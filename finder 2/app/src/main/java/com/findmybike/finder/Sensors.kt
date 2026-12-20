package com.findmybike.finder

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.graphics.Color
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Compass heading in degrees from TRUE north.
 * cameraMode = true: the direction the back camera looks (phone held upright).
 * cameraMode = false: picks automatically — phone flat: direction of the phone's top edge;
 *                     phone upright: direction the back of the phone faces.
 */
class Heading(context: Context, private val cameraMode: Boolean, private val onChange: (Float) -> Unit) :
    SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val r = FloatArray(9)
    private val rRemap = FloatArray(9)
    private val o = FloatArray(3)
    private var sinS = 0.0; private var cosS = 1.0; private var started = false
    var declination = 0f              // magnetic -> true north, set from the current GPS position
    var degrees = 0f; private set
    var accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH; private set
    val available get() = rot != null

    fun start() { rot?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }
    fun stop() = sm.unregisterListener(this)

    fun updateDeclination(loc: Location) {
        declination = GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(),
            loc.altitude.toFloat(), System.currentTimeMillis()).declination
    }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(r, e.values)
        // r[8] = how much the screen faces up. Upright phone (|r[8]| small) -> use the camera direction.
        val upright = cameraMode || abs(r[8]) < 0.6f
        if (upright) {
            SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_X, SensorManager.AXIS_Z, rRemap)
            SensorManager.getOrientation(rRemap, o)
        } else {
            SensorManager.getOrientation(r, o)
        }
        val az = Math.toDegrees(o[0].toDouble())
        // smooth on the circle (no jump at 359 -> 0)
        val a = if (started) 0.15 else 1.0; started = true
        sinS = (1 - a) * sinS + a * sin(Math.toRadians(az))
        cosS = (1 - a) * cosS + a * cos(Math.toRadians(az))
        val smooth = Math.toDegrees(atan2(sinS, cosS)).toFloat()
        degrees = ((smooth + declination) % 360f + 360f) % 360f
        onChange(degrees)
    }

    override fun onAccuracyChanged(s: Sensor?, acc: Int) { accuracy = acc }
}

/** GPS fixes once per second, plus averaging for "I parked here". */
/** How good the GPS signal is right now, for the status line. */
enum class GpsLevel(val color: Int, val word: String) {
    OFF(Color.rgb(136, 135, 128), "off"),
    NONE(Color.rgb(226, 75, 74), "no signal"),
    WEAK(Color.rgb(239, 159, 39), "weak"),
    OK(Color.rgb(99, 153, 34), "OK"),
    GOOD(Color.rgb(15, 110, 86), "good")
}

class Gps(context: Context, private val onFix: (Location) -> Unit) {
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    var last: Location? = null; private set
    /** Satellites the phone can see / is using for its position (from GnssStatus). */
    var satsSeen = 0; private set
    var satsUsed = 0; private set

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
            satsSeen = status.satelliteCount; satsUsed = used
        }
        override fun onStopped() { satsSeen = 0; satsUsed = 0 }
    }

    /** Level + one-line description, e.g. "GPS good · ±4 m · 14 satellites". */
    fun signal(): Pair<GpsLevel, String> {
        val on = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        if (!on) return GpsLevel.OFF to "GPS is off: turn on Location in the phone's settings"
        val l = last; val age = fixAgeS()
        val sats = if (satsSeen > 0) " · using $satsUsed of $satsSeen satellites" else ""
        if (l == null) return GpsLevel.NONE to "No GPS signal yet$sats (go outside, away from buildings)"
        if (age != null && age > 10) return GpsLevel.NONE to "GPS signal lost %.0f s ago$sats".format(age)
        val level = when {
            l.accuracy <= 10f -> GpsLevel.GOOD
            l.accuracy <= 25f -> GpsLevel.OK
            else -> GpsLevel.WEAK
        }
        return level to "GPS ${level.word} · ±%.0f m$sats".format(l.accuracy)
    }
    private var avg: MutableList<Location>? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            last = l
            avg?.add(l)
            onFix(l)
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean = try {
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        try { lm.registerGnssStatusCallback(gnss, Handler(Looper.getMainLooper())) } catch (_: Exception) {}
        true
    } catch (e: Exception) { false }

    fun stop() {
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        try { lm.unregisterGnssStatusCallback(gnss) } catch (_: Exception) {}
    }

    fun fixAgeS(): Double? = last?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1e9 }

    /**
     * Collects fixes for [seconds] and returns a weighted average (weight = 1/accuracy²),
     * with its combined accuracy. Null if no fix arrived.
     */
    fun average(seconds: Int, done: (lat: Double, lon: Double, accM: Float, n: Int) -> Unit, fail: () -> Unit) {
        avg = mutableListOf()
        Handler(Looper.getMainLooper()).postDelayed({
            val fixes = avg.orEmpty().filter { it.hasAccuracy() && it.accuracy > 0f }
            avg = null
            if (fixes.isEmpty()) { fail(); return@postDelayed }
            var w = 0.0; var la = 0.0; var lo = 0.0
            fixes.forEach { val wi = 1.0 / (it.accuracy * it.accuracy); w += wi; la += wi * it.latitude; lo += wi * it.longitude }
            // independent-fix formula would be too optimistic (GPS errors are correlated over seconds),
            // so report the best single-fix accuracy instead
            done(la / w, lo / w, fixes.minOf { it.accuracy }, fixes.size)
        }, seconds * 1000L)
    }
}
