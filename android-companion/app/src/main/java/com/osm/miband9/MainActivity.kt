package com.osm.miband9

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.osm.miband9.databinding.ActivityMainBinding
import com.osm.miband9.databinding.DialogBandDeviceBinding
import com.osm.miband9.databinding.DialogLoadTestBinding
import com.osm.miband9.databinding.DialogSavedPlacesBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var bgService: MapBackgroundService? = null
    private var isBound: Boolean = false

    private val bandBridge: BandBridge? get() = bgService?.bandBridge
    private val loadTester: LoadTester? get() = bgService?.loadTester
    private val testLog: ArrayDeque<String>? get() = bgService?.testLog

    private var currentZoom: Int
        get() = bgService?.currentZoom ?: OsmTileFetcher.DEFAULT_ZOOM
        set(value) { bgService?.currentZoom = value }
    private var currentLat: Double
        get() = bgService?.currentLat ?: DEFAULT_LAT
        set(value) { bgService?.currentLat = value }
    private var currentLon: Double
        get() = bgService?.currentLon ?: DEFAULT_LON
        set(value) { bgService?.currentLon = value }
    private var currentBearing: Float
        get() = bgService?.currentBearing ?: 0f
        set(value) { bgService?.currentBearing = value }
    private var hasRealGpsFix: Boolean
        get() = bgService?.hasRealGpsFix ?: false
        set(value) { bgService?.hasRealGpsFix = value }

    private var watchCenterLat: Double?
        get() = bgService?.watchCenterLat
        set(value) { bgService?.watchCenterLat = value }
    private var watchCenterLon: Double?
        get() = bgService?.watchCenterLon
        set(value) { bgService?.watchCenterLon = value }

    private var activeDestination: OsmRouter.Destination?
        get() = bgService?.activeDestination
        set(value) { bgService?.activeDestination = value }
    private var availableRoutes: List<OsmRouter.RouteResult>
        get() = bgService?.availableRoutes.orEmpty()
        set(value) { bgService?.availableRoutes = value }
    private var selectedRouteIndex: Int
        get() = bgService?.selectedRouteIndex ?: 0
        set(value) { bgService?.selectedRouteIndex = value }
    private var activeRoute: OsmRouter.RouteResult?
        get() = bgService?.activeRoute
        set(value) { bgService?.activeRoute = value }
    private var lastRoutedLat: Double
        get() = bgService?.lastRoutedLat ?: Double.NaN
        set(value) { bgService?.lastRoutedLat = value }
    private var lastRoutedLon: Double
        get() = bgService?.lastRoutedLon ?: Double.NaN
        set(value) { bgService?.lastRoutedLon = value }
    private var travelMode: OsmRouter.TravelMode
        get() = bgService?.travelMode ?: OsmRouter.TravelMode.DRIVING
        set(value) { bgService?.travelMode = value }

    private val isLiveSync: Boolean
        get() = bgService?.isLiveSync ?: false
    private val isSimulating: Boolean
        get() = bgService?.isSimulating ?: false

    private var connDetailsExpanded: Boolean = false
    private var searchSuggestJob: Job? = null
    private var zoomDebounceJob: Job? = null
    private var suppressSuggestOnce: Boolean = false

    private var loadTestDialog: AlertDialog? = null
    private var loadTestBinding: DialogLoadTestBinding? = null
    private var deviceDialog: AlertDialog? = null
    private var deviceBinding: DialogBandDeviceBinding? = null

    private val uiListener = object : MapBackgroundService.UiListener {
        override fun onConnectionStatusChanged(fullStatus: String, summary: String) {
            binding.tvConnectionStatus.text = fullStatus
            binding.tvConnSummary.text = summary
            deviceBinding?.tvDialogConnStatus?.text = fullStatus
            updateConnectionBadge(summary)
        }

        override fun onSyncStatusChanged(status: String, isLoading: Boolean) {
            binding.tvSyncStatus.text = status
            setLoading(isLoading)
        }

        override fun onMapUpdated(bitmap: Bitmap?, tileMeta: String) {
            if (bitmap != null) {
                binding.ivMapPreview.setImageBitmap(bitmap)
            }
            if (tileMeta.isNotEmpty()) {
                binding.tvTileMeta.text = tileMeta
            }
            updateFullMapState()
        }

        override fun onCoordinatesChanged() {
            updateLabels()
        }

        override fun onRouteUpdated(dest: OsmRouter.Destination?, route: OsmRouter.RouteResult?) {
            if (dest != null && route != null) {
                renderRouteCard(dest, route)
            } else {
                updateWatchPreviewOverlay(null)
            }
        }

        override fun onLiveSyncStateChanged(isLive: Boolean) {
            updateStartButtonUi()
        }

        override fun onSimulatingStateChanged(isSimulating: Boolean) {
            updateSimulateButtonUi()
        }

        override fun onLinkStatsChanged(stats: String) {
            binding.tvLinkStats.text = stats
            deviceBinding?.tvDialogLinkStats?.text = stats
        }

        override fun onTestLogAppended(latestLines: String) {
            loadTestBinding?.tvTestLog?.text = latestLines
        }

        override fun onServiceStopped() {
            updateStartButtonUi()
            updateSimulateButtonUi()
            binding.tvConnectionStatus.text = "Kết nối Mi Band: Đã tắt chạy nền"
            binding.tvConnSummary.text = "Đã tắt"
            binding.tvSyncStatus.text = "Trạng thái: Đã dừng chạy nền"
            updateConnectionBadge("Đã tắt")
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? MapBackgroundService.LocalBinder ?: return
            val s = binder.getService()
            bgService = s
            isBound = true
            s.setUiListener(uiListener)
            if (!s.hasStartedConnection) {
                requestRequiredPermissionsOrStart()
            } else {
                updateTravelModeButtons()
                updateLabels()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bgService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val locationGranted =
            results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        bgService?.refreshForegroundType()
        if (locationGranted) {
            refreshAndSend(source = "Quyền GPS đã cấp", sendToBand = false)
        } else {
            binding.tvSyncStatus.text =
                "Trạng thái: Chưa có quyền GPS, dùng tọa độ mặc định để xem trước"
            refreshAndSend(source = "Tọa độ mặc định", sendToBand = false)
        }
        startBandConnection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedTheme()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        OsmTileFetcher.init(cacheDir)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        appVersionLabel = "Phiên bản $versionName • $packageName • Band 9 & 10"

        setupUi()
        updateWatchPreviewOverlay(null)
        updateLabels()

        bindService(
            Intent(this, MapBackgroundService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        // Không dừng MapBackgroundService / GPS / BandBridge để app tiếp tục chạy nền với thông báo
        bgService?.setUiListener(null)
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    private var appVersionLabel: String = ""

    private fun setupUi() {
        binding.btnRefreshSend.setOnClickListener {
            if (isLiveSync) {
                stopLiveSync()
            } else {
                startLiveSync()
            }
        }

        binding.cardWatchPreview.setOnClickListener {
            showBandDeviceDialog()
        }

        binding.btnBandMenu.setOnClickListener {
            showBandDeviceDialog()
        }

        binding.tvConnBadge.setOnClickListener {
            showBandDeviceDialog()
        }

        binding.btnOpenLoadTest.setOnClickListener {
            showLoadTestDialog()
        }

        binding.btnRecenter.setOnClickListener {
            watchCenterLat = null
            watchCenterLon = null
            binding.fullMapView.recenterOnUser()
            refreshAndSend(source = "Về vị trí GPS", sendToBand = false)
        }

        binding.btnSearchRoute.setOnClickListener {
            searchAndStartRoute()
        }

        // Nhấn giữ trên bản đồ để chọn điểm đến bằng tay
        binding.fullMapView.onLocationPicked = { lat, lon -> onMapLocationPicked(lat, lon) }

        binding.etDestination.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                searchAndStartRoute()
                true
            } else {
                false
            }
        }

        binding.etDestination.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                binding.btnClearSearch.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                if (suppressSuggestOnce) {
                    suppressSuggestOnce = false
                    return
                }
                val q = s?.toString()?.trim().orEmpty()
                searchSuggestJob?.cancel()
                if (q.length < 2) {
                    hideSearchResults()
                    return
                }
                searchSuggestJob = lifecycleScope.launch {
                    delay(450)
                    fetchAndShowSuggestions(q)
                }
            }
        })

        binding.btnClearRoute.setOnClickListener {
            clearRoute()
        }

        // Nút X: xoá toàn bộ nội dung ô tìm kiếm và đóng danh sách gợi ý
        binding.btnClearSearch.setOnClickListener {
            searchSuggestJob?.cancel()
            hideSearchResults()
            binding.etDestination.text?.clear()
            binding.etDestination.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.etDestination, InputMethodManager.SHOW_IMPLICIT)
        }

        binding.btnSaveDestination.setOnClickListener {
            toggleSaveActiveDestination()
        }

        binding.btnRecentDestinations.setOnClickListener {
            showRecentDestinationsDialog()
        }

        binding.btnModeDriving.setOnClickListener { applyTravelMode(OsmRouter.TravelMode.DRIVING) }
        binding.btnModeFoot.setOnClickListener { applyTravelMode(OsmRouter.TravelMode.FOOT) }

        binding.btnSimulateRoute.setOnClickListener {
            if (isSimulating) {
                stopRouteSimulation(refreshRealGps = true)
            } else {
                startRouteSimulation()
            }
        }

        binding.btnToggleConnDetails.setOnClickListener {
            connDetailsExpanded = !connDetailsExpanded
            binding.layoutConnDetails.visibility = if (connDetailsExpanded) View.VISIBLE else View.GONE
            binding.ivConnExpand.setImageResource(
                if (connDetailsExpanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more
            )
        }

        binding.btnZoomOut.setOnClickListener { adjustZoom(-1) }
        binding.btnZoomIn.setOnClickListener { adjustZoom(1) }

        updateTravelModeButtons()
    }

    private val chunkSizes = intArrayOf(150, 300, 450, 600, 750)
    private val chunkDelays = longArrayOf(20L, 40L, 80L, 150L)

    private fun styleCustomDialogWindow(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    private fun styleSystemDialogWindow(dialog: AlertDialog) {
        val inset = (16 * resources.displayMetrics.density).toInt()
        val bg = ContextCompat.getDrawable(this, R.drawable.bg_dialog_rounded)
        if (bg != null) {
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(bg, inset))
        }
    }

    private fun selectableItemBgResId(): Int {
        val outValue = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        return outValue.resourceId
    }

    private fun showBandDeviceDialog() {
        deviceDialog?.dismiss()
        val dlgBinding = DialogBandDeviceBinding.inflate(layoutInflater)
        deviceBinding = dlgBinding

        dlgBinding.tvDialogPackageInfo.text = appVersionLabel
        dlgBinding.tvDialogCoordinates.text = String.format(
            Locale.US,
            "GPS: %.5f, %.5f%s • Zoom %d",
            currentLat,
            currentLon,
            if (hasRealGpsFix) "" else " (mặc định)",
            currentZoom
        )
        dlgBinding.tvDialogConnStatus.text = binding.tvConnectionStatus.text
        dlgBinding.tvDialogLinkStats.text = binding.tvLinkStats.text

        dlgBinding.btnDirectConnect.setOnClickListener { showDirectConnectDialog() }
        dlgBinding.btnInstallRpk.setOnClickListener { installBundledRpk() }
        dlgBinding.btnSendTest.setOnClickListener { sendTestText() }

        updateThemeButtons(dlgBinding, getSavedThemeMode())
        dlgBinding.btnThemeLight.setOnClickListener { selectThemeMode(THEME_LIGHT, dlgBinding) }
        dlgBinding.btnThemeDark.setOnClickListener { selectThemeMode(THEME_DARK, dlgBinding) }
        dlgBinding.btnThemeSystem.setOnClickListener { selectThemeMode(THEME_SYSTEM, dlgBinding) }

        val dialog = AlertDialog.Builder(this)
            .setView(dlgBinding.root)
            .create()
        styleCustomDialogWindow(dialog)
        dlgBinding.btnCloseDeviceDialog.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (deviceBinding === dlgBinding) deviceBinding = null
            if (deviceDialog === dialog) deviceDialog = null
        }
        deviceDialog = dialog
        dialog.show()
    }

    private fun showLoadTestDialog() {
        val service = bgService ?: return
        val tester = service.loadTester
        val log = service.testLog
        loadTestDialog?.dismiss()
        val dlgBinding = DialogLoadTestBinding.inflate(layoutInflater)
        loadTestBinding = dlgBinding

        dlgBinding.btnChunkSize.text = "Gói: ${tester.chunkChars}"
        dlgBinding.btnChunkDelay.text = "Nghỉ: ${BandBridge.chunkDelayMs}ms"
        dlgBinding.tvTestLog.text =
            if (log.isEmpty()) "(chưa chạy test)" else log.takeLast(60).joinToString("\n")
        dlgBinding.btnRunAll.text = if (tester.running) "Dừng" else "Chạy tất cả ×3"
        dlgBinding.btnRunAll.setIconResource(if (tester.running) R.drawable.ic_stop else R.drawable.ic_play_arrow)

        dlgBinding.btnChunkSize.setOnClickListener {
            val i = chunkSizes.indexOf(tester.chunkChars)
            tester.chunkChars = chunkSizes[(i + 1) % chunkSizes.size]
            dlgBinding.btnChunkSize.text = "Gói: ${tester.chunkChars}"
            refreshTestCaseButtons()
        }
        dlgBinding.btnChunkDelay.setOnClickListener {
            val i = chunkDelays.indexOf(BandBridge.chunkDelayMs)
            BandBridge.chunkDelayMs = chunkDelays[(i + 1) % chunkDelays.size]
            dlgBinding.btnChunkDelay.text = "Nghỉ: ${BandBridge.chunkDelayMs}ms"
        }
        dlgBinding.btnRunAll.setOnClickListener {
            if (tester.running) {
                tester.stopRequested = true
                dlgBinding.btnRunAll.text = "Đang dừng..."
                return@setOnClickListener
            }
            dlgBinding.btnRunAll.text = "Dừng"
            dlgBinding.btnRunAll.setIconResource(R.drawable.ic_stop)
            service.runLoadTestAll {
                loadTestBinding?.btnRunAll?.text = "Chạy tất cả ×3"
                loadTestBinding?.btnRunAll?.setIconResource(R.drawable.ic_play_arrow)
            }
        }
        dlgBinding.btnCopyLog.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("miband load test", log.joinToString("\n")))
            Toast.makeText(this, "Đã copy ${log.size} dòng log", Toast.LENGTH_SHORT).show()
        }
        dlgBinding.btnClearLog.setOnClickListener {
            service.clearTestLog()
            dlgBinding.tvTestLog.text = "(đã xóa log)"
        }

        val container = dlgBinding.testCaseContainer
        container.removeAllViews()
        for (case in tester.cases) {
            val btn = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                tag = case
                text = case.label
                isAllCaps = false
                textSize = 12f
                cornerRadius = (14 * resources.displayMetrics.density).toInt()
                strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.border_color))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setOnClickListener {
                    if (tester.running) {
                        Toast.makeText(this@MainActivity, "Đang chạy test, đợi xong đã", Toast.LENGTH_SHORT).show()
                    } else {
                        service.runLoadTestSingle(case)
                    }
                }
            }
            container.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        refreshTestCaseButtons()

        val dialog = AlertDialog.Builder(this)
            .setView(dlgBinding.root)
            .create()
        styleCustomDialogWindow(dialog)
        dlgBinding.btnCloseLoadTest.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (loadTestBinding === dlgBinding) loadTestBinding = null
            if (loadTestDialog === dialog) loadTestDialog = null
        }
        loadTestDialog = dialog
        dialog.show()
    }

    /** Ghi kích thước + số gói lên từng nút (tạo dữ liệu nền, bỏ qua tile OSM cần mạng). */
    private fun refreshTestCaseButtons() {
        val tester = loadTester ?: return
        val container = loadTestBinding?.testCaseContainer ?: return
        lifecycleScope.launch {
            for (i in 0 until container.childCount) {
                val btn = container.getChildAt(i) as? android.widget.Button ?: continue
                val case = btn.tag as? LoadTester.TestCase ?: continue
                if (case.key == "osm") continue
                val p = tester.prepare(case) ?: continue
                btn.text = if (p.format == "show" || p.format == "ping") "${case.label}  •  không truyền"
                    else "${case.label}  •  ${LoadTester.fmtSize(p.bytes.size)}  •  ${tester.packetsFor(p)} gói"
            }
        }
    }

    private fun adjustZoom(delta: Int) {
        val next = (currentZoom + delta).coerceIn(OsmTileFetcher.MIN_ZOOM, OsmTileFetcher.MAX_ZOOM)
        if (next == currentZoom) return
        currentZoom = next
        binding.tvTileMeta.text = "z=$currentZoom"
        updateLabels()
        zoomDebounceJob?.cancel()
        zoomDebounceJob = lifecycleScope.launch {
            delay(1_000L)
            refreshAndSend(source = "Zoom $currentZoom", skipRouteFetch = true)
        }
    }

    private fun applyTravelMode(mode: OsmRouter.TravelMode) {
        if (travelMode == mode) return
        travelMode = mode
        updateTravelModeButtons()
        val dest = activeDestination ?: return
        lifecycleScope.launch {
            startRouteToDestination(dest)
        }
    }

    private fun updateTravelModeButtons() {
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.card_bg))
        val inactiveText = ContextCompat.getColor(this, R.color.text_primary)
        val map = listOf(
            OsmRouter.TravelMode.DRIVING to binding.btnModeDriving,
            OsmRouter.TravelMode.FOOT to binding.btnModeFoot
        )
        for ((mode, btn) in map) {
            val selected = mode == travelMode
            btn.backgroundTintList = if (selected) activeBg else inactiveBg
            btn.setTextColor(if (selected) Color.WHITE else inactiveText)
        }
    }

    private fun clearRoute() {
        stopRouteSimulation(refreshRealGps = false)
        searchSuggestJob?.cancel()
        hideSearchResults()
        activeDestination = null
        availableRoutes = emptyList()
        selectedRouteIndex = 0
        activeRoute = null
        binding.scrollRouteOptions.visibility = View.GONE
        binding.llRouteOptions.removeAllViews()
        binding.btnSaveDestination.visibility = View.GONE
        binding.btnClearRoute.visibility = View.GONE
        binding.layoutRouteCard.visibility = View.GONE
        binding.tvRouteInfo.text = "Bản đồ trực tiếp"
        updateWatchPreviewOverlay(null)
        updateLabels()
        refreshAndSend(source = "Đã xóa lộ trình")
    }

    private suspend fun fetchAndShowSuggestions(query: String) {
        try {
            val candidates = OsmRouter.searchDestinations(
                query = query,
                limit = 12,
                nearLat = currentLat,
                nearLon = currentLon
            )
            // Chỉ hiển thị nếu người dùng vẫn đang gõ cùng chuỗi đó
            if (binding.etDestination.text.toString().trim() == query) {
                showInlineSearchResults(candidates)
            }
        } catch (_: Exception) {
            // Im lặng khi đang gõ dở; bấm "Tìm" sẽ hiện thông báo lỗi cụ thể
        }
    }

    private fun hideSearchResults() {
        binding.llSearchResults.removeAllViews()
        binding.cardSearchResults.visibility = View.GONE
    }

    private fun showInlineSearchResults(candidates: List<OsmRouter.Destination>) {
        val container = binding.llSearchResults
        container.removeAllViews()
        if (candidates.isEmpty()) {
            binding.cardSearchResults.visibility = View.GONE
            return
        }
        val dp = resources.displayMetrics.density
        val rippleRes = selectableItemBgResId()
        candidates.forEachIndexed { idx, dest ->
            val distMeters = dest.distanceMeters
                ?: if (dest.isResolved) OsmRouter.haversineMeters(currentLat, currentLon, dest.lat, dest.lon) else null
            val dist = distMeters?.let { OsmRouter.formatDistance(it) } ?: ""
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
                isClickable = true
                isFocusable = true
                setBackgroundResource(rippleRes)
                setOnClickListener {
                    onDestinationPicked(dest)
                }
            }
            val icon = ImageView(this).apply {
                setImageResource(R.drawable.ic_search)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            }
            row.addView(icon, LinearLayout.LayoutParams((16 * dp).toInt(), (16 * dp).toInt()).apply {
                marginEnd = (10 * dp).toInt()
            })

            val textBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val tvTitle = TextView(this).apply {
                text = if (dist.isNotEmpty()) "${dest.name}  •  $dist" else dest.name
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvSub = TextView(this).apply {
                text = dest.fullName
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                textSize = 11f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            textBox.addView(tvTitle)
            textBox.addView(tvSub)
            row.addView(textBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(row)

            if (idx < candidates.lastIndex) {
                val divider = View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
                }
                container.addView(divider, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * dp).toInt().coerceAtLeast(1)
                ).apply {
                    marginStart = (14 * dp).toInt()
                    marginEnd = (14 * dp).toInt()
                })
            }
        }
        val scroll = container.parent as? android.widget.ScrollView
        if (scroll != null) {
            val lp = scroll.layoutParams
            lp.height = if (candidates.size > 4) (260 * dp).toInt() else LinearLayout.LayoutParams.WRAP_CONTENT
            scroll.layoutParams = lp
        }
        binding.cardSearchResults.visibility = View.VISIBLE
    }

    private fun onDestinationPicked(dest: OsmRouter.Destination) {
        searchSuggestJob?.cancel()
        hideSearchResults()
        suppressSuggestOnce = true
        binding.etDestination.setText(dest.name)
        binding.etDestination.setSelection(dest.name.length)
        hideKeyboard()
        lifecycleScope.launch {
            startRouteToDestination(dest)
        }
    }

    private fun onMapLocationPicked(lat: Double, lon: Double) {
        searchSuggestJob?.cancel()
        hideSearchResults()
        hideKeyboard()
        val coordLabel = String.format(Locale.US, "%.5f, %.5f", lat, lon)
        lifecycleScope.launch {
            binding.tvRouteInfo.text = "Đang lấy địa chỉ vị trí đã chọn..."
            val address = runCatching {
                withContext(Dispatchers.IO) { GoogleMapsApi.reverseGeocode(lat, lon) }
            }.getOrNull()
            val name = address?.substringBefore(",")?.trim()?.ifEmpty { null } ?: "Vị trí đã chọn"
            val dest = OsmRouter.Destination(
                lat = lat,
                lon = lon,
                name = name,
                fullName = address ?: coordLabel
            )
            val dist = OsmRouter.formatDistance(OsmRouter.haversineMeters(currentLat, currentLon, lat, lon))
            binding.tvRouteInfo.text = "Đã chọn: ${dest.name}"
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Chỉ đường tới vị trí này?")
                .setMessage("${dest.fullName}\n$coordLabel • cách $dist")
                .setPositiveButton("Chỉ đường") { _, _ ->
                    suppressSuggestOnce = true
                    binding.etDestination.setText(dest.name)
                    binding.etDestination.setSelection(dest.name.length)
                    lifecycleScope.launch { startRouteToDestination(dest) }
                }
                .setNegativeButton("Hủy") { _, _ ->
                    binding.fullMapView.clearPickedLocation()
                    binding.tvRouteInfo.text = if (activeDestination != null) "Đang dẫn đường" else "Bản đồ trực tiếp"
                }
                .setOnCancelListener { binding.fullMapView.clearPickedLocation() }
                .show()
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etDestination.windowToken, 0)
    }

    private fun searchAndStartRoute() {
        val query = binding.etDestination.text.toString().trim()
        if (query.isEmpty()) {
            Toast.makeText(this, "Hãy nhập tên điểm đến hoặc lat,lon", Toast.LENGTH_SHORT).show()
            return
        }
        searchSuggestJob?.cancel()
        hideKeyboard()
        lifecycleScope.launch {
            setLoading(true)
            binding.tvRouteInfo.text = "Đang tìm địa điểm..."
            try {
                val loc = bgService?.locationHelper?.getBestLocation()
                if (loc != null) {
                    currentLat = loc.latitude
                    currentLon = loc.longitude
                    if (loc.hasBearing()) currentBearing = loc.bearing
                    hasRealGpsFix = true
                    updateLabels()
                }
                val candidates = OsmRouter.searchDestinations(
                    query = query,
                    limit = 12,
                    nearLat = currentLat,
                    nearLon = currentLon
                )
                if (candidates.size == 1) {
                    hideSearchResults()
                    startRouteToDestination(candidates.first())
                } else {
                    setLoading(false)
                    binding.tvRouteInfo.text = "Chọn 1 địa điểm bên dưới (${candidates.size} kết quả):"
                    showInlineSearchResults(candidates)
                }
            } catch (e: Exception) {
                hideSearchResults()
                binding.tvRouteInfo.text = "Lỗi tìm đường: ${e.message}"
                setLoading(false)
            }
        }
    }

    private suspend fun startRouteToDestination(picked: OsmRouter.Destination) {
        setLoading(true)
        binding.tvRouteInfo.text = "Đang tính lộ trình (${travelMode.label}) tới ${picked.name}..."
        try {
            // Gợi ý từ Google Places chưa có tọa độ -> lấy qua Place Details
            val dest = OsmRouter.resolveDestination(picked)
            saveRecentDestination(dest)
            activeDestination = dest
            val routes = OsmRouter.fetchRoutes(currentLat, currentLon, dest.lat, dest.lon, travelMode)
            availableRoutes = routes
            selectedRouteIndex = 0
            val route = routes.first()
            activeRoute = route
            lastRoutedLat = currentLat
            lastRoutedLon = currentLon
            renderRouteCard(dest, route)
            updateFullMapState()
            refreshAndSend(source = "Tìm đường", skipRouteFetch = true)
        } catch (e: Exception) {
            binding.tvRouteInfo.text = "Lỗi tính lộ trình: ${e.message}"
            setLoading(false)
        }
    }

    private fun turnIconRes(turnCode: String): Int = when (turnCode) {
        "left", "slight_left" -> R.drawable.ic_turn_left
        "right", "slight_right" -> R.drawable.ic_turn_right
        "uturn" -> R.drawable.ic_turn_uturn
        "arrive" -> R.drawable.ic_flag
        else -> R.drawable.ic_turn_straight
    }

    private fun renderRouteOptions() {
        val container = binding.llRouteOptions
        container.removeAllViews()
        if (availableRoutes.isEmpty()) {
            binding.scrollRouteOptions.visibility = View.GONE
            return
        }
        val dp = resources.displayMetrics.density
        availableRoutes.forEachIndexed { idx, r ->
            val selected = idx == selectedRouteIndex
            val dist = OsmRouter.formatDistance(r.totalDistanceMeters)
            val dur = if (r.durationSeconds > 0) " • ${OsmRouter.formatDuration(r.durationSeconds)}" else ""
            val tag = if (idx == 0) "Nhanh nhất" else "Tuyến ${idx + 1}"
            val btn = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "$tag ($dist$dur)"
                isAllCaps = false
                textSize = 11f
                insetTop = 0
                insetBottom = 0
                setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                setTextColor(if (selected) Color.WHITE else ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@MainActivity, if (selected) R.color.primary else R.color.card_bg)
                )
                strokeColor = ColorStateList.valueOf(
                    ContextCompat.getColor(this@MainActivity, if (selected) R.color.primary else R.color.border_color)
                )
                cornerRadius = (14 * dp).toInt()
                setOnClickListener { selectAlternativeRoute(idx) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (30 * dp).toInt()
            ).apply {
                marginEnd = (6 * dp).toInt()
            }
            container.addView(btn, lp)
        }
        binding.scrollRouteOptions.visibility = View.VISIBLE
    }

    private fun selectAlternativeRoute(idx: Int) {
        if (idx !in availableRoutes.indices || idx == selectedRouteIndex) return
        stopRouteSimulation(refreshRealGps = false)
        selectedRouteIndex = idx
        val chosen = availableRoutes[idx]
        activeRoute = chosen
        val dest = activeDestination ?: return
        renderRouteCard(dest, chosen)
        updateFullMapState()
        refreshAndSend(source = "Chọn tuyến ${idx + 1}", skipRouteFetch = true)
    }

    private fun updateFullMapState() {
        val altPts = availableRoutes.mapIndexedNotNull { idx, r ->
            if (idx == selectedRouteIndex) null else r.points
        }
        binding.fullMapView.updateState(
            userLat = currentLat,
            userLon = currentLon,
            route = activeRoute?.points.orEmpty(),
            destLat = activeDestination?.lat,
            destLon = activeDestination?.lon,
            alternatives = altPts
        )
    }

    private fun renderRouteCard(dest: OsmRouter.Destination, route: OsmRouter.RouteResult) {
        binding.btnSaveDestination.visibility = View.VISIBLE
        updateSaveButtonState(dest)
        binding.btnClearRoute.visibility = View.VISIBLE
        binding.layoutRouteCard.visibility = View.VISIBLE
        renderRouteOptions()
        binding.tvRouteInfo.text = "Tới ${dest.name}"
        binding.ivTurnIcon.setImageResource(turnIconRes(route.turnCode))

        val streetPart = if (route.streetName.isNotBlank()) " • ${route.streetName}" else ""
        binding.tvNextManeuver.text = "${route.distanceText}$streetPart"

        val durPart = if (route.durationSeconds > 0) " • ~${OsmRouter.formatDuration(route.durationSeconds)}" else ""
        binding.tvRouteSummary.text = "Tổng ${OsmRouter.formatDistance(route.totalDistanceMeters)}$durPart"
        updateWatchPreviewOverlay(route)
    }

    private fun updateWatchPreviewOverlay(route: OsmRouter.RouteResult?) {
        binding.tvWatchClock.text = java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date())
        if (route == null) {
            binding.tvWatchTotalDist.visibility = View.GONE
            binding.tvWatchTotalDur.visibility = View.GONE
            binding.tvWatchTurn.visibility = View.GONE
            binding.tvWatchStreet.visibility = View.GONE
            return
        }
        binding.tvWatchTotalDist.text = OsmRouter.formatDistance(route.totalDistanceMeters)
        binding.tvWatchTotalDist.visibility = View.VISIBLE

        if (route.durationSeconds > 0) {
            binding.tvWatchTotalDur.text = OsmRouter.formatDuration(route.durationSeconds)
            binding.tvWatchTotalDur.visibility = View.VISIBLE
        } else {
            binding.tvWatchTotalDur.visibility = View.GONE
        }

        val action = when (route.turnCode) {
            "left" -> "Rẽ trái"
            "slight_left" -> "Chếch trái"
            "right" -> "Rẽ phải"
            "slight_right" -> "Chếch phải"
            "uturn" -> "Quay đầu"
            "arrive" -> "Đến nơi"
            else -> "Đi thẳng"
        }
        val d = route.distanceText.replace(" ", "")
        binding.tvWatchTurn.text = if (d.isNotEmpty()) "$d $action" else action
        binding.tvWatchTurn.visibility = View.VISIBLE

        if (route.streetName.isNotBlank()) {
            binding.tvWatchStreet.text = "vào ${route.streetName}"
            binding.tvWatchStreet.visibility = View.VISIBLE
        } else {
            binding.tvWatchStreet.visibility = View.GONE
        }
    }

    private fun saveRecentDestination(dest: OsmRouter.Destination) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECENT_DESTS, "[]") ?: "[]"
        val arr = runCatching { org.json.JSONArray(raw) }.getOrElse { org.json.JSONArray() }
        val updated = org.json.JSONArray()
        updated.put(
            org.json.JSONObject().apply {
                put("name", dest.name)
                put("fullName", dest.fullName)
                put("lat", dest.lat)
                put("lon", dest.lon)
            }
        )
        for (i in 0 until arr.length()) {
            if (updated.length() >= MAX_RECENT_DESTS) break
            val item = arr.optJSONObject(i) ?: continue
            val sameCoord = kotlin.math.abs(item.optDouble("lat") - dest.lat) < 1e-4 &&
                kotlin.math.abs(item.optDouble("lon") - dest.lon) < 1e-4
            if (!sameCoord) updated.put(item)
        }
        prefs.edit().putString(KEY_RECENT_DESTS, updated.toString()).apply()
    }

    private fun loadRecentDestinations(): List<OsmRouter.Destination> {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECENT_DESTS, "[]") ?: "[]"
        val arr = runCatching { org.json.JSONArray(raw) }.getOrElse { return emptyList() }
        val out = mutableListOf<OsmRouter.Destination>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                OsmRouter.Destination(
                    lat = o.optDouble("lat"),
                    lon = o.optDouble("lon"),
                    name = o.optString("name"),
                    fullName = o.optString("fullName")
                )
            )
        }
        return out
    }

    private fun showRecentDestinationsDialog() {
        val dlgBinding = DialogSavedPlacesBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(this)
            .setView(dlgBinding.root)
            .create()
        styleCustomDialogWindow(dialog)

        fun populate() {
            val saved = loadSavedDestinations()
            val recents = loadRecentDestinations().filter { r ->
                saved.none { s -> isSameLocation(s, r) }
            }
            dlgBinding.tvSavedTitle.text = "Đã lưu (${saved.size}) & Gần đây"
            val container = dlgBinding.llSavedPlacesList
            container.removeAllViews()

            val combined = saved.map { it to true } + recents.map { it to false }
            if (combined.isEmpty()) {
                val emptyTv = TextView(this).apply {
                    text = "Chưa có địa điểm nào."
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 13f
                    gravity = android.view.Gravity.CENTER
                    val p = (24 * resources.displayMetrics.density).toInt()
                    setPadding(p, p, p, p)
                }
                container.addView(emptyTv)
                return
            }

            val dp = resources.displayMetrics.density
            val rippleRes = selectableItemBgResId()
            combined.forEachIndexed { idx, (dest, isSaved) ->
                val dist = OsmRouter.formatDistance(
                    OsmRouter.haversineMeters(currentLat, currentLon, dest.lat, dest.lon)
                )
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding((10 * dp).toInt(), (9 * dp).toInt(), (6 * dp).toInt(), (9 * dp).toInt())
                    setBackgroundResource(rippleRes)
                    setOnClickListener {
                        dialog.dismiss()
                        onDestinationPicked(dest)
                    }
                }
                val icon = ImageView(this).apply {
                    setImageResource(if (isSaved) R.drawable.ic_bookmark else R.drawable.ic_history)
                    imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this@MainActivity, if (isSaved) R.color.accent_sky else R.color.text_secondary)
                    )
                }
                row.addView(icon, LinearLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt()).apply {
                    marginEnd = (10 * dp).toInt()
                })

                val textBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                textBox.addView(TextView(this).apply {
                    text = if (dist.isNotEmpty()) "${dest.name}  •  $dist" else dest.name
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })
                textBox.addView(TextView(this).apply {
                    text = dest.fullName
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                row.addView(textBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                if (isSaved) {
                    val delBtn = ImageView(this).apply {
                        setImageResource(R.drawable.ic_close)
                        imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                        setOnClickListener {
                            removeSavedDestination(dest)
                            activeDestination?.let { updateSaveButtonState(it) }
                            populate()
                        }
                    }
                    row.addView(delBtn, LinearLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt()))
                }

                container.addView(row)
                if (idx < combined.lastIndex) {
                    val divider = View(this).apply {
                        setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
                    }
                    container.addView(divider, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1 * dp).toInt().coerceAtLeast(1)
                    ).apply {
                        marginStart = (10 * dp).toInt()
                        marginEnd = (10 * dp).toInt()
                    })
                }
            }
        }

        populate()
        dlgBinding.btnCloseSavedDialog.setOnClickListener { dialog.dismiss() }
        dlgBinding.btnSaveCurrentPlace.setOnClickListener {
            dialog.dismiss()
            promptSaveCurrentLocation()
        }
        dialog.show()
    }

    private fun promptSaveCurrentLocation() {
        val input = EditText(this).apply {
            hint = "Tên địa điểm (VD: Nhà, Công ty)"
            setText("Vị trí đã lưu")
            setSelection(text.length)
            isSingleLine = true
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Lưu vị trí hiện tại")
            .setMessage(String.format(Locale.US, "Tọa độ: %.5f, %.5f", currentLat, currentLon))
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Vị trí đã lưu" }
                val dest = OsmRouter.Destination(
                    lat = currentLat,
                    lon = currentLon,
                    name = name,
                    fullName = String.format(Locale.US, "%.5f, %.5f", currentLat, currentLon)
                )
                savePlace(dest)
                Toast.makeText(this, "Đã lưu \"$name\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .create()
        styleSystemDialogWindow(dialog)
        dialog.show()
    }

    private fun toggleSaveActiveDestination() {
        val dest = activeDestination ?: return
        if (isDestinationSaved(dest)) {
            removeSavedDestination(dest)
            Toast.makeText(this, "Đã bỏ lưu ${dest.name}", Toast.LENGTH_SHORT).show()
        } else {
            savePlace(dest)
            Toast.makeText(this, "Đã lưu ${dest.name}", Toast.LENGTH_SHORT).show()
        }
        updateSaveButtonState(dest)
    }

    private fun updateSaveButtonState(dest: OsmRouter.Destination) {
        val saved = isDestinationSaved(dest)
        binding.btnSaveDestination.setIconResource(
            if (saved) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border
        )
        binding.btnSaveDestination.iconTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (saved) R.color.accent_sky else R.color.text_secondary)
        )
    }

    private fun isSameLocation(a: OsmRouter.Destination, b: OsmRouter.Destination): Boolean =
        kotlin.math.abs(a.lat - b.lat) < 1e-4 && kotlin.math.abs(a.lon - b.lon) < 1e-4

    private fun isDestinationSaved(dest: OsmRouter.Destination): Boolean =
        loadSavedDestinations().any { isSameLocation(it, dest) }

    private fun loadSavedDestinations(): List<OsmRouter.Destination> {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SAVED_DESTS, "[]") ?: "[]"
        val arr = runCatching { org.json.JSONArray(raw) }.getOrElse { return emptyList() }
        val out = mutableListOf<OsmRouter.Destination>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                OsmRouter.Destination(
                    lat = o.optDouble("lat"),
                    lon = o.optDouble("lon"),
                    name = o.optString("name"),
                    fullName = o.optString("fullName")
                )
            )
        }
        return out
    }

    private fun savePlace(dest: OsmRouter.Destination) {
        val current = loadSavedDestinations().filterNot { isSameLocation(it, dest) }
        val updated = listOf(dest) + current
        writeSavedDestinations(updated)
    }

    private fun removeSavedDestination(dest: OsmRouter.Destination) {
        val updated = loadSavedDestinations().filterNot { isSameLocation(it, dest) }
        writeSavedDestinations(updated)
    }

    private fun writeSavedDestinations(list: List<OsmRouter.Destination>) {
        val arr = org.json.JSONArray()
        for (d in list) {
            arr.put(
                org.json.JSONObject().apply {
                    put("name", d.name)
                    put("fullName", d.fullName)
                    put("lat", d.lat)
                    put("lon", d.lon)
                }
            )
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_DESTS, arr.toString())
            .apply()
    }

    private fun startLiveSync() {
        bgService?.startLiveSync()
    }

    private fun stopLiveSync() {
        bgService?.stopLiveSync()
    }

    private fun updateStartButtonUi() {
        if (isLiveSync) {
            binding.btnRefreshSend.text = "DỪNG"
            binding.btnRefreshSend.setIconResource(R.drawable.ic_stop)
            binding.btnRefreshSend.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
        } else {
            binding.btnRefreshSend.text = "START"
            binding.btnRefreshSend.setIconResource(R.drawable.ic_navigation)
            binding.btnRefreshSend.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2563EB"))
        }
    }

    private fun startRouteSimulation() {
        bgService?.startRouteSimulation()
    }

    private fun stopRouteSimulation(refreshRealGps: Boolean) {
        bgService?.stopRouteSimulation(refreshRealGps)
    }

    private fun updateSimulateButtonUi() {
        if (isSimulating) {
            val danger = ContextCompat.getColor(this, R.color.danger_color)
            binding.btnSimulateRoute.text = "Dừng"
            binding.btnSimulateRoute.setTextColor(danger)
            binding.btnSimulateRoute.strokeColor = ColorStateList.valueOf(danger)
        } else {
            val sky = ContextCompat.getColor(this, R.color.accent_sky)
            binding.btnSimulateRoute.text = "Mô phỏng"
            binding.btnSimulateRoute.setTextColor(sky)
            binding.btnSimulateRoute.strokeColor = ColorStateList.valueOf(sky)
        }
    }

    private fun startBandConnection() {
        bgService?.startBandConnection()
    }

    private fun showDirectConnectDialog() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedMac = prefs.getString(KEY_MAC, "").orEmpty()
        val savedKey = prefs.getString(KEY_AUTH_KEY, "").orEmpty()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }

        val etMac = EditText(this).apply {
            hint = "MAC Mi Band (VD: AA:BB:CC:DD:EE:FF)"
            setText(savedMac)
            isSingleLine = true
        }
        val etAuthKey = EditText(this).apply {
            hint = "authKey (32 ký tự hex từ log Mi Fitness)"
            setText(savedKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        container.addView(etMac)
        container.addView(etAuthKey)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Kết nối trực tiếp")
            .setMessage("Nhập MAC & authKey của Mi Band. Tắt Mi Fitness trước khi kết nối.")
            .setView(container)
            .setPositiveButton("Lưu & Kết nối") { _, _ ->
                val mac = etMac.text.toString().trim()
                val key = etAuthKey.text.toString().trim()
                prefs.edit().putString(KEY_MAC, mac).putString(KEY_AUTH_KEY, key).apply()
                bgService?.connectDirect(mac, key)
            }
            .setNeutralButton("Chọn Bluetooth đã ghép") { _, _ ->
                showPairedDevicesPicker(etMac, prefs)
            }
            .setNegativeButton("Đóng", null)
            .create()
        styleSystemDialogWindow(dialog)
        dialog.show()
    }

    private fun showPairedDevicesPicker(
        etMac: EditText,
        prefs: android.content.SharedPreferences
    ) {
        val devices = bandBridge?.listPairedBluetoothDevices().orEmpty()
        if (devices.isEmpty()) {
            Toast.makeText(
                this,
                "Không thấy thiết bị Bluetooth đã ghép đôi (kiểm tra quyền Bluetooth)",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val labels = devices.map { "${it.first} (${it.second})" }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Chọn Mi Band 9 / 10")
            .setItems(labels) { _, which ->
                val selectedMac = devices[which].second
                prefs.edit().putString(KEY_MAC, selectedMac).apply()
                etMac.setText(selectedMac)
                showDirectConnectDialog()
            }
            .create()
        styleSystemDialogWindow(dialog)
        dialog.show()
    }

    private fun requestRequiredPermissionsOrStart() {
        val needed = mutableListOf<String>()

        val hasLocation = bgService?.locationHelper?.hasLocationPermission() ?: (
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            )
        if (!hasLocation) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
            needed += Manifest.permission.ACCESS_COARSE_LOCATION
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (!btGranted) {
                needed += Manifest.permission.BLUETOOTH_CONNECT
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                needed += Manifest.permission.POST_NOTIFICATIONS
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startBandConnection()
            refreshAndSend(source = "Khởi động", sendToBand = false)
        }
    }

    /** Cài file assets/osm_map.rpk (đóng gói sẵn trong APK) lên vòng qua kết nối trực tiếp. */
    private fun installBundledRpk() {
        val bridge = bandBridge ?: return
        val rpk = runCatching { assets.open("osm_map.rpk").use { it.readBytes() } }.getOrNull()
        if (rpk == null) {
            binding.tvSyncStatus.text = "Trạng thái: APK không có sẵn osm_map.rpk (build lại vela-quickapp trước)"
            return
        }
        deviceBinding?.btnInstallRpk?.isEnabled = false
        deviceBinding?.btnInstallRpk?.text = "Đang chuẩn bị cài..."
        binding.tvSyncStatus.text = "Bắt đầu cài OSM Map (${rpk.size} bytes)..."
        bridge.installRpk(
            rpk = rpk,
            packageName = packageName,
            onProgress = { done, total ->
                runOnUiThread {
                    val msg = "Đang cài .rpk $done/$total mảnh..."
                    binding.tvSyncStatus.text = msg
                    deviceBinding?.btnInstallRpk?.text = msg
                    deviceBinding?.tvDialogConnStatus?.text = msg
                }
            },
            onResult = { _, message ->
                runOnUiThread {
                    deviceBinding?.btnInstallRpk?.isEnabled = true
                    deviceBinding?.btnInstallRpk?.text = "Cài app đồng hồ (.rpk)"
                    deviceBinding?.tvDialogConnStatus?.text = message
                    binding.tvSyncStatus.text = message
                }
            }
        )
    }

    /** Gửi 1 gói chữ siêu nhỏ (~25 byte) kèm số đếm, để kiểm tra đường truyền tới vòng. */
    private fun sendTestText() {
        bgService?.sendTestText()
    }

    private fun refreshAndSend(
        source: String,
        sendToBand: Boolean = true,
        skipRouteFetch: Boolean = false
    ) {
        bgService?.refreshAndSend(source, sendToBand, skipRouteFetch)
    }

    private fun updateConnectionBadge(summary: String) {
        val isConnected = summary.startsWith("Đã kết nối:") || summary.startsWith("Đã kết nối trực tiếp:")
        val isConnecting = !isConnected && (
            summary.startsWith("Đang kết nối") ||
                summary.startsWith("Đang mở kết nối") ||
                summary.startsWith("Đang xin quyền") ||
                summary.startsWith("Đang khởi tạo") ||
                summary.startsWith("Đang gỡ") ||
                summary.startsWith("Đang xin phép")
            )
        val (label, textRes, bgRes) = when {
            isConnected -> Triple("● Đã kết nối", R.color.badge_connected_text, R.color.badge_connected_bg)
            isConnecting -> Triple("● Đang kết nối", R.color.badge_connecting_text, R.color.badge_connecting_bg)
            else -> Triple("● Chưa kết nối", R.color.badge_disconnected_text, R.color.badge_disconnected_bg)
        }
        binding.tvConnBadge.text = label
        binding.tvConnBadge.setTextColor(ContextCompat.getColor(this, textRes))
        binding.tvConnBadge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
    }

    private fun updateLabels() {
        val gpsSuffix = if (hasRealGpsFix) "" else " (mặc định)"
        deviceBinding?.tvDialogCoordinates?.text = String.format(
            Locale.US,
            "GPS: %.5f, %.5f%s • Zoom %d",
            currentLat,
            currentLon,
            gpsSuffix,
            currentZoom
        )
        updateFullMapState()
    }

    private fun setLoading(loading: Boolean) {
        binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun roundCoord(value: Double): Double {
        return Math.round(value * 10_000.0) / 10_000.0
    }

    private fun getSavedThemeMode(): String =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, THEME_LIGHT) ?: THEME_LIGHT

    private fun applySavedTheme() {
        val nightMode = when (getSavedThemeMode()) {
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            THEME_SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() != nightMode) {
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }

    private fun selectThemeMode(mode: String, dlgBinding: DialogBandDeviceBinding) {
        if (getSavedThemeMode() == mode) return
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode)
            .apply()
        updateThemeButtons(dlgBinding, mode)
        deviceDialog?.dismiss()
        applySavedTheme()
    }

    private fun updateThemeButtons(dlgBinding: DialogBandDeviceBinding, currentMode: String) {
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.card_bg))
        val activeStroke = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val inactiveStroke = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.border_color))
        val inactiveText = ContextCompat.getColor(this, R.color.text_primary)
        val buttons = listOf(
            THEME_LIGHT to dlgBinding.btnThemeLight,
            THEME_DARK to dlgBinding.btnThemeDark,
            THEME_SYSTEM to dlgBinding.btnThemeSystem
        )
        for ((mode, btn) in buttons) {
            val selected = mode == currentMode
            btn.backgroundTintList = if (selected) activeBg else inactiveBg
            btn.strokeColor = if (selected) activeStroke else inactiveStroke
            btn.setTextColor(if (selected) Color.WHITE else inactiveText)
        }
    }

    companion object {
        // Tọa độ dự phòng (TP. Hồ Chí Minh) khi thiết bị chưa có fix GPS
        private const val DEFAULT_LAT = 10.7769
        private const val DEFAULT_LON = 106.7009
        private const val PREFS_NAME = "direct_band_prefs"
        private const val KEY_MAC = "band_mac"
        private const val KEY_AUTH_KEY = "band_auth_key"
        private const val KEY_RECENT_DESTS = "recent_destinations"
        private const val KEY_SAVED_DESTS = "saved_destinations"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val THEME_LIGHT = "light"
        private const val THEME_DARK = "dark"
        private const val THEME_SYSTEM = "system"
        private const val MAX_RECENT_DESTS = 6
    }
}
