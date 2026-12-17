package com.osm.miband9

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.auth.AuthApi
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.message.MessageApi
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.node.Node
import com.xiaomi.xms.wearable.node.NodeApi
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import com.xiaomi.xms.wearable.service.ServiceApi
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Cầu nối giao tiếp 2 chiều giữa Android Companion App và Quick App `OSM Map`
 * trên Xiaomi Smart Band 9 thông qua Xiaomi Wearable Interconnect SDK (`xms-wearable-lib`).
 */
class BandBridge(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit,
    private val onCommandReceived: (BandCommand) -> Unit
) {

    data class BandCommand(
        val cmd: String,
        val zoom: Int?,
        /** Toàn bộ JSON gốc (dùng cho lệnh "ack"/"img" của bộ test tải). */
        val extra: JSONObject? = null
    )

    /**
     * Dữ liệu bản đồ gửi xuống vòng. [image] là JPEG đã mã hóa Base64 (không có tiền tố data:).
     *
     * Vòng tay chỉ nhận được gói nhỏ (~1KB/khung), nên payload được chia thành nhiều tin nhắn:
     *  - `{"t":"b","id":N,"n":<số mảnh>,"zoom":..,"turn":..,"dist":..}`  (bắt đầu)
     *  - `{"t":"c","id":N,"i":<0..n-1>,"d":"<base64 ~600 ký tự>"}`       (từng mảnh ảnh)
     */
    data class MapPayload(
        val lat: Double,
        val lon: Double,
        val zoom: Int,
        val place: String = "OpenStreetMap",
        val image: String,
        val turn: String = "none",
        val dist: String = "",
        val street: String = "",
        /** Định dạng ảnh: "png" (4 màu) */
        val format: String = "png",
        val totalDist: String = "",
        val totalDur: String = ""
    ) {
        fun toMessages(transferId: Int, chunkChars: Int = CHUNK_CHARS): List<String> {
            transferStartedAt[transferId] = System.currentTimeMillis()
            val chunks = image.chunked(chunkChars)
            val header = JSONObject().apply {
                put("t", "b")
                put("id", transferId)
                put("n", chunks.size)
                put("zoom", zoom)
                put("f", format)
                // Số byte ảnh sau giải mã: vòng cấp đúng bộ đệm 1 lần, giải mã từng mảnh vào đó
                put("sz", image.length / 4 * 3 - image.takeLast(2).count { it == '=' })
                put("w", OsmTileFetcher.OUTPUT_WIDTH_PX)
                put("h", OsmTileFetcher.OUTPUT_HEIGHT_PX)
                if (turn.isNotEmpty() && turn != "none") put("turn", turn)
                if (dist.isNotEmpty()) put("dist", dist)
                if (street.isNotEmpty()) put("st", street)
                if (totalDist.isNotEmpty()) put("td", totalDist)
                if (totalDur.isNotEmpty()) put("tt", totalDur)
            }
            val out = ArrayList<String>(chunks.size + 1)
            out += header.toString()
            chunks.forEachIndexed { i, part ->
                out += JSONObject().apply {
                    put("t", "c")
                    put("id", transferId)
                    put("i", i)
                    put("d", part)
                }.toString().replace("\\/", "/")
            }
            return out
        }
    }

    @Volatile
    private var sdkSending: Boolean = false

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceApi: ServiceApi by lazy { Wearable.getServiceApi(appContext) }
    private val nodeApi: NodeApi by lazy { Wearable.getNodeApi(appContext) }
    private val messageApi: MessageApi by lazy { Wearable.getMessageApi(appContext) }
    private val authApi: AuthApi by lazy { Wearable.getAuthApi(appContext) }
    private val directClient = DirectBandClient(appContext, onStatusChanged, onCommandReceived)

    private var useDirectSpp: Boolean = false
    private var savedMac: String = ""
    private var savedAuthKey: String = ""

    private var connectedNode: Node? = null
    private var listenerRegistered: Boolean = false
    private var serviceListenerRegistered: Boolean = false
    private var connectResolved: Boolean = false

    private val connectTimeoutRunnable = Runnable {
        if (!connectResolved && connectedNode == null) {
            onStatusChanged(
                "Hết thời gian chờ Mi Fitness phản hồi (XMS_WEARABLE_SERVICE). " +
                    "Hãy kiểm tra: (1) Mi Fitness đang mở & đã kết nối Mi Band 9, " +
                    "(2) Bật 'Tự khởi chạy' cho Mi Fitness, " +
                    "(3) Bản Mi Fitness Global trên CH Play có thể không bật Interconnect (cần Mi Fitness bản Nội địa / Mod hỗ trợ Vela)."
            )
        }
    }

    private val serviceConnectionListener = object : OnServiceConnectionListener {
        override fun onServiceConnected() {
            Log.d(TAG, "XMS_WEARABLE_SERVICE connected")
        }

        override fun onServiceDisconnected() {
            Log.w(TAG, "XMS_WEARABLE_SERVICE disconnected")
            connectedNode = null
            listenerRegistered = false
            onStatusChanged("Mất kết nối dịch vụ Mi Fitness (XMS_WEARABLE_SERVICE)")
        }
    }

    private val messageListener = OnMessageReceivedListener { _, data ->
        handleIncomingBytes(data)
    }

    val isConnected: Boolean
        get() = if (useDirectSpp) directClient.isConnected else connectedNode != null

    fun listPairedBluetoothDevices(): List<Pair<String, String>> =
        directClient.listPairedDevices()

    fun connectDirect(mac: String, authKeyHex: String) {
        useDirectSpp = true
        savedMac = mac
        savedAuthKey = authKeyHex
        disconnectSdkOnly()
        directClient.connect(mac, authKeyHex)
    }

    /**
     * Kiểm tra sự tồn tại của dịch vụ XMS_WEARABLE_SERVICE trong Mi Fitness,
     * tìm Mi Band 9 đang kết nối, xin quyền DEVICE_MANAGER và đăng ký listener.
     */
    fun connect() {
        if (useDirectSpp && savedMac.isNotBlank() && savedAuthKey.isNotBlank()) {
            directClient.connect(savedMac, savedAuthKey)
            return
        }
        useDirectSpp = false
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        connectResolved = false

        val serviceInfo = findWearableServicePackage()
        if (serviceInfo == null) {
            val installedMiFitness = findInstalledMiFitnessPackage()
            val reason = if (installedMiFitness == null) {
                "Chưa cài app Mi Fitness (com.mi.health hoặc com.xiaomi.wearable)."
            } else {
                "Đã thấy $installedMiFitness nhưng KHÔNG có dịch vụ XMS_WEARABLE_SERVICE " +
                    "(bản Mi Fitness hiện tại không bật Xiaomi Interconnect; cần bản Mi Fitness Nội địa / Mod hỗ trợ Vela)."
            }
            connectResolved = true
            onStatusChanged(reason)
            return
        }

        onStatusChanged("Đang kết nối Mi Band 9 qua $serviceInfo...")
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)

        try {
            if (!serviceListenerRegistered) {
                serviceApi.registerServiceConnectionListener(serviceConnectionListener)
                serviceListenerRegistered = true
            }

            nodeApi.connectedNodes
                .addOnSuccessListener { nodes ->
                    connectResolved = true
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    val node = nodes?.firstOrNull()
                    if (node == null) {
                        connectedNode = null
                        listenerRegistered = false
                        onStatusChanged("Đã kết nối $serviceInfo nhưng không thấy Mi Band 9 nào đang online")
                    } else {
                        connectedNode = node
                        ensurePermissionAndListen(node)
                    }
                }
                .addOnFailureListener { error ->
                    connectResolved = true
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    Log.e(TAG, "getConnectedNodes thất bại", error)
                    connectedNode = null
                    listenerRegistered = false
                    onStatusChanged("Lỗi Mi Fitness (${error.javaClass.simpleName}): ${error.message}")
                }
        } catch (e: Exception) {
            connectResolved = true
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            Log.e(TAG, "Lỗi gọi NodeApi.getConnectedNodes", e)
            onStatusChanged("Lỗi Xiaomi SDK (${e.javaClass.simpleName}): ${e.message}")
        }
    }

    /**
     * Gửi bản đồ xuống Mi Band 9, chia thành nhiều gói nhỏ (xem [MapPayload.toMessages]).
     */
    fun sendPayload(payload: MapPayload, onResult: (Boolean, String) -> Unit) {
        if (useDirectSpp) {
            directClient.sendPayload(payload, onResult)
            return
        }
        val node = connectedNode
        if (node == null) {
            onResult(false, "Chưa kết nối Mi Band 9 (xem dòng trạng thái Mi Fitness ở trên)")
            connect()
            return
        }

        if (sdkSending) {
            onResult(false, "Đang gửi ảnh trước, bỏ qua lần này")
            return
        }
        val messages = payload.toMessages(nextTransferId())
        sdkSending = true
        sendSdkSequential(node, messages, 0, 0, onResult)
    }

    private fun sendSdkSequential(
        node: Node,
        messages: List<String>,
        index: Int,
        totalBytes: Int,
        onResult: (Boolean, String) -> Unit
    ) {
        if (index >= messages.size) {
            sdkSending = false
            val name = node.name?.takeIf { it.isNotBlank() } ?: node.id
            onResult(true, "Đã gửi tới $name (${messages.size} gói, $totalBytes bytes)")
            return
        }
        val bytes = messages[index].toByteArray(StandardCharsets.UTF_8)
        try {
            messageApi.sendMessage(node.id, bytes)
                .addOnSuccessListener {
                    txPackets.incrementAndGet()
                    mainHandler.postDelayed({
                        sendSdkSequential(node, messages, index + 1, totalBytes + bytes.size, onResult)
                    }, chunkDelayMs)
                }
                .addOnFailureListener { error ->
                    sdkSending = false
                    Log.e(TAG, "sendMessage thất bại", error)
                    onResult(
                        false,
                        "Gửi thất bại ở gói ${index + 1}/${messages.size} (${error.javaClass.simpleName}): ${error.message}"
                    )
                }
        } catch (e: Exception) {
            sdkSending = false
            Log.e(TAG, "Lỗi gọi MessageApi.sendMessage", e)
            onResult(false, "Lỗi gửi SDK (${e.javaClass.simpleName}): ${e.message}")
        }
    }

    /** Cài .rpk lên vòng – chỉ làm được qua kết nối trực tiếp (SPP + authKey). */
    fun installRpk(
        rpk: ByteArray,
        packageName: String,
        onProgress: (Int, Int) -> Unit,
        onResult: (Boolean, String) -> Unit
    ) {
        if (!useDirectSpp) {
            onResult(false, "Cài .rpk cần Kết nối trực tiếp (MAC + authKey), không đi qua Mi Fitness được")
            return
        }
        directClient.installRpk(rpk, packageName, onProgress, onResult)
    }

    /** Gửi 1 tin nhắn chữ ngắn (dùng cho nút "Gửi test"). */
    fun sendText(text: String, onResult: (Boolean, String) -> Unit) =
        sendMessages(listOf(text), onResult)

    /** Gửi lần lượt nhiều tin nhắn (mỗi tin = 1 gói) tới app trên vòng. */
    fun sendMessages(messages: List<String>, onResult: (Boolean, String) -> Unit) {
        if (useDirectSpp) {
            directClient.sendMessages(messages, onResult)
            return
        }
        val node = connectedNode
        if (node == null) {
            onResult(false, "Chưa kết nối Mi Band 9 (xem dòng trạng thái Mi Fitness ở trên)")
            connect()
            return
        }
        if (sdkSending) {
            onResult(false, "Đang gửi dở, thử lại sau")
            return
        }
        sdkSending = true
        sendSdkSequential(node, messages, 0, 0, onResult)
    }

    /**
     * Hủy đăng ký listener khi đóng Activity.
     */
    fun disconnect() {
        disconnectSdkOnly()
        directClient.disconnect()
    }

    private fun disconnectSdkOnly() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        val node = connectedNode
        if (node != null && listenerRegistered) {
            runCatching {
                messageApi.removeListener(node.id)
            }.onFailure {
                Log.w(TAG, "removeListener thất bại", it)
            }
        }
        if (serviceListenerRegistered) {
            runCatching {
                serviceApi.unregisterServiceConnectionListener(serviceConnectionListener)
            }
            serviceListenerRegistered = false
        }
        listenerRegistered = false
        connectedNode = null
    }

    private fun findWearableServicePackage(): String? {
        val pm = appContext.packageManager
        for (pkg in listOf(PKG_MI_HEALTH, PKG_XIAOMI_WEARABLE)) {
            val intent = Intent(ACTION_WEARABLE_SERVICE).setPackage(pkg)
            val resolved = pm.resolveService(intent, 0)
            if (resolved != null) {
                return pkg
            }
        }
        return null
    }

    private fun findInstalledMiFitnessPackage(): String? {
        val pm = appContext.packageManager
        for (pkg in listOf(PKG_MI_HEALTH, PKG_XIAOMI_WEARABLE)) {
            val installed = runCatching {
                pm.getPackageInfo(pkg, 0)
                true
            }.getOrDefault(false)
            if (installed) return pkg
        }
        return null
    }

    private fun ensurePermissionAndListen(node: Node) {
        val displayName = node.name?.takeIf { it.isNotBlank() } ?: "Mi Band 9"
        authApi.checkPermission(node.id, Permission.DEVICE_MANAGER)
            .addOnSuccessListener { granted ->
                if (granted == true) {
                    registerMessageListener(node, displayName)
                } else {
                    onStatusChanged("Đang xin quyền DEVICE_MANAGER trên Mi Fitness cho $displayName...")
                    authApi.requestPermission(node.id, Permission.DEVICE_MANAGER)
                        .addOnSuccessListener {
                            registerMessageListener(node, displayName)
                        }
                        .addOnFailureListener { error ->
                            Log.w(TAG, "Xin quyền DEVICE_MANAGER thất bại", error)
                            registerMessageListener(node, displayName)
                        }
                }
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "checkPermission thất bại, thử đăng ký listener trực tiếp", error)
                registerMessageListener(node, displayName)
            }
    }

    private fun registerMessageListener(node: Node, displayName: String) {
        messageApi.addListener(node.id, messageListener)
            .addOnSuccessListener {
                listenerRegistered = true
                onStatusChanged("Đã kết nối: $displayName")
            }
            .addOnFailureListener { error ->
                listenerRegistered = false
                Log.e(TAG, "addListener thất bại", error)
                onStatusChanged(
                    "Thấy $displayName nhưng lỗi lắng nghe (${error.javaClass.simpleName}): ${error.message}"
                )
            }
    }

    private fun handleIncomingBytes(data: ByteArray) {
        val raw = String(data, StandardCharsets.UTF_8).trim()
        rxPackets.incrementAndGet()
        rawListener?.invoke("SDK: $raw")
        Log.d(TAG, "Nhận lệnh từ Mi Band 9: $raw")
        val command = parseBandCommand(raw)
        if (command != null) {
            onCommandReceived(command)
        } else {
            Log.w(TAG, "Bỏ qua gói tin không hợp lệ từ Mi Band 9: $raw")
        }
    }

    companion object {
        private const val TAG = "BandBridge"
        private const val ACTION_WEARABLE_SERVICE = "com.xiaomi.wearable.XMS_WEARABLE_SERVICE"
        private const val PKG_MI_HEALTH = "com.mi.health"
        private const val PKG_XIAOMI_WEARABLE = "com.xiaomi.wearable"
        private const val CONNECT_TIMEOUT_MS = 6_000L

        /** Số ký tự Base64 mỗi gói: JSON + vỏ protobuf/mã hóa vẫn < ~963 byte/khung của vòng. */
        const val CHUNK_CHARS = 600

        /** Nghỉ giữa các gói để vòng kịp xử lý. */
        const val CHUNK_DELAY_MS = 25L

        /** Thời gian nghỉ giữa các gói, chỉnh được từ bộ test tải. */
        @Volatile
        var chunkDelayMs: Long = CHUNK_DELAY_MS

        private val transferCounter = java.util.concurrent.atomic.AtomicInteger(0)

        /** Thống kê đường truyền để hiện trên điện thoại: số gói gửi/nhận, độ trễ. */
        val txPackets = java.util.concurrent.atomic.AtomicInteger(0)
        val rxPackets = java.util.concurrent.atomic.AtomicInteger(0)
        /** id lần gửi bản đồ -> thời điểm bắt đầu gửi (ms) */
        val transferStartedAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

        /** Ghi lại mọi thứ vòng gửi lên (để hiện trong log bộ test). */
        @Volatile
        var rawListener: ((String) -> Unit)? = null

        /** `{"t":"txt","n":5}` – vòng sẽ hiện số 5 to giữa màn hình khi nhận được. */
        fun buildTestMessage(n: Int): String =
            JSONObject().apply {
                put("t", "txt")
                put("n", n)
            }.toString()

        /** Gói cập nhật chỉ đường nhẹ (~80B, 1 gói) không cần gửi lại ảnh bản đồ. */
        fun buildNavMessage(
            turn: String,
            dist: String,
            street: String,
            totalDist: String,
            totalDur: String
        ): String =
            JSONObject().apply {
                put("t", "nav")
                put("turn", turn)
                if (dist.isNotEmpty()) put("dist", dist)
                if (street.isNotEmpty()) put("st", street)
                if (totalDist.isNotEmpty()) put("td", totalDist)
                if (totalDur.isNotEmpty()) put("tt", totalDur)
            }.toString()

        fun nextTransferId(): Int = (transferCounter.incrementAndGet() and 0x7FFF)

        /**
         * Parse JSON lệnh từ Mi Band 9:
         * `{"cmd": "refresh" | "zoom_in" | "zoom_out", "zoom": 16}`
         */
        fun parseBandCommand(rawJson: String): BandCommand? {
            return runCatching {
                // Vòng có thể gửi object JSON hoặc 1 chuỗi chứa JSON ("{\"cmd\":...}")
                var v: Any = org.json.JSONTokener(rawJson.trim()).nextValue()
                if (v is String) v = org.json.JSONTokener(v.trim()).nextValue()
                val json = v as JSONObject
                val cmd = json.optString("cmd", "").trim()
                if (cmd == "ack" || cmd == "img") {
                    return BandCommand(cmd = cmd, zoom = null, extra = json)
                }
                if (cmd !in setOf("refresh", "zoom_in", "zoom_out", "pan", "recenter")) return null
                val zoom = if (json.has("zoom") && !json.isNull("zoom")) {
                    json.optInt("zoom", OsmTileFetcher.DEFAULT_ZOOM)
                        .coerceIn(OsmTileFetcher.MIN_ZOOM, OsmTileFetcher.MAX_ZOOM)
                } else {
                    null
                }
                BandCommand(cmd = cmd, zoom = zoom, extra = json)
            }.getOrNull()
        }
    }
}
