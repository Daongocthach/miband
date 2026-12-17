package com.osm.miband9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PalettePngTest {

    @Test
    fun palettePngHasValidStructureAndReportsSizes() {
        val outDir = File("build/test-pngs").apply { mkdirs() }
        val cases = listOf(
            Triple(192, 256, 2), Triple(192, 256, 4), Triple(192, 320, 4),
            Triple(192, 256, 16), Triple(384, 384, 4), Triple(384, 384, 16)
        )
        for ((w, h, c) in cases) {
            val scene = TestScene.render(w, h, c)
            val png = PalettePng.encode(w, h, scene.indices, scene.palette)
            // Chữ ký PNG + IHDR đúng kích thước
            assertEquals(0x89.toByte(), png[0])
            assertEquals('P'.code.toByte(), png[1])
            val wRead = java.nio.ByteBuffer.wrap(png, 16, 4).int
            val hRead = java.nio.ByteBuffer.wrap(png, 20, 4).int
            assertEquals(w, wRead)
            assertEquals(h, hRead)
            assertEquals(PalettePng.bitDepthFor(scene.palette.size), png[24].toInt())
            assertTrue(png.size < 20_000)
            File(outDir, "scene_${w}x${h}_${c}c.png").writeBytes(png)
            // Lưu thêm bản ARGB thô để so màu từng điểm ảnh
            val raw = java.nio.ByteBuffer.allocate(w * h * 3)
            for (p in scene.toArgb()) {
                raw.put((p shr 16).toByte()); raw.put((p shr 8).toByte()); raw.put(p.toByte())
            }
            File(outDir, "scene_${w}x${h}_${c}c.rgb").writeBytes(raw.array())
            File(outDir, "scene_${w}x${h}_${c}c.vec").writeBytes(scene.vector)
            println("SIZE | PNG $c màu ${w}x$h | ${png.size} bytes | vec ${scene.vector.size} bytes")
        }
    }
}
