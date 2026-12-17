package com.osm.miband9

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Vẽ một "bản đồ giả" màu phẳng (đường, hồ, công viên, khối nhà, tuyến đi, mũi tên)
 * để đo kích thước ảnh và thử tải truyền xuống vòng. Thuần Kotlin, không cần mạng.
 */
object TestScene {

    /**
     * [vector]: cùng cảnh đó nhưng dạng lệnh vẽ để vòng tự vẽ bằng canvas (định dạng "vec"):
     *  u8 ver=1, i16 w, i16 h, u8 số màu, màu RGB x3, u8 màu nền, rồi các lệnh:
     *   1 rect   : u8 màu, i16 x, y, w, h
     *   2 line   : u8 màu, u8 độ rộng, u8 n, n x (i16 x, i16 y)
     *   3 polygon: u8 màu, u8 n, n x (i16 x, i16 y)
     *   4 disc   : u8 màu, i16 cx, cy, u8 r
     *  (i16 = little-endian có dấu)
     */
    data class Scene(
        val width: Int,
        val height: Int,
        val indices: IntArray,
        val palette: IntArray,
        val vector: ByteArray = ByteArray(0)
    ) {
        fun toArgb(): IntArray = IntArray(indices.size) { 0xFF000000.toInt() or palette[indices[it]] }
    }

    // Chỉ số màu dùng chung; mỗi bảng màu ánh xạ về số màu thực có
    private const val BG = 0
    private const val ROAD = 1
    private const val WATER = 2
    private const val ROUTE = 3
    private const val PARK = 4
    private const val BUILDING = 5
    private const val MAJOR = 6
    private const val EDGE = 7
    private const val ROUTE_EDGE = 8
    private const val WHITE = 9

    /** colors = 2, 4 hoặc 16 (16 thực tế dùng 10 màu, vẫn là PNG 4-bit). */
    fun render(width: Int, height: Int, colors: Int, seed: Int = 7): Scene {
        val palette: IntArray
        val map: IntArray // chỉ số logic -> chỉ số trong bảng màu
        when (colors) {
            2 -> {
                palette = intArrayOf(0x2B2F36, 0xFFFFFF)
                map = intArrayOf(0, 1, 0, 1, 0, 0, 1, 0, 1, 1)
            }
            4 -> {
                palette = intArrayOf(0xD9DCE1, 0xFFFFFF, 0x9CC8F5, 0x2563EB)
                map = intArrayOf(0, 1, 2, 3, 0, 0, 1, 0, 3, 1)
            }
            else -> {
                palette = intArrayOf(
                    0xE8E6E1, 0xFFFFFF, 0x9CC8F5, 0x2563EB, 0xC5E8C0,
                    0xD3D0CB, 0xFCE7A8, 0xC4C4C4, 0x1E3A8A, 0xFFFFFF
                )
                map = IntArray(10) { it }
            }
        }
        val rich = colors >= 16
        val px = IntArray(width * height) { map[BG] }
        val rnd = Random(seed)
        val vec = java.io.ByteArrayOutputStream()
        fun u8(v: Int) = vec.write(v and 0xFF)
        fun i16(v: Int) { vec.write(v and 0xFF); vec.write((v shr 8) and 0xFF) }
        u8(1); i16(width); i16(height); u8(palette.size)
        for (c in palette) { u8(c shr 16); u8(c shr 8); u8(c) }
        u8(map[BG])

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, c: Int) {
            val v = map[c]
            val cx0 = maxOf(0, x0); val cy0 = maxOf(0, y0)
            val cx1 = minOf(width, x1); val cy1 = minOf(height, y1)
            if (cx1 > cx0 && cy1 > cy0) { u8(1); u8(v); i16(cx0); i16(cy0); i16(cx1 - cx0); i16(cy1 - cy0) }
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) px[y * width + x] = v
            }
        }

        fun discPx(cx: Double, cy: Double, r: Double, c: Int) {
            val v = map[c]
            val ri = r.toInt() + 1
            for (y in (cy.toInt() - ri)..(cy.toInt() + ri)) {
                if (y < 0 || y >= height) continue
                for (x in (cx.toInt() - ri)..(cx.toInt() + ri)) {
                    if (x < 0 || x >= width) continue
                    if (hypot(x - cx, y - cy) <= r) px[y * width + x] = v
                }
            }
        }

        fun disc(cx: Double, cy: Double, r: Double, c: Int) {
            u8(4); u8(map[c]); i16(cx.toInt()); i16(cy.toInt()); u8(r.toInt())
            discPx(cx, cy, r, c)
        }

        fun line(x0: Double, y0: Double, x1: Double, y1: Double, w: Double, c: Int) {
            u8(2); u8(map[c]); u8(w.toInt()); u8(2)
            i16(x0.toInt()); i16(y0.toInt()); i16(x1.toInt()); i16(y1.toInt())
            val len = hypot(x1 - x0, y1 - y0)
            val steps = maxOf(1, (len / 1.0).toInt())
            for (i in 0..steps) {
                val t = i.toDouble() / steps
                discPx(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, w / 2, c)
            }
        }

        fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double, c: Int) {
            val v = map[c]
            u8(3); u8(v); u8(32)
            for (k in 0 until 32) {
                val a = k * Math.PI * 2 / 32
                i16((cx + rx * Math.cos(a)).toInt()); i16((cy + ry * Math.sin(a)).toInt())
            }
            for (y in 0 until height) for (x in 0 until width) {
                val dx = (x - cx) / rx
                val dy = (y - cy) / ry
                if (dx * dx + dy * dy <= 1.0) px[y * width + x] = v
            }
        }

        // Lưới đường
        val vRoads = mutableListOf<Pair<Int, Int>>() // (x, độ rộng)
        var x = rnd.nextInt(10, 30)
        while (x < width) {
            vRoads += x to (if (rnd.nextInt(4) == 0) 10 else rnd.nextInt(4, 7))
            x += rnd.nextInt(34, 64)
        }
        val hRoads = mutableListOf<Pair<Int, Int>>()
        var y = rnd.nextInt(10, 30)
        while (y < height) {
            hRoads += y to (if (rnd.nextInt(4) == 0) 10 else rnd.nextInt(4, 7))
            y += rnd.nextInt(34, 70)
        }

        // Công viên + khối nhà trong từng ô phố
        if (rich) {
            val xs = listOf(0) + vRoads.map { it.first } + listOf(width)
            val ys = listOf(0) + hRoads.map { it.first } + listOf(height)
            for (i in 0 until xs.size - 1) for (j in 0 until ys.size - 1) {
                val bx0 = xs[i] + 6
                val bx1 = xs[i + 1] - 6
                val by0 = ys[j] + 6
                val by1 = ys[j + 1] - 6
                if (bx1 - bx0 < 8 || by1 - by0 < 8) continue
                if (rnd.nextInt(6) == 0) {
                    fillRect(bx0, by0, bx1, by1, PARK)
                } else {
                    var yy = by0
                    while (yy < by1 - 4) {
                        val hh = rnd.nextInt(6, 14)
                        var xx = bx0
                        while (xx < bx1 - 4) {
                            val ww = rnd.nextInt(6, 16)
                            fillRect(xx, yy, minOf(xx + ww, bx1), minOf(yy + hh, by1), BUILDING)
                            xx += ww + 2
                        }
                        yy += hh + 2
                    }
                }
            }
        }

        // Hồ nước
        ellipse(width * 0.78, height * 0.42, width * 0.22, height * 0.12, WATER)

        // Vẽ đường (đường lớn có viền ở bản 16 màu)
        for ((rx, w) in vRoads) {
            val major = w >= 10
            if (rich) fillRect(rx - w / 2 - 1, 0, rx + w / 2 + 1, height, EDGE)
            fillRect(rx - w / 2, 0, rx + w / 2, height, if (major) MAJOR else ROAD)
        }
        for ((ry, w) in hRoads) {
            val major = w >= 10
            if (rich) fillRect(0, ry - w / 2 - 1, width, ry + w / 2 + 1, EDGE)
            fillRect(0, ry - w / 2, width, ry + w / 2, if (major) MAJOR else ROAD)
        }
        // Một đường chéo
        line(0.0, height * 0.85, width.toDouble(), height * 0.55, 5.0, ROAD)

        // Tuyến đi: từ vị trí người dùng đi lên theo đường dọc gần tâm rồi rẽ trái
        val anchorX = width / 2.0
        val anchorY = height * 0.62
        val roadX = vRoads.minByOrNull { abs(it.first - anchorX) }?.first?.toDouble() ?: anchorX
        val turnY = hRoads.filter { it.first < anchorY - 40 }.maxByOrNull { it.first }?.first?.toDouble()
            ?: (anchorY - 80)
        val pts = listOf(roadX to height.toDouble(), roadX to turnY, 0.0 to turnY)
        for (k in 0 until pts.size - 1) {
            val (ax, ay) = pts[k]
            val (bx, by) = pts[k + 1]
            if (rich) line(ax, ay, bx, by, 9.0, ROUTE_EDGE)
            line(ax, ay, bx, by, 6.0, ROUTE)
        }

        // Mũi tên vị trí
        disc(roadX, anchorY, 10.0, WHITE)
        u8(3); u8(map[ROUTE]); u8(3)
        i16(roadX.toInt()); i16((anchorY - 7).toInt())
        i16((roadX + 6.3).toInt()); i16((anchorY + 7).toInt())
        i16((roadX - 6.3).toInt()); i16((anchorY + 7).toInt())
        for (yy in -7..7) {
            val half = (yy + 7) * 0.45
            for (xx in -half.toInt()..half.toInt()) {
                val ix = (roadX + xx).toInt()
                val iy = (anchorY + yy).toInt()
                if (ix in 0 until width && iy in 0 until height) px[iy * width + ix] = map[ROUTE]
            }
        }

        return Scene(width, height, px, palette, vec.toByteArray())
    }
}
