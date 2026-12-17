package com.osm.miband9

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Giao thức Xiaomi Mi Band 9 (Vela v5):
 * framing `0xA5 0xA5`, CRC16-ARC, Protobuf wire codec, HKDF/HMAC/AES-CCM/AES-CTR,
 * và các lệnh RPK Interconnect (`type = 20`).
 */
object VelaProtocol {

    val MAGIC = byteArrayOf(0xA5.toByte(), 0xA5.toByte())

    // Khung SessionConfig chuẩn gửi ngay khi mở kết nối SPP
    val SESSION_CONFIG_FRAME = hexToBytes(
        "a5a5020016001d4d0101030001000002020000fc03020020000402001027"
    )

    object PktType {
        const val ACK = 1
        const val SESSION_CONFIG = 2
        const val DATA = 3
    }

    object Channel {
        const val PB = 1
        const val MASS = 2
    }

    object OpCode {
        const val PLAIN = 1
        const val ENCRYPTED = 2
    }

    object RpkSubtype {
        const val LIST = 0
        const val INSTALL = 1
        const val UNINSTALL = 3
        const val LAUNCH = 4
        const val LAUNCHED = 6
        const val SESSION_END = 7
        const val MESSAGE = 8
        /** Vòng -> điện thoại: tin nhắn từ interconnect.send() trên vòng */
        const val MESSAGE_FROM_WATCH = 9
        /** 7 = trạng thái app bên điện thoại (1 đã kết nối, 2 ngắt, 3 chưa cài) – trả lời cho 20/6 */
        const val APP_STATUS = 7
    }

    data class Frame(
        val pktType: Int,
        val seq: Int,
        val body: ByteArray
    ) {
        fun dataParts(): Triple<Int, Int, ByteArray>? {
            if (pktType != PktType.DATA || body.size < 2) return null
            val channel = body[0].toInt() and 0xFF
            val opcode = body[1].toInt() and 0xFF
            val payload = body.copyOfRange(2, body.size)
            return Triple(channel, opcode, payload)
        }
    }

    data class SessionKeys(
        val decKey: ByteArray,
        val encKey: ByteArray,
        val decNonce: ByteArray,
        val encNonce: ByteArray
    )

    // -----------------------------------------------------------------------
    // Framing & CRC16-ARC
    // -----------------------------------------------------------------------

    fun crc16Arc(data: ByteArray): Int {
        var crc = 0x0000
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else (crc ushr 1)
            }
        }
        return crc and 0xFFFF
    }

    fun encodeFrame(pktType: Int, seq: Int, body: ByteArray): ByteArray {
        val out = ByteArray(8 + body.size)
        out[0] = MAGIC[0]
        out[1] = MAGIC[1]
        out[2] = (pktType and 0x0F).toByte()
        out[3] = (seq and 0xFF).toByte()
        val len = body.size
        val crc = crc16Arc(body)
        out[4] = (len and 0xFF).toByte()
        out[5] = ((len ushr 8) and 0xFF).toByte()
        out[6] = (crc and 0xFF).toByte()
        out[7] = ((crc ushr 8) and 0xFF).toByte()
        System.arraycopy(body, 0, out, 8, body.size)
        return out
    }

    fun encodeAck(seq: Int): ByteArray = encodeFrame(PktType.ACK, seq, ByteArray(0))

    fun encodeDataFrame(seq: Int, channel: Int, opcode: Int, payload: ByteArray): ByteArray {
        val body = ByteArray(2 + payload.size)
        body[0] = (channel and 0xFF).toByte()
        body[1] = (opcode and 0xFF).toByte()
        System.arraycopy(payload, 0, body, 2, payload.size)
        return encodeFrame(PktType.DATA, seq, body)
    }

    fun parseFrames(buf: ByteArray): Pair<List<Frame>, ByteArray> {
        val frames = mutableListOf<Frame>()
        var idx = 0
        val n = buf.size
        while (idx < n) {
            val pos = findMagic(buf, idx)
            if (pos < 0) {
                val rem = if (n > 0 && buf[n - 1] == MAGIC[0]) byteArrayOf(MAGIC[0]) else ByteArray(0)
                return frames to rem
            }
            idx = pos
            if (n - idx < 8) {
                return frames to buf.copyOfRange(idx, n)
            }
            val pktType = buf[idx + 2].toInt() and 0x0F
            val seq = buf[idx + 3].toInt() and 0xFF
            val length = (buf[idx + 4].toInt() and 0xFF) or ((buf[idx + 5].toInt() and 0xFF) shl 8)
            val crcGiven = (buf[idx + 6].toInt() and 0xFF) or ((buf[idx + 7].toInt() and 0xFF) shl 8)
            if (n - idx < 8 + length) {
                return frames to buf.copyOfRange(idx, n)
            }
            val body = buf.copyOfRange(idx + 8, idx + 8 + length)
            if (crc16Arc(body) != crcGiven) {
                idx += 1
                continue
            }
            frames.add(Frame(pktType, seq, body))
            idx += 8 + length
        }
        return frames to ByteArray(0)
    }

    private fun findMagic(buf: ByteArray, start: Int): Int {
        for (i in start until buf.size - 1) {
            if (buf[i] == MAGIC[0] && buf[i + 1] == MAGIC[1]) return i
        }
        return -1
    }

    // -----------------------------------------------------------------------
    // Minimal Protobuf wire encoder / decoder
    // -----------------------------------------------------------------------

    fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return out.toByteArray()
            }
        }
    }

    fun pbUint(field: Int, value: Long): ByteArray =
        concat(varint(((field shl 3) or 0).toLong()), varint(value))

    fun pbBytes(field: Int, value: ByteArray): ByteArray =
        concat(varint(((field shl 3) or 2).toLong()), varint(value.size.toLong()), value)

    fun pbStr(field: Int, value: String): ByteArray =
        pbBytes(field, value.toByteArray(StandardCharsets.UTF_8))

    fun pbFloat(field: Int, value: Float): ByteArray {
        val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()
        return concat(varint(((field shl 3) or 5).toLong()), bytes)
    }

    sealed class PbValue {
        data class Varint(val value: Long) : PbValue()
        data class Bytes(val value: ByteArray) : PbValue()
    }

    fun parsePb(data: ByteArray): Map<Int, List<PbValue>> {
        val out = linkedMapOf<Int, MutableList<PbValue>>()
        var i = 0
        val n = data.size
        while (i < n) {
            var key = 0L
            var shift = 0
            while (i < n) {
                val b = data[i++].toInt() and 0xFF
                key = key or ((b and 0x7F).toLong() shl shift)
                shift += 7
                if ((b and 0x80) == 0) break
            }
            val field = (key ushr 3).toInt()
            val wire = (key and 7L).toInt()
            when (wire) {
                0 -> {
                    var v = 0L
                    var s = 0
                    while (i < n) {
                        val b = data[i++].toInt() and 0xFF
                        v = v or ((b and 0x7F).toLong() shl s)
                        s += 7
                        if ((b and 0x80) == 0) break
                    }
                    out.getOrPut(field) { mutableListOf() }.add(PbValue.Varint(v))
                }
                1 -> {
                    if (i + 8 > n) break
                    out.getOrPut(field) { mutableListOf() }
                        .add(PbValue.Bytes(data.copyOfRange(i, i + 8)))
                    i += 8
                }
                2 -> {
                    var ln = 0
                    var s = 0
                    while (i < n) {
                        val b = data[i++].toInt() and 0xFF
                        ln = ln or ((b and 0x7F) shl s)
                        s += 7
                        if ((b and 0x80) == 0) break
                    }
                    if (ln < 0 || i + ln > n) break
                    out.getOrPut(field) { mutableListOf() }
                        .add(PbValue.Bytes(data.copyOfRange(i, i + ln)))
                    i += ln
                }
                5 -> {
                    if (i + 4 > n) break
                    out.getOrPut(field) { mutableListOf() }
                        .add(PbValue.Bytes(data.copyOfRange(i, i + 4)))
                    i += 4
                }
                else -> break
            }
        }
        return out
    }

    fun Map<Int, List<PbValue>>.firstUint(field: Int): Long? =
        (this[field]?.firstOrNull() as? PbValue.Varint)?.value

    fun Map<Int, List<PbValue>>.firstBytes(field: Int): ByteArray? =
        (this[field]?.firstOrNull() as? PbValue.Bytes)?.value

    // -----------------------------------------------------------------------
    // Cryptography (HKDF, HMAC-SHA256, AES-CCM-4, AES-CTR)
    // -----------------------------------------------------------------------

    fun deriveSessionKeys(authKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): SessionKeys {
        require(authKey.size == 16) { "authKey phải đúng 16 bytes (32 ký tự hex)" }
        val hmacKey = hmacSha256(concat(phoneNonce, watchNonce), authKey)
        val okm = ByteArrayOutputStream()
        var prev = ByteArray(0)
        val label = "miwear-auth".toByteArray(StandardCharsets.US_ASCII)
        for (counter in 1..3) {
            prev = hmacSha256(hmacKey, concat(prev, label, byteArrayOf(counter.toByte())))
            okm.write(prev)
        }
        val raw = okm.toByteArray()
        return SessionKeys(
            decKey = raw.copyOfRange(0, 16),
            encKey = raw.copyOfRange(16, 32),
            decNonce = raw.copyOfRange(32, 36),
            encNonce = raw.copyOfRange(36, 40)
        )
    }

    fun verifyWatchHmac(
        decKey: ByteArray,
        watchNonce: ByteArray,
        phoneNonce: ByteArray,
        watchHmac: ByteArray
    ): Boolean {
        val expected = hmacSha256(decKey, concat(watchNonce, phoneNonce))
        return expected.contentEquals(watchHmac)
    }

    fun computePhoneHmac(encKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): ByteArray =
        hmacSha256(encKey, concat(phoneNonce, watchNonce))

    /**
     * RFC 3610 AES-128-CCM (nonce = 12 bytes, tag = 4 bytes, AAD = empty)
     * dùng AES/ECB/NoPadding chuẩn của JDK/Android nên chạy ổn định trên mọi máy.
     */
    fun encryptDeviceInfo(encKey: ByteArray, encNonce: ByteArray, plaintext: ByteArray): ByteArray {
        val nonce12 = ByteArray(12)
        System.arraycopy(encNonce, 0, nonce12, 0, minOf(encNonce.size, 4))
        return aesCcmEncrypt(encKey, nonce12, plaintext, tagLen = 4)
    }

    fun aesCcmEncrypt(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray, tagLen: Int = 4): ByteArray {
        require(nonce12.size == 12)
        val q = 15 - nonce12.size // = 3
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }

        // B_0: flags = (q - 1) | (((tagLen - 2) / 2) shl 3)
        val b0 = ByteArray(16)
        b0[0] = (((q - 1) and 0x07) or (((tagLen - 2) / 2) shl 3)).toByte()
        System.arraycopy(nonce12, 0, b0, 1, 12)
        val pLen = plaintext.size
        b0[13] = ((pLen ushr 16) and 0xFF).toByte()
        b0[14] = ((pLen ushr 8) and 0xFF).toByte()
        b0[15] = (pLen and 0xFF).toByte()

        var y = ecb.doFinal(b0)
        var offset = 0
        while (offset < plaintext.size) {
            val block = ByteArray(16)
            val count = minOf(16, plaintext.size - offset)
            System.arraycopy(plaintext, offset, block, 0, count)
            for (j in 0 until 16) block[j] = (block[j].toInt() xor y[j].toInt()).toByte()
            y = ecb.doFinal(block)
            offset += 16
        }

        // CTR encryption for tag (counter 0) and payload (counter 1..)
        fun ctrBlock(counter: Int): ByteArray {
            val ctr = ByteArray(16)
            ctr[0] = (q - 1).toByte()
            System.arraycopy(nonce12, 0, ctr, 1, 12)
            ctr[13] = ((counter ushr 16) and 0xFF).toByte()
            ctr[14] = ((counter ushr 8) and 0xFF).toByte()
            ctr[15] = (counter and 0xFF).toByte()
            return ecb.doFinal(ctr)
        }

        val s0 = ctrBlock(0)
        val out = ByteArray(plaintext.size + tagLen)
        offset = 0
        var counter = 1
        while (offset < plaintext.size) {
            val s = ctrBlock(counter++)
            val count = minOf(16, plaintext.size - offset)
            for (j in 0 until count) {
                out[offset + j] = (plaintext[offset + j].toInt() xor s[j].toInt()).toByte()
            }
            offset += count
        }
        for (j in 0 until tagLen) {
            out[plaintext.size + j] = (y[j].toInt() xor s0[j].toInt()).toByte()
        }
        return out
    }

    fun aesCtrCrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        return cipher.doFinal(data)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    // -----------------------------------------------------------------------
    // Command builders (Auth + RPK Interconnect)
    // -----------------------------------------------------------------------

    fun buildAuthStep1(phoneNonce: ByteArray): ByteArray {
        val phoneNonceMsg = pbBytes(1, phoneNonce)
        val authMsg = pbBytes(30, phoneNonceMsg)
        return concat(pbUint(1, 1), pbUint(2, 26), pbBytes(3, authMsg))
    }

    fun buildAuthDeviceInfo(
        model: String = "PLZ110",
        capability: Long = 25171686L,
        region: String = "CN"
    ): ByteArray {
        return concat(
            pbUint(1, 0),
            pbFloat(2, 36.0f),
            pbStr(3, model),
            pbUint(4, capability),
            pbStr(5, region)
        )
    }

    fun buildAuthStep2(encryptedNonces: ByteArray, encryptedDeviceInfo: ByteArray): ByteArray {
        val step3 = concat(pbBytes(1, encryptedNonces), pbBytes(2, encryptedDeviceInfo))
        val authMsg = pbBytes(32, step3)
        return concat(pbUint(1, 1), pbUint(2, 27), pbBytes(3, authMsg))
    }

    fun buildRpkListCmd(): ByteArray =
        concat(pbUint(1, 20), pbUint(2, RpkSubtype.LIST.toLong()))

    fun buildRpkRef(id: String, sha: ByteArray): ByteArray =
        concat(pbStr(1, id), pbBytes(2, sha))

    fun buildRpkLaunchCmd(id: String, sha: ByteArray, wearPackage: String = id): ByteArray {
        val launch = concat(pbBytes(1, buildRpkRef(id, sha)), pbStr(2, wearPackage))
        val rpk = pbBytes(6, launch)
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.LAUNCH.toLong()), pbBytes(22, rpk))
    }

    fun buildRpkLaunchedAckCmd(id: String, sha: ByteArray): ByteArray {
        val rpk = pbBytes(5, buildRpkRef(id, sha))
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.LAUNCHED.toLong()), pbBytes(22, rpk))
    }

    fun buildRpkMessageCmd(id: String, sha: ByteArray, payload: ByteArray): ByteArray {
        val msg = concat(pbBytes(1, buildRpkRef(id, sha)), pbBytes(2, payload))
        val rpk = pbBytes(9, msg)
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.MESSAGE.toLong()), pbBytes(22, rpk))
    }

    /**
     * 20/7: báo cho vòng biết app bên điện thoại đang "đã kết nối" (status=1).
     * Vòng hỏi bằng 20/6 khi app trên vòng mở interconnect; không trả lời thì
     * interconnect.send() trên vòng sẽ bị từ chối.
     */
    fun buildRpkAppStatusCmd(id: String, sha: ByteArray, status: Int = 1): ByteArray {
        val st = concat(pbBytes(1, buildRpkRef(id, sha)), pbUint(2, status.toLong()))
        val rpk = pbBytes(8, st)
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.APP_STATUS.toLong()), pbBytes(22, rpk))
    }

    fun buildRpkSessionEndCmd(id: String, sha: ByteArray): ByteArray {
        val end = concat(pbBytes(1, buildRpkRef(id, sha)), pbUint(2, 1))
        val rpk = pbBytes(8, end)
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.SESSION_END.toLong()), pbBytes(22, rpk))
    }

    // ---- Cài / gỡ .rpk (port từ src/miband9/protocol.py) ----

    /** Command{type=20, subtype=1, rpk(22){rpkInfo(2){id=1, unknown2=3, size=3}}} */
    fun buildRpkInstallRequestCmd(packageName: String, fileSize: Int): ByteArray {
        val info = concat(pbStr(1, packageName), pbUint(2, 3), pbUint(3, fileSize.toLong()))
        val rpk = pbBytes(2, info)
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.INSTALL.toLong()), pbBytes(22, rpk))
    }

    /** Command{type=20, subtype=3, rpk(22){rpkDel(5){id=1, sha=2}}} */
    fun buildRpkUninstallCmd(packageName: String, sha: ByteArray): ByteArray {
        val rpk = pbBytes(5, buildRpkRef(packageName, sha))
        return concat(pbUint(1, 20), pbUint(2, RpkSubtype.UNINSTALL.toLong()), pbBytes(22, rpk))
    }

    /** Command{type=22, subtype=0, dataUpload(24){request(1){type=64, md5=2, size=3}}} */
    fun buildDataUploadRequestCmd(md5: ByteArray, fileSize: Int, uploadType: Int = 64): ByteArray {
        val req = concat(pbUint(1, uploadType.toLong()), pbBytes(2, md5), pbUint(3, fileSize.toLong()))
        return concat(pbUint(1, 22), pbUint(2, 0), pbBytes(24, pbBytes(1, req)))
    }

    /** Blob kênh Mass: 00 | type | md5(16) | len(u32 LE) | data | crc32(u32 LE) */
    fun buildMassBlob(data: ByteArray, md5: ByteArray, uploadType: Int = 64): ByteArray {
        val len = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array()
        val inner = concat(byteArrayOf(0, uploadType.toByte()), md5, len, data)
        val crc = java.util.zip.CRC32().apply { update(inner) }.value
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.toInt()).array()
        return concat(inner, crcBytes)
    }

    /** Chia blob thành các mảnh: u16(tổng) | u16(số thứ tự, từ 1) | mảnh (tối đa fragSize byte) */
    fun massChunks(blob: ByteArray, fragSize: Int = 963): List<ByteArray> {
        val total = (blob.size + fragSize - 1) / fragSize
        return (0 until total).map { idx ->
            val frag = blob.copyOfRange(idx * fragSize, minOf((idx + 1) * fragSize, blob.size))
            val head = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(total.toShort()).putShort((idx + 1).toShort()).array()
            concat(head, frag)
        }
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(":", "").replace("-", "").replace(" ", "")
        require(clean.length % 2 == 0) { "Chuỗi hex không hợp lệ" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (arr in arrays) {
            System.arraycopy(arr, 0, out, pos, arr.size)
            pos += arr.size
        }
        return out
    }
}
