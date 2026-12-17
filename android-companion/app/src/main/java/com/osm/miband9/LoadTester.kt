package com.osm.miband9

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Bộ test chịu tải: gửi từng loại ảnh / gói dữ liệu có kích thước khác nhau xuống vòng,
 * đo thời gian, xem vòng có nhận đủ mảnh và hiện được ảnh không.
 *
 * Giao thức (giống gửi bản đồ):
 *  điện thoại -> vòng: {"t":"b","id","n","f":"png|jpg|bin","sz","w","h"} rồi n gói {"t":"c","id","i","d"}
 *  vòng -> điện thoại: {"cmd":"ack","id","ok","got","n","ms"}  (nhận đủ / bị thiếu sau 4s)
 *                       {"cmd":"img","id","ok","e"}             (ảnh hiện được hay lỗi)
 */
class LoadTester(
    private val bandBridge: BandBridge,
    private val osmBytesProvider: suspend () -> ByteArray?,
    private val onLog: (String) -> Unit
) {

    data class Payload(val format: String, val bytes: ByteArray, val width: Int = 0, val height: Int = 0)

    class TestCase(val key: String, val label: String, val build: suspend () -> Payload?) {
        @Volatile
        var cached: Payload? = null
    }

    data class RunResult(
        val case: TestCase,
        val ok: Boolean,
        val totalMs: Long,
        val line: String
    )

    private class Pending {
        val ack = CompletableDeferred<JSONObject>()
        val img = CompletableDeferred<JSONObject>()
    }

    private val pending = ConcurrentHashMap<Int, Pending>()

    @Volatile
    var chunkChars: Int = 600

    @Volatile
    var running: Boolean = false
        private set

    /** Bấm "Dừng" -> dừng sau lượt đang chạy */
    @Volatile
    var stopRequested: Boolean = false

    val cases: List<TestCase> = listOf(
        // Chỉ hỏi vòng 1 câu và chờ vòng trả lời -> kiểm tra chiều vòng -> điện thoại
        TestCase("ping", "Ping (vòng trả lời về)") { Payload("ping", ByteArray(0)) },
        // Chẩn đoán: ảnh nằm sẵn trong app trên vòng, không truyền gì -> biết vòng đọc được định dạng nào
        showCase("p4.png", "Ảnh sẵn trên vòng: PNG 4 màu"),
        showCase("rgb.png", "Ảnh sẵn trên vòng: PNG RGB"),
        showCase("rgba.png", "Ảnh sẵn trên vòng: PNG RGBA"),
        showCase("jpg.jpg", "Ảnh sẵn trên vòng: JPG"),
        // Vòng tự vẽ bằng canvas từ lệnh vẽ (không dùng ảnh)
        vecCase(192, 256, 4),
        vecCase(192, 256, 16),
        vecCase(384, 384, 16),
        TestCase("png32", "PNG thường (Android) 192x256") {
            val scene = TestScene.render(192, 256, 4)
            val bmp = Bitmap.createBitmap(scene.toArgb(), 192, 256, Bitmap.Config.ARGB_8888)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            Payload("png", out.toByteArray(), 192, 256)
        },
        binCase(512), binCase(1024), binCase(2048), binCase(4096), binCase(8192), binCase(16384),
        pngCase(192, 256, 2),
        pngCase(192, 256, 4),
        pngCase(192, 320, 4),
        pngCase(192, 256, 16),
        pngCase(384, 384, 4),
        pngCase(384, 384, 16),
        TestCase("jpg50", "JPEG q50 192x256") {
            val scene = TestScene.render(192, 256, 16)
            val bmp = Bitmap.createBitmap(scene.toArgb(), 192, 256, Bitmap.Config.ARGB_8888)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 50, out)
            Payload("jpg", out.toByteArray(), 192, 256)
        },
        TestCase("osm", "Bản đồ OSM thật (4 màu)") {
            osmBytesProvider()?.let { Payload("png", it, OsmTileFetcher.OUTPUT_WIDTH_PX, OsmTileFetcher.OUTPUT_HEIGHT_PX) }
        }
    )

    private fun binCase(size: Int) = TestCase("bin$size", "Chỉ truyền ${fmtSize(size)}") {
        Payload("bin", Random(size).nextBytes(size))
    }

    private fun showCase(file: String, label: String) = TestCase("show_$file", label) {
        Payload("show", "/common/t/$file".toByteArray())
    }

    private fun vecCase(w: Int, h: Int, colors: Int) = TestCase("vec${colors}_${w}x$h", "Vòng tự vẽ $colors màu ${w}x$h") {
        Payload("vec", TestScene.render(w, h, colors).vector, w, h)
    }

    private fun pngCase(w: Int, h: Int, colors: Int) = TestCase("png${colors}_${w}x$h", "PNG $colors màu ${w}x$h") {
        val scene = TestScene.render(w, h, colors)
        Payload("png", PalettePng.encode(w, h, scene.indices, scene.palette), w, h)
    }

    suspend fun prepare(case: TestCase): Payload? {
        case.cached?.let { return it }
        // Tile OSM tải từ mạng: tối đa 20s, quá thì bỏ qua lượt này
        val p = withTimeoutOrNull(20_000) {
            withContext(Dispatchers.Default) { runCatching { case.build() }.getOrNull() }
        }
        if (case.key != "osm") case.cached = p // tile OSM lấy mới mỗi lần
        return p
    }

    fun packetsFor(p: Payload): Int {
        if (p.format == "show" || p.format == "ping") return 1
        val chars = (p.bytes.size + 2) / 3 * 4
        return 1 + (chars + chunkChars - 1) / chunkChars
    }

    /** Lệnh "ack"/"img" từ vòng. */
    fun onBandCommand(cmd: BandBridge.BandCommand) {
        val json = cmd.extra ?: return
        val id = json.optInt("id", -1)
        val p = pending[id] ?: return
        when (cmd.cmd) {
            "ack" -> p.ack.complete(json)
            "img" -> p.img.complete(json)
        }
    }

    fun buildMessages(id: Int, p: Payload): List<String> {
        if (p.format == "ping") {
            return listOf(JSONObject().apply { put("t", "ping"); put("id", id) }.toString())
        }
        if (p.format == "show") {
            return listOf(JSONObject().apply {
                put("t", "show"); put("id", id); put("src", String(p.bytes))
            }.toString().replace("\\/", "/"))
        }
        val b64 = Base64.encodeToString(p.bytes, Base64.NO_WRAP)
        val parts = b64.chunked(chunkChars)
        val out = ArrayList<String>(parts.size + 1)
        out += JSONObject().apply {
            put("t", "b"); put("id", id); put("n", parts.size); put("f", p.format)
            put("sz", p.bytes.size); put("w", p.width); put("h", p.height)
        }.toString()
        parts.forEachIndexed { i, part ->
            out += JSONObject().apply {
                put("t", "c"); put("id", id); put("i", i); put("d", part)
            }.toString().replace("\\/", "/")
        }
        return out
    }

    suspend fun runOnce(case: TestCase): RunResult {
        if (case.key == "osm") onLog("… đang tải tile OSM từ mạng (tối đa 20s)")
        val p = prepare(case)
            ?: return RunResult(case, false, 0, "✗ ${case.label}: không tải/tạo được dữ liệu (mạng chậm hoặc server OSM chặn)")
                .also { onLog(it.line) }

        val id = BandBridge.nextTransferId()
        val msgs = buildMessages(id, p)
        val pend = Pending()
        pending[id] = pend
        val sizeLabel = if (p.format == "show" || p.format == "ping") "0B" else fmtSize(p.bytes.size)
        val head = String.format(
            Locale.US, "#%d %s %s %d gói [%d ký tự, %dms]",
            id, case.label, sizeLabel, msgs.size, chunkChars, BandBridge.chunkDelayMs
        )

        try {
            val t0 = System.currentTimeMillis()
            val sent = CompletableDeferred<Pair<Boolean, String>>()
            withContext(Dispatchers.Main) {
                bandBridge.sendMessages(msgs) { ok, m -> sent.complete(ok to m) }
            }
            val sendRes = withTimeoutOrNull(60_000) { sent.await() } ?: (false to "quá 60s chưa gửi xong")
            val sendMs = System.currentTimeMillis() - t0
            if (!sendRes.first) {
                return finish(case, false, sendMs, "✗ $head | gửi lỗi: ${sendRes.second}")
            }

            val ack = withTimeoutOrNull(12_000) { pend.ack.await() }
            if (ack == null) {
                return finish(case, false, System.currentTimeMillis() - t0,
                    "✗ $head | gửi ${sendMs}ms | vòng KHÔNG phản hồi (12s) – xem số rx/tx trên vòng")
            }
            val got = ack.optInt("got"); val n = ack.optInt("n"); val wms = ack.optLong("ms")
            if (!ack.optBoolean("ok")) {
                val e = ack.optString("e", "")
                return finish(case, false, System.currentTimeMillis() - t0,
                    "✗ $head | gửi ${sendMs}ms | vòng nhận $got/$n${if (e.isNotEmpty()) " lỗi $e" else " (rớt gói)"}")
            }
            if (p.format == "bin" || p.format == "ping") {
                val total = System.currentTimeMillis() - t0
                return finish(case, true, total,
                    "✓ $head | gửi ${sendMs}ms | vòng nhận đủ $got/$n trong ${wms}ms | tổng ${total}ms")
            }

            val img = withTimeoutOrNull(8_000) { pend.img.await() }
            val total = System.currentTimeMillis() - t0
            return when {
                img == null -> finish(case, false, total,
                    "? $head | gửi ${sendMs}ms | nhận đủ $got/$n (${wms}ms) | KHÔNG rõ hiện ảnh (vòng không báo)")
                img.optBoolean("ok") -> {
                    val draw = (if (img.has("draw")) " (vẽ ${img.optLong("draw")}ms)" else "") +
                        (if (img.has("d")) " [${img.optString("d")}]" else "")
                    finish(case, true, total,
                        "✓ $head | gửi ${sendMs}ms | nhận đủ ${wms}ms | HIỆN ẢNH OK$draw | tổng ${total}ms")
                }
                else -> finish(case, false, total,
                    "✗ $head | gửi ${sendMs}ms | nhận đủ ${wms}ms | hiện ảnh LỖI: ${img.optString("e")}")
            }
        } finally {
            pending.remove(id)
        }
    }

    private fun finish(case: TestCase, ok: Boolean, ms: Long, line: String): RunResult {
        onLog(line)
        return RunResult(case, ok, ms, line)
    }

    /** Chạy tất cả (hoặc danh sách cho trước) mỗi loại [reps] lần, cuối cùng in bảng tổng kết. */
    suspend fun runAll(selected: List<TestCase> = cases, reps: Int = 3) {
        if (running) return
        running = true
        stopRequested = false
        try {
            onLog("=== Chạy ${selected.size} loại x $reps lần (gói $chunkChars ký tự, nghỉ ${BandBridge.chunkDelayMs}ms) ===")
            val results = mutableListOf<RunResult>()
            val totalRuns = selected.size * reps
            var k = 0
            loop@ for (case in selected) {
                for (r in 1..reps) {
                    if (stopRequested) {
                        onLog("■ Đã dừng ở lượt $k/$totalRuns")
                        break@loop
                    }
                    k++
                    onLog("[$k/$totalRuns] ${case.label} (lần $r)")
                    results += runOnce(case)
                    delay(1_000)
                }
            }
            onLog("=== TỔNG KẾT ===")
            for (case in selected) {
                val rs = results.filter { it.case === case }
                if (rs.isEmpty()) continue
                val okRs = rs.filter { it.ok }
                val avg = if (okRs.isEmpty()) "-" else "${okRs.map { it.totalMs }.average().toLong()}ms"
                val size = case.cached?.bytes?.size?.let { fmtSize(it) } ?: "?"
                onLog(String.format(Locale.US, "%-24s %7s  OK %d/%d  TB %s", case.label, size, okRs.size, rs.size, avg))
            }
        } finally {
            running = false
        }
    }

    suspend fun runSingle(case: TestCase) {
        if (running) return
        running = true
        try {
            runOnce(case)
        } finally {
            running = false
        }
    }

    companion object {
        fun fmtSize(bytes: Int): String =
            if (bytes < 1024) "${bytes}B" else String.format(Locale.US, "%.1fKB", bytes / 1024.0)
    }
}
