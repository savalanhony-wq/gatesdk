package com.example.sensornode

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONObject

object DeviceInfo {
    fun battery(c: Context): JSONObject {
        val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val o = JSONObject()
        if (i == null) return o
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        o.put("percent", if (level >= 0 && scale > 0) level * 100 / scale else -1)
        o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
        o.put("tempC", i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
        return o
    }

    fun name(): String = "${Build.MANUFACTURER} ${Build.MODEL}"
}

class Torch(private val c: Context) {
    private val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val id: String? = try {
        cm.cameraIdList.firstOrNull {
            val ch = cm.getCameraCharacteristics(it)
            ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    } catch (e: Exception) { null }

    fun set(on: Boolean): Boolean {
        val cam = id ?: return false
        return try { cm.setTorchMode(cam, on); true } catch (e: Exception) { false }
    }
}

object Haptics {
    @Suppress("DEPRECATION")
    fun vibrate(c: Context, ms: Long): Boolean {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31)
            (c.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (!v.hasVibrator()) return false
        v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10, 5000), VibrationEffect.DEFAULT_AMPLITUDE))
        return true
    }
}

/** GPS / network location updates pushed to [sink] as JSON text. All calls on the handler thread. */
class LocationFeed(private val c: Context, private val handler: Handler, private val sink: (String) -> Unit) {
    private val lm = c.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var started = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val o = JSONObject().put("type", "location")
                .put("lat", l.latitude).put("lon", l.longitude)
                .put("acc", if (l.hasAccuracy()) l.accuracy.toDouble() else JSONObject.NULL)
                .put("alt", if (l.hasAltitude()) l.altitude else JSONObject.NULL)
                .put("speed", if (l.hasSpeed()) l.speed.toDouble() else JSONObject.NULL)
                .put("bearing", if (l.hasBearing()) l.bearing.toDouble() else JSONObject.NULL)
                .put("provider", l.provider ?: "")
                .put("t", l.time)
            sink(o.toString())
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun isStarted() = started

    /** Returns false when the permission is missing or no provider is available. */
    fun start(): Boolean {
        if (started) return true
        var ok = false
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0f, listener, handler.looper)
                    ok = true
                }
            } catch (e: SecurityException) { return false } catch (e: Exception) { }
        }
        started = ok
        return ok
    }

    fun stop() {
        if (!started) return
        try { lm.removeUpdates(listener) } catch (e: Exception) { }
        started = false
    }
}
