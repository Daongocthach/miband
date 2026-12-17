package com.osm.miband9

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.location.Location
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground Service giữ kết nối Mi Band, cập nhật GPS, tải bản đồ và đồng bộ dẫn đường
 * ngay cả khi người dùng thu nhỏ hoặc vuốt tắt MainActivity.
 */
class MapBackgroundService : Service() {

    interface UiListener {
        fun onConnectionStatusChanged(fullStatus: String, summary: String)
        fun onSyncStatusChanged(status: String, isLoading: Boolean)
        fun onMapUpdated(bitmap: Bitmap?, tileMeta: String)
        fun onCoordinatesChanged()
        fun onRouteUpdated(dest: OsmRouter.Destination?, route: OsmRouter.RouteResult?)
        fun onLiveSyncStateChanged(isLive: Boolean)
        fun onSimulatingStateChanged(isSimulating: Boolean)
        fun onLinkStatsChanged(stats: String)
        fun onTestLogAppended(latestLines: String)
        fun onServiceStopped()
    }

    inner class LocalBinder : Binder() {
        fun getService(): MapBackgroundService = this@MapBackgroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var locationHelper: LocationHelper
        private set
    lateinit var bandBridge: BandBridge
        private set
    lateinit var loadTester: LoadTester
        private set

    private var uiListener: UiListener? = null
    private var isForegroundStarted: Boolean = false
    var hasStartedConnection: Boolean = false
        private set

    // Trạng thái bản đồ & dẫn đường dùng chung với UI
    var currentZoom: Int = OsmTileFetcher.DEFAULT_ZOOM
    var currentLat: Double = DEFAULT_LAT
    var currentLon: Double = DEFAULT_LON
    var currentBearing: Float = 0f
    var hasRealGpsFix: Boolean = false

    var watchCenterLat: Double? = null
    var watchCenterLon: Double? = null

    var activeDestination: OsmRouter.Destination? = null
    var availableRoutes: List<OsmRouter.RouteResult> = emptyList()
    var selectedRouteIndex: Int = 0
    var activeRoute: OsmRouter.RouteResult? = null
    var lastRoutedLat: Double = Double.NaN
    var lastRoutedLon: Double = Double.NaN
    private var offRouteStrikes: Int = 0
    private var lastRerouteAtMs: Long = 0L
    /** Tuyến gốc và vị trí (m dọc polyline) đã khớp lần trước, để giữ tiến độ liên tục ở vòng xoay/quay đầu. */
    private var matchedRoute: OsmRouter.RouteResult? = null
    private var matchedAlongMeters: Double? = null
    var travelMode: OsmRouter.TravelMode = OsmRouter.TravelMode.DRIVING

    var isLiveSync: Boolean = false
        private set
    var isSimulating: Boolean = false
        private set

    @Volatile
    private var liveSendingInFlight: Boolean = false
    private var lastSentLat: Double = Double.NaN
    private var lastSentLon: Double = Double.NaN
    private var lastSentBearing: Float = 0f
    private var lastSentZoom: Int = -1
    private var lastSentAtMs: Long = 0L
    private var lastNavSentAtMs: Long = 0L

    private var activeSyncJob: Job? = null
    private var liveSyncJob: Job? = null
    private var simulateJob: Job? = null

    private var lastAckMs: Long = -1
    private var lastImgMs: Long = -1
    private var lastLinkNote: String = ""
    @Volatile
    private var pendingImgAck: CompletableDeferred<Unit>? = null

    var lastBitmap: Bitmap? = null
        private set
    var lastTileMeta: String = ""
        private set
    var connStatusText: String = "Kết nối Mi Band: Đang khởi tạo..."
        private set
    var connSummaryText: String = "Đang khởi tạo..."
        private set
    var syncStatusText: String = "Trạng thái: Sẵn sàng"
        private set
    var isLoading: Boolean = false
        private set

    private var testCounter: Int = 0
    val testLog = ArrayDeque<String>()

    override fun onCreate() {
        super.onCreate()
        OsmTileFetcher.init(cacheDir)
        createNotificationChannel()

        locationHelper = LocationHelper(this)
        bandBridge = BandBridge(
            context = this,
            onStatusChanged = { status ->
                runOnMain {
                    connSummaryText = status
                    connStatusText = "Kết nối Mi Band: $status"
                    uiListener?.onConnectionStatusChanged(connStatusText, connSummaryText)
                    updateNotification()
                }
            },
            onCommandReceived = { command ->
                runOnMain {
                    handleBandCommand(command)
                }
            }
        )

        loadTester = LoadTester(
            bandBridge = bandBridge,
            osmBytesProvider = {
                runCatching {
                    val tile = OsmTileFetcher.fetchTile(currentLat, currentLon, currentZoom, currentBearing)
                    android.util.Base64.decode(tile.base64, android.util.Base64.NO_WRAP)
                }.getOrNull()
            },
            onLog = { line -> runOnMain { appendTestLog(line) } }
        )

        BandBridge.rawListener = { text ->
            runOnMain {
                appendTestLog("← vòng: " + text.take(160))
                notifyLinkStats()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopBackgroundService()
                return START_NOT_STICKY
            }
            ACTION_STOP_LIVE -> {
                stopLiveSync()
                stopRouteSimulation(refreshRealGps = false)
                return START_NOT_STICKY
            }
        }
        if (isLiveSync || isSimulating) {
            startOrUpdateForeground()
            return START_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Không tự tắt service khi người dùng vuốt app khỏi màn hình Đa nhiệm (Recents)
        updateNotification()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        BandBridge.rawListener = null
        locationHelper.stopUpdates()
        activeSyncJob?.cancel()
        liveSyncJob?.cancel()
        simulateJob?.cancel()
        serviceScope.cancel()
        bandBridge.disconnect()
        super.onDestroy()
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        if (listener != null) {
            syncAllToUi(listener)
        }
    }

    fun syncAllToUi(listener: UiListener) {
        listener.onConnectionStatusChanged(connStatusText, connSummaryText)
        listener.onSyncStatusChanged(syncStatusText, isLoading)
        listener.onMapUpdated(lastBitmap, lastTileMeta)
        listener.onCoordinatesChanged()
        listener.onRouteUpdated(activeDestination, activeRoute)
        listener.onLiveSyncStateChanged(isLiveSync)
        listener.onSimulatingStateChanged(isSimulating)
        listener.onLinkStatsChanged(buildLinkStats())
        if (testLog.isNotEmpty()) {
            listener.onTestLogAppended(testLog.takeLast(60).joinToString("\n"))
        }
    }

    /** Cập nhật lại foregroundServiceType khi vừa được cấp quyền GPS (chỉ khi đang chạy nền). */
    fun refreshForegroundType() {
        if (isForegroundStarted) {
            startOrUpdateForeground()
        }
    }

    private fun ensureForegroundStarted() {
        val intent = Intent(this, MapBackgroundService::class.java).apply {
            action = ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        startOrUpdateForeground()
    }

    private fun stopForegroundNotificationIfIdle() {
        if (isLiveSync || isSimulating || !isForegroundStarted) return
        isForegroundStarted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    fun stopBackgroundService() {
        stopLiveSync()
        stopRouteSimulation(refreshRealGps = false)
        activeSyncJob?.cancel()
        locationHelper.stopUpdates()
        bandBridge.disconnect()
        hasStartedConnection = false
        isForegroundStarted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        uiListener?.onServiceStopped()
        stopSelf()
    }

    fun startBandConnection() {
        hasStartedConnection = true
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mac = prefs.getString(KEY_MAC, "").orEmpty().trim()
        val authKey = prefs.getString(KEY_AUTH_KEY, "").orEmpty().trim()
        if (mac.isNotEmpty() && authKey.isNotEmpty()) {
            bandBridge.connectDirect(mac, authKey)
        } else {
            bandBridge.connect()
        }
    }

    fun connectDirect(mac: String, key: String) {
        hasStartedConnection = true
        bandBridge.connectDirect(mac, key)
    }

    fun runLoadTestAll(onFinished: () -> Unit) {
        serviceScope.launch {
            try {
                loadTester.runAll(reps = 3)
            } finally {
                onFinished()
            }
        }
    }

    fun runLoadTestSingle(case: LoadTester.TestCase) {
        serviceScope.launch {
            loadTester.runSingle(case)
        }
    }

    fun appendTestLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        testLog.addLast("$ts $line")
        while (testLog.size > 300) testLog.removeFirst()
        uiListener?.onTestLogAppended(testLog.takeLast(60).joinToString("\n"))
    }

    fun clearTestLog() {
        testLog.clear()
    }

    fun buildLinkStats(): String {
        val ack = if (lastAckMs >= 0) "${lastAckMs}ms" else "-"
        val img = if (lastImgMs >= 0) "${lastImgMs}ms" else "-"
        return "tx ${BandBridge.txPackets.get()} • rx ${BandBridge.rxPackets.get()} • ack $ack • img $img$lastLinkNote"
    }

    private fun notifyLinkStats() {
        uiListener?.onLinkStatsChanged(buildLinkStats())
    }

    fun startLiveSync() {
        stopRouteSimulation(refreshRealGps = false)
        liveSyncJob?.cancel()
        isLiveSync = true
        watchCenterLat = null
        watchCenterLon = null
        uiListener?.onLiveSyncStateChanged(true)
        ensureForegroundStarted()
        updateNotification()

        liveSyncJob = serviceScope.launch {
            liveSendingInFlight = true
            try {
                refreshAndSendAwait(source = "Live")
            } finally {
                liveSendingInFlight = false
            }
        }
        locationHelper.startUpdates(minTimeMs = 1_500L, minDistanceM = 5f) { loc ->
            onLiveLocation(loc)
        }
    }

    fun stopLiveSync() {
        locationHelper.stopUpdates()
        liveSyncJob?.cancel()
        liveSyncJob = null
        liveSendingInFlight = false
        if (!isLiveSync) return
        isLiveSync = false
        uiListener?.onLiveSyncStateChanged(false)
        stopForegroundNotificationIfIdle()
    }

    private fun onLiveLocation(loc: Location) {
        if (!isLiveSync) return
        currentLat = loc.latitude
        currentLon = loc.longitude
        if (loc.hasBearing()) currentBearing = loc.bearing
        hasRealGpsFix = true
        uiListener?.onCoordinatesChanged()

        if (liveSendingInFlight || loadTester.running) return

        val now = System.currentTimeMillis()
        val elapsedMs = now - lastSentAtMs
        val movedMeters = if (lastSentLat.isNaN()) Double.MAX_VALUE
        else OsmRouter.haversineMeters(lastSentLat, lastSentLon, currentLat, currentLon)
        val bearingDiff = kotlin.math.abs(((currentBearing - lastSentBearing + 540f) % 360f) - 180f)

        val minIntervalMs = when {
            loc.hasSpeed() && loc.speed > 5.0f -> 2_000L
            loc.hasSpeed() && loc.speed > 2.5f -> 3_000L
            else -> 4_000L
        }

        val needMapFrame = lastSentLat.isNaN() ||
            (elapsedMs >= minIntervalMs && (movedMeters >= 12.0 || bearingDiff >= 15f || currentZoom != lastSentZoom)) ||
            elapsedMs >= 20_000L

        if (needMapFrame) {
            liveSyncJob = serviceScope.launch {
                liveSendingInFlight = true
                try {
                    refreshAndSendAwait(source = "Live", skipLocationQuery = true)
                } finally {
                    liveSendingInFlight = false
                }
            }
            return
        }

        val route = activeRoute
        if (route != null && now - lastNavSentAtMs >= 1_500L) {
            lastNavSentAtMs = now
            val msg = BandBridge.buildNavMessage(
                turn = route.turnCode,
                dist = route.distanceText,
                street = route.streetName,
                totalDist = OsmRouter.formatDistance(route.totalDistanceMeters),
                totalDur = if (route.durationSeconds > 0) OsmRouter.formatDuration(route.durationSeconds) else ""
            )
            bandBridge.sendText(msg) { _, _ -> }
        }
    }

    fun startRouteSimulation() {
        val route = activeRoute ?: return
        val dest = activeDestination ?: return
        if (route.points.size < 2) return

        stopLiveSync()
        simulateJob?.cancel()
        isSimulating = true
        uiListener?.onSimulatingStateChanged(true)
        ensureForegroundStarted()
        updateNotification()

        val samples = sampleRoutePoints(route.points, stepMeters = 70.0)
        val totalBaseDist = route.totalDistanceMeters.coerceAtLeast(1.0)
        val totalBaseDur = route.durationSeconds

        simulateJob = serviceScope.launch {
            try {
                for (i in samples.indices) {
                    val (lat, lon) = samples[i]
                    currentLat = lat
                    currentLon = lon
                    if (i < samples.lastIndex) {
                        currentBearing = bearingBetween(
                            lat, lon,
                            samples[i + 1].first, samples[i + 1].second
                        )
                    }

                    var remMeters = 0.0
                    for (k in i until samples.lastIndex) {
                        remMeters += OsmRouter.haversineMeters(
                            samples[k].first, samples[k].second,
                            samples[k + 1].first, samples[k + 1].second
                        )
                    }
                    val remDur = if (totalBaseDur > 0) totalBaseDur * (remMeters / totalBaseDist) else 0.0
                    val traveled = (totalBaseDist - remMeters).coerceAtLeast(0.0)

                    var turn = "straight"
                    var distToTurn = remMeters
                    var nextStreet = route.streetName
                    if (i >= samples.lastIndex - 1 || remMeters <= 40.0) {
                        turn = "arrive"
                        distToTurn = remMeters
                        nextStreet = ""
                    } else if (route.steps.size >= 2) {
                        var acc = 0.0
                        var found = false
                        for (sIdx in 0 until route.steps.lastIndex) {
                            acc += route.steps[sIdx].distanceMeters
                            if (acc > traveled + 10.0) {
                                val nextStep = route.steps[sIdx + 1]
                                turn = nextStep.turnCode
                                distToTurn = (acc - traveled).coerceAtLeast(5.0)
                                nextStreet = nextStep.streetName
                                found = true
                                break
                            }
                        }
                        if (!found) {
                            turn = "arrive"
                            distToTurn = remMeters
                            nextStreet = ""
                        }
                    }

                    val simRoute = route.copy(
                        turnCode = turn,
                        distanceText = OsmRouter.formatDistance(distToTurn.coerceAtLeast(1.0)),
                        streetName = nextStreet,
                        totalDistanceMeters = remMeters,
                        durationSeconds = remDur
                    )
                    activeRoute = simRoute
                    uiListener?.onRouteUpdated(dest, simRoute)
                    updateNotification()
                    refreshAndSendAwait(source = "Mô phỏng", skipRouteFetch = true)
                    delay(1_500L)
                }
            } finally {
                stopRouteSimulation(refreshRealGps = false)
            }
        }
    }

    fun stopRouteSimulation(refreshRealGps: Boolean) {
        simulateJob?.cancel()
        simulateJob = null
        if (!isSimulating) return
        isSimulating = false
        uiListener?.onSimulatingStateChanged(false)
        stopForegroundNotificationIfIdle()
        if (refreshRealGps) {
            currentBearing = 0f
            refreshAndSend(source = "Dừng mô phỏng")
        }
    }

    private fun handleBandCommand(command: BandBridge.BandCommand) {
        if (command.cmd == "ack" || command.cmd == "img") {
            val json = command.extra
            val id = json?.optInt("id", -1) ?: -1
            val started = BandBridge.transferStartedAt[id]
            if (started != null) {
                val ms = System.currentTimeMillis() - started
                if (command.cmd == "ack") {
                    lastAckMs = ms
                    lastLinkNote = if (json?.optBoolean("ok") == false) " • THIẾU GÓI" else ""
                } else {
                    lastImgMs = ms
                    BandBridge.transferStartedAt.remove(id)
                    lastLinkNote = if (json?.optBoolean("ok") == false) " • LỖI ẢNH ${json.optString("e")}" else ""
                    pendingImgAck?.complete(Unit)
                }
            }
            notifyLinkStats()
            loadTester.onBandCommand(command)
            return
        }
        if (loadTester.running) return
        val nextZoom = when (command.cmd) {
            "zoom_in" -> {
                val z = command.zoom
                if (z != null && z != currentZoom) z else currentZoom + 1
            }
            "zoom_out" -> {
                val z = command.zoom
                if (z != null && z != currentZoom) z else currentZoom - 1
            }
            else -> command.zoom ?: currentZoom
        }.coerceIn(OsmTileFetcher.MIN_ZOOM, OsmTileFetcher.MAX_ZOOM)

        currentZoom = nextZoom
        when (command.cmd) {
            "pan" -> {
                val dx = command.extra?.optInt("dx", 0) ?: 0
                val dy = command.extra?.optInt("dy", 0) ?: 0
                applyWatchPan(dx, dy)
            }
            "recenter" -> {
                watchCenterLat = null
                watchCenterLon = null
            }
        }
        uiListener?.onCoordinatesChanged()
        refreshAndSend(source = "Lệnh Mi Band (${command.cmd})")
    }

    private fun applyWatchPan(dxPx: Int, dyPx: Int) {
        if (dxPx == 0 && dyPx == 0) return
        val baseLat = watchCenterLat ?: currentLat
        val baseLon = watchCenterLon ?: currentLon
        val c = OsmTileFetcher.toSlippyTile(baseLat, baseLon, currentZoom)
        val n = (1 shl currentZoom).toDouble()
        val tileSize = 256.0
        val rad = Math.toRadians(currentBearing.toDouble())
        val mapDx = -dxPx * kotlin.math.cos(rad) + dyPx * kotlin.math.sin(rad)
        val mapDy = -dxPx * kotlin.math.sin(rad) - dyPx * kotlin.math.cos(rad)
        val newFx = (c.fx + mapDx / tileSize).coerceIn(0.0, n - 0.0001)
        val newFy = (c.fy + mapDy / tileSize).coerceIn(0.0, n - 0.0001)
        watchCenterLon = newFx / n * 360.0 - 180.0
        val latRad = kotlin.math.atan(kotlin.math.sinh(Math.PI * (1.0 - 2.0 * newFy / n)))
        watchCenterLat = Math.toDegrees(latRad)
    }

    fun sendTestText() {
        testCounter++
        val n = testCounter
        setSyncState("Trạng thái: Đang gửi test #$n...", isLoading)
        bandBridge.sendText(BandBridge.buildTestMessage(n)) { ok, message ->
            runOnMain {
                setSyncState("Trạng thái: Test #$n ${if (ok) "đã gửi" else "lỗi"} – $message", isLoading)
            }
        }
    }

    fun refreshAndSend(
        source: String,
        sendToBand: Boolean = true,
        skipRouteFetch: Boolean = false
    ) {
        activeSyncJob?.cancel()
        activeSyncJob = serviceScope.launch {
            refreshAndSendAwait(source, sendToBand, skipRouteFetch)
        }
    }

    suspend fun refreshAndSendAwait(
        source: String,
        sendToBand: Boolean = true,
        skipRouteFetch: Boolean = false,
        skipLocationQuery: Boolean = false
    ) {
        setSyncState("Đang cập nhật ($source)...", true)

        if (!isSimulating && !skipLocationQuery) {
            val location = locationHelper.getQuickLocation()
            if (location != null) {
                currentLat = location.latitude
                currentLon = location.longitude
                if (location.hasBearing()) {
                    currentBearing = location.bearing
                }
                hasRealGpsFix = true
            }
        }
        uiListener?.onCoordinatesChanged()

        val dest = activeDestination
        if (dest != null && !skipRouteFetch) {
            // Tuyến gốc từ API (đủ polyline + các bước). activeRoute là bản đã cập nhật tiến độ.
            val baseRoute = availableRoutes.getOrNull(selectedRouteIndex)
            // Chỉ dùng tiến độ cũ khi vẫn là cùng một tuyến (đổi tuyến/tính lại đường thì khớp lại từ đầu)
            val prevAlong = matchedAlongMeters.takeIf { baseRoute != null && baseRoute === matchedRoute }
            val progress = baseRoute?.let { OsmRouter.progressAlong(it, currentLat, currentLon, prevAlong) }
            val threshold = if (travelMode == OsmRouter.TravelMode.FOOT) OFF_ROUTE_WALK_M else OFF_ROUTE_DRIVE_M
            val offRoute = progress == null || progress.offRouteMeters > threshold
            offRouteStrikes = if (offRoute) offRouteStrikes + 1 else 0

            // Chỉ gọi Routes API khi chưa có tuyến hoặc lệch tuyến (2 lần liên tiếp, hoặc lệch xa),
            // và cách lần gọi trước ít nhất REROUTE_MIN_INTERVAL_MS.
            val farOff = progress != null && progress.offRouteMeters > threshold * 2.5
            val now = System.currentTimeMillis()
            val needReroute = baseRoute == null ||
                (offRoute && (offRouteStrikes >= 2 || farOff || progress == null) &&
                    now - lastRerouteAtMs >= REROUTE_MIN_INTERVAL_MS)

            if (needReroute) {
                lastRerouteAtMs = now
                runCatching {
                    // Lần đầu (chưa có tuyến) lấy đủ tuyến thay thế + giao thông; tính lại khi lệch tuyến dùng SKU rẻ.
                    val routes = OsmRouter.fetchRoutes(
                        currentLat, currentLon, dest.lat, dest.lon, travelMode,
                        economy = baseRoute != null
                    )
                    availableRoutes = routes
                    selectedRouteIndex = selectedRouteIndex.coerceIn(0, routes.lastIndex)
                    val updatedRoute = routes[selectedRouteIndex]
                    activeRoute = updatedRoute
                    lastRoutedLat = currentLat
                    lastRoutedLon = currentLon
                    offRouteStrikes = 0
                    uiListener?.onRouteUpdated(dest, updatedRoute)
                    updateNotification()
                }
            } else if (progress != null && !offRoute) {
                matchedRoute = baseRoute
                matchedAlongMeters = progress.alongMeters
                activeRoute = progress.route
                uiListener?.onRouteUpdated(dest, progress.route)
                updateNotification()
            }
        }

        try {
            val route = activeRoute
            val tileResult = OsmTileFetcher.fetchTile(
                lat = currentLat,
                lon = currentLon,
                zoom = currentZoom,
                bearingDegrees = currentBearing,
                routePoints = route?.points.orEmpty(),
                centerLat = watchCenterLat ?: currentLat,
                centerLon = watchCenterLon ?: currentLon
            )

            lastBitmap = tileResult.bitmap
            lastTileMeta = String.format(
                Locale.US,
                "z=%d • %.1fKB",
                tileResult.coords.zoom,
                tileResult.pngBytesCount / 1024.0
            )
            uiListener?.onMapUpdated(lastBitmap, lastTileMeta)

            val payload = BandBridge.MapPayload(
                lat = roundCoord(currentLat),
                lon = roundCoord(currentLon),
                zoom = currentZoom,
                place = dest?.name ?: "Google Maps",
                image = tileResult.base64,
                format = "jpg",
                turn = route?.turnCode ?: "none",
                dist = route?.distanceText.orEmpty(),
                street = route?.streetName.orEmpty(),
                totalDist = route?.let { OsmRouter.formatDistance(it.totalDistanceMeters) }.orEmpty(),
                totalDur = route?.takeIf { it.durationSeconds > 0 }
                    ?.let { OsmRouter.formatDuration(it.durationSeconds) }.orEmpty()
            )

            if (sendToBand && !loadTester.running) {
                val sendDone = CompletableDeferred<Boolean>()
                val imgDone = CompletableDeferred<Unit>()
                pendingImgAck = imgDone
                bandBridge.sendPayload(payload) { ok, message ->
                    runOnMain {
                        setSyncState(message, isLoading)
                        notifyLinkStats()
                    }
                    sendDone.complete(ok)
                }
                val sentOk = withTimeoutOrNull(5_000L) { sendDone.await() } == true
                if (sentOk) {
                    lastSentLat = currentLat
                    lastSentLon = currentLon
                    lastSentBearing = currentBearing
                    lastSentZoom = currentZoom
                    lastSentAtMs = System.currentTimeMillis()
                    lastNavSentAtMs = lastSentAtMs
                    withTimeoutOrNull(3_000L) { imgDone.await() }
                }
                if (pendingImgAck === imgDone) pendingImgAck = null
                setSyncState(syncStatusText, false)
            } else {
                setSyncState("Đã cập nhật xem trước", false)
            }
        } catch (e: Exception) {
            setSyncState("Lỗi tải bản đồ: ${e.message}", false)
        }
    }

    private fun setSyncState(status: String, loading: Boolean) {
        syncStatusText = status
        isLoading = loading
        uiListener?.onSyncStatusChanged(status, loading)
        updateNotification()
    }

    private fun startOrUpdateForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (locationHelper.hasLocationPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isForegroundStarted = true
    }

    private fun updateNotification() {
        if (!isForegroundStarted) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopServiceIntent = Intent(this, MapBackgroundService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopServicePending = PendingIntent.getService(
            this,
            1,
            stopServiceIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            isSimulating -> "Đang mô phỏng lộ trình • Mi Band"
            isLiveSync && activeRoute != null -> "Đang dẫn đường • Mi Band"
            isLiveSync -> "Đang đồng bộ GPS • Mi Band"
            else -> "OSM Map • Đang chạy nền"
        }

        val route = activeRoute
        val content = if (route != null && (isLiveSync || isSimulating)) {
            val turnPart = listOf(route.distanceText, route.streetName)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (turnPart.isNotBlank()) "$turnPart • $connSummaryText" else connSummaryText
        } else {
            "$connSummaryText • $syncStatusText"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_navigation)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (isLiveSync || isSimulating) {
            val stopLiveIntent = Intent(this, MapBackgroundService::class.java).apply {
                action = ACTION_STOP_LIVE
            }
            val stopLivePending = PendingIntent.getService(
                this,
                2,
                stopLiveIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_stop, "Dừng Live", stopLivePending)
        }

        builder.addAction(R.drawable.ic_close, "Tắt chạy nền", stopServicePending)
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Chạy nền bản đồ & Mi Band",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Giữ kết nối Mi Band và đồng bộ GPS khi tắt hoặc thu nhỏ ứng dụng"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun sampleRoutePoints(
        points: List<Pair<Double, Double>>,
        stepMeters: Double
    ): List<Pair<Double, Double>> {
        if (points.size < 2) return points
        val out = mutableListOf(points.first())
        var acc = 0.0
        for (i in 0 until points.lastIndex) {
            val (aLat, aLon) = points[i]
            val (bLat, bLon) = points[i + 1]
            val seg = OsmRouter.haversineMeters(aLat, aLon, bLat, bLon)
            if (seg <= 0.5) continue
            var d = stepMeters - acc
            while (d <= seg) {
                val t = d / seg
                out.add((aLat + (bLat - aLat) * t) to (aLon + (bLon - aLon) * t))
                d += stepMeters
            }
            acc = (seg - (d - stepMeters)).coerceAtLeast(0.0)
        }
        if (out.last() != points.last()) out.add(points.last())
        return out
    }

    private fun bearingBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = kotlin.math.sin(dLambda) * kotlin.math.cos(phi2)
        val x = kotlin.math.cos(phi1) * kotlin.math.sin(phi2) -
            kotlin.math.sin(phi1) * kotlin.math.cos(phi2) * kotlin.math.cos(dLambda)
        val deg = Math.toDegrees(kotlin.math.atan2(y, x)).toFloat()
        return (deg + 360f) % 360f
    }

    private fun roundCoord(value: Double): Double {
        return Math.round(value * 10_000.0) / 10_000.0
    }

    companion object {
        private const val CHANNEL_ID = "osm_map_background"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.osm.miband9.ACTION_START_BG"
        private const val ACTION_STOP_SERVICE = "com.osm.miband9.ACTION_STOP_BG"
        private const val ACTION_STOP_LIVE = "com.osm.miband9.ACTION_STOP_LIVE"

        /** Lệch khỏi polyline quá ngưỡng này mới coi là đi sai đường (tính lại tuyến). */
        private const val OFF_ROUTE_DRIVE_M = 40.0
        private const val OFF_ROUTE_WALK_M = 30.0
        /** Khoảng cách tối thiểu giữa 2 lần gọi Routes API khi tính lại đường. */
        private const val REROUTE_MIN_INTERVAL_MS = 15_000L

        private const val DEFAULT_LAT = 10.7769
        private const val DEFAULT_LON = 106.7009
        private const val PREFS_NAME = "direct_band_prefs"
        private const val KEY_MAC = "band_mac"
        private const val KEY_AUTH_KEY = "band_auth_key"

        fun start(context: Context) {
            val intent = Intent(context, MapBackgroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
