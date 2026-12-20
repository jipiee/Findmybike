package com.findmybike.finder

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Location
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Posts the "Bike parked" notification (picture + Navigate / Wrong spot / Not parked). */
object ParkNotifier {

    fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Engine fix -> Location, so ParkingCard can draw it. */
    fun loc(f: ParkEngine.Fix?): Location? = f?.let {
        Location("gps").apply { latitude = it.lat; longitude = it.lon; accuracy = it.acc }
    }

    fun post(ctx: Context, pin: Pin, card: Bitmap, me: Location?, note: String) {
        val nid = DemoParkingService.parkingNotifId(pin.id)
        fun activity(action: String, code: Int) = PendingIntent.getActivity(ctx, nid * 10 + code,
            Intent(ctx, MainActivity::class.java).setAction(action).putExtra(DemoParkingService.EXTRA_PIN, pin.id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notParked = PendingIntent.getBroadcast(ctx, nid * 10 + 3,
            Intent(ctx, FeedbackReceiver::class.java).setAction(FeedbackReceiver.NOT_PARKED).putExtra(DemoParkingService.EXTRA_PIN, pin.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(pin.timeMs))
        val where = ParkingCard.describe(pin, me)?.let { (d, dir) -> "About ${Geo.formatDistance(d)} $dir of you" } ?: "Tap to navigate"
        val n = NotificationCompat.Builder(ctx, DemoParkingService.CH_PARK)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("Bike parked at $time")
            .setContentText("$where · ±%.0f m".format(pin.accM) + note)
            .setLargeIcon(card)
            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(card).bigLargeIcon(null as Bitmap?)
                .showBigPictureWhenCollapsed(true))
            .setContentIntent(activity(MainActivity.ACTION_NAVIGATE, 1))
            .addAction(0, "Navigate", activity(MainActivity.ACTION_NAVIGATE, 1))
            .addAction(0, "Wrong spot", activity(MainActivity.ACTION_WRONG, 2))
            .addAction(0, "Not parked", notParked)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        if (canNotify(ctx)) try { NotificationManagerCompat.from(ctx).notify(nid, n) } catch (_: SecurityException) {}
    }

    /** Engine found a parking: save the pin (selected), draw the picture, notify. Returns the pin. */
    fun onParked(ctx: Context, r: ParkEngine.Result, source: String, note: String): Pin {
        val t = if (r.utcMs > 0) r.utcMs else System.currentTimeMillis()
        val label = if (source == "auto") "Parked " else "Replay "
        val pin = Pin(System.currentTimeMillis(), label + SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(t)),
            r.lat, r.lon, r.accM, t, source)
        PinStore(ctx).add(pin)
        val path = r.pathAfter.mapNotNull { loc(it) }
        val me = loc(r.me)
        post(ctx, pin, ParkingCard.draw(pin, path, me), me, note)
        Feedback.log(ctx, pin, "detected", if (r.pushed) "pushed" else "")
        return pin
    }
}
