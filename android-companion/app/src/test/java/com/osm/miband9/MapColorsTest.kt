package com.osm.miband9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MapColorsTest {

    @Test
    fun classifiesOsmColors() {
        assertEquals(MapColors.ROAD, MapColors.classOf(0xFFFFFFFF.toInt()))   // đường trắng
        assertEquals(MapColors.ROAD, MapColors.classOf(0xFFFCD6A4.toInt()))   // đường chính (cam)
        assertEquals(MapColors.ROAD, MapColors.classOf(0xFFF7FABF.toInt()))   // đường cấp 2 (vàng)
        assertEquals(MapColors.ROAD, MapColors.classOf(0xFFE892A2.toInt()))   // cao tốc (hồng)
        assertEquals(MapColors.ROUTE, MapColors.classOf(MapColors.ROUTE_MARK))
        assertEquals(MapColors.WATER, MapColors.classOf(0xFFAAD3DF.toInt()))  // nước
        assertEquals(MapColors.BG, MapColors.classOf(0xFFF2EFE9.toInt()))     // nền đất
        assertEquals(MapColors.BG, MapColors.classOf(0xFFD9D0C9.toInt()))     // nhà
        assertEquals(MapColors.BG, MapColors.classOf(0xFFC8FACC.toInt()))     // công viên
    }

    /** Chạy với ảnh OSM thật nếu có (do script ngoài tạo ra), in dung lượng PNG 4 màu. */
    @Test
    fun encodesRealOsmComposite() {
        val src = File("build/test-osm/composite.rgb")
        if (!src.exists()) return
        val w = 192
        val h = 490
        val raw = src.readBytes()
        assertEquals(w * h * 3, raw.size)
        val px = IntArray(w * h) {
            0xFF000000.toInt() or ((raw[it * 3].toInt() and 0xFF) shl 16) or
                ((raw[it * 3 + 1].toInt() and 0xFF) shl 8) or (raw[it * 3 + 2].toInt() and 0xFF)
        }
        val (png, _) = MapColors.encode(px, w, h, 96, (h * 0.66f).toInt())
        File(src.parentFile, "map_4color.png").writeBytes(png)
        println("SIZE | OSM 4 màu 192x490 | ${png.size} bytes")
        assertTrue(png.size < 10_000)
    }
}
