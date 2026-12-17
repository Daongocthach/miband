package com.osm.miband9

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object OsmRouter {

    /** [googleMode]: travelMode của Google Routes API. */
    enum class TravelMode(val googleMode: String, val label: String) {
        DRIVING("DRIVE", "Ô tô / Xe máy"),
        FOOT("WALK", "Đi bộ")
    }

    /**
     * Điểm đến. Kết quả gợi ý từ Google Places Autocomplete chỉ có [placeId] (lat/lon = NaN)
     * cho tới khi gọi [resolveDestination] (Place Details).
     */
    data class Destination(
        val lat: Double,
        val lon: Double,
        val name: String,
        val fullName: String = name,
        val placeId: String? = null,
        val distanceMeters: Double? = null
    ) {
        val isResolved: Boolean get() = !lat.isNaN() && !lon.isNaN()
    }

    data class RouteStep(
        val turnCode: String,
        val instruction: String,
        val streetName: String,
        val distanceMeters: Double,
        val durationSeconds: Double
    )

    data class RouteResult(
        val points: List<Pair<Double, Double>>,
        val turnCode: String,
        val distanceText: String,
        val streetName: String,
        val totalDistanceMeters: Double,
        val durationSeconds: Double = 0.0,
        val steps: List<RouteStep> = emptyList()
    )

    /**
     * Lấy tọa độ cho một gợi ý Google Places (Place Details). Điểm đã có tọa độ thì trả lại nguyên.
     */
    suspend fun resolveDestination(dest: Destination): Destination {
        if (dest.isResolved) return dest
        val placeId = dest.placeId ?: throw IOException("Địa điểm không có tọa độ")
        val detail = withContext(Dispatchers.IO) { GoogleMapsApi.placeDetails(placeId) }
        return dest.copy(
            lat = detail.lat,
            lon = detail.lon,
            name = dest.name.ifBlank { detail.name },
            fullName = detail.address.ifBlank { dest.fullName }
        )
    }

    // Khung tọa độ bao 3 tỉnh: TP. Hồ Chí Minh, Bình Dương, Bà Rịa - Vũng Tàu
    private const val REGION_MIN_LAT = 10.30
    private const val REGION_MAX_LAT = 11.55
    private const val REGION_MIN_LON = 106.30
    private const val REGION_MAX_LON = 107.62

    fun isInTargetRegion(lat: Double, lon: Double): Boolean =
        lat in REGION_MIN_LAT..REGION_MAX_LAT && lon in REGION_MIN_LON..REGION_MAX_LON

    /**
     * Tìm tối đa [limit] địa điểm bằng Google Places Autocomplete trong khu vực TP.HCM, Bình Dương, BR-VT.
     * Kết quả chưa có tọa độ (trừ khi nhập trực tiếp "lat, lon"); gọi [resolveDestination] trước khi chỉ đường.
     */
    suspend fun searchDestinations(
        query: String,
        limit: Int = 5,
        nearLat: Double? = null,
        nearLon: Double? = null
    ): List<Destination> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            throw IOException("Hãy nhập tên địa điểm hoặc tọa độ lat,lon")
        }
        val coordMatch = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)\s*$""")
            .matchEntire(trimmed)
        if (coordMatch != null) {
            val lat = coordMatch.groupValues[1].toDouble()
            val lon = coordMatch.groupValues[2].toDouble()
            val label = String.format(Locale.US, "%.4f, %.4f", lat, lon)
            return@withContext listOf(Destination(lat, lon, label, label))
        }

        val predictions = GoogleMapsApi.autocomplete(
            input = trimmed,
            originLat = nearLat,
            originLon = nearLon,
            south = REGION_MIN_LAT,
            west = REGION_MIN_LON,
            north = REGION_MAX_LAT,
            east = REGION_MAX_LON
        )
        if (predictions.isEmpty()) {
            throw IOException("Không tìm thấy \"$trimmed\" tại TP.HCM, Bình Dương, BR-VT")
        }
        predictions.take(limit.coerceIn(1, 20)).map { p ->
            Destination(
                lat = Double.NaN,
                lon = Double.NaN,
                name = p.mainText,
                fullName = listOf(p.mainText, p.secondaryText).filter { it.isNotBlank() }
                    .joinToString(", ").ifEmpty { p.description },
                placeId = p.placeId,
                distanceMeters = p.distanceMeters
            )
        }
    }

    /**
     * Tính lộ trình nhanh nhất (Google Routes API).
     */
    suspend fun fetchRoute(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        mode: TravelMode = TravelMode.DRIVING
    ): RouteResult = fetchRoutes(fromLat, fromLon, toLat, toLon, mode).first()

    /**
     * Tính danh sách lộ trình (tối đa 3 phương án, tuyến đầu tiên là tuyến Google đề xuất) từ Google Routes API.
     */
    suspend fun fetchRoutes(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        mode: TravelMode = TravelMode.DRIVING,
        economy: Boolean = false
    ): List<RouteResult> = withContext(Dispatchers.IO) {
        val routes = GoogleMapsApi.computeRoutes(fromLat, fromLon, toLat, toLon, mode.googleMode, economy)
        if (routes.isEmpty()) {
            throw IOException("Không tìm thấy đường đi phù hợp")
        }
        routes.take(3).map { toRouteResult(it) }
    }

    private fun toRouteResult(route: GoogleMapsApi.GoogleRoute): RouteResult {
        val parsedSteps = ArrayList<RouteStep>(route.steps.size + 1)
        route.steps.forEachIndexed { idx, s ->
            val turn = mapGoogleManeuver(s.maneuver)
            val street = extractStreetName(s.instructions)
            val type = if (idx == 0) "depart" else "turn"
            parsedSteps.add(
                RouteStep(
                    turnCode = turn,
                    instruction = formatStepInstruction(turn, type, street, s.distanceMeters),
                    streetName = street,
                    distanceMeters = s.distanceMeters,
                    durationSeconds = s.durationSeconds
                )
            )
        }
        // Google không trả bước "đến nơi" -> thêm bước cuối giống OSRM để logic điều hướng không đổi
        parsedSteps.add(
            RouteStep(
                turnCode = "arrive",
                instruction = formatStepInstruction("arrive", "arrive", "", 0.0),
                streetName = "",
                distanceMeters = 0.0,
                durationSeconds = 0.0
            )
        )

        val first = parsedSteps.first()
        val target = if (parsedSteps.size > 1) parsedSteps[1] else first
        return RouteResult(
            points = route.points,
            turnCode = target.turnCode,
            distanceText = formatDistance(if (route.steps.isNotEmpty()) first.distanceMeters else route.distanceMeters),
            streetName = target.streetName,
            totalDistanceMeters = route.distanceMeters,
            durationSeconds = route.durationSeconds,
            steps = parsedSteps
        )
    }

    /** Ánh xạ navigationInstruction.maneuver của Google Routes API sang mã rẽ của vòng. */
    fun mapGoogleManeuver(maneuver: String): String = when (maneuver) {
        "TURN_LEFT", "TURN_SHARP_LEFT", "RAMP_LEFT", "ROUNDABOUT_LEFT", "ROUNDABOUT_SHARP_LEFT" -> "left"
        "TURN_SLIGHT_LEFT", "FORK_LEFT", "MERGE_LEFT", "ROUNDABOUT_SLIGHT_LEFT" -> "slight_left"
        "TURN_RIGHT", "TURN_SHARP_RIGHT", "RAMP_RIGHT", "ROUNDABOUT_RIGHT", "ROUNDABOUT_SHARP_RIGHT" -> "right"
        "TURN_SLIGHT_RIGHT", "FORK_RIGHT", "MERGE_RIGHT", "ROUNDABOUT_SLIGHT_RIGHT" -> "slight_right"
        "UTURN_LEFT", "UTURN_RIGHT", "ROUNDABOUT_U_TURN" -> "uturn"
        else -> "straight"
    }

    /**
     * Lấy tên đường từ câu chỉ dẫn tiếng Việt của Google, ví dụ
     * "Rẽ phải tại Nhà hàng X vào Pasteur" -> "Pasteur", "Đi về hướng Đông Bắc trên Lê Thánh Tôn về phía Đồng Khởi" -> "Lê Thánh Tôn".
     */
    fun extractStreetName(instructions: String): String {
        val line = instructions.lineSequence().firstOrNull()?.trim().orEmpty()
        if (line.isEmpty()) return ""
        // ".*" tham lam -> lấy lần xuất hiện CUỐI của từ khóa
        val patterns = listOf(
            Regex("""^.*(?:^|\s)vào\s+(.+)$"""),
            Regex("""^.*(?:^|\s)trên\s+(.+?)(?:\s+về (?:phía|hướng)\s+.*)?$"""),
            Regex("""^.*(?:^|\s)(?:theo|về hướng|về phía)\s+(.+)$""")
        )
        for (re in patterns) {
            val m = re.matchEntire(line) ?: continue
            val name = m.groupValues[1].trim().trimEnd('.', ',')
            if (name.isNotEmpty()) return name
        }
        return ""
    }

    fun turnSymbol(turnCode: String): String = when (turnCode) {
        "left", "slight_left" -> "↰"
        "right", "slight_right" -> "↱"
        "uturn" -> "↺"
        "arrive" -> "⚑"
        else -> "↑"
    }

    fun formatDuration(seconds: Double): String {
        val mins = (seconds / 60.0).roundToInt().coerceAtLeast(1)
        return if (mins < 60) {
            "$mins phút"
        } else {
            val h = mins / 60
            val m = mins % 60
            if (m == 0) "$h giờ" else "$h giờ $m phút"
        }
    }

    private fun formatStepInstruction(
        turnCode: String,
        maneuverType: String,
        streetName: String,
        distanceMeters: Double
    ): String {
        val action = when {
            maneuverType == "depart" -> "Xuất phát"
            turnCode == "arrive" -> "Đến điểm đến"
            turnCode == "left" -> "Rẽ trái"
            turnCode == "slight_left" -> "Chếch trái"
            turnCode == "right" -> "Rẽ phải"
            turnCode == "slight_right" -> "Chếch phải"
            turnCode == "uturn" -> "Quay đầu"
            else -> "Đi thẳng"
        }
        val onStreet = if (streetName.isNotEmpty() && turnCode != "arrive") " vào $streetName" else ""
        val distSuffix = if (turnCode != "arrive" && distanceMeters > 0) " (${formatDistance(distanceMeters)})" else ""
        return "$action$onStreet$distSuffix"
    }

    fun mapManeuverToTurnCode(type: String, modifier: String): String {
        if (type == "arrive") return "arrive"
        return when (modifier) {
            "left", "sharp left" -> "left"
            "slight left" -> "slight_left"
            "right", "sharp right" -> "right"
            "slight right" -> "slight_right"
            "uturn" -> "uturn"
            else -> "straight"
        }
    }

    fun formatDistance(meters: Double): String {
        return if (meters < 1000.0) {
            "${meters.roundToInt().coerceAtLeast(1)} m"
        } else {
            String.format(Locale.US, "%.1f km", meters / 1000.0)
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Kết quả khớp vị trí hiện tại lên tuyến đã có (không gọi API). */
    data class RouteProgress(
        /** Khoảng cách từ vị trí tới đoạn polyline gần nhất (m), dùng để phát hiện đi lệch tuyến. */
        val offRouteMeters: Double,
        /** Vị trí đã khớp, tính theo mét dọc polyline từ điểm xuất phát; truyền lại lần sau làm [prevAlongMeters]. */
        val alongMeters: Double,
        /** Tuyến với hướng rẽ kế tiếp, khoảng cách tới chỗ rẽ, quãng đường/thời gian còn lại đã cập nhật. */
        val route: RouteResult
    )

    /** Được lùi lại tối đa chừng này (m) so với lần khớp trước mà không bị phạt (sai số GPS). */
    private const val MATCH_BACKTRACK_TOLERANCE_M = 30.0
    /** Nhảy tới trước quá chừng này (m) so với lần khớp trước thì bắt đầu bị phạt nhẹ. */
    private const val MATCH_FORWARD_TOLERANCE_M = 300.0

    /**
     * Chiếu vị trí (lat, lon) lên polyline của [route] (tuyến gốc lấy từ API) để tính tiến độ
     * mà không cần gọi lại Routes API. Trả null nếu tuyến không có polyline.
     *
     * [prevAlongMeters]: vị trí đã khớp lần trước trên cùng tuyến. Khi có, đoạn polyline được chọn
     * phải liên tục với tiến độ cũ: ở vòng xoay hay chỗ quay đầu, chiều đi và chiều về nằm chồng lên
     * nhau, nên nếu chỉ lấy đoạn gần nhất thì có thể nhận nhầm sang chiều kia. Đi lùi bị phạt nặng,
     * nhảy quá xa về phía trước bị phạt nhẹ.
     */
    fun progressAlong(
        route: RouteResult,
        lat: Double,
        lon: Double,
        prevAlongMeters: Double? = null
    ): RouteProgress? {
        val pts = route.points
        if (pts.size < 2) return null
        // Phép chiếu phẳng cục bộ (đủ chính xác cho khoảng cách vài km)
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(lat))
        fun x(p: Pair<Double, Double>) = (p.second - lon) * mPerDegLon
        fun y(p: Pair<Double, Double>) = (p.first - lat) * mPerDegLat

        var polyLen = 0.0
        var minDist = Double.MAX_VALUE
        var bestCost = Double.MAX_VALUE
        var bestAlong = 0.0
        for (i in 0 until pts.lastIndex) {
            val ax = x(pts[i]); val ay = y(pts[i])
            val bx = x(pts[i + 1]); val by = y(pts[i + 1])
            val dx = bx - ax; val dy = by - ay
            val segLen = sqrt(dx * dx + dy * dy)
            val t = if (segLen < 1e-6) 0.0 else ((-ax * dx - ay * dy) / (segLen * segLen)).coerceIn(0.0, 1.0)
            val px = ax + t * dx; val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            val along = polyLen + t * segLen
            if (d < minDist) minDist = d
            var cost = d
            if (prevAlongMeters != null) {
                val back = prevAlongMeters - MATCH_BACKTRACK_TOLERANCE_M - along
                if (back > 0) cost += back
                val ahead = along - prevAlongMeters - MATCH_FORWARD_TOLERANCE_M
                if (ahead > 0) cost += ahead * 0.2
            }
            if (cost < bestCost) {
                bestCost = cost
                bestAlong = along
            }
            polyLen += segLen
        }
        if (polyLen <= 0.0) return null
        val bestDist = minDist

        val total = route.totalDistanceMeters.takeIf { it > 0 } ?: polyLen
        val traveled = total * (bestAlong / polyLen)
        val remaining = (total - traveled).coerceAtLeast(0.0)

        var turn = "arrive"
        var distToTurn = remaining
        var street = ""
        if (remaining > 40.0 && route.steps.size >= 2) {
            var acc = 0.0
            for (sIdx in 0 until route.steps.lastIndex) {
                acc += route.steps[sIdx].distanceMeters
                if (acc > traveled + 10.0) {
                    val next = route.steps[sIdx + 1]
                    turn = next.turnCode
                    distToTurn = (acc - traveled).coerceAtLeast(5.0)
                    street = next.streetName
                    break
                }
            }
        }

        val remainingDur = if (route.durationSeconds > 0 && total > 0) route.durationSeconds * remaining / total else 0.0
        return RouteProgress(
            offRouteMeters = bestDist,
            alongMeters = bestAlong,
            route = route.copy(
                turnCode = turn,
                distanceText = formatDistance(distToTurn.coerceAtLeast(1.0)),
                streetName = street,
                totalDistanceMeters = remaining,
                durationSeconds = remainingDur
            )
        )
    }
}
