package top.lizhixing.cammerphone.protocol.gb28181

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Android 平台定位源：仅在平台订阅 MobilePosition 期间监听定位。
 * 优先使用 GPS，同时监听网络/融合/被动定位，保证室内或 GPS 未锁定时也能上报最近位置。
 */
class AndroidGpsSource(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    companion object {
        private const val TAG = "GbGps"
        private const val MIN_UPDATE_INTERVAL_MS = 1000L
        const val MAX_FIX_AGE_MS = 10 * 60 * 1000L
        private const val FUSED_PROVIDER_NAME = "fused"
    }

    private val lock = Any()
    private val locationManager: LocationManager? by lazy {
        runCatching {
            context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }.getOrNull()
    }
    @Volatile
    private var latest: GpsFix? = null
    private var started = false
    private var permissionWarned = false
    private var providerWarned = false
    private var locationDisabledWarned = false

    private val listener = LocationListener { location ->
        updateFromLocation(location)
    }

    fun current(): GpsFix? = latest

    fun isStarted(): Boolean = synchronized(lock) { started }

    /** 开始监听；已开始则直接返回 true。没有权限/定位开关关闭时返回 false 并记录一次提示。 */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val lm = locationManager
        if (lm == null) {
            warnOnce("定位服务不可用") { onLog("GPS 定位服务不可用") }
            return false
        }
        synchronized(lock) {
            if (started) return true
            if (!hasLocationPermission()) {
                if (!permissionWarned) {
                    permissionWarned = true
                    val message = "未授予定位权限，请在系统权限中允许定位"
                    Log.w(TAG, message)
                    onLog("GPS $message")
                }
                return false
            }
            permissionWarned = false
            if (!isLocationEnabled(lm)) {
                if (!locationDisabledWarned) {
                    locationDisabledWarned = true
                    val message = "系统定位开关未开启，请打开位置信息"
                    Log.w(TAG, message)
                    onLog("GPS $message")
                }
                return false
            }
            locationDisabledWarned = false
            seedLastKnown(lm)
            val providers = availableProviders(lm)
            if (providers.isEmpty()) {
                if (!providerWarned) {
                    providerWarned = true
                    val message = "没有可用的定位服务提供者"
                    Log.w(TAG, message)
                    onLog("GPS $message")
                }
                return false
            }
            var registered = 0
            for (provider in providers) {
                try {
                    lm.requestLocationUpdates(
                        provider,
                        MIN_UPDATE_INTERVAL_MS,
                        0f,
                        listener,
                        Looper.getMainLooper(),
                    )
                    registered++
                } catch (e: Throwable) {
                    Log.w(TAG, "requestLocationUpdates($provider) failed: ${e.message}")
                }
            }
            if (registered == 0) {
                if (!providerWarned) {
                    providerWarned = true
                    val message = "注册定位监听失败"
                    Log.w(TAG, message)
                    onLog("GPS $message")
                }
                return false
            }
            providerWarned = false
            started = true
            val current = latest
            Log.i(
                TAG,
                "location started providers=${providers.joinToString(",")} " +
                    "last=${current?.let { "${it.latitude},${it.longitude}@${it.timeMs}" } ?: "-"}",
            )
            return true
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            runCatching { locationManager?.removeUpdates(listener) }
            Log.i(TAG, "location stopped")
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun isLocationEnabled(lm: LocationManager): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF,
            ) != Settings.Secure.LOCATION_MODE_OFF
        }
    }.getOrDefault(false)

    private fun availableProviders(lm: LocationManager): List<String> {
        val enabled = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        val desired = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            FUSED_PROVIDER_NAME,
            LocationManager.PASSIVE_PROVIDER,
        )
        return desired.filter { it in enabled }
    }

    @SuppressLint("MissingPermission")
    private fun seedLastKnown(lm: LocationManager) {
        val providers = runCatching { lm.getProviders(false) }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        for (provider in providers) {
            val location = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            // 系统缓存可能停留数天，过期坐标不当作当前位置上报；等待本次监听的新定位。
            if (location.time > 0 && now - location.time > MAX_FIX_AGE_MS) continue
            updateFromLocation(location)
        }
    }

    private fun updateFromLocation(location: Location) {
        val fix = runCatching {
            val latitude = location.latitude
            val longitude = location.longitude
            GpsFix(
                latitude = latitude,
                longitude = longitude,
                timeMs = if (location.time > 0) location.time else System.currentTimeMillis(),
                speedKmh = if (location.hasSpeed()) location.speed.toDouble() * 3.6 else 0.0,
                directionDeg = if (location.hasBearing()) location.bearing.toDouble() else 0.0,
                altitudeMeters = if (location.hasAltitude()) location.altitude else 0.0,
                accuracyMeters = if (location.hasAccuracy()) location.accuracy else Float.MAX_VALUE,
                provider = location.provider,
            )
        }.getOrNull() ?: return
        if (!fix.valid) return
        synchronized(lock) {
            if (isBetter(fix, latest)) latest = fix
        }
    }

    private fun isBetter(candidate: GpsFix, current: GpsFix?): Boolean {
        if (current == null) return true
        if (candidate.timeMs > current.timeMs + 1000L) return true
        if (current.timeMs > candidate.timeMs + 1000L) return false
        if (candidate.accuracyMeters < current.accuracyMeters) return true
        if (candidate.provider == LocationManager.GPS_PROVIDER &&
            current.provider != LocationManager.GPS_PROVIDER
        ) {
            return true
        }
        return false
    }

    private fun warnOnce(message: String, notify: () -> Unit) {
        if (!providerWarned) {
            providerWarned = true
            Log.w(TAG, message)
            notify()
        }
    }
}
