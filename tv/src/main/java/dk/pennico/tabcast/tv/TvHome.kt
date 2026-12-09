// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import dk.pennico.tabcast.LicencesActivity
import dk.pennico.tabcast.core.Urls
import dk.pennico.tabcast.link.Pairing
import dk.pennico.tabcast.look.Look
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The TV's start screen (0.6, the look of shared `Look`): a grey top bar with the LCD (ready / tablet connected) and
 * the web remote's address, a sidebar (Sites · Recent · Test videos, the paired devices, updates, licences) and a striped list
 * the D-pad moves through, the blue row being the focus. OK opens a page; holding OK removes it from Sites or Recent.
 * Sized for the TV's 960x540 dp.
 */
class TvHome(
    private val a: Activity,
    private val start: TvStart,
    private val pairing: () -> Pairing,
    private val onOpen: (String) -> Unit,
    private val onPair: () -> Unit,
    private val onPaired: () -> Unit,
    onUpdate: () -> Unit,
    private val onForgetLogins: () -> Unit = {},
) {
    enum class Section(val label: String) { SITES("Sites"), RECENT("Recent"), TESTS("Test videos") }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).roundToInt()

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(a).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    // The LCD.
    val lcdTitle = text("Ready", 16f, Look.LCD_INK, bold = true).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    /** What to do next ("On the tablet: …"); TvActivity also puts problems here (a port it can't listen on). */
    val info = text("", 12f, Look.LCD_DIM).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val address = text("", 12f, 0xFF33373C.toInt()).apply { gravity = Gravity.END }
    private val status = text("", 12f, 0xFF2B2E33.toInt()).apply { gravity = Gravity.END; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    val credits = text("", 10f, Look.DIM).apply { setPadding(dp(16), dp(10), dp(16), dp(10)) }
    val updateLine = text("", 13f, Look.SEL_LINE).apply { setPadding(dp(22), dp(2), dp(12), dp(4)); visibility = View.GONE }
    val updateButton: Button = sideButton("Check for updates") { onUpdate() }

    private val listTitle = text("Sites", 17f, Look.INK, bold = true)
    private val rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val listHead = LinearLayout(a)
    private val sectionItems = LinkedHashMap<Section, TextView>()
    private val devices = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    @VisibleForTesting var section = Section.SITES
        private set

    val root: LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Look.ROW_A)
        isFocusable = false
    }

    init {
        val name = text("Tab Cast TV", 19f, 0xFF2B2E33.toInt(), bold = true)
        val lcd = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = Look.lcd(a)
            setPadding(dp(16), dp(4), dp(16), dp(4))
            addView(lcdTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val top = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Look.metal(a)
            setPadding(dp(24), dp(8), dp(24), dp(9))
            addView(name, LinearLayout.LayoutParams(dp(160), WRAP_CONTENT))
            addView(lcd, LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(12); marginEnd = dp(20) })
            addView(address, LinearLayout.LayoutParams(dp(190), WRAP_CONTENT))
        }

        val side = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(10))
            addView(head("Watch"))
            for (s in Section.entries) addView(sideItem(s.label) { show(s, focusList = true) }.also { v ->
                sectionItems[s] = v
                v.setOnFocusChangeListener { _, has -> if (has && section != s) show(s, focusList = false) }
            })
            addView(head("Paired devices"))
            addView(devices)
            addView(sideItem("Pair a device…", dim = true) { onPair() })
            addView(head("Tab Cast TV"))
            addView(updateButton)
            addView(updateLine)
            // 0.6.1: signs the TV's browser out of every site (also logins the tablet sent with a page).
            addView(sideItem("Forget logins…", dim = true) { onForgetLogins() })
            addView(sideItem(LicencesActivity.TITLE, dim = true) { LicencesActivity.open(a) }.apply { maxLines = 2 })
        }
        val sideScroll = ScrollView(a).apply { background = Look.sidebar(a); addView(side); isFocusable = false }

        listHead.apply {
            orientation = LinearLayout.HORIZONTAL
            background = Look.listHeader(a)
        }
        val main = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(listTitle.apply { setPadding(dp(18), dp(8), dp(18), dp(8)) })
            addView(View(a).apply { setBackgroundColor(Look.GRID_LINE) }, LinearLayout.LayoutParams(MATCH_PARENT, 1))
            addView(listHead, LinearLayout.LayoutParams(MATCH_PARENT, dp(28)))
            addView(ScrollView(a).apply {
                isFocusable = false
                isFillViewport = true
                addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(rows, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(credits, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        val middle = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sideScroll, LinearLayout.LayoutParams(dp(210), MATCH_PARENT))
            addView(main, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        val hints = text("OK  open     ▲ ▼  choose     ◀  the list on the left     hold OK  remove", 13f, 0xFF2B2E33.toInt())
        val bottom = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Look.metalUp(a)
            setPadding(dp(24), 0, dp(24), 0)
            addView(hints, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
        }
        root.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(middle, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(MATCH_PARENT, dp(BOTTOM_BAR_DP)))
        show(Section.SITES, focusList = false)
    }

    private fun head(s: String) = text(s, 11f, Look.SIDE_HEAD, bold = true).apply {
        isAllCaps = true
        letterSpacing = 0.06f
        setPadding(dp(16), dp(12), dp(12), dp(4))
    }

    private fun sideItem(label: String, dim: Boolean = false, dot: Int? = null, onClick: () -> Unit) = TextView(a).apply {
        text = label
        textSize = 15f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Look.rowText(if (dim) Look.SIDE_HEAD else Look.SIDE_INK))
        background = Look.sideItem(a, selected = false)
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(34)
        setPadding(dp(26), 0, dp(12), 0)
        if (dot != null) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(Look.dot(a, dot), null, null, null)
            compoundDrawablePadding = dp(8)
        }
        setOnClickListener { onClick() }
    }

    /** The update entry is a Button (TvActivity enables/disables it and changes its text) drawn as a sidebar item. */
    private fun sideButton(label: String, onClick: () -> Unit) = Button(a).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_pressed), intArrayOf()), intArrayOf(Look.OFF, Look.SEL_INK, Look.SEL_INK, Look.SIDE_INK)))
        background = Look.sideItem(a, selected = false)
        stateListAnimator = null
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minHeight = dp(34); minimumHeight = dp(34); minWidth = 0; minimumWidth = 0
        setPadding(dp(26), 0, dp(12), 0)
        isFocusable = true
        setOnClickListener { onClick() }
    }

    /** Fills the top bar, the devices and the list again (the tablet connected, a page was opened, sites changed). */
    fun refresh(lcd: String, next: String, remote: String, footer: String, connectedName: String?) {
        lcdTitle.text = lcd
        info.text = next
        address.text = remote
        status.text = footer
        devices.removeAllViews()
        val list = pairing().devices().sortedByDescending { it.lastSeen }
        if (list.isEmpty()) devices.addView(text("None yet", 14f, Look.SIDE_HEAD).apply { setPadding(dp(26), dp(6), dp(12), dp(6)) })
        for (d in list.take(6)) {
            val on = connectedName != null && d.name == connectedName
            devices.addView(sideItem(d.name, dot = if (on) Look.OK else Look.IDLE) { onPaired() })
        }
        show(section, focusList = false)
    }

    private fun columns(vararg c: Pair<String, Int>, header: Boolean) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for ((i, col) in c.withIndex()) {
            val t = TextView(a).apply {
                text = col.first
                textSize = if (header) 12f else 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (header) { setTypeface(typeface, Typeface.BOLD); setTextColor(Look.INK) } else setTextColor(Look.rowText(if (i == 0) Look.INK else Look.DIM))
                isDuplicateParentStateEnabled = true
                setPadding(dp(18), 0, dp(10), 0)
            }
            addView(t, if (col.second == 0) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) else LinearLayout.LayoutParams(dp(col.second), WRAP_CONTENT))
        }
    }

    /** Shows [s] in the list; [focusList] moves the D-pad focus to its first row. */
    fun show(s: Section, focusList: Boolean) {
        section = s
        sectionItems.forEach { (k, v) -> v.isSelected = k == s }
        listTitle.text = s.label
        listHead.removeAllViews()
        rows.removeAllViews()
        val items = when (s) {
            Section.SITES -> start.sites()
            Section.RECENT -> start.recent
            Section.TESTS -> TvStart.TESTS
        }
        val third = if (s == Section.RECENT) "Last opened" else ""
        listHead.addView(columns("Name" to 0, "Site" to 200, third to 130, header = true), LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (items.isEmpty()) {
            rows.addView(text(when (s) {
                Section.SITES -> "No sites yet. The tablet's start-page sites show here once it connects; the web remote can add more."
                Section.RECENT -> "Pages opened on the TV show here."
                Section.TESTS -> ""
            }, 15f, Look.DIM).apply { setPadding(dp(18), dp(14), dp(18), dp(14)) })
        }
        val now = System.currentTimeMillis()
        for ((i, site) in items.withIndex()) {
            val host = Urls.host(site.url).removePrefix("www.")
            val r = columns(site.title.ifBlank { host } to 0, host to 200, (if (s == Section.RECENT) whenText(site.time, now) else "") to 130, header = false).apply {
                background = Look.row(a, i)
                isFocusable = true
                isFocusableInTouchMode = true // the TV has no touch screen; also lets tests focus it
                isClickable = true
                minimumHeight = dp(40)
                setOnClickListener { onOpen(site.url) }
                if (s != Section.TESTS) setOnLongClickListener { remove(s, site); true }
            }
            rows.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)))
        }
        if (focusList) focusFirst()
    }

    /** Puts the D-pad focus on the list's first row, or on the section when the list is empty. */
    fun focusFirst() {
        val first = (0 until rows.childCount).map { rows.getChildAt(it) }.firstOrNull { it.isFocusable }
        (first ?: sectionItems[section])?.requestFocus()
    }

    private fun remove(s: Section, site: TvStart.Site) {
        AlertDialog.Builder(a).setTitle("Remove \"${site.title.ifBlank { Urls.host(site.url) }}\" from ${s.label}?")
            .setMessage(if (s == Section.SITES) "A site from the tablet comes back when the tablet connects, unless it is removed there too." else null)
            .setPositiveButton("Remove") { _, _ ->
                if (s == Section.SITES) start.removeSite(site.url) else start.forget(site.url)
                show(s, focusList = true)
            }
            .setNegativeButton("Keep", null).show()
    }

    private fun whenText(t: Long, now: Long): String {
        if (t <= 0) return ""
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val d = Calendar.getInstance().apply { timeInMillis = t }
        val days = ((startOfDay(c) - startOfDay(d)) / 86_400_000L).toInt()
        return when {
            days <= 0 -> "today"
            days == 1 -> "yesterday"
            days < 7 -> SimpleDateFormat("EEEE", Locale.ENGLISH).format(Date(t))
            else -> SimpleDateFormat("d MMM", Locale.ENGLISH).format(Date(t))
        }
    }

    companion object {
        /** Height of the bottom bar (hints and status); TvActivity shows its notes there on the start screen. */
        const val BOTTOM_BAR_DP = 36
    }

    private fun startOfDay(c: Calendar): Long = (c.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
