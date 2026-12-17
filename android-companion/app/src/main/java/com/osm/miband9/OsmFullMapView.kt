package com.osm.miband9

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * View bản đồ Google Maps (Map Tiles API) toàn màn hình:
 * - Tải và ghép tile từ OsmTileFetcher (dùng chung LRU cache)
 * - Áp bộ lọc tối dịu mắt (phong cách dark-map) để nổi bật lộ trình xanh dương
 * - Hỗ trợ kéo tay di chuyển bản đồ, vẽ vị trí GPS, tuyến đi và ghim điểm đến
 */
class OsmFullMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val inFlight = HashSet<String>()
    private val failedAt = HashMap<String, Long>()

    private var viewLat: Double = 10.7769
    private var viewLon: Double = 106.7009
    private var exactZoom: Double = OsmTileFetcher.DEFAULT_ZOOM.toDouble()
    private val zoom: Int
        get() = kotlin.math.round(exactZoom).toInt().coerceIn(11, 19)

    private fun slippyFxFy(lat: Double, lon: Double, z: Int): Pair<Double, Double> {
        val n = (1 shl z).toDouble()
        val latRad = Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878))
        val fx = (lon + 180.0) / 360.0 * n
        val fy = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        return fx to fy
    }

    private var userLat: Double = 10.7769
    private var userLon: Double = 106.7009
    private var routePoints: List<Pair<Double, Double>> = emptyList()
    private var altRoutes: List<List<Pair<Double, Double>>> = emptyList()
    private var destLat: Double? = null
    private var destLon: Double? = null
    private var followUser: Boolean = true

    private val srcRect = Rect()
    private val dstRect = RectF()
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var wasScaling = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor.coerceIn(0.8f, 1.25f)
                if (width == 0 || height == 0) return false
                val oldExact = exactZoom
                val newExact = (oldExact + ln(factor.toDouble()) / ln(2.0)).coerceIn(11.0, 19.0)
                if (newExact == oldExact) return true

                // Giữ nguyên điểm địa lý dưới tâm 2 ngón tay (focusX, focusY)
                val screenCenterX = width / 2f
                val screenCenterY = height * 0.42f
                val oldScale = 2.0.pow(oldExact) * 256.0
                val newScale = 2.0.pow(newExact) * 256.0
                val fxOffset = (detector.focusX - screenCenterX).toDouble()
                val fyOffset = (detector.focusY - screenCenterY).toDouble()

                val latRad0 = Math.toRadians(viewLat.coerceIn(-85.05112878, 85.05112878))
                val worldCenterX = (viewLon + 180.0) / 360.0
                val worldCenterY = (1.0 - ln(tan(latRad0) + 1.0 / cos(latRad0)) / PI) / 2.0
                val worldX = worldCenterX + fxOffset / oldScale - fxOffset / newScale
                val worldY = worldCenterY + fyOffset / oldScale - fyOffset / newScale

                viewLon = (worldX.coerceIn(0.0, 0.999999)) * 360.0 - 180.0
                val latRad = atan(sinh(PI * (1.0 - 2.0 * worldY.coerceIn(0.0, 0.999999))))
                viewLat = Math.toDegrees(latRad)
                exactZoom = newExact
                followUser = false
                invalidate()
                return true
            }
        }
    )

    /** Gọi khi người dùng nhấn giữ lên bản đồ để chọn vị trí bằng tay (lat, lon). */
    var onLocationPicked: ((Double, Double) -> Unit)? = null

    /** Điểm vừa chọn tay (hiện ghim tạm trong lúc chờ xác nhận). */
    private var pickedLat: Double? = null
    private var pickedLon: Double? = null

    private val gestureDetector = android.view.GestureDetector(
        context,
        object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                if (wasScaling || width == 0 || height == 0) return
                val (lat, lon) = screenToLatLon(e.x, e.y)
                pickedLat = lat
                pickedLon = lon
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                invalidate()
                onLocationPicked?.invoke(lat, lon)
            }
        }
    )

    /** Bỏ ghim tạm của điểm chọn tay (khi người dùng hủy). */
    fun clearPickedLocation() {
        pickedLat = null
        pickedLon = null
        invalidate()
    }

    /** Đổi tọa độ màn hình sang (lat, lon) theo đúng phép chiếu đang vẽ trong onDraw. */
    fun screenToLatLon(x: Float, y: Float): Pair<Double, Double> {
        val baseZoom = zoom
        val scaledTileSize = 256.0 * 2.0.pow(exactZoom - baseZoom)
        val (cfx, cfy) = slippyFxFy(viewLat, viewLon, baseZoom)
        val n = (1 shl baseZoom).toDouble()
        val fx = (cfx + (x - width / 2f) / scaledTileSize).coerceIn(0.0, n - 0.0001)
        val fy = (cfy + (y - height * 0.42f) / scaledTileSize).coerceIn(0.0, n - 0.0001)
        val lon = fx / n * 360.0 - 180.0
        val lat = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * fy / n))))
        return lat to lon
    }

    private val pickedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EA4335")
    }

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint().apply {
        color = Color.parseColor("#E5E7EB")
    }
    private val altRouteBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#475569")
    }
    private val altRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#CBD5E1")
    }
    private val routeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 15f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#1E3A8A")
    }
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#2563EB")
    }
    private val userHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#443B82F6")
    }
    private val userBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val userDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
    }
    private val pinOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
    }
    private val pinInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val attributionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5F6368")
        textSize = 11f * context.resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val attributionHaloPaint = Paint(attributionPaint).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * context.resources.displayMetrics.density
    }

    fun updateState(
        userLat: Double,
        userLon: Double,
        route: List<Pair<Double, Double>>,
        destLat: Double? = null,
        destLon: Double? = null,
        recenter: Boolean = false,
        alternatives: List<List<Pair<Double, Double>>> = emptyList()
    ) {
        this.userLat = userLat
        this.userLon = userLon
        this.routePoints = route
        this.altRoutes = alternatives
        this.destLat = destLat
        this.destLon = destLon
        if (destLat != null) {
            pickedLat = null
            pickedLon = null
        }
        if (recenter || followUser) {
            this.viewLat = userLat
            this.viewLon = userLon
            if (recenter) followUser = true
        }
        invalidate()
    }

    fun recenterOnUser() {
        followUser = true
        viewLat = userLat
        viewLon = userLon
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scope.cancel()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress || event.pointerCount > 1) {
            wasScaling = true
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wasScaling = false
                lastTouchX = event.x
                lastTouchY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val nextIdx = if (event.actionIndex == 0) 1 else 0
                if (nextIdx < event.pointerCount) {
                    lastTouchX = event.getX(nextIdx)
                    lastTouchY = event.getY(nextIdx)
                }
                wasScaling = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (wasScaling) {
                    wasScaling = false
                    lastTouchX = event.x
                    lastTouchY = event.y
                    return true
                }
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y
                if (dx != 0f || dy != 0f) {
                    followUser = false
                    panByPixels(-dx, -dy)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                wasScaling = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun panByPixels(dx: Float, dy: Float) {
        val baseZoom = zoom
        val renderScale = 2.0.pow(exactZoom - baseZoom)
        val (cfx, cfy) = slippyFxFy(viewLat, viewLon, baseZoom)
        val n = (1 shl baseZoom).toDouble()
        val tileSize = 256.0 * renderScale
        val newFx = (cfx + dx / tileSize).coerceIn(0.0, n - 0.0001)
        val newFy = (cfy + dy / tileSize).coerceIn(0.0, n - 0.0001)
        viewLon = newFx / n * 360.0 - 180.0
        val latRad = atan(sinh(PI * (1.0 - 2.0 * newFy / n)))
        viewLat = Math.toDegrees(latRad)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (width == 0 || height == 0) return

        val baseZoom = zoom
        val renderScale = 2.0.pow(exactZoom - baseZoom).toFloat()
        val tileSize = 256f
        val scaledTileSize = tileSize * renderScale
        val (cfx, cfy) = slippyFxFy(viewLat, viewLon, baseZoom)
        val centerPxX = (cfx * tileSize).toFloat()
        val centerPxY = (cfy * tileSize).toFloat()
        // Đặt tâm hơi lệch lên trên một chút để tránh bị bottom sheet che
        val screenCenterX = width / 2f
        val screenCenterY = height * 0.42f

        val offsetX = screenCenterX - centerPxX * renderScale
        val offsetY = screenCenterY - centerPxY * renderScale

        val maxTile = (1 shl baseZoom) - 1
        val minTx = floor((-offsetX) / scaledTileSize).toInt().coerceIn(0, maxTile)
        val maxTx = ceil((width - offsetX) / scaledTileSize).toInt().coerceIn(0, maxTile)
        val minTy = floor((-offsetY) / scaledTileSize).toInt().coerceIn(0, maxTile)
        val maxTy = ceil((height - offsetY) / scaledTileSize).toInt().coerceIn(0, maxTile)

        canvas.save()
        canvas.translate(screenCenterX, screenCenterY)
        canvas.scale(renderScale, renderScale)
        canvas.translate(-centerPxX, -centerPxY)

        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                val key = "$baseZoom/$tx/$ty"
                val left = tx * tileSize
                val top = ty * tileSize
                val bmp = OsmTileFetcher.getCachedTile(baseZoom, tx, ty)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, left, top, tilePaint)
                } else {
                    drawParentFallbackTile(canvas, baseZoom, tx, ty, left, top, tileSize)
                    requestTile(baseZoom, tx, ty, key)
                }
            }
        }
        canvas.restore()

        val worldOffsetX = screenCenterX - centerPxX * renderScale
        val worldOffsetY = screenCenterY - centerPxY * renderScale

        // Vẽ các tuyến đường thay thế (nếu có) bên dưới
        for (alt in altRoutes) {
            if (alt.size >= 2) {
                val p = Path()
                alt.forEachIndexed { i, (lat, lon) ->
                    val (fx, fy) = slippyFxFy(lat, lon, baseZoom)
                    val sx = worldOffsetX + (fx * scaledTileSize).toFloat()
                    val sy = worldOffsetY + (fy * scaledTileSize).toFloat()
                    if (i == 0) p.moveTo(sx, sy) else p.lineTo(sx, sy)
                }
                canvas.drawPath(p, altRouteBorderPaint)
                canvas.drawPath(p, altRoutePaint)
            }
        }

        // Vẽ tuyến đường chính màu xanh dương nổi bật (viền đậm + lõi sáng)
        if (routePoints.size >= 2) {
            val path = Path()
            routePoints.forEachIndexed { i, (lat, lon) ->
                val (fx, fy) = slippyFxFy(lat, lon, baseZoom)
                val sx = worldOffsetX + (fx * scaledTileSize).toFloat()
                val sy = worldOffsetY + (fy * scaledTileSize).toFloat()
                if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
            }
            canvas.drawPath(path, routeGlowPaint)
            canvas.drawPath(path, routePaint)
        }

        // Vẽ vị trí GPS người dùng
        val (ufx, ufy) = slippyFxFy(userLat, userLon, baseZoom)
        val ux = worldOffsetX + (ufx * scaledTileSize).toFloat()
        val uy = worldOffsetY + (ufy * scaledTileSize).toFloat()
        canvas.drawCircle(ux, uy, 22f, userHaloPaint)
        canvas.drawCircle(ux, uy, 11f, userBorderPaint)
        canvas.drawCircle(ux, uy, 7.5f, userDotPaint)

        // Vẽ ghim điểm đến
        val dLat = destLat
        val dLon = destLon
        if (dLat != null && dLon != null) {
            val (dfx, dfy) = slippyFxFy(dLat, dLon, baseZoom)
            val dx = worldOffsetX + (dfx * scaledTileSize).toFloat()
            val dy = worldOffsetY + (dfy * scaledTileSize).toFloat()
            canvas.drawCircle(dx, dy - 18f, 15f, pinOuterPaint)
            val tri = Path().apply {
                moveTo(dx - 11f, dy - 12f)
                lineTo(dx + 11f, dy - 12f)
                lineTo(dx, dy)
                close()
            }
            canvas.drawPath(tri, pinOuterPaint)
            canvas.drawCircle(dx, dy - 18f, 6f, pinInnerPaint)
        }

        // Ghim đỏ tạm cho điểm vừa chọn tay
        val pLat = pickedLat
        val pLon = pickedLon
        if (pLat != null && pLon != null) {
            val (pfx, pfy) = slippyFxFy(pLat, pLon, baseZoom)
            val px = worldOffsetX + (pfx * scaledTileSize).toFloat()
            val py = worldOffsetY + (pfy * scaledTileSize).toFloat()
            canvas.drawCircle(px, py - 18f, 15f, pickedPaint)
            val tri = Path().apply {
                moveTo(px - 11f, py - 12f)
                lineTo(px + 11f, py - 12f)
                lineTo(px, py)
                close()
            }
            canvas.drawPath(tri, pickedPaint)
            canvas.drawCircle(px, py - 18f, 6f, pinInnerPaint)
        }

        // Ghi nguồn bản đồ theo yêu cầu của Google Maps Platform (phần trên bottom sheet)
        val pad = 8f * resources.displayMetrics.density
        val ay = height * 0.80f
        canvas.drawText("Google", pad, ay, attributionHaloPaint)
        canvas.drawText("Google", pad, ay, attributionPaint)
    }

    private fun drawParentFallbackTile(
        canvas: Canvas,
        z: Int,
        tx: Int,
        ty: Int,
        left: Float,
        top: Float,
        tileSize: Float
    ) {
        // Tìm tile cha ở mức zoom thấp hơn (tối đa 2 bậc) để hiển thị ngay khi đang zoom/pan
        for (dz in 1..2) {
            val pz = z - dz
            if (pz < OsmTileFetcher.MIN_ZOOM) break
            val scale = 1 shl dz
            val ptx = tx shr dz
            val pty = ty shr dz
            val parentBmp = OsmTileFetcher.getCachedTile(pz, ptx, pty) ?: continue
            val subSize = parentBmp.width / scale
            val sx = (tx and (scale - 1)) * subSize
            val sy = (ty and (scale - 1)) * subSize
            srcRect.set(sx, sy, sx + subSize, sy + subSize)
            dstRect.set(left, top, left + tileSize, top + tileSize)
            canvas.drawBitmap(parentBmp, srcRect, dstRect, tilePaint)
            return
        }
    }

    private fun requestTile(z: Int, tx: Int, ty: Int, key: String) {
        val lastFail = failedAt[key]
        if (lastFail != null && System.currentTimeMillis() - lastFail < 15_000L) return
        if (!inFlight.add(key)) return
        scope.launch {
            val bmp = OsmTileFetcher.getTileBitmap(z, tx, ty)
            inFlight.remove(key)
            if (bmp != null) {
                failedAt.remove(key)
                postInvalidateOnAnimation()
            } else {
                failedAt[key] = System.currentTimeMillis()
            }
        }
    }
}
