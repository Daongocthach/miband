package com.osm.miband9

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs

/**
 * Bộ mã hóa PNG có bảng màu (color type 3), 1/2/4/8 bit mỗi điểm ảnh.
 * Android Bitmap.compress() chỉ xuất PNG 32-bit nên ảnh màu phẳng vẫn to;
 * PNG bảng màu + deflate mức 9 cho ảnh "bản đồ ít màu" nhỏ hơn nhiều.
 *
 * Thuần Kotlin/JVM (không dùng API Android) để chạy được trong unit test.
 */
object PalettePng {

    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    fun bitDepthFor(colorCount: Int): Int = when {
        colorCount <= 2 -> 1
        colorCount <= 4 -> 2
        colorCount <= 16 -> 4
        else -> 8
    }

    /**
     * @param indices chỉ số bảng màu của từng điểm ảnh (width*height phần tử, theo hàng)
     * @param palette màu RGB (0xRRGGBB), tối đa 256 màu
     */
    fun encode(width: Int, height: Int, indices: IntArray, palette: IntArray, minBitDepth: Int = 1): ByteArray {
        require(indices.size == width * height) { "Sai kích thước indices" }
        require(palette.size in 1..256) { "Bảng màu phải có 1..256 màu" }
        val bitDepth = maxOf(bitDepthFor(palette.size), minBitDepth)
        val rows = packRows(width, height, indices, bitDepth)

        // Nén tối thiểu: thử mọi kiểu lọc dòng (cố định 0..4 + tự chọn) x mọi chiến lược deflate,
        // giữ bản nhỏ nhất. Ảnh nhỏ nên thử hết vẫn chỉ mất vài chục ms.
        val filtered = (0..4).map { filterRows(rows, fixedType = it) } + listOf(filterRows(rows, fixedType = null))
        val strategies = intArrayOf(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY)
        var idat: ByteArray? = null
        for (data in filtered) for (st in strategies) {
            val z = deflate(data, st)
            if (idat == null || z.size < idat.size) idat = z
        }
        val idatBytes = idat!!

        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        val ihdr = ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply {
                writeInt(width)
                writeInt(height)
                writeByte(bitDepth)
                writeByte(3) // color type: indexed
                writeByte(0) // compression
                writeByte(0) // filter
                writeByte(0) // interlace
            }
        }.toByteArray()
        writeChunk(out, "IHDR", ihdr)
        val plte = ByteArray(palette.size * 3)
        palette.forEachIndexed { i, c ->
            plte[i * 3] = (c shr 16 and 0xFF).toByte()
            plte[i * 3 + 1] = (c shr 8 and 0xFF).toByte()
            plte[i * 3 + 2] = (c and 0xFF).toByte()
        }
        writeChunk(out, "PLTE", plte)
        writeChunk(out, "IDAT", idatBytes)
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun packRows(width: Int, height: Int, indices: IntArray, bitDepth: Int): Array<ByteArray> {
        val rowBytes = (width * bitDepth + 7) / 8
        val perByte = 8 / bitDepth
        return Array(height) { y ->
            val row = ByteArray(rowBytes)
            for (x in 0 until width) {
                val v = indices[y * width + x]
                if (bitDepth == 8) {
                    row[x] = v.toByte()
                } else {
                    val byteIdx = x / perByte
                    val shift = 8 - bitDepth * (x % perByte + 1)
                    row[byteIdx] = (row[byteIdx].toInt() or (v shl shift)).toByte()
                }
            }
            row
        }
    }

    /** Bộ lọc PNG theo byte (bpp = 1 với ảnh bảng màu). */
    /** fixedType = 0..4: mọi dòng dùng cùng bộ lọc; null: mỗi dòng tự chọn bộ lọc tốt nhất. */
    private fun filterRows(rows: Array<ByteArray>, fixedType: Int?): ByteArray {
        val out = ByteArrayOutputStream()
        var prev = ByteArray(if (rows.isEmpty()) 0 else rows[0].size)
        for (row in rows) {
            if (fixedType != null) {
                out.write(fixedType)
                out.write(applyFilter(fixedType, row, prev))
            } else {
                var bestType = 0
                var bestBytes = row
                var bestScore = Long.MAX_VALUE
                for (type in 0..4) {
                    val f = applyFilter(type, row, prev)
                    var score = 0L
                    for (b in f) score += abs(b.toInt())
                    if (score < bestScore) {
                        bestScore = score
                        bestType = type
                        bestBytes = f
                    }
                }
                out.write(bestType)
                out.write(bestBytes)
            }
            prev = row
        }
        return out.toByteArray()
    }

    private fun applyFilter(type: Int, row: ByteArray, prev: ByteArray): ByteArray {
        val out = ByteArray(row.size)
        for (i in row.indices) {
            val x = row[i].toInt() and 0xFF
            val a = if (i > 0) row[i - 1].toInt() and 0xFF else 0
            val b = prev[i].toInt() and 0xFF
            val c = if (i > 0) prev[i - 1].toInt() and 0xFF else 0
            val pred = when (type) {
                0 -> 0
                1 -> a
                2 -> b
                3 -> (a + b) / 2
                else -> paeth(a, b, c)
            }
            out[i] = (x - pred).toByte()
        }
        return out
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun deflate(data: ByteArray, strategy: Int): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        d.setStrategy(strategy)
        d.setInput(data)
        d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!d.finished()) {
            val n = d.deflate(buf)
            out.write(buf, 0, n)
        }
        d.end()
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val dos = DataOutputStream(out)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        dos.writeInt(crc.value.toInt())
    }
}
