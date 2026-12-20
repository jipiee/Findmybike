package com.findmybike.finder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.tan

/**
 * Drawn on top of the camera preview:
 *  - a marker where the pin is (from compass + GPS), or an edge arrow if it's off screen;
 *  - boxes around detected bicycles. Bikes in the pin's direction (within the search
 *    angle) are highlighted as "likely", the rest are drawn thin.
 *
 * Geometry: the camera frame (frameW x frameH, upright) is scaled to fill the view
 * (PreviewView FILL_CENTER). The frame's horizontal field of view is [hfovDeg].
 * A direction rel degrees right of the camera axis lands at x = cx + f * tan(rel),
 * with f = (frameW * scale / 2) / tan(hfov / 2) in screen pixels.
 */
class OverlayView(context: Context) : View(context) {
    companion object {
        /**
         * The best-scoring bike in view is highlighted only if it leads the second best by this much.
         * Calibrated on 15 photos of your rack: photo similarity alone picks the right bike ~64 % of the
         * time; with a lead of >= 0.04 it is shown in ~63 % of views and right ~69 % of the time.
         * Photo scores alone are never "sure": your bike is named only when its text (e.g. CELLO) is read on it.
         */
        const val MARGIN = 0.04f
        /** Only confident detections can be "best match" (a false "bicycle" on the pavement scored 87 %). */
        const val BEST_MIN_DET = 0.55f
    }
    var hfovDeg = 60f
    var frameW = 0; var frameH = 0
    var bikes: List<Bike> = emptyList()
    var relDeg: Float? = null           // pin direction relative to camera axis (+ = right)
    var distanceM = 0f
    var searchAngleDeg = 15f            // half-width of the "likely" sector
    var message = ""
    var bikeName = "My bike"
    var inSearchArea = false            // closer than the GPS error: direction to the pin is meaningless
    var radiusM = 5f
    var sessionBest = 0f                // best look-alike seen since the camera opened
    var showAll = true                  // false: draw only the best match to the user's bike
    var onBikeTapped: ((Bike) -> Unit)? = null

    init {
        setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_UP) {
                val (fx, fy) = toFrame(e.x, e.y)
                visibleBikes().ownerOf(fx, fy)?.let { onBikeTapped?.invoke(it); v.performClick() }
            }
            true
        }
    }

    private val density = context.resources.displayMetrics.density
    private val LIKELY = Color.rgb(93, 202, 165)
    private val likely = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LIKELY; style = Paint.Style.STROKE; strokeWidth = 4 * density }
    private val mine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BIKE; style = Paint.Style.STROKE; strokeWidth = 6 * density }
    private val other = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 2 * density }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BIKE; style = Paint.Style.FILL }
    private val sector = Paint().apply { color = Color.argb(40, 216, 90, 48); style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14 * density; typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 22 * density; typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL); textAlign = Paint.Align.CENTER }
    private val mid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 255, 255, 255); textSize = 14 * density; textAlign = Paint.Align.CENTER }
    private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /** Text on a rounded translucent pill; (x, y) = centre of the pill. */
    private fun pill(c: Canvas, t: String, x: Float, y: Float, p: Paint, bg: Int) {
        val padX = 14 * density; val padY = 8 * density
        val w = p.measureText(t); val fm = p.fontMetrics; val h = fm.descent - fm.ascent
        val left = when (p.textAlign) { Paint.Align.CENTER -> x - w / 2; else -> x }
        val r = RectF(left - padX, y - h / 2 - padY, left + w + padX, y + h / 2 + padY)
        pillBg.color = bg; c.drawRoundRect(r, r.height() / 2, r.height() / 2, pillBg)
        c.drawText(t, x, y - (fm.ascent + fm.descent) / 2, p)
    }

    private fun scale(): Float = if (frameW == 0 || frameH == 0) 1f else max(width / frameW.toFloat(), height / frameH.toFloat())
    private fun focalPx(): Float {
        val w = (if (frameW > 0) frameW * scale() else width.toFloat())
        return (w / 2f) / tan(Math.toRadians(hfovDeg / 2.0)).toFloat()
    }
    private fun xForAngle(rel: Float): Float = width / 2f + focalPx() * tan(Math.toRadians(rel.toDouble())).toFloat()
    private fun angleForX(x: Float): Float = Math.toDegrees(atan(((x - width / 2f) / focalPx()).toDouble())).toFloat()

    /** Frame box -> screen box (FILL_CENTER: scale up, crop the overflow equally on both sides). */
    private fun toScreen(b: RectF): RectF {
        val s = scale()
        val dx = (width - frameW * s) / 2f; val dy = (height - frameH * s) / 2f
        return RectF(b.left * s + dx, b.top * s + dy, b.right * s + dx, b.bottom * s + dy)
    }

    /** Screen point -> frame point (inverse of [toScreen]). */
    private fun toFrame(x: Float, y: Float): Pair<Float, Float> {
        val s = scale()
        val dx = (width - frameW * s) / 2f; val dy = (height - frameH * s) / 2f
        return (x - dx) / s to (y - dy) / s
    }

    /** Best look-alike in view, if it's also the best seen since the camera opened. */
    private fun bestBike(): Bike? {
        val scored = bikes.filter { it.match != null && it.score >= BEST_MIN_DET }
        scored.firstOrNull { it.sure }?.let { return it }                  // your text read on it
        if (scored.size < 2) return null                                   // nothing to compare against
        val s = scored.sortedByDescending { it.match!! }
        return s[0].takeIf { it.match!! - s[1].match!! >= MARGIN }
    }

    /** Boxes that are drawn (and can be tapped): all bikes, or only the best match. */
    private fun visibleBikes(): List<Bike> = if (showAll) bikes else listOfNotNull(bestBike())

    override fun onDraw(c: Canvas) {
        val rel = relDeg
        // search sector + pin marker
        if (rel != null && inSearchArea) {
            pill(c, "Your bike is within ~${Geo.formatDistance(radiusM)}", width / 2f, height * 0.25f, big, Color.argb(170, 0, 0, 0))
            pill(c, "Pan over the bikes · tap yours to confirm", width / 2f, height * 0.25f + 44 * density, mid, Color.argb(130, 0, 0, 0))
        } else if (rel != null) {
            val halfVisible = angleForX(width.toFloat())
            if (abs(rel) <= halfVisible) {
                val x = xForAngle(rel)
                val xl = xForAngle((rel - searchAngleDeg).coerceAtLeast(-89f))
                val xr = xForAngle((rel + searchAngleDeg).coerceAtMost(89f))
                c.drawRect(xl.coerceIn(0f, width.toFloat()), 0f, xr.coerceIn(0f, width.toFloat()), height.toFloat(), sector)
                path.reset()                                  // downward triangle at the top
                path.moveTo(x, height * 0.30f); path.lineTo(x - 22 * density, height * 0.24f); path.lineTo(x + 22 * density, height * 0.24f); path.close()
                c.drawPath(path, marker)
                pill(c, "Bike · ${Geo.formatDistance(distanceM)}", x, height * 0.25f, big, Color.argb(170, 0, 0, 0))
            } else {
                val right = rel > 0
                val x = if (right) width - 40 * density else 40 * density
                val y = height / 2f
                path.reset()
                if (right) { path.moveTo(x + 24 * density, y); path.lineTo(x - 10 * density, y - 30 * density); path.lineTo(x - 10 * density, y + 30 * density) }
                else { path.moveTo(x - 24 * density, y); path.lineTo(x + 10 * density, y - 30 * density); path.lineTo(x + 10 * density, y + 30 * density) }
                path.close(); c.drawPath(path, marker)
                pill(c, "Turn ${if (right) "right" else "left"} · ${Geo.formatDistance(distanceM)}", width / 2f, height * 0.25f, big, Color.argb(170, 0, 0, 0))
            }
        }
        // bicycles: coral = the best look-alike in view, if it's also the best seen since the camera
        // opened (one bike is usually in view at a time, so compare across the whole look-around)
        val best = bestBike()
        if (!showAll && best == null && bikes.isNotEmpty()) {
            mid.color = Color.WHITE
            pill(c, "Looking for your bike… (${bikes.size} other bike${if (bikes.size == 1) "" else "s"} hidden)",
                width / 2f, height - 170 * density, mid, Color.argb(150, 0, 0, 0))
            mid.color = Color.argb(230, 255, 255, 255)
        }
        visibleBikes().forEach { b ->
            val r = toScreen(b.box)
            val isLikely = !inSearchArea && rel != null && abs(Geo.angleDiff(angleForX(r.centerX()), rel)) <= searchAngleDeg

            val label = when {
                b === best -> (if (b.sure) "$bikeName" else "best match %.0f%%".format((b.match ?: 0f) * 100)) +
                    (b.cue?.let { " · $it" } ?: "")
                b.match != null -> (if (isLikely) "likely · " else "") + "look-alike %.0f%%".format(b.match * 100)
                else -> (if (isLikely) "likely " else "") + "bike %.0f%%".format(b.score * 100)
            }
            val edge = b.edge; val fill = b.fill
            if (edge != null && fill != null) {
                // outline of the bike itself: tinted shape for your bike / likely bikes, a line for the rest
                val col = when { b === best -> Ui.BIKE; isLikely -> LIKELY; else -> Color.WHITE }
                if (b === best || isLikely) {
                    maskPaint.color = col; maskPaint.alpha = if (b === best) 95 else 55
                    c.drawBitmap(fill, null, r, maskPaint)
                }
                maskPaint.color = col; maskPaint.alpha = if (b === best || isLikely) 255 else 200
                c.drawBitmap(edge, null, r, maskPaint)
            } else {
                val corner = 12 * density
                c.drawRoundRect(r, corner, corner, if (b === best) mine else if (isLikely) likely else other)
            }
            val tagBg = when { b === best -> Ui.BIKE; isLikely -> Color.rgb(15, 110, 86); else -> Color.argb(150, 0, 0, 0) }
            text.textAlign = Paint.Align.LEFT
            pill(c, label, r.left + 14 * density, r.top - 18 * density, text, tagBg)
        }
        if (message.isNotEmpty()) {
            text.textAlign = Paint.Align.CENTER
            pill(c, message, width / 2f, height - 120 * density, text, Color.argb(170, 0, 0, 0))
            text.textAlign = Paint.Align.LEFT
        }
    }
}
