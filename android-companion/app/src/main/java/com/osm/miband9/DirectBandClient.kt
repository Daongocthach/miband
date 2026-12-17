package com.osm.miband9

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.osm.miband9.VelaProtocol.firstBytes
import com.osm.miband9.VelaProtocol.firstUint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kết nối trực tiếp Bluetooth Classic SPP (RFCOMM ch5) tới Xiaomi Smart Band 9
 * bằng giao thức Vela v5 + `authKey` (không cần qua Mi Fitness).
 */
class DirectBandClient(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit,
    private val onCommandReceived: (BandBridge.BandCommand) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val sendMutex = Mutex()

    @Volatile
    private var appLaunched: Boolean = false

    /** Đã gửi 20/7 (trạng thái "đã kết nối") cho vòng trong phiên này chưa */
    @Volatile
    private var statusSent: Boolean = false
    private val seqCounter = AtomicInteger(0)
    private val frameIdCounter = AtomicInteger(1)
    private val random = SecureRandom()

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null

    @Volatile
    private var sessionKeys: VelaProtocol.SessionKeys? = null

    @Volatile
    private var rxBuffer = ByteArray(0)

    @Volatile
    private var targetRpkSha: ByteArray? = null

    @Volatile
    private var connectedDeviceName: String = "Mi Band 9"

    private var pendingPbWaiter: Pair<(Map<Int, List<VelaProtocol.PbValue>>) -> Boolean, CompletableDeferred<Map<Int, List<VelaProtocol.PbValue>>>>? =
        null
    private var pendingLaunchDeferred: CompletableDeferred<ByteArray>? = null

    val isConnected: Boolean
        get() = socket?.isConnected == true && sessionKeys != null

    @SuppressLint("MissingPermission")
    fun listPairedDevices(): List<Pair<String, String>> {
        val adapter = getBluetoothAdapter() ?: return emptyList()
        return runCatching {
            adapter.bondedDevices.orEmpty()
                .map { (it.name ?: "Thiết bị Bluetooth") to it.address }
                .sortedBy { it.first }
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    fun connect(mac: String, authKeyHex: String) {
        val cleanMac = mac.trim().uppercase()
        val cleanKey = authKeyHex.trim().replace(" ", "").replace(":", "").lowercase()
        if (!BluetoothAdapter.checkBluetoothAddress(cleanMac)) {
            onStatusChanged("Địa chỉ MAC không hợp lệ: $mac")
            return
        }
        if (cleanKey.length != 32 || !cleanKey.all { it in '0'..'9' || it in 'a'..'f' }) {
            onStatusChanged("authKey phải đủ 32 ký tự hex")
            return
        }

        val adapter = getBluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            onStatusChanged("Hãy bật Bluetooth trên điện thoại")
            return
        }

        disconnectInternal()
        scope.launch {
            try {
                onStatusChanged("Đang mở kết nối SPP trực tiếp tới $cleanMac...")
                val authKey = VelaProtocol.hexToBytes(cleanKey)
                val device = adapter.getRemoteDevice(cleanMac)
                connectedDeviceName = runCatching { device.name }.getOrNull() ?: cleanMac

                val btSocket = openRfcommSocket(device)
                socket = btSocket
                input = btSocket.inputStream
                output = btSocket.outputStream
                rxBuffer = ByteArray(0)
                seqCounter.set(0)

                startReaderLoop()

                // 1. SessionConfig
                sendRaw(VelaProtocol.SESSION_CONFIG_FRAME)
                kotlinx.coroutines.delay(350)

                // 2. Auth Step 1
                val phoneNonce = ByteArray(16).also { random.nextBytes(it) }
                sendPb(VelaProtocol.buildAuthStep1(phoneNonce), encrypted = false)

                val resp1 = waitForPb(6_000L) { pb ->
                    pb.firstUint(1) == 1L && pb.firstUint(2) == 26L
                } ?: throw IOException("Hết thời gian chờ phản hồi Auth Step 1 (kiểm tra đã tắt Mi Fitness chưa)")

                val authBytes = resp1.firstBytes(3) ?: throw IOException("Thiếu trường auth")
                val authPb = VelaProtocol.parsePb(authBytes)
                val wnBytes = authPb.firstBytes(31) ?: throw IOException("Thiếu watchNonce")
                val wnPb = VelaProtocol.parsePb(wnBytes)
                val watchNonce = wnPb.firstBytes(1) ?: throw IOException("Thiếu watchNonce.nonce")
                val watchHmac = wnPb.firstBytes(2) ?: throw IOException("Thiếu watchNonce.hmac")

                val keys = VelaProtocol.deriveSessionKeys(authKey, phoneNonce, watchNonce)
                if (!VelaProtocol.verifyWatchHmac(keys.decKey, watchNonce, phoneNonce, watchHmac)) {
                    throw SecurityException("Sai authKey! Không khớp với Mi Band 9 ($cleanMac)")
                }

                // 3. Auth Step 2
                val phoneHmac = VelaProtocol.computePhoneHmac(keys.encKey, phoneNonce, watchNonce)
                val devInfo = VelaProtocol.buildAuthDeviceInfo()
                val encDevInfo = VelaProtocol.encryptDeviceInfo(keys.encKey, keys.encNonce, devInfo)
                sendPb(VelaProtocol.buildAuthStep2(phoneHmac, encDevInfo), encrypted = false)

                waitForPb(6_000L) { pb ->
                    pb.firstUint(1) == 1L && pb.firstUint(2) == 27L
                } ?: throw IOException("Hết thời gian chờ xác nhận Auth Step 2")

                sessionKeys = keys

                // 4. Lấy danh sách .rpk để tìm SHA của com.osm.miband9
                val rpkSha = fetchTargetRpkSha(PACKAGE_ID)
                targetRpkSha = rpkSha
                if (rpkSha != null) {
                    onStatusChanged("Đã kết nối trực tiếp: $connectedDeviceName (tìm thấy OSM Map)")
                } else {
                    onStatusChanged(
                        "Đã kết nối trực tiếp: $connectedDeviceName (chưa cài $PACKAGE_ID.rpk trên vòng)"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Kết nối trực tiếp thất bại", e)
                disconnectInternal()
                onStatusChanged("Lỗi kết nối trực tiếp: ${e.message}")
            }
        }
    }

    fun sendPayload(payload: BandBridge.MapPayload, onResult: (Boolean, String) -> Unit) =
        sendMessages(payload.toMessages(BandBridge.nextTransferId()), onResult)

    /** Gửi lần lượt từng tin nhắn (mỗi tin = 1 khung nhỏ) tới app OSM Map trên vòng. */
    fun sendMessages(messages: List<String>, onResult: (Boolean, String) -> Unit) {
        if (!isConnected) {
            onResult(false, "Chưa kết nối trực tiếp tới Mi Band 9")
            return
        }
        // Đang gửi ảnh trước đó thì bỏ qua, tránh trộn mảnh của 2 ảnh với nhau
        if (!sendMutex.tryLock()) {
            onResult(false, "Đang gửi ảnh trước, bỏ qua lần này")
            return
        }

        scope.launch {
            try {
                var sha = targetRpkSha
                if (sha == null) {
                    sha = fetchTargetRpkSha(PACKAGE_ID)
                    targetRpkSha = sha
                }
                if (sha == null) {
                    onResult(false, "Chưa thấy app $PACKAGE_ID trên Mi Band 9 (hãy cài file .rpk trước)")
                    return@launch
                }

                // Chỉ mở app trên vòng 1 lần (hoặc khi vòng chưa gửi gì lên), không mở lại mỗi lần gửi
                if (!appLaunched) {
                    val launchDeferred = CompletableDeferred<ByteArray>()
                    pendingLaunchDeferred = launchDeferred
                    sendPb(VelaProtocol.buildRpkLaunchCmd(PACKAGE_ID, sha, PACKAGE_ID), encrypted = true)
                    val launchedSha = withTimeoutOrNull(3_000L) { launchDeferred.await() }
                    pendingLaunchDeferred = null
                    if (launchedSha != null) {
                        sha = launchedSha
                        targetRpkSha = launchedSha
                    }
                    appLaunched = true
                    // Cho app trên vòng kịp khởi tạo interconnect
                    kotlinx.coroutines.delay(800)
                }
                // Luôn báo vòng biết app điện thoại "đã kết nối" để vòng được phép gửi ngược lên
                if (!statusSent) {
                    sendPb(VelaProtocol.buildRpkAppStatusCmd(PACKAGE_ID, sha!!, 1), encrypted = true)
                    statusSent = true
                    kotlinx.coroutines.delay(100)
                }

                var total = 0
                for ((i, msg) in messages.withIndex()) {
                    val bytes = msg.toByteArray(StandardCharsets.UTF_8)
                    sendPb(VelaProtocol.buildRpkMessageCmd(PACKAGE_ID, sha!!, bytes), encrypted = true)
                    BandBridge.txPackets.incrementAndGet()
                    total += bytes.size
                    if (i < messages.size - 1) kotlinx.coroutines.delay(BandBridge.chunkDelayMs)
                }

                onResult(
                    true,
                    "Đã gửi trực tiếp tới $connectedDeviceName (${messages.size} gói, $total bytes)"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Gửi payload trực tiếp thất bại", e)
                onResult(false, "Gửi trực tiếp lỗi: ${e.message}")
            } finally {
                sendMutex.unlock()
            }
        }
    }

    /**
     * Cài file .rpk lên vòng (port từ MiBand9Client.install_rpk bên Python):
     * gỡ bản cũ (nếu có) -> xin cài -> xin upload -> stream kênh Mass từng mảnh 963 byte.
     */
    fun installRpk(
        rpk: ByteArray,
        packageName: String,
        onProgress: (Int, Int) -> Unit,
        onResult: (Boolean, String) -> Unit
    ) {
        if (!isConnected) {
            onResult(false, "Chưa kết nối trực tiếp tới Mi Band 9 (bấm Kết nối trực tiếp trước)")
            return
        }
        if (!sendMutex.tryLock()) {
            onResult(false, "Đang bận gửi dữ liệu, thử lại sau vài giây")
            return
        }
        scope.launch {
            try {
                val md5 = java.security.MessageDigest.getInstance("MD5").digest(rpk)

                // 0. Gỡ bản cũ nếu đã cài
                val oldSha = fetchTargetRpkSha(packageName)
                if (oldSha != null) {
                    onStatusChanged("Đang gỡ bản cũ $packageName...")
                    sendPb(VelaProtocol.buildRpkUninstallCmd(packageName, oldSha), encrypted = true)
                    waitForPb(2_500L) { pb -> pb.firstUint(1) == 20L }
                    kotlinx.coroutines.delay(300)
                }

                // 1. Xin cài -> chờ rpkInstallStart(field 3) với cmd = 0
                onStatusChanged("Đang xin phép cài đặt trên vòng...")
                sendPb(VelaProtocol.buildRpkInstallRequestCmd(packageName, rpk.size), encrypted = true)
                val start = waitForPb(10_000L) { pb ->
                    pb.firstUint(1) == 20L &&
                        pb.firstBytes(22)?.let { VelaProtocol.parsePb(it).containsKey(3) } == true
                } ?: throw IOException("Vòng không phản hồi yêu cầu cài (rpkInstallStart)")
                val startPb = VelaProtocol.parsePb(
                    VelaProtocol.parsePb(start.firstBytes(22)!!).firstBytes(3) ?: ByteArray(0)
                )
                val code = startPb.firstUint(1) ?: 0L
                if (code != 0L) {
                    throw IOException("Vòng từ chối cài (cmd=$code) – kiểm tra bộ nhớ trống / file .rpk")
                }

                // 2. Xin upload -> chờ dataUpload ack (field 24 -> 2)
                sendPb(VelaProtocol.buildDataUploadRequestCmd(md5, rpk.size), encrypted = true)
                waitForPb(8_000L) { pb ->
                    pb.firstUint(1) == 22L &&
                        pb.firstBytes(24)?.let { VelaProtocol.parsePb(it).containsKey(2) } == true
                } ?: throw IOException("Vòng không xác nhận upload")

                // 3. Stream kênh Mass
                val chunks = VelaProtocol.massChunks(VelaProtocol.buildMassBlob(rpk, md5))
                for ((i, chunk) in chunks.withIndex()) {
                    val seq = seqCounter.getAndIncrement() and 0xFF
                    sendRaw(
                        VelaProtocol.encodeDataFrame(
                            seq, VelaProtocol.Channel.MASS, VelaProtocol.OpCode.PLAIN, chunk
                        )
                    )
                    onProgress(i + 1, chunks.size)
                    kotlinx.coroutines.delay(70)
                }

                // Chờ vòng ghi flash rồi kiểm tra lại
                kotlinx.coroutines.delay(2_000)
                appLaunched = false
                statusSent = false
                val newSha = fetchTargetRpkSha(packageName)
                targetRpkSha = newSha
                if (newSha != null) {
                    onResult(true, "Đã cài xong $packageName (${rpk.size} bytes, ${chunks.size} mảnh)")
                } else {
                    onResult(false, "Đã gửi xong ${chunks.size} mảnh nhưng chưa thấy app trong danh sách – thử mở app trên vòng")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cài .rpk thất bại", e)
                onResult(false, "Cài .rpk lỗi: ${e.message}")
            } finally {
                sendMutex.unlock()
            }
        }
    }

    fun disconnect() {
        disconnectInternal()
        scope.cancel()
    }

    private fun disconnectInternal() {
        readerJob?.cancel()
        readerJob = null
        sessionKeys = null
        targetRpkSha = null
        appLaunched = false
        statusSent = false
        pendingLaunchDeferred = null
        pendingPbWaiter = null
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        val attempts = listOf<() -> BluetoothSocket>(
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            {
                val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 5) as BluetoothSocket
            },
            {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 5) as BluetoothSocket
            }
        )
        var lastErr: Exception? = null
        for (create in attempts) {
            val s = runCatching { create() }.getOrNull() ?: continue
            try {
                s.connect()
                return s
            } catch (e: Exception) {
                lastErr = e
                runCatching { s.close() }
            }
        }
        throw IOException(
            "Không mở được kênh Bluetooth SPP tới ${device.address}. " +
                "Hãy chắc chắn đã ghép đôi Mi Band 9 và đã TẮT/BUỘC DỪNG Mi Fitness.",
            lastErr
        )
    }

    private fun startReaderLoop() {
        val inp = input ?: return
        readerJob = scope.launch {
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val count = inp.read(buf)
                    if (count <= 0) break
                    val chunk = buf.copyOfRange(0, count)
                    rxBuffer = VelaProtocol.concat(rxBuffer, chunk)
                    val (frames, remaining) = VelaProtocol.parseFrames(rxBuffer)
                    rxBuffer = remaining
                    for (frame in frames) {
                        if (frame.pktType == VelaProtocol.PktType.DATA) {
                            sendRaw(VelaProtocol.encodeAck(frame.seq))
                            handleDataFrame(frame)
                        }
                    }
                }
            } catch (e: Exception) {
                if (socket?.isConnected == true) {
                    Log.w(TAG, "Reader loop ended: ${e.message}")
                    disconnectInternal()
                    onStatusChanged("Đã ngắt kết nối SPP tới $connectedDeviceName")
                }
            }
        }
    }

    private fun handleDataFrame(frame: VelaProtocol.Frame) {
        val parts = frame.dataParts() ?: return
        val (channel, opcode, payload) = parts
        if (channel != VelaProtocol.Channel.PB) return

        val keys = sessionKeys
        val plain = if (opcode == VelaProtocol.OpCode.ENCRYPTED && keys != null) {
            VelaProtocol.aesCtrCrypt(keys.decKey, payload)
        } else {
            payload
        }

        val pb = VelaProtocol.parsePb(plain)
        val waiter = pendingPbWaiter
        if (waiter != null && waiter.first(pb)) {
            pendingPbWaiter = null
            waiter.second.complete(pb)
        }

        // Xử lý gói tin RPK Interconnect từ Mi Band 9
        if (pb.firstUint(1) == 20L) {
            val subtype = pb.firstUint(2)?.toInt()
            val rpkBytes = pb.firstBytes(22) ?: return
            val rpkPb = VelaProtocol.parsePb(rpkBytes)
            when (subtype) {
                VelaProtocol.RpkSubtype.LAUNCH -> {
                    val launchBytes = rpkPb.firstBytes(6) ?: return
                    val launchPb = VelaProtocol.parsePb(launchBytes)
                    val appBytes = launchPb.firstBytes(1)
                    val appPb = appBytes?.let { VelaProtocol.parsePb(it) }
                    val id = appPb?.firstBytes(1)?.toString(StandardCharsets.UTF_8) ?: PACKAGE_ID
                    val sha = appPb?.firstBytes(2) ?: targetRpkSha ?: ByteArray(0)
                    if (id == PACKAGE_ID) {
                        scope.launch {
                            runCatching {
                                sendPb(VelaProtocol.buildRpkLaunchedAckCmd(id, sha), encrypted = true)
                            }
                        }
                    }
                }
                null -> {}
                VelaProtocol.RpkSubtype.LAUNCHED -> {
                    // 20/6: app trên vòng đã mở / hỏi trạng thái app bên điện thoại -> trả lời "đã kết nối"
                    val infoBytes = rpkPb.firstBytes(5) ?: return
                    val infoPb = VelaProtocol.parsePb(infoBytes)
                    val id = infoPb.firstBytes(1)?.toString(StandardCharsets.UTF_8)
                    val sha = infoPb.firstBytes(2) ?: targetRpkSha
                    BandBridge.rawListener?.invoke("(vòng hỏi trạng thái app: $id) -> trả lời đã kết nối")
                    if (id == PACKAGE_ID && sha != null) {
                        pendingLaunchDeferred?.complete(sha)
                        appLaunched = true
                        scope.launch {
                            runCatching {
                                sendPb(VelaProtocol.buildRpkAppStatusCmd(id, sha, 1), encrypted = true)
                            }
                        }
                    }
                }
                VelaProtocol.RpkSubtype.MESSAGE, VelaProtocol.RpkSubtype.MESSAGE_FROM_WATCH -> {
                    val msgBytes = rpkPb.firstBytes(9) ?: return
                    val msgPb = VelaProtocol.parsePb(msgBytes)
                    val payloadBytes = msgPb.firstBytes(2) ?: return
                    val text = payloadBytes.toString(StandardCharsets.UTF_8).trim()
                    BandBridge.rxPackets.incrementAndGet()
                    BandBridge.rawListener?.invoke(text)
                    appLaunched = true
                    val cmd = BandBridge.parseBandCommand(text)
                    if (cmd != null) {
                        onCommandReceived(cmd)
                    }
                }
                else -> BandBridge.rawListener?.invoke("(khung rpk loại $subtype)")
            }
        }
    }

    private suspend fun fetchTargetRpkSha(packageId: String): ByteArray? {
        sendPb(VelaProtocol.buildRpkListCmd(), encrypted = true)
        val resp = waitForPb(5_000L) { pb ->
            pb.firstUint(1) == 20L && pb.firstUint(2) == VelaProtocol.RpkSubtype.LIST.toLong()
        } ?: return null

        val rpkRaw = resp.firstBytes(22) ?: return null
        val rpkPb = VelaProtocol.parsePb(rpkRaw)
        val listRaw = rpkPb.firstBytes(1) ?: return null
        val listPb = VelaProtocol.parsePb(listRaw)
        val items = listPb[1] ?: return null
        for (itemVal in items) {
            val itemBytes = (itemVal as? VelaProtocol.PbValue.Bytes)?.value ?: continue
            val itemPb = VelaProtocol.parsePb(itemBytes)
            val id = itemPb.firstBytes(1)?.toString(StandardCharsets.UTF_8) ?: continue
            if (id == packageId) {
                return itemPb.firstBytes(2)
            }
        }
        return null
    }

    private suspend fun waitForPb(
        timeoutMs: Long,
        predicate: (Map<Int, List<VelaProtocol.PbValue>>) -> Boolean
    ): Map<Int, List<VelaProtocol.PbValue>>? {
        val deferred = CompletableDeferred<Map<Int, List<VelaProtocol.PbValue>>>()
        pendingPbWaiter = predicate to deferred
        return withTimeoutOrNull(timeoutMs) { deferred.await() }.also {
            if (pendingPbWaiter?.second === deferred) {
                pendingPbWaiter = null
            }
        }
    }

    private suspend fun sendPb(plainPb: ByteArray, encrypted: Boolean) {
        val keys = sessionKeys
        val (opcode, payload) = if (encrypted) {
            requireNotNull(keys) { "Chưa xác thực phiên Vela v5" }
            VelaProtocol.OpCode.ENCRYPTED to VelaProtocol.aesCtrCrypt(keys.encKey, plainPb)
        } else {
            VelaProtocol.OpCode.PLAIN to plainPb
        }
        val seq = seqCounter.getAndIncrement() and 0xFF
        val frame = VelaProtocol.encodeDataFrame(seq, VelaProtocol.Channel.PB, opcode, payload)
        sendRaw(frame)
    }

    private suspend fun sendRaw(bytes: ByteArray) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val out = output ?: throw IOException("Socket chưa mở")
            try {
                out.write(bytes)
                out.flush()
            } catch (e: IOException) {
                disconnectInternal()
                onStatusChanged("Mất kết nối SPP (${e.message ?: "Broken pipe"})")
                throw e
            }
        }
    }

    companion object {
        private const val TAG = "DirectBandClient"
        private const val PACKAGE_ID = "com.osm.miband9"
        private const val CHUNK_CHARS = 1200
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
