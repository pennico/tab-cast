// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import dk.pennico.tabcast.look.Look

/** 0.6: the look's building blocks for the tablet's screens (colours and drawables in shared `Look`). */

/** A round glossy transport button with a short label ("−10") or an icon. */
fun Context.roundButton(label: String, desc: String, sizeDp: Int, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    contentDescription = desc
    isAllCaps = false
    textSize = if (sizeDp >= 44) 13f else 12f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(Look.buttonText())
    background = Look.roundButton(context)
    stateListAnimator = null
    setPadding(0, 0, 0, 0)
    minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
    gravity = Gravity.CENTER
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    setOnClickListener { onClick() }
}

fun Context.roundIconButton(@DrawableRes icon: Int, desc: String, sizeDp: Int, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
    setImageResource(icon)
    contentDescription = desc
    background = Look.roundButton(context)
    imageTintList = ColorStateList.valueOf(Look.GLYPH)
    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
    val pad = dp(sizeDp) / 4
    setPadding(pad, pad, pad, pad)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    setOnClickListener { onClick() }
}

/** A small square bar button with a label. */
fun Context.squareButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 13f
    setTextColor(Look.buttonText())
    background = Look.squareButton(context)
    stateListAnimator = null
    minWidth = 0; minimumWidth = dp(40); minHeight = 0; minimumHeight = 0
    setPadding(dp(12), 0, dp(12), 0)
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginEnd = dp(8) }
    setOnClickListener { onClick() }
}

/** A small square bar button with an icon (address bar). */
fun Context.squareIcon(@DrawableRes icon: Int, desc: String, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
    setImageResource(icon)
    contentDescription = desc
    background = Look.squareButton(context)
    imageTintList = ColorStateList.valueOf(Look.GLYPH)
    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
    setPadding(dp(6), dp(4), dp(6), dp(4))
    layoutParams = LinearLayout.LayoutParams(dp(44), dp(36)).apply { marginEnd = dp(6) }
    setOnClickListener { onClick() }
}

/** A rounded pill button; [blue] = the main action. */
fun Context.pillButton(label: String, blue: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 14f
    setTypeface(typeface, if (blue) Typeface.BOLD else Typeface.NORMAL)
    stylePill(blue)
    stateListAnimator = null
    minWidth = 0; minimumWidth = dp(64); minHeight = 0; minimumHeight = 0
    setPadding(dp(16), 0, dp(16), 0)
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) }
    setOnClickListener { onClick() }
}

fun TextView.stylePill(blue: Boolean) {
    background = Look.pill(context, blue)
    setTextColor(Look.buttonText(blue))
}

/** A sidebar section heading: small grey capitals. */
fun Context.sideHeader(s: String): TextView = TextView(this).apply {
    text = s
    isAllCaps = true
    textSize = 11f
    letterSpacing = 0.06f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(Look.SIDE_HEAD)
    setPadding(dp(14), dp(14), dp(14), dp(4))
}

/** A sidebar item; [dot] = a status light before the name. */
fun Context.sideItem(label: String, selected: Boolean = false, dot: Int? = null, dim: Boolean = false, onClick: () -> Unit): TextView =
    TextView(this).apply {
        text = label
        textSize = 15f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(if (selected) ColorStateList.valueOf(Look.SEL_INK) else Look.rowText(if (dim) Look.SIDE_HEAD else Look.SIDE_INK))
        background = Look.sideItem(context, selected)
        isClickable = true
        isFocusable = true
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(44)
        setPadding(dp(22), 0, dp(12), 0)
        if (dot != null) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(Look.dot(context, dot), null, null, null)
            compoundDrawablePadding = dp(8)
        }
        setOnClickListener { onClick() }
    }

/**
 * The LCD panel's progress line (and the volume level): an outlined track, a dark fill and, for seeking, a small
 * diamond. [onSeek] gets the fraction the user tapped or dragged to (null = not seekable).
 */
class Track(ctx: Context, private val knob: Boolean, private val lcd: Boolean = true) : View(ctx) {
    var fraction = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var onSeek: ((Float) -> Unit)? = null
    private var dragging = false
    private val d = ctx.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d; color = if (lcd) Look.LCD_DIM else 0xFF777777.toInt() }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (lcd) 0x80FFFFFF.toInt() else 0xFFF0F0F0.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (lcd) Look.LCD_FILL_BOTTOM else 0xFF4D4D4D.toInt() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Look.LCD_INK }
    private val r = RectF()
    private val diamond = Path()

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, w), (14 * d).toInt())

    override fun onDraw(c: Canvas) {
        val th = (if (knob) 9 else 7) * d
        val top = (height - th) / 2
        r.set(d, top, width - d, top + th)
        c.drawRoundRect(r, th / 2, th / 2, bg)
        val fw = (width - 2 * d) * fraction
        if (fw > 0) { r.set(d, top, d + fw, top + th); c.drawRoundRect(r, th / 2, th / 2, fill) }
        r.set(d, top, width - d, top + th)
        c.drawRoundRect(r, th / 2, th / 2, line)
        if (knob && isEnabled) {
            val x = d + fw; val cy = height / 2f; val k = 5 * d
            diamond.reset(); diamond.moveTo(x, cy - k); diamond.lineTo(x + k * .7f, cy); diamond.lineTo(x, cy + k); diamond.lineTo(x - k * .7f, cy); diamond.close()
            c.drawPath(diamond, ink)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val seek = onSeek ?: return false
        if (!isEnabled) return false
        val f = ((e.x - d) / (width - 2 * d)).coerceIn(0f, 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dragging = true; parent?.requestDisallowInterceptTouchEvent(true); fraction = f }
            MotionEvent.ACTION_MOVE -> if (dragging) fraction = f
            MotionEvent.ACTION_UP -> { if (dragging) { fraction = f; seek(f) }; dragging = false }
            MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }

    val isDragging get() = dragging
}

/** The green-grey LCD status panel: a title, a line under it, and the progress with times. */
class Lcd(ctx: Context) : LinearLayout(ctx) {
    val title: TextView = line(14f, true, Look.LCD_INK)
    val sub: TextView = line(12f, false, Look.LCD_DIM)
    val timeLeft: TextView = line(11f, false, Look.LCD_INK)
    val timeRight: TextView = line(11f, false, Look.LCD_INK)
    val track = Track(ctx, knob = true)
    val progress: LinearLayout

    private fun line(size: Float, bold: Boolean, color: Int) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        fontFeatureSettings = "tnum"
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        background = Look.lcd(ctx)
        val dp = ctx.resources.displayMetrics.density
        setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(sub, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        progress = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timeLeft, LayoutParams((44 * dp).toInt(), LayoutParams.WRAP_CONTENT))
            addView(track, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(timeRight, LayoutParams((50 * dp).toInt(), LayoutParams.WRAP_CONTENT))
        }
        addView(progress, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** Shows [t] / [sub] and, when [dur] is known, the progress; [live] shows "live" instead of the length. */
    fun show(t: String, s: String, pos: Double? = null, dur: Double? = null, live: Boolean = false) {
        title.text = t
        sub.text = s
        sub.visibility = if (s.isEmpty()) GONE else VISIBLE
        val d = dur?.takeIf { it > 0 && it < 1e7 }
        when {
            d != null && pos != null -> {
                progress.visibility = VISIBLE
                track.isEnabled = true
                if (!track.isDragging) track.fraction = (pos / d).toFloat()
                timeLeft.text = fmtTime(pos)
                timeRight.text = "−" + fmtTime((d - pos).coerceAtLeast(0.0))
            }
            live && pos != null -> {
                progress.visibility = VISIBLE
                track.isEnabled = false
                track.fraction = 1f
                timeLeft.text = fmtTime(pos)
                timeRight.text = "live"
            }
            else -> progress.visibility = GONE
        }
    }
}
