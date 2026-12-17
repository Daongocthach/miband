package com.osm.miband9

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

object OsmTileFetcher {

    const val MIN_ZOOM = 12
    const val MAX_ZOOM = 18
    const val DEFAULT_ZOOM = 16
    const val OUTPUT_WIDTH_PX = 192
    const val OUTPUT_HEIGHT_PX = 490
    private const val JPEG_QUALITY = 32
    /** Giới hạn dung lượng JPEG gửi xuống vòng (Bluetooth chậm, gói nhỏ ~1KB). */
    const val USER_AGENT = "miband9-osm-companion/1.0"

    private const val TILE_SIZE = 256
    /** Tile Google chỉ giữ tạm trên đĩa tối đa 7 ngày. */
    private const val DISK_CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_MERCATOR_LAT = 85.05112878
    private const val ANCHOR_X = OUTPUT_WIDTH_PX / 2f
    private const val ANCHOR_Y = OUTPUT_HEIGHT_PX * 0.62f

    private val tileCache = object : LruCache<String, Bitmap>(256) {}
    private val tileLoadingLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    @Volatile
    private var diskCacheDir: File? = null

    fun init(cacheRootDir: File) {
        // Thư mục riêng cho tile Google (không trộn với tile OSM cũ)
        File(cacheRootDir, "osm_tiles").takeIf { it.exists() }?.deleteRecursively()
        val dir = File(cacheRootDir, "gmap_tiles")
        if (!dir.exists()) dir.mkdirs()
        diskCacheDir = dir
    }

    data class SlippyTileCoords(
        val zoom: Int,
        val fx: Double,
        val fy: Double,
        val xTile: Int,
        val yTile: Int
    )

    data class TileResult(
        val bitmap: Bitmap,
        /** PNG 4 màu (2-bit) đã mã hóa Base64 (không có tiền tố data:). */
        val base64: String,
        val coords: SlippyTileCoords,
        val pngBytesCount: Int
    )

    /**
     * Tính tọa độ tile Slippy Map (fx, fy, xTile, yTile) từ (lat, lon, zoom).
     */
    fun toSlippyTile(lat: Double, lon: Double, zoom: Int): SlippyTileCoords {
        val clampedZoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val n = (1 shl clampedZoom).toDouble()
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val latRad = Math.toRadians(clampedLat)

        val fx = (lon + 180.0) / 360.0 * n
        val fy = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n

        val maxIndex = (1 shl clampedZoom) - 1
        val xTile = floor(fx).toInt().coerceIn(0, maxIndex)
        val yTile = floor(fy).toInt().coerceIn(0, maxIndex)

        return SlippyTileCoords(
            zoom = clampedZoom,
            fx = fx,
            fy = fy,
            xTile = xTile,
            yTile = yTile
        )
    }

    /**
     * Tải lưới tile Google Maps (Map Tiles API) quanh (lat, lon), ghép lại thành khung 192x256 px
     * lấy vị trí GPS làm tâm (xoay theo bearing nếu có), vẽ đường đi màu xanh + mũi tên điều hướng,
     * nén JPEG nhỏ và mã hóa Base64.
     */
    suspend fun fetchTile(
        lat: Double,
        lon: Double,
        zoom: Int,
        bearingDegrees: Float = 0f,
        routePoints: List<Pair<Double, Double>> = emptyList(),
        centerLat: Double = lat,
        centerLon: Double = lon
    ): TileResult = withContext(Dispatchers.IO) {
        val coords = toSlippyTile(lat, lon, zoom)
        val centerCoords = if (centerLat == lat && centerLon == lon) coords else toSlippyTile(centerLat, centerLon, zoom)
        val maxTileIdx = (1 shl coords.zoom) - 1

        // Điểm ảnh toàn cục của người dùng và của tâm khung nhìn
        val userPx = coords.fx * TILE_SIZE
        val userPy = coords.fy * TILE_SIZE
        val centerPx = centerCoords.fx * TILE_SIZE
        val centerPy = centerCoords.fy * TILE_SIZE

        // Không xoay thì chỉ cần phủ đúng khung 192x490 quanh (ANCHOR_X, ANCHOR_Y), giảm số tile cần tải
        val rx = if (bearingDegrees == 0f) 110.0 else 380.0
        val ryTop = if (bearingDegrees == 0f) (ANCHOR_Y + 16.0).toDouble() else 380.0
        val ryBottom = if (bearingDegrees == 0f) (OUTPUT_HEIGHT_PX - ANCHOR_Y + 16.0).toDouble() else 380.0
        val minTx = floor((centerPx - rx) / TILE_SIZE).toInt().coerceIn(0, maxTileIdx)
        val maxTx = ceil((centerPx + rx) / TILE_SIZE).toInt().coerceIn(0, maxTileIdx)
        val minTy = floor((centerPy - ryTop) / TILE_SIZE).toInt().coerceIn(0, maxTileIdx)
        val maxTy = ceil((centerPy + ryBottom) / TILE_SIZE).toInt().coerceIn(0, maxTileIdx)

        // Tải song song các tile cần thiết (tận dụng LRU cache)
        val tileRequests = mutableListOf<Pair<Int, Int>>()
        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                tileRequests.add(tx to ty)
            }
        }

        val tiles = coroutineScope {
            tileRequests.map { (tx, ty) ->
                async {
                    (tx to ty) to loadOrDownloadTile(coords.zoom, tx, ty)
                }
            }.awaitAll()
        }

        val outBitmap = Bitmap.createBitmap(OUTPUT_WIDTH_PX, OUTPUT_HEIGHT_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBitmap)
        canvas.drawColor(Color.parseColor("#E5E7EB"))

        // Biến đổi ma trận: đưa (centerPx, centerPy) về (ANCHOR_X, ANCHOR_Y) và xoay theo -bearing
        val matrix = Matrix().apply {
            postTranslate(-centerPx.toFloat(), -centerPy.toFloat())
            if (bearingDegrees != 0f) {
                postRotate(-bearingDegrees)
            }
            postTranslate(ANCHOR_X, ANCHOR_Y)
        }

        canvas.save()
        canvas.concat(matrix)

        // 1. Vẽ toàn bộ các tile Google Maps vào canvas
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((pos, bmp) in tiles) {
            if (bmp != null) {
                val left = (pos.first * TILE_SIZE).toFloat()
                val top = (pos.second * TILE_SIZE).toFloat()
                canvas.drawBitmap(bmp, left, top, tilePaint)
            }
        }

        // 2. Vẽ lộ trình đường đi màu xanh dương (nếu có)
        if (routePoints.size >= 2) {
            drawRoutePolyline(canvas, routePoints, coords.zoom)
        }

        canvas.restore()

        // 3. Mũi tên vị trí người dùng (vẽ theo tọa độ đã chiếu để khi pan bản đồ mũi tên trôi theo đúng vị trí)
        val arrowPt = floatArrayOf(userPx.toFloat(), userPy.toFloat())
        matrix.mapPoints(arrowPt)
        drawUserArrow(canvas, arrowPt[0], arrowPt[1])

        // 4. Nén JPEG đủ màu, chất lượng thấp nhất mà vẫn đọc được tên đường (~9KB)
        val jpegBytes = java.io.ByteArrayOutputStream().use { out ->
            outBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
        val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val preview = outBitmap

        TileResult(
            bitmap = preview,
            base64 = base64,
            coords = coords,
            pngBytesCount = jpegBytes.size
        )
    }

    private fun drawRoutePolyline(
        canvas: Canvas,
        routePoints: List<Pair<Double, Double>>,
        zoom: Int
    ) {
        val path = Path()
        routePoints.forEachIndexed { index, (lat, lon) ->
            val c = toSlippyTile(lat, lon, zoom)
            val px = (c.fx * TILE_SIZE).toFloat()
            val py = (c.fy * TILE_SIZE).toFloat()
            if (index == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }

        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 11f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        val routePaint = Paint(outlinePaint).apply {
            strokeWidth = 7f
            color = Color.parseColor("#2563EB")
        }
        canvas.drawPath(path, outlinePaint)
        canvas.drawPath(path, routePaint)
    }

    /** Vòng tròn xanh viền trắng + mũi tên trắng chỉ lên (bản đồ đã xoay theo hướng đi). */
    private fun drawUserArrow(canvas: Canvas, cx: Float, cy: Float) {
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) }
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val blue = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2563EB") }
        canvas.drawCircle(cx, cy + 1.5f, 16f, shadow)
        canvas.drawCircle(cx, cy, 15f, white)
        canvas.drawCircle(cx, cy, 12f, blue)
        val arrow = Path().apply {
            moveTo(cx, cy - 8f)
            lineTo(cx + 6.5f, cy + 7f)
            lineTo(cx, cy + 3.5f)
            lineTo(cx - 6.5f, cy + 7f)
            close()
        }
        canvas.drawPath(arrow, white)
    }

    fun getCachedTile(zoom: Int, xTile: Int, yTile: Int): Bitmap? =
        tileCache.get("$zoom/$xTile/$yTile")

    suspend fun getTileBitmap(zoom: Int, xTile: Int, yTile: Int): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { loadOrDownloadTile(zoom, xTile, yTile) }.getOrNull()
    }

    private fun loadOrDownloadTile(zoom: Int, xTile: Int, yTile: Int): Bitmap? {
        val key = "$zoom/$xTile/$yTile"
        tileCache.get(key)?.let { return it }

        val lock = tileLoadingLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            tileCache.get(key)?.let { return it }
            readFromDiskCache(zoom, xTile, yTile)?.let {
                tileCache.put(key, it)
                tileLoadingLocks.remove(key, lock)
                return it
            }
            val bmp = GoogleMapsApi.downloadTile(zoom, xTile, yTile)
            tileCache.put(key, bmp)
            saveToDiskCache(zoom, xTile, yTile, bmp)
            tileLoadingLocks.remove(key, lock)
            return bmp
        }
    }

    private fun tileDiskFile(zoom: Int, xTile: Int, yTile: Int): File? {
        val dir = diskCacheDir ?: return null
        return File(dir, "${zoom}_${xTile}_${yTile}.png")
    }

    private fun readFromDiskCache(zoom: Int, xTile: Int, yTile: Int): Bitmap? {
        val f = tileDiskFile(zoom, xTile, yTile) ?: return null
        if (!f.exists() || f.length() <= 0L) return null
        if (System.currentTimeMillis() - f.lastModified() > DISK_CACHE_MAX_AGE_MS) {
            f.delete()
            return null
        }
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    private fun saveToDiskCache(zoom: Int, xTile: Int, yTile: Int, bmp: Bitmap) {
        val f = tileDiskFile(zoom, xTile, yTile) ?: return
        runCatching {
            f.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
    }
}
