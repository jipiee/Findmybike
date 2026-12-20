package com.findmybike.finder

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DEMO of the real app's flow. The pin is set by hand; this service then does what the background
 * detector will do after a real parking: keep recording GPS while you walk away, and after a delay
 * (the real stop rule waits ~2 min) post the "Bike parked" notification with the drawn picture.
 */
class DemoParkingService : Service() {

    companion object {
        const val EXTRA_PIN = "pin_id"
        const val EXTRA_DELAY = "delay_s"
        const val ACTION_NOW = "com.findmybike.finder.NOW"
        const val ACTION_CANCEL = "com.findmybike.finder.CANCEL"
        const val CH_RUN = "demo_running"
        const val CH_PARK = "parking"
        private const val ID_RUN = 1

        fun parkingNotifId(pinId: Long) = (pinId % 1_000_000L).toInt() + 1000

        fun makeChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_RUN, "Recording after parking", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_PARK, "Bike parked", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    private lateinit var lm: LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val path = mutableListOf<Location>()
    private var pinId = -1L
    private var endAtMs = 0L
    private var running = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { if (l.accuracy <= 30f) path.add(l) }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val left = ((endAtMs - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
            if (left == 0L) { finishDemo(); return }
            notifyRunning(left)
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_NOW -> { if (running) finishDemo(); return START_NOT_STICKY }
            ACTION_CANCEL -> { stopAll(); return START_NOT_STICKY }
        }
        makeChannels(this)
        pinId = intent?.getLongExtra(EXTRA_PIN, -1L) ?: -1L
        val delayS = intent?.getIntExtra(EXTRA_DELAY, 60) ?: 60
        endAtMs = SystemClock.elapsedRealtime() + delayS * 1000L
        ServiceCompat.startForeground(this, ID_RUN, runningNotification(delayS.toLong()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        if (!running) {
            running = true
            lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper()) }
            catch (_: Exception) {}
            handler.post(tick)
        }
        return START_NOT_STICKY
    }

    private fun servicePending(action: String, code: Int): PendingIntent =
        PendingIntent.getService(this, code, Intent(this, DemoParkingService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun runningNotification(leftS: Long) = NotificationCompat.Builder(this, CH_RUN)
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setContentTitle("Demo: walk away from the bike")
        .setContentText("Notification in $leftS s · ${path.size} GPS points recorded")
        .setOngoing(true).setOnlyAlertOnce(true)
        .addAction(0, "Send now", servicePending(ACTION_NOW, 1))
        .addAction(0, "Cancel", servicePending(ACTION_CANCEL, 2))
        .build()

    private fun notifyRunning(leftS: Long) {
        if (canNotify()) try { NotificationManagerCompat.from(this).notify(ID_RUN, runningNotification(leftS)) } catch (_: SecurityException) {}
    }

    private fun canNotify() = Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun finishDemo() {
        val pin = PinStore(this).all().firstOrNull { it.id == pinId }
        val me = path.lastOrNull() ?: try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
        val walked = path.toList()
        stopAll()
        if (pin == null) return
        val card = ParkingCard.draw(pin, walked, me)
        ParkNotifier.post(this, pin, card, me, "")
        Feedback.log(this, pin, "notified", me?.let { "%.1f".format(ParkingCard.describe(pin, it)?.first ?: 0f) } ?: "")
    }

    private fun stopAll() {
        running = false
        handler.removeCallbacks(tick)
        if (::lm.isInitialized) try { lm.removeUpdates(listener) } catch (_: Exception) {}
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}

/** "Not parked" button: delete the pin without opening the app. */
class FeedbackReceiver : BroadcastReceiver() {
    companion object { const val NOT_PARKED = "com.findmybike.finder.NOT_PARKED" }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != NOT_PARKED) return
        val id = intent.getLongExtra(DemoParkingService.EXTRA_PIN, -1L)
        val store = PinStore(ctx)
        store.all().firstOrNull { it.id == id }?.let { Feedback.log(ctx, it, "not_parked", "") }
        store.delete(id)
        NotificationManagerCompat.from(ctx).cancel(DemoParkingService.parkingNotifId(id))
    }
}

/** Every button press is a free label: appended to files/feedback.csv inside the app. */
object Feedback {
    fun file(ctx: Context) = File(ctx.filesDir, "feedback.csv")

    fun log(ctx: Context, pin: Pin, kind: String, value: String) {
        val f = file(ctx)
        if (!f.exists()) f.writeText("time_ms,pin_id,pin_source,lat,lon,event,value\n")
        f.appendText("${System.currentTimeMillis()},${pin.id},${pin.source},${pin.lat},${pin.lon},$kind,$value\n")
    }

    fun read(ctx: Context): String = file(ctx).let { if (it.exists()) it.readText() else "(no feedback yet)" }
}
