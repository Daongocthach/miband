package com.osm.miband9

import com.osm.miband9.VelaProtocol.firstBytes
import com.osm.miband9.VelaProtocol.firstUint

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmProtocolTest {

    @Test
    fun slippyTileMatchesHoChiMinhZoom16() {
        val coords = OsmTileFetcher.toSlippyTile(10.7769, 106.7009, 16)
        assertEquals(16, coords.zoom)
        assertEquals(52192, coords.xTile)
        assertEquals(30794, coords.yTile)
        assertTrue(coords.fx - coords.xTile in 0.0..1.0)
        assertTrue(coords.fy - coords.yTile in 0.0..1.0)
    }

    @Test
    fun slippyTileClampsZoomBetween12And18() {
        assertEquals(12, OsmTileFetcher.toSlippyTile(10.7769, 106.7009, 5).zoom)
        assertEquals(18, OsmTileFetcher.toSlippyTile(10.7769, 106.7009, 22).zoom)
    }

    @Test
    fun parseBandCommandHandlesValidAndInvalidJson() {
        val refresh = BandBridge.parseBandCommand("""{"cmd": "refresh", "zoom": 16}""")
        assertNotNull(refresh)
        assertEquals("refresh", refresh?.cmd)
        assertEquals(16, refresh?.zoom)

        val zoomIn = BandBridge.parseBandCommand("""{"cmd": "zoom_in", "zoom": 20}""")
        assertNotNull(zoomIn)
        assertEquals("zoom_in", zoomIn?.cmd)
        assertEquals(18, zoomIn?.zoom)

        val zoomOut = BandBridge.parseBandCommand("""{"cmd": "zoom_out", "zoom": 10}""")
        assertNotNull(zoomOut)
        assertEquals("zoom_out", zoomOut?.cmd)
        assertEquals(12, zoomOut?.zoom)

        val pan = BandBridge.parseBandCommand("""{"cmd": "pan", "dx": 40, "dy": -60, "zoom": 16}""")
        assertNotNull(pan)
        assertEquals("pan", pan?.cmd)
        assertEquals(40, pan?.extra?.optInt("dx"))
        assertEquals(-60, pan?.extra?.optInt("dy"))

        val recenter = BandBridge.parseBandCommand("""{"cmd": "recenter", "zoom": 16}""")
        assertNotNull(recenter)
        assertEquals("recenter", recenter?.cmd)

        assertNull(BandBridge.parseBandCommand("""{"cmd": "unknown", "zoom": 16}"""))
    }

    @Test
    fun mapPayloadSplitsIntoSmallChunks() {
        val image = "A".repeat(1500)
        val payload = BandBridge.MapPayload(
            lat = 10.7769,
            lon = 106.7009,
            zoom = 16,
            image = image,
            turn = "left",
            dist = "120 m"
        )
        val msgs = payload.toMessages(transferId = 42, chunkChars = 600)
        assertEquals(4, msgs.size)

        val header = JSONObject(msgs[0])
        assertEquals("b", header.getString("t"))
        assertEquals(42, header.getInt("id"))
        assertEquals(3, header.getInt("n"))
        assertEquals(16, header.getInt("zoom"))
        assertEquals("left", header.getString("turn"))

        val rebuilt = StringBuilder()
        for (i in 1 until msgs.size) {
            val c = JSONObject(msgs[i])
            assertEquals("c", c.getString("t"))
            assertEquals(i - 1, c.getInt("i"))
            rebuilt.append(c.getString("d"))
        }
        assertEquals(image, rebuilt.toString())

        // Mỗi gói phải nhỏ để vòng nhận được (khung ~963 byte, chừa chỗ cho vỏ protobuf/mã hóa)
        val sha = ByteArray(32)
        for (m in msgs) {
            val pb = VelaProtocol.buildRpkMessageCmd("com.osm.miband9", sha, m.toByteArray())
            assertTrue("gói quá lớn: ${pb.size}", pb.size < 900)
        }
        val nav = JSONObject(
            BandBridge.buildNavMessage(
                turn = "left",
                dist = "30 m",
                street = "Đường Số 10",
                totalDist = "2.4 km",
                totalDur = "7 phút"
            )
        )
        assertEquals("nav", nav.getString("t"))
        assertEquals("left", nav.getString("turn"))
        assertEquals("30 m", nav.getString("dist"))
        assertEquals("Đường Số 10", nav.getString("st"))
        assertEquals("2.4 km", nav.getString("td"))
        assertEquals("7 phút", nav.getString("tt"))
    }

    @Test
    fun velaFrameRoundTripAndSessionConfigCrcMatch() {
        val (frames, remaining) = VelaProtocol.parseFrames(VelaProtocol.SESSION_CONFIG_FRAME)
        assertEquals(1, frames.size)
        assertEquals(0, remaining.size)
        assertEquals(VelaProtocol.PktType.SESSION_CONFIG, frames[0].pktType)

        val encoded = VelaProtocol.encodeDataFrame(
            seq = 7,
            channel = VelaProtocol.Channel.PB,
            opcode = VelaProtocol.OpCode.PLAIN,
            payload = VelaProtocol.buildRpkListCmd()
        )
        val (decoded, rem) = VelaProtocol.parseFrames(encoded)
        assertEquals(1, decoded.size)
        assertEquals(0, rem.size)
        assertEquals(7, decoded[0].seq)
        assertEquals(VelaProtocol.Channel.PB, decoded[0].dataParts()?.first)
    }

    @Test
    fun velaCryptoDerivesKeysAndEncryptsDeviceInfo() {
        val authKey = ByteArray(16) { it.toByte() }
        val phoneNonce = ByteArray(16) { (it + 16).toByte() }
        val watchNonce = ByteArray(16) { (it + 32).toByte() }
        val keys = VelaProtocol.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        assertEquals(16, keys.decKey.size)
        assertEquals(16, keys.encKey.size)
        assertEquals(4, keys.decNonce.size)
        assertEquals(4, keys.encNonce.size)

        val devInfo = VelaProtocol.buildAuthDeviceInfo()
        val encrypted = VelaProtocol.encryptDeviceInfo(keys.encKey, keys.encNonce, devInfo)
        assertEquals(devInfo.size + 4, encrypted.size)
    }

    @Test
    fun osmRouterFormatsDistanceAndMapsTurns() {
        assertEquals("12 m", OsmRouter.formatDistance(12.2))
        assertEquals("1.5 km", OsmRouter.formatDistance(1500.0))
        assertEquals("left", OsmRouter.mapManeuverToTurnCode("turn", "left"))
        assertEquals("arrive", OsmRouter.mapManeuverToTurnCode("arrive", ""))
        assertEquals("1 phút", OsmRouter.formatDuration(20.0))
        assertEquals("1 giờ 15 phút", OsmRouter.formatDuration(4500.0))
        assertEquals("↰", OsmRouter.turnSymbol("left"))
        assertEquals("⚑", OsmRouter.turnSymbol("arrive"))
        assertEquals("DRIVE", OsmRouter.TravelMode.DRIVING.googleMode)
        assertEquals("WALK", OsmRouter.TravelMode.FOOT.googleMode)
        assertEquals("right", OsmRouter.mapGoogleManeuver("TURN_RIGHT"))
        assertEquals("slight_left", OsmRouter.mapGoogleManeuver("TURN_SLIGHT_LEFT"))
        assertEquals("uturn", OsmRouter.mapGoogleManeuver("UTURN_LEFT"))
        assertEquals("straight", OsmRouter.mapGoogleManeuver("DEPART"))
        assertEquals("Pasteur", OsmRouter.extractStreetName("Rẽ phải tại Nhà hàng, làng nướng vào Pasteur\nĐi qua FAM COFFEE"))
        assertEquals("Lê Thánh Tôn", OsmRouter.extractStreetName("Đi về hướng Đông Bắc trên Lê Thánh Tôn về phía Đồng Khởi"))
        assertEquals("Đồng Khởi", OsmRouter.extractStreetName("Đi về hướng Đông Bắc về phía Đồng Khởi"))
        assertEquals("Đ. Phan Đình Phùng", OsmRouter.extractStreetName("Tại CLINE CLINIC, tiếp tục vào Đ. Phan Đình Phùng"))
        assertEquals("", OsmRouter.extractStreetName("Rẽ trái sau Honda Moto Phát Tiến (ở bên trái)"))
        assertEquals(878.0, GoogleMapsApi.parseDuration("878s"), 0.0)
        val poly = GoogleMapsApi.decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, poly.size)
        assertEquals(38.5, poly[0].first, 1e-5)
        assertEquals(-120.2, poly[0].second, 1e-5)
        assertEquals(43.252, poly[2].first, 1e-5)
        assertTrue(OsmRouter.isInTargetRegion(10.7769, 106.7009)) // TP.HCM
        assertTrue(OsmRouter.isInTargetRegion(10.9804, 106.6519)) // Bình Dương
        assertTrue(OsmRouter.isInTargetRegion(10.4114, 107.1362)) // Vũng Tàu
        org.junit.Assert.assertFalse(OsmRouter.isInTargetRegion(21.0285, 105.8542)) // Hà Nội
    }

    @Test
    fun rpkInstallCommandsMatchPythonTool() {
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val data = ByteArray(3000) { (it % 251).toByte() }
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(data)

        val blob = VelaProtocol.buildMassBlob(data, md5)
        assertEquals(3026, blob.size)
        assertEquals("b8af4b65", hex(blob.copyOfRange(blob.size - 4, blob.size)))

        val chunks = VelaProtocol.massChunks(blob)
        assertEquals(4, chunks.size)
        assertEquals("04000400", hex(chunks.last().copyOfRange(0, 4)))
        assertEquals(141, chunks.last().size)

        assertEquals(
            "08141001b2011812160a0f636f6d2e6f736d2e6d6962616e6439100318f250",
            hex(VelaProtocol.buildRpkInstallRequestCmd("com.osm.miband9", 10354))
        )
        assertEquals(
            "08161000c201190a1708401210a216503cb86d01a23e71e047d4ccf00118b817",
            hex(VelaProtocol.buildDataUploadRequestCmd(md5, 3000))
        )
        assertEquals(
            "08141003b201192a170a0f636f6d2e6f736d2e6d6962616e6439120400010203",
            hex(VelaProtocol.buildRpkUninstallCmd("com.osm.miband9", byteArrayOf(0, 1, 2, 3)))
        )
    }

    @Test
    fun parsesBandReplyAsObjectOrQuotedString() {
        val a = BandBridge.parseBandCommand("{\"cmd\":\"ack\",\"id\":5,\"ok\":true}")
        val b = BandBridge.parseBandCommand("\"{\\\"cmd\\\":\\\"ack\\\",\\\"id\\\":6,\\\"ok\\\":true}\"")
        org.junit.Assert.assertEquals(5, a!!.extra!!.getInt("id"))
        org.junit.Assert.assertEquals(6, b!!.extra!!.getInt("id"))
    }

    @Test
    fun appStatusCommandHasExpectedShape() {
        val sha = ByteArray(20) { it.toByte() }
        val pb = VelaProtocol.parsePb(VelaProtocol.buildRpkAppStatusCmd("com.osm.miband9", sha, 1))
        org.junit.Assert.assertEquals(20L, pb.firstUint(1))
        org.junit.Assert.assertEquals(7L, pb.firstUint(2))
        val st = VelaProtocol.parsePb(VelaProtocol.parsePb(pb.firstBytes(22)!!).firstBytes(8)!!)
        org.junit.Assert.assertEquals(1L, st.firstUint(2))
        val ref = VelaProtocol.parsePb(st.firstBytes(1)!!)
        org.junit.Assert.assertEquals("com.osm.miband9", String(ref.firstBytes(1)!!))
    }

    @Test
    fun parsesWatchToPhoneMessage20_9FromCapture() {
        // Bản ghi 20/9 thật từ Mi Band 9 (Gadgetbridge issue #7218)
        val hex = "08141009B201574A550A2C0A1465752E7061626C2E696E746572636F6E6E6563741214383E40C4A180876D76B830B9E358BDA92322C48712257B2274223A2270696E67222C226E223A342C227473223A313739333230353935363731357D"
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val pb = VelaProtocol.parsePb(bytes)
        org.junit.Assert.assertEquals(9L, pb.firstUint(2))
        val msg = VelaProtocol.parsePb(VelaProtocol.parsePb(pb.firstBytes(22)!!).firstBytes(9)!!)
        org.junit.Assert.assertEquals("{\"t\":\"ping\",\"n\":4,\"ts\":1793205956715}", String(msg.firstBytes(2)!!))
    }

    @Test
    fun progressAlongRouteTracksTurnsAndOffRoute() {
        // Đi thẳng về hướng Bắc ~1110 m rồi rẽ phải về hướng Đông ~1095 m
        val route = OsmRouter.RouteResult(
            points = listOf(10.0 to 106.0, 10.01 to 106.0, 10.01 to 106.01),
            turnCode = "right",
            distanceText = "1.1 km",
            streetName = "B",
            totalDistanceMeters = 2205.0,
            durationSeconds = 441.0,
            steps = listOf(
                OsmRouter.RouteStep("straight", "", "A", 1110.0, 222.0),
                OsmRouter.RouteStep("right", "", "B", 1095.0, 219.0),
                OsmRouter.RouteStep("arrive", "", "", 0.0, 0.0)
            )
        )
        val mid = OsmRouter.progressAlong(route, 10.005, 106.0)!!
        assertTrue(mid.offRouteMeters < 1.0)
        assertEquals("right", mid.route.turnCode)
        assertEquals("B", mid.route.streetName)
        assertEquals(1650.0, mid.route.totalDistanceMeters, 15.0)

        val afterTurn = OsmRouter.progressAlong(route, 10.01, 106.005)!!
        assertEquals("arrive", afterTurn.route.turnCode)

        val off = OsmRouter.progressAlong(route, 10.005, 106.001)!!
        assertEquals(109.0, off.offRouteMeters, 3.0)
    }

    @Test
    fun progressAlongKeepsContinuityOnOverlappingUTurn() {
        // Đi lên Bắc ~500 m, quay đầu đi ngược lại đúng đoạn đó, rồi rẽ trái sang Đông
        val route = OsmRouter.RouteResult(
            points = listOf(10.0 to 106.0, 10.0045 to 106.0, 10.0 to 106.0, 10.0 to 106.005),
            turnCode = "uturn",
            distanceText = "500 m",
            streetName = "A",
            totalDistanceMeters = 1549.0,
            durationSeconds = 300.0,
            steps = listOf(
                OsmRouter.RouteStep("straight", "", "A", 501.0, 100.0),
                OsmRouter.RouteStep("uturn", "", "A", 501.0, 100.0),
                OsmRouter.RouteStep("left", "", "C", 547.0, 100.0),
                OsmRouter.RouteStep("arrive", "", "", 0.0, 0.0)
            )
        )
        // Chiều đi: điểm 10.002 trùng cả chiều đi lẫn chiều về -> tiến độ trước (100 m) chọn chiều đi
        val outbound = OsmRouter.progressAlong(route, 10.002, 106.0, prevAlongMeters = 100.0)!!
        assertEquals("uturn", outbound.route.turnCode)
        assertEquals(222.0, outbound.alongMeters, 5.0)

        // Chiều về: cùng điểm đó nhưng đã quay đầu (tiến độ trước 740 m) -> không bị nhảy ngược về chiều đi
        val inbound = OsmRouter.progressAlong(route, 10.002, 106.0, prevAlongMeters = 740.0)!!
        assertEquals("left", inbound.route.turnCode)
        assertEquals("C", inbound.route.streetName)
        assertEquals(779.0, inbound.alongMeters, 5.0)
        assertTrue(inbound.offRouteMeters < 1.0)
    }
}
