package com.findmybike.finder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Location
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Draws the offline "where is my bike" picture for the notification: north up, distance rings,
 * the walked path (dashed), the bike pin with its uncertainty circle, and you. No map tiles needed.
 */
object ParkingCard {

    private const val W = 1024
    private const val H = 560

    private val BG = Color.rgb(247, 246, 242)
    private val RING = Color.rgb(180, 178, 169)
    private val TEXT = Color.rgb(68, 68, 65)
    private val YOU = Color.rgb(83, 74, 183)
    private val BIKE = Color.rgb(216, 90, 48)

    /** Distance (m) and compass word ("north-east") from you to the bike, or null if you are unknown. */
    fun describe(pin: Pin, me: Location?): Pair<Float, String>? {
        if (me == null) return null
        val (d, b) = Geo.distanceAndBearing(me.latitude, me.longitude, pin.lat, pin.lon)
        val words = arrayOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")
        return d to words[(((b + 22.5f) / 45f).toInt()) % 8]
    }

    fun draw(pin: Pin, path: List<Location>, me: Location?): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // local flat-earth coordinates in metres around the pin (fine for a few km)
        val kx = 111_320.0 * cos(Math.toRadians(pin.lat))
        val ky = 110_574.0
        fun east(l: Double) = ((l - pin.lon) * kx).toFloat()
        fun north(l: Double) = ((l - pin.lat) * ky).toFloat()

        // centre on you if known (like a radar), otherwise on the bike
        val cxM = me?.let { east(it.longitude) } ?: 0f
        val cyM = me?.let { north(it.latitude) } ?: 0f
        var far = 15f
        far = max(far, hypot(-cxM, -cyM) + pin.accM)
        path.forEach { far = max(far, hypot(east(it.longitude) - cxM, north(it.latitude) - cyM)) }

        val steps = floatArrayOf(5f, 10f, 20f, 50f, 100f, 200f, 500f, 1000f, 2000f, 5000f, 10000f)
        val step = steps.firstOrNull { 2 * it >= far } ?: steps.last()
        val cx = W / 2f
        val cy = H / 2f + 10f
        val scale = (min(W, H) / 2f - 40f) / (2 * step)          // px per metre: outer ring fits
        fun px(eM: Float) = cx + (eM - cxM) * scale
        fun py(nM: Float) = cy - (nM - cyM) * scale

        // background
        p.color = BG; c.drawRoundRect(RectF(0f, 0f, W.toFloat(), H.toFloat()), 28f, 28f, p)

        // rings
        p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.color = RING
        p.pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
        c.drawCircle(cx, cy, step * scale, p)
        c.drawCircle(cx, cy, 2 * step * scale, p)
        p.pathEffect = null; p.style = Paint.Style.FILL
        p.color = TEXT; p.textSize = 24f
        c.drawText(Geo.formatDistance(step), cx + step * scale + 8f, cy - 6f, p)
        c.drawText(Geo.formatDistance(2 * step), cx + 2 * step * scale + 8f, cy - 6f, p)

        // walked path
        if (path.size >= 2) {
            val pp = Path()
            path.forEachIndexed { i, l ->
                val x = px(east(l.longitude)); val y = py(north(l.latitude))
                if (i == 0) pp.moveTo(x, y) else pp.lineTo(x, y)
            }
            p.style = Paint.Style.STROKE; p.strokeWidth = 6f; p.color = YOU
            p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
            p.pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
            c.drawPath(pp, p)
            p.pathEffect = null; p.style = Paint.Style.FILL
        }

        // bike: uncertainty circle + marker
        val bx = px(0f); val by = py(0f)
        p.color = Color.argb(45, 216, 90, 48)
        c.drawCircle(bx, by, max(pin.accM * scale, 26f), p)
        p.color = BIKE; c.drawCircle(bx, by, 26f, p)
        p.color = Color.WHITE; p.textSize = 30f; p.typeface = Typeface.DEFAULT_BOLD
        p.textAlign = Paint.Align.CENTER
        c.drawText("B", bx, by + 11f, p)
        p.color = TEXT; p.textSize = 26f; p.typeface = Typeface.DEFAULT
        c.drawText("your bike", bx, by - 38f, p)

        // you
        if (me != null) {
            p.color = Color.WHITE; c.drawCircle(cx, cy, 17f, p)
            p.color = YOU; c.drawCircle(cx, cy, 13f, p)
            p.color = TEXT; c.drawText("you", cx, cy + 46f, p)
        }

        // north arrow
        p.textAlign = Paint.Align.CENTER; p.textSize = 30f; p.typeface = Typeface.DEFAULT_BOLD
        c.drawText("N", 50f, 48f, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 4f
        c.drawLine(50f, 60f, 50f, 110f, p)
        c.drawLine(40f, 74f, 50f, 60f, p); c.drawLine(60f, 74f, 50f, 60f, p)
        p.style = Paint.Style.FILL; p.typeface = Typeface.DEFAULT

        // caption
        p.textAlign = Paint.Align.LEFT; p.textSize = 26f; p.color = TEXT
        val caption = describe(pin, me)?.let { (d, dir) -> "≈ ${Geo.formatDistance(d)} $dir of you" } ?: "your position unknown"
        c.drawText(caption, 28f, H - 26f, p)
        return bmp
    }
}
