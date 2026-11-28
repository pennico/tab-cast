// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.look

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue

/**
 * The 0.6 look of both apps (tablet + Tab Cast TV start screen): an early-2000s jukebox style with brushed-grey bars,
 * round glossy transport buttons, a green-grey "LCD" status panel, a blue-grey sidebar with small grey capitals,
 * striped lists and a blue gradient selection. Own colours and gradients drawn in code, the system font, no images.
 * One set of values for both apps (the Mac app keeps its own copy).
 */
object Look {
    // Bars
    const val METAL_HI = 0xFFF3F3F3.toInt()
    const val METAL_TOP = 0xFFECECEC.toInt()
    const val METAL_BOTTOM = 0xFFBCBCBC.toInt()
    const val METAL_LINE = 0xFF8A8A8A.toInt()
    const val METAL_UP_TOP = 0xFFDEDEDE.toInt()

    // The LCD panel
    const val LCD_TOP = 0xFFF4F6E8.toInt()
    const val LCD_BOTTOM = 0xFFD9DDC5.toInt()
    const val LCD_LINE = 0xFF8B8F79.toInt()
    const val LCD_INK = 0xFF1F2118.toInt()
    const val LCD_DIM = 0xFF4C5040.toInt()
    const val LCD_FILL_TOP = 0xFF5C6049.toInt()
    const val LCD_FILL_BOTTOM = 0xFF2A2C22.toInt()

    // Sidebar
    const val SIDE = 0xFFD8DFE7.toInt()
    const val SIDE_LINE = 0xFFA9B1BB.toInt()
    const val SIDE_HEAD = 0xFF4B535E.toInt()
    const val SIDE_INK = 0xFF14181D.toInt()

    // Lists and text
    const val ROW_A = 0xFFFFFFFF.toInt()
    const val ROW_B = 0xFFEDF3FD.toInt()
    const val GRID_LINE = 0xFFD3D8DF.toInt()
    const val HEAD_TOP = 0xFFF7F7F7.toInt()
    const val HEAD_BOTTOM = 0xFFDCDCDC.toInt()
    const val HEAD_LINE = 0xFFA8A8A8.toInt()
    const val INK = 0xFF15171A.toInt()
    const val DIM = 0xFF555B63.toInt()
    const val OFF = 0xFF767C84.toInt()
    const val PANEL = 0xFFF6F7F9.toInt()
    const val OK = 0xFF3F9B48.toInt()
    const val IDLE = 0xFF9AA0A6.toInt()
    const val WARN = 0xFFA4511B.toInt()

    // The selection (and the TV's D-pad focus)
    const val SEL_TOP = 0xFF6FA2DC.toInt()
    const val SEL_BOTTOM = 0xFF3C6FB8.toInt()
    const val SEL_LINE = 0xFF2F5C9C.toInt()
    const val SEL_INK = Color.WHITE

    // Buttons
    const val BTN_HI = 0xFFFFFFFF.toInt()
    const val BTN_TOP = 0xFFFDFDFD.toInt()
    const val BTN_BOTTOM = 0xFFC6C6C6.toInt()
    const val BTN_LINE = 0xFF777777.toInt()
    const val BTN_DOWN_TOP = 0xFFE6E6E6.toInt()
    const val BTN_DOWN_BOTTOM = 0xFFA9A9A9.toInt()
    const val GLYPH = 0xFF262626.toInt()

    private fun Context.px(dp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)
    private fun Context.ipx(dp: Float) = (px(dp) + 0.5f).toInt()

    private fun vertical(vararg colors: Int) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors)

    /** A [base] with a 1 dp line along the top or bottom edge. */
    private fun Context.lined(base: Drawable, line: Int, top: Boolean): Drawable {
        val l = GradientDrawable().apply { setColor(line) }
        return LayerDrawable(arrayOf(l, base)).apply {
            val w = ipx(1f)
            if (top) setLayerInset(1, 0, w, 0, 0) else setLayerInset(1, 0, 0, 0, w)
        }
    }

    /** The top toolbar: light grey to darker grey, a line below. */
    fun metal(ctx: Context): Drawable = ctx.lined(vertical(METAL_HI, METAL_TOP, METAL_BOTTOM), METAL_LINE, top = false)

    /** The bottom bar: a line on top. */
    fun metalUp(ctx: Context): Drawable = ctx.lined(vertical(METAL_UP_TOP, METAL_BOTTOM), METAL_LINE, top = true)

    /** The LCD status panel (rounded, a sunk inner edge). */
    fun lcd(ctx: Context, radiusDp: Float = 7f): Drawable {
        val face = vertical(LCD_TOP, LCD_BOTTOM).apply {
            cornerRadius = ctx.px(radiusDp); setStroke(ctx.ipx(1f), LCD_LINE)
        }
        // The inner shadow along the top edge.
        val shade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x30000000, 0x00000000, 0x00000000)).apply {
            cornerRadius = ctx.px(radiusDp)
        }
        return LayerDrawable(arrayOf(face, shade)).apply { val w = ctx.ipx(1f); setLayerInset(1, w, w, w, w) }
    }

    /** The LCD's progress track (outline) and its fill. */
    fun lcdTrack(ctx: Context): Drawable = GradientDrawable().apply {
        cornerRadius = ctx.px(5f); setColor(0x80FFFFFF.toInt()); setStroke(ctx.ipx(1f), LCD_DIM)
    }

    fun lcdFill(ctx: Context): Drawable = vertical(LCD_FILL_TOP, LCD_FILL_BOTTOM).apply { cornerRadius = ctx.px(4f) }

    private fun glossyOval(ctx: Context, down: Boolean): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        gradientType = GradientDrawable.RADIAL_GRADIENT
        colors = if (down) intArrayOf(BTN_DOWN_TOP, BTN_DOWN_BOTTOM) else intArrayOf(BTN_HI, BTN_TOP, BTN_BOTTOM)
        setGradientCenter(0.5f, if (down) 0.7f else 0.3f)
        gradientRadius = ctx.px(34f)
        setStroke(ctx.ipx(1f), BTN_LINE)
    }

    private fun focusRing(ctx: Context, base: Drawable, oval: Boolean): Drawable {
        val ring = GradientDrawable().apply {
            if (oval) shape = GradientDrawable.OVAL else cornerRadius = ctx.px(8f)
            setStroke(ctx.ipx(3f), SEL_BOTTOM)
        }
        return LayerDrawable(arrayOf(base, ring))
    }

    /** A round glossy transport button (pressed: the light moves down; focused: a blue ring). */
    fun roundButton(ctx: Context): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), glossyOval(ctx, true))
        addState(intArrayOf(android.R.attr.state_focused), focusRing(ctx, glossyOval(ctx, false), oval = true))
        addState(intArrayOf(), glossyOval(ctx, false))
    }

    private fun box(ctx: Context, radiusDp: Float, down: Boolean, blue: Boolean = false): GradientDrawable = when {
        blue && down -> vertical(SEL_BOTTOM, SEL_LINE)
        blue -> vertical(SEL_TOP, SEL_BOTTOM)
        down -> vertical(0xFFD0D0D0.toInt(), 0xFFA8A8A8.toInt())
        else -> vertical(0xFFFEFEFE.toInt(), 0xFFD0D0D0.toInt())
    }.apply { cornerRadius = ctx.px(radiusDp); setStroke(ctx.ipx(1f), if (blue) SEL_LINE else BTN_LINE) }

    private fun states(ctx: Context, radiusDp: Float, blue: Boolean): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), box(ctx, radiusDp, true, blue))
        addState(intArrayOf(-android.R.attr.state_enabled), box(ctx, radiusDp, false, false).apply { alpha = 110 })
        addState(intArrayOf(android.R.attr.state_focused), focusRing(ctx, box(ctx, radiusDp, false, blue), oval = false))
        addState(intArrayOf(), box(ctx, radiusDp, false, blue))
    }

    /** A small square bar button (bottom bar, address bar). */
    fun squareButton(ctx: Context): Drawable = states(ctx, 4f, false)

    /** A rounded "pill" button; [blue] = the main action (Cast). */
    fun pill(ctx: Context, blue: Boolean = false): Drawable = states(ctx, 16f, blue)

    /** Text colours for a pill or square button. */
    fun buttonText(blue: Boolean = false): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(0xFF8E9298.toInt(), if (blue) SEL_INK else GLYPH),
    )

    /** The blue selection (a selected row, the TV's focused row). */
    fun selection(ctx: Context): Drawable = ctx.lined(vertical(SEL_TOP, SEL_BOTTOM), SEL_LINE, top = true)

    /** A list row: striped, blue when pressed, selected or focused (D-pad). */
    fun row(ctx: Context, index: Int, selected: Boolean = false): Drawable = StateListDrawable().apply {
        val plain = GradientDrawable().apply { setColor(if (index % 2 == 0) ROW_A else ROW_B) }
        addState(intArrayOf(android.R.attr.state_pressed), selection(ctx))
        addState(intArrayOf(android.R.attr.state_focused), selection(ctx))
        addState(intArrayOf(android.R.attr.state_selected), selection(ctx))
        addState(intArrayOf(), if (selected) selection(ctx) else plain)
    }

    /** Text that turns white on the blue selection. */
    fun rowText(normal: Int = INK): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_selected), intArrayOf()),
        intArrayOf(SEL_INK, SEL_INK, SEL_INK, normal),
    )

    /** A sidebar item: no background until selected, pressed or focused. */
    fun sideItem(ctx: Context, selected: Boolean): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), selection(ctx))
        addState(intArrayOf(android.R.attr.state_focused), selection(ctx))
        // The TV's current section: a quieter grey-blue while the D-pad focus is in the list.
        addState(intArrayOf(android.R.attr.state_selected), vertical(0xFF7A8EAA.toInt(), 0xFF5B6F8C.toInt()))
        addState(intArrayOf(), if (selected) selection(ctx) else GradientDrawable().apply { setColor(Color.TRANSPARENT) })
    }

    /** The sidebar's background with its line on the right. */
    fun sidebar(ctx: Context): Drawable {
        val l = GradientDrawable().apply { setColor(SIDE_LINE) }
        val f = GradientDrawable().apply { setColor(SIDE) }
        return LayerDrawable(arrayOf(l, f)).apply { setLayerInset(1, 0, 0, ctx.ipx(1f), 0) }
    }

    /** A list's column header. */
    fun listHeader(ctx: Context): Drawable = ctx.lined(vertical(HEAD_TOP, HEAD_BOTTOM), HEAD_LINE, top = false)

    /** The small round status light (green = ready/connected). */
    fun dot(ctx: Context, color: Int = OK): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color); setSize(ctx.ipx(9f), ctx.ipx(9f))
    }

    /** The address / search field: white, rounded, a darker edge. */
    fun field(ctx: Context): Drawable = InsetDrawable(GradientDrawable().apply {
        cornerRadius = ctx.px(14f); setColor(Color.WHITE); setStroke(ctx.ipx(1f), 0xFF8F959C.toInt())
    }, 0)

    /** Plain white panel with a 1 dp grey edge (dialogs' boxes, cards). */
    fun panel(ctx: Context): Drawable = GradientDrawable().apply {
        cornerRadius = ctx.px(6f); setColor(Color.WHITE); setStroke(ctx.ipx(1f), GRID_LINE)
    }
}
