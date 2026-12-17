package com.osm.miband9

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID

/**
 * Các call Google Maps Platform dùng chung một API key (giống wake-map):
 * - Map Tiles API (2D roadmap) cho bản đồ trên điện thoại và ảnh gửi xuống vòng
 * - Places Autocomplete + Place Details để tìm kiếm địa điểm
 * - Routes API (directions/v2:computeRoutes) để chỉ đường
 */
object GoogleMapsApi {

    val apiKey: String get() = BuildConfig.GOOGLE_MAPS_API_KEY

    private fun requireKey(): String {
        val key = apiKey
        if (key.isBlank()) {
            throw IOException("Chưa cấu hình GOOGLE_MAPS_API_KEY (android-companion/local.properties)")
        }
        return key
    }

    // ---------------------------------------------------------------- Map Tiles

    private data class TileSession(val token: String, val expiresAtMs: Long)

    @Volatile
    private var tileSession: TileSession? = null
    private val sessionLock = Any()

    private fun currentTileSession(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        tileSession?.let { if (!forceRefresh && now < it.expiresAtMs) return it.token }
        synchronized(sessionLock) {
            tileSession?.let { if (!forceRefresh && now < it.expiresAtMs) return it.token }
            val body = JSONObject()
                .put("mapType", "roadmap")
                .put("language", "vi-VN")
                .put("region", "VN")
            val resp = JSONObject(
                httpRequest(
                    "https://tile.googleapis.com/v1/createSession?key=${enc(requireKey())}",
                    method = "POST",
                    body = body.toString()
                )
            )
            val token = resp.getString("session")
            // expiry là epoch giây; làm mới sớm 1 giờ cho an toàn
            val expirySec = resp.optString("expiry").toLongOrNull()
            val expiresAt = if (expirySec != null) expirySec * 1000L - 3_600_000L else now + 12 * 3_600_000L
            tileSession = TileSession(token, expiresAt)
            return token
        }
    }

    fun downloadTile(zoom: Int, x: Int, y: Int): Bitmap {
        val key = requireKey()
        var lastError: Exception? = null
        for (attempt in 0..1) {
            try {
                val session = currentTileSession(forceRefresh = attempt > 0)
                val url = "https://tile.googleapis.com/v1/2dtiles/$zoom/$x/$y?session=${enc(session)}&key=${enc(key)}"
                val bytes = httpBytes(url)
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw IOException("Không giải mã được tile Google $zoom/$x/$y")
            } catch (e: HttpStatusException) {
                lastError = e
                // 400/401/403: session hết hạn hoặc không hợp lệ -> thử tạo session mới một lần
                if (e.code !in listOf(400, 401, 403)) break
            } catch (e: UnknownHostException) {
                throw IOException(
                    "Không thể phân giải DNS (mất mạng hoặc MIUI/HyperOS đang chặn dữ liệu di động của app). " +
                        "Hãy kiểm tra 4G/Wi-Fi và mục Thông tin ứng dụng -> Hạn chế sử dụng dữ liệu.",
                    e
                )
            }
        }
        throw lastError ?: IOException("Không thể tải tile Google Maps")
    }

    // ---------------------------------------------------------------- Places

    data class Prediction(
        val placeId: String,
        val mainText: String,
        val secondaryText: String,
        val description: String,
        val distanceMeters: Double?
    )

    data class PlaceDetail(
        val lat: Double,
        val lon: Double,
        val name: String,
        val address: String
    )

    /** Session token gom các lần gõ autocomplete + 1 lần lấy details thành một phiên tính phí. */
    @Volatile
    private var placesSessionToken: String = UUID.randomUUID().toString()

    /**
     * Places Autocomplete (giống GooglePlacesAutocomplete bên wake-map: language=vi, components=country:vn),
     * giới hạn trong khung [south,west,north,east] và trả về khoảng cách từ [originLat],[originLon].
     */
    fun autocomplete(
        input: String,
        originLat: Double?,
        originLon: Double?,
        south: Double,
        west: Double,
        north: Double,
        east: Double
    ): List<Prediction> {
        val key = requireKey()
        val sb = StringBuilder("https://maps.googleapis.com/maps/api/place/autocomplete/json")
            .append("?input=").append(enc(input))
            .append("&language=vi&components=country:vn")
            .append("&sessiontoken=").append(enc(placesSessionToken))
            .append(
                String.format(
                    Locale.US,
                    "&locationrestriction=rectangle:%.4f,%.4f|%.4f,%.4f",
                    south, west, north, east
                ).replace("|", "%7C")
            )
        if (originLat != null && originLon != null) {
            sb.append(String.format(Locale.US, "&origin=%.6f,%.6f", originLat, originLon))
        }
        sb.append("&key=").append(enc(key))
        val json = JSONObject(httpRequest(sb.toString()))
        checkLegacyStatus(json, allowZeroResults = true)
        val arr = json.optJSONArray("predictions") ?: JSONArray()
        val out = ArrayList<Prediction>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            val fmt = p.optJSONObject("structured_formatting")
            val description = p.optString("description")
            out.add(
                Prediction(
                    placeId = p.getString("place_id"),
                    mainText = fmt?.optString("main_text").orEmpty().ifEmpty { description.substringBefore(",") },
                    secondaryText = fmt?.optString("secondary_text").orEmpty(),
                    description = description,
                    distanceMeters = if (p.has("distance_meters")) p.optDouble("distance_meters") else null
                )
            )
        }
        return out
    }

    /** Place Details (legacy, giống fetchWakeMapPlaceDetails bên wake-map) để lấy tọa độ. */
    fun placeDetails(placeId: String): PlaceDetail {
        val key = requireKey()
        val url = "https://maps.googleapis.com/maps/api/place/details/json" +
            "?placeid=${enc(placeId)}&language=vi&fields=geometry/location,name,formatted_address" +
            "&sessiontoken=${enc(placesSessionToken)}&key=${enc(key)}"
        // Details kết thúc phiên autocomplete hiện tại
        placesSessionToken = UUID.randomUUID().toString()
        val json = JSONObject(httpRequest(url))
        checkLegacyStatus(json, allowZeroResults = false)
        val result = json.getJSONObject("result")
        val loc = result.getJSONObject("geometry").getJSONObject("location")
        return PlaceDetail(
            lat = loc.getDouble("lat"),
            lon = loc.getDouble("lng"),
            name = result.optString("name"),
            address = result.optString("formatted_address")
        )
    }

    /**
     * Geocoding API (ngược): lấy địa chỉ dễ đọc cho điểm chọn tay trên bản đồ. Trả null nếu không có kết quả.
     */
    fun reverseGeocode(lat: Double, lon: Double): String? {
        val key = requireKey()
        val url = String.format(
            Locale.US,
            "https://maps.googleapis.com/maps/api/geocode/json?latlng=%.6f,%.6f&language=vi&key=%s",
            lat, lon, enc(key)
        )
        val json = JSONObject(httpRequest(url))
        checkLegacyStatus(json, allowZeroResults = true)
        val results = json.optJSONArray("results") ?: return null
        val plusCode = Regex("""^[23456789CFGHJMPQRVWX]{4,8}\+[23456789CFGHJMPQRVWX]{2,3},?\s*""")
        for (i in 0 until results.length()) {
            val r = results.getJSONObject(i)
            val types = r.optJSONArray("types")?.toString().orEmpty()
            if (types.contains("plus_code")) continue
            val addr = r.optString("formatted_address").replace(plusCode, "").trim()
            if (addr.isNotEmpty()) return addr
        }
        return null
    }

    private fun checkLegacyStatus(json: JSONObject, allowZeroResults: Boolean) {
        val status = json.optString("status")
        if (status == "OK" || (allowZeroResults && status == "ZERO_RESULTS")) return
        val msg = json.optString("error_message").ifEmpty { status }
        throw IOException("Google Places lỗi: $msg")
    }

    // ---------------------------------------------------------------- Routes

    data class GoogleStep(
        val maneuver: String,
        val instructions: String,
        val distanceMeters: Double,
        val durationSeconds: Double
    )

    data class GoogleRoute(
        val points: List<Pair<Double, Double>>,
        val distanceMeters: Double,
        val durationSeconds: Double,
        val steps: List<GoogleStep>
    )

    /**
     * Routes API computeRoutes (giống GoogleMap.tsx bên wake-map) kèm các tuyến thay thế và từng bước rẽ.
     * [travelMode]: DRIVE, TWO_WHEELER, BICYCLE, WALK.
     * [economy] = true: không tuyến thay thế, không TRAFFIC_AWARE -> tính phí SKU Essentials (rẻ hơn Pro),
     * dùng khi tính lại đường lúc đi lệch tuyến.
     */
    fun computeRoutes(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double,
        travelMode: String,
        economy: Boolean = false
    ): List<GoogleRoute> {
        val key = requireKey()
        fun waypoint(lat: Double, lon: Double) = JSONObject().put(
            "location",
            JSONObject().put("latLng", JSONObject().put("latitude", lat).put("longitude", lon))
        )
        val body = JSONObject()
            .put("origin", waypoint(fromLat, fromLon))
            .put("destination", waypoint(toLat, toLon))
            .put("travelMode", travelMode)
            .put("computeAlternativeRoutes", !economy)
            .put("languageCode", "vi")
            .put("units", "METRIC")
            .put("polylineEncoding", "ENCODED_POLYLINE")
        if (!economy && (travelMode == "DRIVE" || travelMode == "TWO_WHEELER")) {
            body.put("routingPreference", "TRAFFIC_AWARE")
        }
        val text = httpRequest(
            "https://routes.googleapis.com/directions/v2:computeRoutes",
            method = "POST",
            body = body.toString(),
            headers = mapOf(
                "X-Goog-Api-Key" to key,
                "X-Goog-FieldMask" to "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline," +
                    "routes.legs.steps.distanceMeters,routes.legs.steps.staticDuration," +
                    "routes.legs.steps.navigationInstruction"
            )
        )
        val routes = JSONObject(text).optJSONArray("routes") ?: return emptyList()
        val out = ArrayList<GoogleRoute>(routes.length())
        for (r in 0 until routes.length()) {
            val route = routes.getJSONObject(r)
            val encoded = route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()
            if (encoded.isEmpty()) continue
            val steps = mutableListOf<GoogleStep>()
            val legs = route.optJSONArray("legs") ?: JSONArray()
            for (l in 0 until legs.length()) {
                val ls = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (i in 0 until ls.length()) {
                    val s = ls.getJSONObject(i)
                    val nav = s.optJSONObject("navigationInstruction")
                    steps.add(
                        GoogleStep(
                            maneuver = nav?.optString("maneuver").orEmpty(),
                            instructions = nav?.optString("instructions").orEmpty(),
                            distanceMeters = s.optDouble("distanceMeters", 0.0).let { if (it.isNaN()) 0.0 else it },
                            durationSeconds = parseDuration(s.optString("staticDuration"))
                        )
                    )
                }
            }
            out.add(
                GoogleRoute(
                    points = decodePolyline(encoded),
                    distanceMeters = route.optDouble("distanceMeters", 0.0).let { if (it.isNaN()) 0.0 else it },
                    durationSeconds = parseDuration(route.optString("duration")),
                    steps = steps
                )
            )
        }
        return out
    }

    /** "878s" -> 878.0 */
    fun parseDuration(value: String?): Double =
        value?.trim()?.removeSuffix("s")?.toDoubleOrNull() ?: 0.0

    /** Giải mã Encoded Polyline Algorithm Format của Google thành danh sách (lat, lon). */
    fun decodePolyline(encoded: String): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var result = 0
            var shift = 0
            var b: Int
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            lat += if (result and 1 != 0) (result shr 1).inv() else (result shr 1)

            result = 0
            shift = 0
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            lng += if (result and 1 != 0) (result shr 1).inv() else (result shr 1)

            out.add(lat / 1e5 to lng / 1e5)
        }
        return out
    }

    // ---------------------------------------------------------------- HTTP

    class HttpStatusException(val code: Int, message: String) : IOException(message)

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun openConnection(
        urlString: String,
        method: String,
        body: String?,
        headers: Map<String, String>
    ): HttpURLConnection {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", OsmTileFetcher.USER_AGENT)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return conn
    }

    private fun readError(conn: HttpURLConnection): String {
        val raw = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
        val msg = runCatching {
            JSONObject(raw).optJSONObject("error")?.optString("message")
        }.getOrNull()
        return (msg ?: raw).take(300)
    }

    private fun httpRequest(
        urlString: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap()
    ): String {
        val conn = openConnection(urlString, method, body, headers)
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw HttpStatusException(code, "Google Maps HTTP $code: ${readError(conn)}")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpBytes(urlString: String): ByteArray {
        val conn = openConnection(urlString, "GET", null, emptyMap())
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw HttpStatusException(code, "Google Map Tiles HTTP $code: ${readError(conn)}")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
