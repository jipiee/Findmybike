package com.findmybike.finder

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Small design kit for the app: one palette, rounded cards, buttons, list rows and chips,
 * built from plain Android views (no extra libraries).
 */
object Ui {
    // palette
    val BG = Color.rgb(245, 244, 239)          // warm off-white page
    val SURFACE = Color.WHITE
    val INK = Color.rgb(31, 31, 29)            // main text
    val MUTED = Color.rgb(107, 106, 100)       // secondary text
    val LINE = Color.rgb(230, 228, 220)        // hairlines
    val PRIMARY = Color.rgb(15, 110, 86)       // teal
    val PRIMARY_SOFT = Color.rgb(225, 245, 238)
    val BIKE = Color.rgb(216, 90, 48)          // coral: "your bike"
    val BIKE_SOFT = Color.rgb(250, 236, 231)
    val WARN = Color.rgb(186, 117, 23)
    val WARN_SOFT = Color.rgb(250, 238, 218)

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
    fun dpf(c: Context, v: Float) = v * c.resources.displayMetrics.density

    fun rounded(c: Context, color: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dpf(c, radiusDp)
        if (stroke != null) setStroke(dp(c, 1), stroke)
    }

    /** Background with a touch ripple. */
    fun pressable(c: Context, color: Int, radiusDp: Float, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(Color.argb(40, 0, 0, 0)), rounded(c, color, radiusDp, stroke),
            rounded(c, Color.BLACK, radiusDp))

    /** Light page, dark status-bar icons, content kept clear of the status and navigation bars. */
    fun edgeToEdge(a: Activity, root: View, extraTopDp: Int = 12, extraBottomDp: Int = 16, darkPage: Boolean = false) {
        a.window.statusBarColor = Color.TRANSPARENT
        a.window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(a.window, root).apply {
            isAppearanceLightStatusBars = !darkPage; isAppearanceLightNavigationBars = !darkPage
        }
        val l = root.paddingLeft; val t = root.paddingTop; val r = root.paddingRight; val b = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            // status bar, navigation bar (3-button or gesture) and camera cutouts
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(l + bars.left, t + bars.top + dp(a, extraTopDp), r + bars.right, b + bars.bottom + dp(a, extraBottomDp))
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    fun text(c: Context, t: CharSequence, sizeSp: Float = 15f, color: Int = INK, bold: Boolean = false) =
        TextView(c).apply {
            text = t; textSize = sizeSp; setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.15f)
        }

    fun title(c: Context, t: String) = text(c, t, 28f, INK, true).apply { letterSpacing = -0.01f }

    /** Small grey label above a group of cards. */
    fun section(c: Context, t: String) = text(c, t.uppercase(), 12f, MUTED, true).apply {
        letterSpacing = 0.08f; setPadding(dp(c, 4), dp(c, 22), 0, dp(c, 8))
    }

    fun card(c: Context, padDp: Int = 18) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(c, SURFACE, 22f)
        elevation = dpf(c, 1.5f)
        setPadding(dp(c, padDp), dp(c, padDp), dp(c, padDp), dp(c, padDp))
    }

    fun cardParams(c: Context, topDp: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, topDp) }

    /** Filled button (main action). */
    fun primary(c: Context, t: String, color: Int = PRIMARY, onClick: () -> Unit) = TextView(c).apply {
        text = t; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = pressable(c, color, 16f); minHeight = dp(c, 54)
        setPadding(dp(c, 16), 0, dp(c, 16), 0); isClickable = true
        setOnClickListener { onClick() }
    }

    /** Soft-tinted button (second action). */
    fun tonal(c: Context, t: String, fg: Int = PRIMARY, bg: Int = PRIMARY_SOFT, onClick: () -> Unit) = TextView(c).apply {
        text = t; textSize = 16f; setTextColor(fg); gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = pressable(c, bg, 16f); minHeight = dp(c, 54)
        setPadding(dp(c, 16), 0, dp(c, 16), 0); isClickable = true
        setOnClickListener { onClick() }
    }

    /** List row: round icon, title + subtitle, chevron. Returns the row and its subtitle view. */
    fun row(c: Context, icon: String, iconBg: Int, t: String, sub: String, onClick: () -> Unit): Pair<View, TextView> {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pressable(c, SURFACE, 14f); isClickable = true
            setPadding(dp(c, 6), dp(c, 10), dp(c, 6), dp(c, 10))
            setOnClickListener { onClick() }
        }
        row.addView(TextView(c).apply {
            text = icon; textSize = 18f; gravity = Gravity.CENTER
            background = rounded(c, iconBg, 14f)
        }, LinearLayout.LayoutParams(dp(c, 44), dp(c, 44)))
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(c, 14), 0, dp(c, 8), 0) }
        col.addView(text(c, t, 16f, INK, true))
        val subView = text(c, sub, 13f, MUTED)
        col.addView(subView)
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text(c, "›", 24f, LINE))
        return row to subView
    }

    /** Thin line between rows inside a card. */
    fun divider(c: Context) = View(c).apply { setBackgroundColor(LINE) }.also {
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)).apply {
            leftMargin = dp(c, 64); topMargin = dp(c, 2); bottomMargin = dp(c, 2)
        }
    }

    /** Pill with a coloured dot, e.g. GPS status. */
    fun chip(c: Context) = TextView(c).apply {
        textSize = 13f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(c, 12), dp(c, 7), dp(c, 14), dp(c, 7))
    }

    fun setChip(c: Context, chip: TextView, color: Int, t: String) {
        chip.text = "●  $t"; chip.setTextColor(color)
        chip.background = rounded(c, Color.argb(28, Color.red(color), Color.green(color), Color.blue(color)), 50f)
    }

    fun styleSwitch(s: Switch) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        s.thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, Color.WHITE))
        s.trackTintList = ColorStateList(states, intArrayOf(PRIMARY, Color.rgb(200, 198, 190)))
    }
}
