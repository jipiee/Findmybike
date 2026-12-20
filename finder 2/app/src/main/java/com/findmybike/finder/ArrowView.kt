package com.findmybike.finder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.min

/**
 * Navigation dial. angle = where the bike is relative to straight ahead (degrees, + = right).
 * Far away: a teal arrow on a soft dial. Inside the search area: coral "you're here" rings.
 */
class ArrowView(context: Context) : View(context) {
    var angle: Float? = null
        set(v) { field = v; invalidate() }
    var close = false                       // within the search radius
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val dial = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PRIMARY_SOFT; style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(200, 230, 218); style = Paint.Style.STROKE; strokeWidth = 2 * d }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(160, 205, 188); strokeWidth = 2 * d; strokeCap = Paint.Cap.ROUND }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.PRIMARY; style = Paint.Style.FILL; pathEffect = CornerPathEffect(6 * d)
        setShadowLayer(8 * d, 0f, 3 * d, Color.argb(50, 0, 0, 0))
    }
    private val bikeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BIKE; style = Paint.Style.FILL }
    private val bikeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BIKE; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val idle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(200, 198, 190); style = Paint.Style.STROKE; strokeWidth = 2 * d
        pathEffect = DashPathEffect(floatArrayOf(6 * d, 6 * d), 0f)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.MUTED; textSize = 13 * d; textAlign = Paint.Align.CENTER
    }
    private val path = Path()

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }   // for the arrow's soft shadow

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = min(width, height) * 0.45f
        val a = angle
        if (a == null) {
            c.drawCircle(cx, cy, r, idle)
            c.drawText("no direction yet", cx, cy + 5 * d, label)
            return
        }
        if (close) {
            bikeFill.alpha = 22; c.drawCircle(cx, cy, r, bikeFill)
            bikeFill.alpha = 40; c.drawCircle(cx, cy, r * 0.66f, bikeFill)
            bikeRing.alpha = 120; c.drawCircle(cx, cy, r * 0.66f, bikeRing)
            bikeFill.alpha = 255; c.drawCircle(cx, cy, r * 0.2f, bikeFill)
            return
        }
        // dial with 12 ticks
        c.drawCircle(cx, cy, r, dial); c.drawCircle(cx, cy, r, ring)
        for (i in 0 until 12) {
            c.save(); c.rotate(i * 30f, cx, cy)
            c.drawLine(cx, cy - r + 6 * d, cx, cy - r + (if (i == 0) 16 else 11) * d, tick)
            c.restore()
        }
        // arrow
        c.save(); c.rotate(a, cx, cy)
        path.reset()
        path.moveTo(cx, cy - r * 0.78f)
        path.lineTo(cx + r * 0.42f, cy + r * 0.02f)
        path.lineTo(cx + r * 0.15f, cy + r * 0.02f)
        path.lineTo(cx + r * 0.15f, cy + r * 0.6f)
        path.lineTo(cx - r * 0.15f, cy + r * 0.6f)
        path.lineTo(cx - r * 0.15f, cy + r * 0.02f)
        path.lineTo(cx - r * 0.42f, cy + r * 0.02f)
        path.close()
        c.drawPath(path, arrow)
        c.restore()
    }
}
