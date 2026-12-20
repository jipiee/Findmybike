package com.findmybike.finder

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/**
 * Automatic parking detection on the phone, built to cost almost nothing when you're not riding.
 *
 *   SLEEP   phone still for 2 min -> accelerometer off; only the hardware significant-motion
 *           sensor is armed (it wakes us when you start moving). CPU can sleep.
 *   WATCH   moving: accelerometer at 25 Hz, *batched* in the sensor chip and delivered every
 *           ~20 s (wake-up sensor, so nothing is lost). No wake lock. ParkEngine checks pedalling.
 *   ACTIVE  engine wants GPS (pedalling seen / riding / waiting after parking): wake lock,
 *           accelerometer at 100 Hz, GPS 1 Hz. Riding is allowed to cost battery.
 */
class AutoParkService : Service(), SensorEventListener, ParkEngine.Listener {

    companion object {
        @Volatile var running = false
            private set
        @Volatile var status = "Off"
            private set
        private const val CH = "auto_detect"
        private const val ID = 2
        const val ACTION_STOP = "com.findmybike.finder.AUTO_STOP"

        private const val STILL_STD = 0.3      // m/s²: std of |a| within a second below this = phone at rest
        private const val STILL_FOR_S = 120.0  // this long at rest -> SLEEP

        fun start(ctx: Context) = androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, AutoParkService::class.java))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, AutoParkService::class.java).setAction(ACTION_STOP))
    }

    private enum class Power { SLEEP, WATCH, ACTIVE }

    private lateinit var sm: SensorManager
    private lateinit var lm: LocationManager
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler            // the engine only ever runs on this thread
    private var wake: PowerManager.WakeLock? = null
    private val engine = ParkEngine(this)
    private val logFile by lazy { File(filesDir, "auto_log.txt") }

    private var power = Power.WATCH
    private var accel: Sensor? = null
    private var accelIsWakeUp = false
    private var sigMotion: Sensor? = null
    // per-second rest check (in WATCH)
    private var curSec = Long.MIN_VALUE
    private var n = 0
    private var sum = 0.0
    private var sumSq = 0.0
    private var stillSince = Double.NaN

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val t = l.elapsedRealtimeNanos / 1e9
            handler.post { engine.onGps(t, l.latitude, l.longitude, l.accuracy, if (l.hasSpeed()) l.speed else 0f, l.time) }
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val motionTrigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            handler.post { if (running && power == Power.SLEEP) { onLog(0.0, "movement -> watching"); enterWatch() } }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { shutdown(); return START_NOT_STICKY }
        if (running) return START_STICKY
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Automatic parking detection", NotificationManager.IMPORTANCE_LOW))
        DemoParkingService.makeChannels(this)
        status = "Watching for pedalling"
        try {
            ServiceCompat.startForeground(this, ID, ongoing(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: Exception) {           // e.g. location permission missing
            status = "Off"; stopSelf(); return START_NOT_STICKY
        }
        running = true
        thread = HandlerThread("park-engine").apply { start() }
        handler = Handler(thread.looper)
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FindMyBike:ride")
        // A wake-up accelerometer batches in the sensor chip and wakes the CPU itself when its buffer fills.
        val wakeUp = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
        accelIsWakeUp = wakeUp != null
        accel = wakeUp ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        sigMotion = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        onLog(0.0, "auto detection started (wake-up accelerometer: $accelIsWakeUp, buffer ${accel?.fifoMaxEventCount ?: 0} samples, significant motion: ${sigMotion != null})")
        handler.post { enterWatch() }
        return START_STICKY
    }

    // ---------- power modes (engine thread) ----------

    private fun setAccel(periodUs: Int, latencyUs: Int) {
        sm.unregisterListener(this)
        accel?.let { sm.registerListener(this, it, periodUs, latencyUs, handler) }
    }

    private fun enterWatch() {
        power = Power.WATCH
        stillSince = Double.NaN
        setAccel(40_000, 20_000_000)                              // 25 Hz, delivered in ~20 s batches
        if (accelIsWakeUp) releaseWake() else holdWake()        // without a wake-up sensor, samples would be lost asleep
        setStatus("Watching for pedalling")
    }

    private fun enterSleep() {
        val s = sigMotion ?: return                              // no such sensor: just keep watching
        power = Power.SLEEP
        sm.unregisterListener(this)
        sm.requestTriggerSensor(motionTrigger, s)
        releaseWake()
        onLog(0.0, "phone still for 2 min -> sleeping until it moves")
        setStatus("Phone still, sleeping")
    }

    private fun enterActive() {
        power = Power.ACTIVE
        sigMotion?.let { sm.cancelTriggerSensor(motionTrigger, it) }
        holdWake()
        setAccel(10_000, 0)                                      // 100 Hz, like the collector app
    }

    private fun holdWake() { wake?.let { if (!it.isHeld) it.acquire() } }
    private fun releaseWake() { wake?.let { if (it.isHeld) it.release() } }

    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp / 1e9
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        engine.onAccel(t, x, y, z)                               // already on the engine thread
        if (power != Power.WATCH) return
        // rest check: every second, std of |a|
        val sec = Math.floor(t).toLong()
        if (sec != curSec) {
            if (n > 1) {
                val std = sqrt(maxOf(0.0, (sumSq - sum * sum / n) / (n - 1)))
                if (std < STILL_STD) { if (stillSince.isNaN()) stillSince = curSec.toDouble() } else stillSince = Double.NaN
                if (!stillSince.isNaN() && sec - stillSince >= STILL_FOR_S && !engine.gpsWanted()) {
                    curSec = Long.MIN_VALUE; n = 0; enterSleep(); return
                }
            }
            curSec = sec; n = 0; sum = 0.0; sumSq = 0.0
        }
        val m = sqrt((x * x + y * y + z * z).toDouble())
        n++; sum += m; sumSq += m * m
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- ParkEngine.Listener (engine thread) ----------

    override fun onState(s: ParkEngine.State, msg: String) { if (power != Power.SLEEP) setStatus(msg) }

    private fun setStatus(msg: String) {
        if (msg == status) return
        status = msg
        if (ParkNotifier.canNotify(this)) try { NotificationManagerCompat.from(this).notify(ID, ongoing()) } catch (_: SecurityException) {}
    }

    @SuppressLint("MissingPermission")
    override fun onGpsNeeded(on: Boolean) {
        if (on) enterActive() else if (running) enterWatch()
        try {
            if (on) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, thread.looper)
            else lm.removeUpdates(gpsListener)
        } catch (_: Exception) {}
    }

    override fun onParked(r: ParkEngine.Result) {
        val pushed = if (r.pushed) " · pushed to the rack" else ""
        Handler(Looper.getMainLooper()).post { ParkNotifier.onParked(this, r, "auto", pushed) }
    }

    override fun onLog(t: Double, msg: String) {
        val line = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + "  " + msg + "\n"
        try { logFile.appendText(line) } catch (_: Exception) {}
    }

    // ---------- lifecycle ----------

    private fun ongoing() = NotificationCompat.Builder(this, CH)
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setContentTitle("Find My Bike: auto parking detection")
        .setContentText(status)
        .setOngoing(true).setOnlyAlertOnce(true)
        .addAction(0, "Turn off", PendingIntent.getService(this, 7,
            Intent(this, AutoParkService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        .build()

    private fun shutdown() {
        if (running) {
            running = false
            sm.unregisterListener(this)
            sigMotion?.let { sm.cancelTriggerSensor(motionTrigger, it) }
            try { lm.removeUpdates(gpsListener) } catch (_: Exception) {}
            releaseWake()
            onLog(0.0, "auto detection stopped")
            thread.quitSafely()
        }
        status = "Off"
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { if (running) shutdown(); super.onDestroy() }
}
