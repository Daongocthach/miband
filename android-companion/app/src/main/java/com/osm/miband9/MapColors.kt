package com.osm.miband9

/**
 * Chuyển ảnh bản đồ OSM (đã ghép tile + vẽ tuyến đi) thành ảnh 4 màu:
 *  0 nền (xanh đen), 1 đường (trắng), 2 nước (xanh đậm), 3 tuyến đi + mũi tên (xanh da trời).
 * Rồi vẽ mũi tên vị trí trực tiếp lên ảnh 4 màu và nén PNG 2-bit.
 *
 * Thuần Kotlin (làm việc trên mảng màu ARGB) để test được không cần Android.
 */
object MapColors {

    const val BG = 0
    const val ROAD = 1
    const val WATER = 2
    const val ROUTE = 3

    /**
     * Nền tối, tương phản cao để nhìn rõ trên màn hình vòng
     * (bộ màu sáng cũ: nền xám nhạt + đường trắng gần như trùng màu trên vòng).
     */
    val PALETTE = intArrayOf(0x0F172A, 0xF1F5F9, 0x1E4E8C, 0x38BDF8)

    /** Màu "đánh dấu" khi vẽ tuyến đi lên ảnh màu, để phân loại chính xác. */
    const val ROUTE_MARK = 0xFF0000FF.toInt()

    fun classOf(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        // Tuyến đi (xanh thuần do mình vẽ)
        if (b > 200 && r < 80 && g < 80) return ROUTE
        // Đường nhỏ OSM màu trắng
        if (r >= 248 && g >= 248 && b >= 248) return ROAD
        // Đường lớn OSM: vàng, cam, hồng cam, hồng
        if (r >= 225 && g >= 140 && r - b >= 52) return ROAD
        // Nước OSM (#AAD3DF): xanh dương/lục trội hơn đỏ rõ rệt
        if (b >= 180 && b - r >= 35 && g - r >= 20) return WATER
        return BG
    }

    fun classify(pixels: IntArray): IntArray = IntArray(pixels.size) { classOf(pixels[it]) }

    /**
     * Lọc nhiễu: điểm nào gần như không có hàng xóm cùng màu thì lấy màu đa số xung quanh
     * (bỏ chấm lẻ, lấp lỗ chữ tên đường). Ảnh sạch hơn => PNG nhỏ hơn, dễ nhìn hơn.
     */
    fun denoise(idx: IntArray, w: Int, h: Int): IntArray {
        val out = idx.copyOf()
        val count = IntArray(4)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            count.fill(0)
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                count[idx[(y + dy) * w + x + dx]]++
            }
            val i = y * w + x
            var best = 0
            for (c in 1..3) if (count[c] > count[best]) best = c
            if (count[idx[i]] <= 2 || (best != idx[i] && count[best] >= 6)) out[i] = best
        }
        return out
    }

    /** Mũi tên vị trí: vòng xanh, lõi trắng, mũi tên xanh chỉ lên trên. */
    fun drawArrow(idx: IntArray, w: Int, h: Int, cx: Int, cy: Int, r: Int = 15) {
        for (y in cy - r..cy + r) for (x in cx - r..cx + r) {
            if (x !in 0 until w || y !in 0 until h) continue
            val d2 = (x - cx) * (x - cx) + (y - cy) * (y - cy)
            if (d2 <= r * r) idx[y * w + x] = if (d2 <= (r - 3) * (r - 3)) ROAD else ROUTE
        }
        for (y in cy - 9..cy + 8) {
            val half = ((y - (cy - 9)) / 17.0 * 8.0).toInt()
            for (x in cx - half..cx + half) {
                if (x !in 0 until w || y !in 0 until h) continue
                if (y > cy + 3 && kotlin.math.abs(x - cx) < (y - (cy + 3)) * 1.6) continue
                idx[y * w + x] = ROUTE
            }
        }
    }

    fun toArgb(idx: IntArray): IntArray = IntArray(idx.size) { 0xFF000000.toInt() or PALETTE[idx[it]] }

    /** Ảnh màu ARGB -> PNG 4 màu (2-bit) kèm mũi tên tại (cx, cy). Trả về (png, chỉ số màu). */
    fun encode(pixels: IntArray, w: Int, h: Int, cx: Int, cy: Int): Pair<ByteArray, IntArray> {
        val idx = denoise(denoise(classify(pixels), w, h), w, h)
        drawArrow(idx, w, h, cx, cy)
        // 4-bit: Band 9 không vẽ được PNG bảng màu 2-bit (tải xong nhưng màn hình đen); 1-bit và 4-bit thì hiện được.
        return PalettePng.encode(w, h, idx, PALETTE, minBitDepth = 4) to idx
    }
}
