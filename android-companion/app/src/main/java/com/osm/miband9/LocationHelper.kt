package com.osm.miband9

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class LocationHelper(private val context: Context) {

    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var activeListener: LocationListener? = null

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /**
     * Lấy tọa độ GPS mới nhất. Ưu tiên gọi request vị trí hiện tại (timeout 4s),
     * nếu chưa kịp có fix thì dùng vị trí lastKnown mới nhất từ GPS/Network/Passive.
     */
    @SuppressLint("MissingPermission")
    suspend fun getBestLocation(timeoutMs: Long = 4_000L): Location? {
        if (!hasLocationPermission()) return null

        val lastKnown = getMostRecentLastKnownLocation()
        val now = System.currentTimeMillis()
        if (lastKnown != null && (now - lastKnown.time) <= 15_000L) {
            return lastKnown
        }

        val fresh = withTimeoutOrNull(timeoutMs) {
            requestFreshLocation()
        }
        return fresh ?: lastKnown
    }

    /**
     * Phiên bản nhanh không chặn UI lâu: dùng ngay lastKnown nếu < 2 phút,
     * chỉ chờ tối đa 1.2s khi hoàn toàn chưa có vị trí.
     */
    @SuppressLint("MissingPermission")
    suspend fun getQuickLocation(): Location? {
        if (!hasLocationPermission()) return null
        val lastKnown = getMostRecentLastKnownLocation()
        val now = System.currentTimeMillis()
        if (lastKnown != null && (now - lastKnown.time) <= 120_000L) {
            return lastKnown
        }
        val fresh = withTimeoutOrNull(1_200L) {
            requestFreshLocation()
        }
        return fresh ?: lastKnown
    }

    @SuppressLint("MissingPermission")
    private fun getMostRecentLastKnownLocation(): Location? {
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
                ?: continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshLocation(): Location? {
        val provider = when {
            isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> return null
        }

        return suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    locationManager.getCurrentLocation(
                        provider,
                        signal,
                        context.mainExecutor
                    ) { location ->
                        if (cont.isActive) {
                            cont.resume(location)
                        }
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        locationManager.removeUpdates(this)
                        if (cont.isActive) cont.resume(location)
                    }

                    @Deprecated("Deprecated in Android Q")
                    override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(p: String) = Unit
                    override fun onProviderDisabled(p: String) = Unit
                }
                cont.invokeOnCancellation {
                    runCatching { locationManager.removeUpdates(listener) }
                }
                try {
                    @Suppress("DEPRECATION")
                    locationManager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startUpdates(
        minTimeMs: Long = 1_500L,
        minDistanceM: Float = 5f,
        onLocation: (Location) -> Unit
    ) {
        stopUpdates()
        if (!hasLocationPermission()) return
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                onLocation(location)
            }

            @Deprecated("Deprecated in Android Q")
            override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(p: String) = Unit
            override fun onProviderDisabled(p: String) = Unit
        }
        activeListener = listener
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (isProviderEnabled(provider)) {
                runCatching {
                    locationManager.requestLocationUpdates(
                        provider,
                        minTimeMs,
                        minDistanceM,
                        listener,
                        Looper.getMainLooper()
                    )
                }
            }
        }
    }

    fun stopUpdates() {
        val listener = activeListener ?: return
        activeListener = null
        runCatching { locationManager.removeUpdates(listener) }
    }

    private fun isProviderEnabled(provider: String): Boolean {
        return runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
    }
}
