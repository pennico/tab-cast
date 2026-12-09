// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.text.Html
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.progressindicator.LinearProgressIndicator
import dk.pennico.tabcast.AppLog
import dk.pennico.tabcast.Bookmark
import dk.pennico.tabcast.R
import dk.pennico.tabcast.core.StartPage
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.cast.CastManager
import dk.pennico.tabcast.cast.Conn
import dk.pennico.tabcast.cast.Play
import dk.pennico.tabcast.cast.Protocol
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.mirror.MirrorService
import dk.pennico.tabcast.tvlink.TvLink
import dk.pennico.tabcast.core.Classify
import dk.pennico.tabcast.core.Urls
import dk.pennico.tabcast.web.WebCatcher
import kotlinx.coroutines.launch

/** The browser: open a page, play the video, tap Cast. */
class BrowserActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_YTDLP_FAILED = "ytdlp_failed"
        /** Menu items about the page shown: add it, yt-dlp, ad blocking, open on the TV (twice), share. */
        private val PAGE_ITEMS = intArrayOf(2, 3, 12, 9, 10, 7)
        private const val KEY_RENDERER_GONE = "renderer_gone"
        private const val KEY_RENDERER_CRASHED = "renderer_crashed"
        private const val KEY_RENDERER_DEATHS = "renderer_deaths"
    }

    /** The page's renderer process is gone (see Client.onRenderProcessGone); the WebView must not be used. */
    private var webDead = false
    /** When the renderer was lost lately (elapsedRealtime, see [RendererGuard]), and whether the last loss was a crash. */
    private var rendererDeaths = LongArray(0)
    private var rendererCrashed = false
    /** Per-render secret of the start page's tabcast:// links (no other page can trigger them). */
    private var startToken = ""
    /** Every token issued in this activity: a start page reached with Back still works. */
    private val startTokens = HashSet<String>()
    private var resumedOnce = false

    private lateinit var web: WebView
    private lateinit var catcher: WebCatcher
    private lateinit var urlBar: EditText
    private lateinit var progress: LinearProgressIndicator
    // 0.6 look: the toolbar (transport, LCD, volume), the sidebar, the address row and the bottom bar.
    private lateinit var castButton: android.widget.Button
    private lateinit var lcd: Lcd
    private lateinit var playBtn: android.widget.ImageButton
    private val transport = ArrayList<View>()
    private lateinit var volume: Track
    private lateinit var sidebar: android.widget.ScrollView
    private lateinit var sideList: LinearLayout
    private lateinit var sideToggle: View
    private lateinit var bottomStatus: TextView
    private lateinit var remoteBtn: View
    private lateinit var stopBtn: View
    private var pageProgress = 100
    private lateinit var fullscreen: FrameLayout
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    var sheet: CastSheet? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        buildUi()
        catcher = WebCatcher(this, web, lifecycleScope, dk.pennico.tabcast.web.TabletCatcherHost)
        catcher.setup()
        catcher.onChange = { refreshFab(); sheet?.refresh() }
        refreshFab()
        refreshSidebar()
        web.webViewClient = Client()
        web.webChromeClient = Chrome()
        web.setDownloadListener { url, _, _, mime, _ ->
            val kind = Classify.fromMime(mime) ?: Classify.fromUrl(url)
            if (kind != null) {
                catcher.addExternal(url, kind, "download", mapOf("Referer" to (web.url ?: url)), null, null, null, 40)
                openSheet()
            } else Toast.makeText(this, "Downloads aren't supported here", Toast.LENGTH_SHORT).show()
        }
        onBackPressedDispatcher.addCallback(this) {
            when {
                customView != null -> exitFullscreen()
                web.canGoBack() -> web.goBack()
                else -> finish()
            }
        }
        rendererDeaths = savedInstanceState?.getLongArray(KEY_RENDERER_DEATHS) ?: LongArray(0)
        val rendererGone = savedInstanceState?.getBoolean(KEY_RENDERER_GONE) == true
        if (rendererGone) {
            // The page's renderer is gone; this is a fresh WebView. Reopen the last page, unless that would likely
            // lose it again (a crash, or the second time within a minute): then the start page and a Reload button.
            val last = TabCastApp.prefs.lastUrl?.takeIf { Urls.isHttp(it) }
            val crashed = savedInstanceState!!.getBoolean(KEY_RENDERER_CRASHED)
            if (last != null && RendererGuard.reopen(rendererDeaths, crashed)) {
                go(last)
                Toast.makeText(this, "Android closed the page to free memory; it was reopened.", Toast.LENGTH_LONG).show()
            } else {
                home()
                if (last != null) pageLost(last, crashed)
                else Toast.makeText(this, "Android closed the page to free memory.", Toast.LENGTH_LONG).show()
            }
        } else if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else if (!handleIntent(intent)) home()
        if (savedInstanceState == null) CastFlow.offerStopLeftover(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(CastManager.state, TvLink.state, MirrorService.state) { _, _, _ -> }
                    .collect { renderBars() }
            }
        }
        if (TabCastApp.devices.all().isEmpty()) {
            dialog("Set up your TV").setMessage("Tab Cast needs to know your TV once. It will scan the Wi-Fi for it (FCast Receiver or Chromecast).")
                .setPositiveButton("Set up") { _, _ -> startActivity(Intent(this, DevicesActivity::class.java)) }
                .setNegativeButton("Later", null).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?): Boolean {
        // Only web addresses, also in the extra: any app can send this intent, and a javascript: or content: address
        // would run in (or read into) the page shown now.
        val extra = i?.getStringExtra(EXTRA_URL)
        if (extra != null && !Urls.isHttp(extra)) AppLog.i("browser: ignored a non-web address from another app (${extra.substringBefore(':').take(20)}:)")
        val url = extra?.takeIf { Urls.isHttp(it) } ?: i?.dataString?.takeIf { Urls.isHttp(it) }
            ?: i?.getStringExtra(Intent.EXTRA_TEXT)?.let { Urls.firstUrlIn(it) } ?: return false
        go(url)
        i?.getStringExtra(EXTRA_YTDLP_FAILED)?.let {
            Toast.makeText(this, "yt-dlp: $it\nPress play on the video, then tap Cast.", Toast.LENGTH_LONG).show()
        }
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLongArray(KEY_RENDERER_DEATHS, rendererDeaths)
        if (webDead) {
            outState.putBoolean(KEY_RENDERER_GONE, true)
            outState.putBoolean(KEY_RENDERER_CRASHED, rendererCrashed)
        } else web.saveState(outState)
    }

    /** The page wasn't reopened after its renderer was lost: say why, and let the user try once more. */
    private fun pageLost(url: String, crashed: Boolean) {
        val site = Urls.host(url).removePrefix("www.")
        AppLog.i("page not reopened after its renderer was lost (${if (crashed) "crash" else "twice within a minute"})")
        dialog("The page closed the browser")
            .setMessage(if (crashed) "$site stopped working and closed the browser, so it wasn't opened again."
                else "Android closed $site twice within a minute to free memory, so it wasn't opened again.")
            .setPositiveButton("Reload") { _, _ -> go(url) }
            .setNegativeButton("Close", null).show()
    }

    override fun onDestroy() {
        if (::catcher.isInitialized) catcher.dispose()
        (web.parent as? ViewGroup)?.removeView(web)
        if (!webDead) web.destroy()
        super.onDestroy()
    }

    // A page left open (often an ad-heavy one) shouldn't keep its scripts and timers running in the background,
    // where a cast's wake lock keeps the CPU up for it.
    override fun onPause() {
        if (!webDead) web.onPause()
        super.onPause()
    }

    override fun onStop() {
        // Timers are paused for every WebView in the app (there is only this one). Not while a video is full screen,
        // which the user left playing on purpose.
        if (!webDead && customView == null) web.pauseTimers()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        // Always: a browser recreated after a stop starts with the timers its old self paused.
        if (!webDead) web.resumeTimers()
    }

    override fun onResume() {
        super.onResume()
        if (!webDead) web.onResume()
        if (resumedOnce && !webDead && web.url == "about:blank" && startToken.isNotEmpty()) home() // fresh recents / TV state
        resumedOnce = true
        refreshSidebar() // TVs added or changed meanwhile
        renderBars()
    }

    private fun buildUi() {
        // The toolbar: round transport buttons, the LCD, the TV's volume.
        playBtn = roundIconButton(R.drawable.ic_play, "Play/pause", 56) { toggle() }
        val back30 = roundButton("−30", "Back 30 seconds", 40) { seekBy(-30.0) }
        val fwd30 = roundButton("+30", "Forward 30 seconds", 40) { seekBy(30.0) }
        val tr = row {
            addView(back30)
            addView(roundButton("−10", "Back 10 seconds", 44) { seekBy(-10.0) })
            addView(playBtn)
            addView(roundButton("+10", "Forward 10 seconds", 44) { seekBy(10.0) })
            addView(fwd30)
            for (i in 0 until childCount) {
                transport += getChildAt(i)
                (getChildAt(i).layoutParams as LinearLayout.LayoutParams).marginEnd = dp(7)
            }
        }
        lcd = Lcd(this).apply {
            setOnClickListener { openRemoteNow() }
            track.onSeek = { f -> seekTo(f) }
        }
        volume = Track(this, knob = false, lcd = false)
        val volDown = roundButton("−", "TV volume down", 34) { vol(-1) }.apply { textSize = 17f }
        val volUp = roundButton("+", "TV volume up", 34) { vol(1) }.apply { textSize = 17f }
        transport += listOf(volDown, volUp, volume)
        val wide = resources.configuration.screenWidthDp >= 900
        if (!wide) { back30.visibility = View.GONE; fwd30.visibility = View.GONE }
        val toolbar = row {
            background = dk.pennico.tabcast.look.Look.metal(context)
            setPadding(dp(14), dp(6), dp(14), dp(7))
            addView(tr)
            addView(lcd, LinearLayout.LayoutParams(0, dp(62), 1f).apply { marginStart = dp(8); marginEnd = dp(14) })
            addView(volDown)
            addView(volume, LinearLayout.LayoutParams(dp(if (wide) 70 else 48), dp(14)).apply { marginStart = dp(6); marginEnd = dp(6) })
            addView(volUp)
        }
        progress = LinearProgressIndicator(this).apply {
            isIndeterminate = false; max = 100; visibility = View.INVISIBLE
            setIndicatorColor(dk.pennico.tabcast.look.Look.SEL_BOTTOM)
            trackColor = android.graphics.Color.TRANSPARENT
        }

        // The address row above the page.
        urlBar = EditText(this@BrowserActivity).apply {
            hint = "Address or search"
            isSingleLine = true
            textSize = 15f
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSelectAllOnFocus(true)
            background = dk.pennico.tabcast.look.Look.field(context)
            setPadding(dp(14), 0, dp(14), 0)
            setTextColor(dk.pennico.tabcast.look.Look.INK)
            setHintTextColor(dk.pennico.tabcast.look.Look.OFF)
            setOnEditorActionListener { _, a, ev ->
                if (a == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    go(toUrl(text.toString())); hideKeyboard(); true
                } else false
            }
        }
        castButton = pillButton("Cast") { openSheet() }.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_cast, 0, 0, 0)
            compoundDrawablePadding = dp(6)
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        }
        lateinit var more: View
        sideToggle = squareIcon(R.drawable.ic_sidebar, "Show or hide the list on the left") { toggleSidebar() }
        val address = row {
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(dk.pennico.tabcast.look.Look.GRID_LINE),
                android.graphics.drawable.ColorDrawable(dk.pennico.tabcast.look.Look.PANEL))).apply { setLayerInset(1, 0, 0, 0, dp(1)) }
            addView(sideToggle)
            addView(squareIcon(R.drawable.ic_home, "Start page") { home() })
            addView(urlBar, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
            addView(squareIcon(R.drawable.ic_refresh, "Reload") { web.reload() })
            more = squareIcon(R.drawable.ic_more, "Menu") { menu(more) }
            addView(more)
            addView(castButton)
        }

        // The sidebar: what to cast, the TVs, the rest.
        sideList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(12)) }
        sidebar = android.widget.ScrollView(this).apply {
            background = dk.pennico.tabcast.look.Look.sidebar(context)
            addView(sideList)
            visibility = if (wide) View.VISIBLE else View.GONE
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(address, matchWrap())
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(sidebar, LinearLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(page, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }

        // The bottom bar.
        bottomStatus = text("", 12f, false, 0xFF33373C.toInt()).apply {
            gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        remoteBtn = squareButton("Remote…") { openRemoteNow() }
        stopBtn = squareButton("Stop") { stopTv() }
        val bottom = row {
            background = dk.pennico.tabcast.look.Look.metalUp(context)
            setPadding(dp(10), dp(4), dp(2), dp(4))
            addView(remoteBtn)
            addView(stopBtn)
            addView(bottomStatus, weight1())
            addView(squareButton("+ Add to start page") { web.url?.takeIf { Urls.isHttp(it) }?.let { addSite(it) } ?: addSite(null) })
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, matchWrap())
            addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
            addView(middle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        }
        fullscreen = FrameLayout(this).apply { visibility = View.GONE; setBackgroundColor(0xFF000000.toInt()) }
        val root = FrameLayout(this).apply {
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(fullscreen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)
    }

    private fun toggleSidebar() {
        sidebar.visibility = if (sidebar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    /** In a narrow window (portrait) the sidebar is folded away again after a choice. */
    private fun sideChosen(block: () -> Unit) {
        if (resources.configuration.screenWidthDp < 900) sidebar.visibility = View.GONE
        block()
    }

    /** The sidebar's items: what to cast, the TVs (tap = cast to that one), settings and the rest. */
    private fun refreshSidebar() {
        if (!::sideList.isInitialized) return
        val l = sideList
        l.removeAllViews()
        l.addView(sideHeader("Cast"))
        l.addView(sideItem("This page", selected = true) { sideChosen { } })
        l.addView(sideItem("A file") { sideChosen { startActivity(Intent(this, FilesActivity::class.java)) } })
        l.addView(sideItem("The tablet's screen") { sideChosen { startActivity(Intent(this, MirrorActivity::class.java)) } })
        l.addView(sideHeader("TVs"))
        val def = CastFlow.defaultDevice()
        for (d in TabCastApp.devices.all()) {
            val on = d.key == def?.key
            l.addView(sideItem(d.name, dot = if (on) dk.pennico.tabcast.look.Look.OK else dk.pennico.tabcast.look.Look.IDLE) {
                if (!on) {
                    TabCastApp.prefs.defaultDevice = d.key
                    Toast.makeText(this, "Casting to ${d.name} from now on", Toast.LENGTH_SHORT).show()
                    refreshSidebar(); renderBars()
                }
            }.apply {
                setOnLongClickListener { startActivity(Intent(this@BrowserActivity, DevicesActivity::class.java)); true }
            })
        }
        l.addView(sideItem(if (def == null) "Set up your TV…" else "Add or change TVs…", dim = def != null) {
            sideChosen { startActivity(Intent(this, DevicesActivity::class.java)) }
        })
        l.addView(sideHeader("More"))
        l.addView(sideItem("Remote") { sideChosen { openRemoteNow() } })
        l.addView(sideItem("Ad blocking") {
            sideChosen { web.url?.takeIf { Urls.isHttp(it) }?.let { adsForSite(it) } ?: startActivity(Intent(this, SettingsActivity::class.java)) }
        })
        l.addView(sideItem("Settings") { sideChosen { startActivity(Intent(this, SettingsActivity::class.java)) } })
        l.addView(sideItem("Log") { sideChosen { startActivity(Intent(this, LogActivity::class.java)) } })
        l.addView(sideItem("Check for updates") {
            sideChosen {
                startActivity(Intent(this, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_UPDATES, true).putExtra(SettingsActivity.EXTRA_CHECK, true))
            }
        })
    }

    /** What the TV is doing now, as far as the tablet knows. */
    private enum class OnTv { CAST, MIRROR, LINK, NONE }

    private fun onTv(): OnTv = when {
        CastManager.state.value.active -> OnTv.CAST
        MirrorService.state.value.running -> OnTv.MIRROR
        TvLink.session -> OnTv.LINK
        else -> OnTv.NONE
    }

    /** The toolbar's LCD, buttons and volume, and the bottom bar, from the cast/link/mirror states and the page. */
    private fun renderBars() {
        if (!::lcd.isInitialized) return
        val c = CastManager.state.value
        val l = TvLink.state.value
        val m = MirrorService.state.value
        val what = onTv()
        when (what) {
            OnTv.CAST -> {
                val st = when (c.conn) {
                    Conn.CONNECTING -> "connecting…"; Conn.RECONNECTING -> "reconnecting…"; Conn.FAILED -> "can't reach the TV"
                    Conn.IDLE -> "not connected"; Conn.CONNECTED -> when (c.playback) {
                        Play.PLAYING -> "playing"; Play.PAUSED -> "paused"; Play.BUFFERING -> "loading…"; Play.IDLE -> "ready"
                    }
                }
                val sub = listOfNotNull("Playing on ${c.device?.name ?: "the TV"}", st, c.note, c.error?.let { "⚠ $it" }).joinToString(" · ")
                lcd.show(c.title ?: "On the TV", sub, c.time, c.duration, live = c.media?.live == true)
                volume.fraction = c.volume.toFloat()
                playBtn.setImageResource(if (c.playback == Play.PLAYING) R.drawable.ic_pause else R.drawable.ic_play)
            }
            OnTv.MIRROR -> lcd.show("Mirroring the tablet's screen",
                "On ${m.tv ?: "the TV"}" + (if (m.fps > 0) " · %.0f fps".format(java.util.Locale.ROOT, m.fps) else ""))
            OnTv.LINK -> {
                val mode = when {
                    l.reconnecting -> "reconnecting…"
                    l.film -> if (l.playing) "playing the file" else "file paused"
                    else -> when (l.mode) {
                        "player" -> if (l.playing) "playing in the TV's player" else "paused"
                        "inpage" -> "the page's own player"
                        "mirror" -> "mirroring"
                        "page" -> "page open"
                        else -> "ready"
                    }
                }
                lcd.show(l.title?.takeIf { it.isNotBlank() } ?: "A page on the TV", "On ${l.tvName ?: "Tab Cast TV"} · $mode", l.pos, l.dur)
                l.volume?.let { volume.fraction = it.toFloat() }
                playBtn.setImageResource(if (l.playing) R.drawable.ic_pause else R.drawable.ic_play)
            }
            OnTv.NONE -> {
                val url = if (webDead) null else web.url?.takeIf { Urls.isHttp(it) }
                val tv = CastFlow.defaultDevice()
                val title = url?.let { web.title?.takeIf { t -> t.isNotBlank() && t != it } ?: Urls.host(it).removePrefix("www.") } ?: "Tab Cast"
                val sub = when {
                    url != null && pageProgress < 100 -> "Loading ${Urls.host(url).removePrefix("www.")}… $pageProgress %"
                    tv != null -> "Ready to cast to ${tv.name}"
                    else -> "No TV set up yet: TVs › Set up your TV"
                }
                lcd.show(title, sub)
                playBtn.setImageResource(R.drawable.ic_play)
            }
        }
        val active = what != OnTv.NONE
        val controls = what == OnTv.CAST || what == OnTv.LINK
        for (v in transport) { v.isEnabled = controls; v.alpha = if (controls) 1f else 0.45f }
        if (what == OnTv.CAST) volume.isEnabled = controls && c.canVolume
        remoteBtn.isEnabled = active
        stopBtn.isEnabled = active
        lcd.isClickable = active
        bottomStatus.text = buildString {
            append("Tab Cast ").append(dk.pennico.tabcast.BuildConfig.VERSION_NAME)
            CastFlow.defaultDevice()?.let { append(" · to ").append(it.name) }
            if (what == OnTv.CAST && c.relayed) append(" · through the tablet (${CastManager.relay.bytesServed.get() / 1_048_576} MB)")
            if (what == OnTv.LINK && l.pending > 0) append(" · ${l.pending} waiting")
            if (what == OnTv.MIRROR && m.kbps > 0) append(" · ${m.kbps} kbit/s")
        }
    }

    private fun toggle() = when (onTv()) {
        OnTv.CAST -> CastManager.togglePlay()
        OnTv.LINK -> TvLink.command(if (TvLink.state.value.playing) Wire.Cmd.PAUSE else Wire.Cmd.PLAY)
        else -> Unit
    }

    private fun seekBy(d: Double) {
        when (onTv()) {
            OnTv.CAST -> CastManager.seekBy(d)
            OnTv.LINK -> {
                // Absolute when the position is known (safe to send again after a reconnect), as the TV remote does.
                val s = TvLink.state.value
                val p = s.pos
                if (p == null) TvLink.cmd(Wire.Cmd.SEEK_BY, d.toInt())
                else TvLink.command(Wire.Cmd.SEEK, (p + d).coerceIn(0.0, s.dur?.takeIf { it > 0 }?.let { it - 1 } ?: Double.MAX_VALUE))
            }
            else -> Unit
        }
    }

    private fun seekTo(f: Float) {
        when (onTv()) {
            OnTv.CAST -> CastManager.state.value.duration.takeIf { it > 0 }?.let { CastManager.seekTo(it * f) }
            OnTv.LINK -> TvLink.state.value.dur?.takeIf { it > 0 }?.let { TvLink.command(Wire.Cmd.SEEK, it * f) }
            else -> Unit
        }
    }

    private fun vol(step: Int) {
        when (onTv()) {
            OnTv.CAST -> CastManager.setVolume((CastManager.state.value.volume + 0.1 * step).coerceIn(0.0, 1.0))
            OnTv.LINK -> TvLink.command(Wire.Cmd.VOLUME_BY, step)
            else -> Unit
        }
    }

    private fun stopTv() {
        when (onTv()) {
            OnTv.CAST -> CastManager.stop()
            OnTv.MIRROR -> MirrorService.stop(this)
            OnTv.LINK -> TvLink.cmd(Wire.Cmd.CLOSE)
            OnTv.NONE -> Unit
        }
    }

    /**
     * The one "Remote" (menu, bottom bar, the display, the start page's pill): the remote for a cast, or the Tab Cast TV
     * remote for a page, film or mirroring on Tab Cast TV (and when nothing plays but a Tab Cast TV is paired).
     */
    private fun openRemoteNow() {
        // Paired with a Tab Cast TV, and the default TV can be one (a Chromecast can't: it gets the cast remote).
        val tvPaired = TabCastApp.prefs.tvToken != null && CastFlow.defaultDevice()?.protocol == Protocol.FCAST
        val tv = Remotes.tvRemote(CastManager.state.value.active, MirrorService.state.value.running, TvLink.session, tvPaired)
        if (tv) TvFlow.remote(this) else openRemote()
    }

    /** The page shown now, when it is a web page (not the start page, not a lost renderer). */
    private fun webPage(): String? = if (webDead) null else web.url?.takeIf { Urls.isHttp(it) }

    /** The Cast button: blue once the page has played something (or yt-dlp is looking). */
    private fun refreshFab() {
        val s = catcher.session
        val n = s.count()
        val yt = catcher.yt?.takeIf { it.running }
        castButton.text = when {
            yt != null && n > 0 -> "Cast ($n) · yt-dlp…"
            yt != null -> "Cast · yt-dlp…"
            n > 0 -> "Cast ($n)"
            else -> "Cast"
        }
        val hot = n > 0 || s.mseSeen || yt != null
        castButton.stylePill(blue = hot)
        castButton.compoundDrawablesRelative[0]?.mutate()?.setTint(if (hot) dk.pennico.tabcast.look.Look.SEL_INK else dk.pennico.tabcast.look.Look.GLYPH)
    }

    fun openSheet() {
        if (sheet != null) return
        sheet = CastSheet(this, catcher).also { it.show() }
    }

    private fun openRemote() = startActivity(Intent(this, RemoteActivity::class.java))

    private fun toUrl(input: String): String {
        val t = input.trim()
        if (Urls.isHttp(t)) return t
        if (!t.contains(' ') && t.contains('.') && !t.endsWith('.')) return "https://$t"
        return "https://duckduckgo.com/?q=" + Uri.encode(t)
    }

    /** Load [url], applying a site rule's user agent first. */
    fun go(url: String) {
        // Web pages only: loadUrl("javascript:…") runs in the page shown now. The start page has its own way in (home()).
        if (!Urls.isHttp(url)) { AppLog.i("browser: not a web address, not opened (${url.substringBefore(':').take(20)}:)"); return }
        applyRuleUa(url)
        web.loadUrl(url)
    }

    private fun applyRuleUa(url: String): Boolean {
        val ua = catcher.rulesFor(url).firstNotNullOfOrNull { it.userAgent }
        val want = when (ua) {
            null -> if (TabCastApp.prefs.desktopMode) catcher.desktopUa else catcher.mobileUa
            "desktop" -> catcher.desktopUa
            "mobile" -> catcher.mobileUa
            else -> ua
        }
        if (web.settings.userAgentString == want) return false
        web.settings.userAgentString = want
        catcher.userAgent = want
        TabCastApp.webUserAgent = want
        return true
    }

    private fun home() {
        if (webDead) return
        val p = TabCastApp.prefs
        startToken = java.util.UUID.randomUUID().toString()
        startTokens += startToken
        val st = CastManager.state.value
        val tv = CastFlow.defaultDevice()
        val last = p.lastUrl?.takeIf { Urls.isHttp(it) && p.bookmarks.none { b -> b.url == it } }
        val page = StartPage.html(StartPage.Model(
            token = startToken,
            sites = p.bookmarks.map { StartPage.Site(it.title, it.url) },
            tests = dk.pennico.tabcast.Prefs.TEST_PAGES.map { StartPage.Site(it.title.substringAfter(": "), it.url) },
            recent = p.recent.take(8),
            tv = tv?.label,
            nowPlaying = if (st.active) (st.title ?: "a video") else if (dk.pennico.tabcast.tvlink.TvLink.session)
                dk.pennico.tabcast.tvlink.TvLink.state.value.title?.takeIf { it.isNotBlank() } ?: "a page" else null,
            lastPage = last?.let { StartPage.Site(p.lastTitle?.takeIf { t -> t.isNotBlank() } ?: Urls.host(it), it) },
            mirror = true,
        ))
        catcher.newPage("about:blank")
        web.loadDataWithBaseURL(null, page, "text/html", "utf-8", null)
        urlBar.setText("")
    }

    /** A tabcast:// link on the start page (only with the current page's token). */
    private fun startAction(url: String): Boolean {
        val k = Regex("[?&]k=([^&]+)").find(url)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        val (action, q) = StartPage.parseAction(url, k?.takeIf { it in startTokens } ?: return false) ?: return false
        val p = TabCastApp.prefs
        val i = q["i"]?.toIntOrNull()
        when (action) {
            "go" -> q["q"]?.trim()?.takeIf { it.isNotEmpty() }?.let { go(toUrl(it)) }
            "add" -> addSite(null)
            "edit" -> p.bookmarks.getOrNull(i ?: -1)?.let { editSite(i!!, it) }
            "recast" -> p.recent.getOrNull(i ?: -1)?.let { r ->
                startActivity(Intent(this, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, r.pageUrl ?: r.mediaUrl))
            }
            "clear-recent" -> dialog("Clear the list of recent casts?")
                .setPositiveButton("Clear") { _, _ -> p.recent = emptyList(); home() }.setNegativeButton("Cancel", null).show()
            "tvs" -> startActivity(Intent(this, DevicesActivity::class.java))
            "remote" -> openRemoteNow()
            "files" -> startActivity(Intent(this, FilesActivity::class.java))
            "mirror" -> startActivity(Intent(this, MirrorActivity::class.java))
            else -> return false
        }
        return true
    }

    /** Add a site to the start page: [current] = the page shown now, or ask for an address. */
    private fun addSite(current: String?) {
        val name = EditText(this).apply { hint = "Name"; setText(if (current != null) web.title ?: Urls.host(current) else "") }
        val addr = EditText(this).apply {
            hint = "Address, e.g. raiplay.it"; setText(current ?: ""); isSingleLine = true
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        dialog("Add to start page").setView(column(20) { addView(name, matchWrap()); addView(addr, matchWrap()) })
            .setPositiveButton("Add") { _, _ ->
                val url = toUrl(addr.text.toString())
                if (!Urls.isHttp(url) || addr.text.isBlank()) return@setPositiveButton
                val title = name.text.toString().trim().ifEmpty { Urls.host(url).removePrefix("www.") }
                TabCastApp.prefs.bookmarks = TabCastApp.prefs.bookmarks.filter { it.url != url } + Bookmark(title, url)
                Toast.makeText(this, "Added to the start page", Toast.LENGTH_SHORT).show()
                if (web.url == "about:blank") home()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun editSite(i: Int, b: Bookmark) {
        dialog(b.title).setItems(arrayOf("Rename", "Move to the front", "Remove")) { _, which ->
            val list = TabCastApp.prefs.bookmarks.toMutableList()
            if (i !in list.indices || list[i] != b) return@setItems
            when (which) {
                0 -> {
                    val input = EditText(this).apply { setText(b.title) }
                    dialog("Rename").setView(column(20) { addView(input, matchWrap()) }).setPositiveButton("Save") { _, _ ->
                        list[i] = b.copy(title = input.text.toString().trim().ifEmpty { b.title }); TabCastApp.prefs.bookmarks = list; home()
                    }.setNegativeButton("Cancel", null).show()
                }
                1 -> { list.removeAt(i); list.add(0, b); TabCastApp.prefs.bookmarks = list; home() }
                2 -> { list.removeAt(i); TabCastApp.prefs.bookmarks = list; home() }
            }
        }.show()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(urlBar.windowToken, 0)
        urlBar.clearFocus()
    }

    private fun menu(anchor: View) {
        val p = PopupMenu(this, anchor)
        val m = p.menu
        val page = webPage()
        m.add(0, 1, 0, "Start page")
        m.add(0, 2, 0, "Add this page to the start page")
        m.add(0, 3, 0, "Find the video with yt-dlp")
        m.add(0, 4, 0, "Desktop site").apply { isCheckable = true; isChecked = TabCastApp.prefs.desktopMode }
        m.add(0, 12, 0, "Ad blocking on this site…")
        m.add(0, 9, 0, "Open this page on the TV")
        m.add(0, 10, 0, "Open on the TV with my login")
        m.add(0, 5, 0, "TVs")
        m.add(0, 6, 0, "Remote")
        m.add(0, 7, 0, "Share page link")
        m.add(0, 8, 0, "Settings")
        m.add(0, 13, 0, "Check for updates")
        // Items about the page shown are greyed out on the start page (they did nothing there).
        for (id in PAGE_ITEMS) m.findItem(id).isEnabled = page != null
        p.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> home()
                2 -> page?.let { u -> addSite(u) }
                3 -> page?.let { u ->
                    // Starts yt-dlp on the page at once; the Cast list shows it working (no second tap there).
                    catcher.runYt(catcher.session.pageUrl.takeIf { s -> Urls.isHttp(s) } ?: u)
                    openSheet()
                }
                4 -> {
                    TabCastApp.prefs.desktopMode = !TabCastApp.prefs.desktopMode
                    catcher.applyUa(TabCastApp.prefs.desktopMode); web.reload()
                }
                5 -> startActivity(Intent(this, DevicesActivity::class.java))
                6 -> openRemoteNow()
                7 -> page?.let { u ->
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u), "Share"))
                }
                8 -> startActivity(Intent(this, SettingsActivity::class.java))
                9, 10 -> page?.let { u -> TvFlow.open(this, u, withLogin = it.itemId == 10) }
                    ?: Toast.makeText(this, "Open a page first", Toast.LENGTH_SHORT).show()
                12 -> page?.let { u -> adsForSite(u) }
                13 -> startActivity(Intent(this, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_UPDATES, true).putExtra(SettingsActivity.EXTRA_CHECK, true))
            }
            true
        }
        p.show()
    }

    /** The site's own ad-blocking level (or back to the one for all sites); the page reloads with it. */
    private fun adsForSite(url: String) {
        val ads = TabCastApp.ads
        val site = ads.siteOf(url)
        val levels = dk.pennico.tabcast.core.adblock.FilterEngine.Level.entries
        val options = listOf("As on all sites (${ads.global.label})") + levels.map { it.label }
        val cur = ads.site(url)?.let { levels.indexOf(it) + 1 } ?: 0
        dialog("Ad blocking on $site").setSingleChoiceItems(options.toTypedArray(), cur) { d, i ->
            ads.setSite(url, if (i == 0) null else levels[i - 1])
            AppLog.i("ad blocking on $site: ${if (i == 0) "default" else levels[i - 1].label} (was ${catcher.adSummary()})")
            catcher.refreshAdLevel()
            web.reload()
            d.dismiss()
        }.show()
    }

    /** The "Open in …?" question on screen now: one at a time (a page could ask again and again after one tap). */
    private var asking: android.app.Dialog? = null
    /**
     * When the user said Cancel (0 = not on this page): the page asks no more while the tap that let it ask can still
     * carry it ([TAP_FOLLOW_MS]). A later tap of the user's own (a phone number, a map) is asked about again.
     */
    private var refusedAt = 0L
    /**
     * When a tap in the page itself last started a navigation of the main page (0 = none since): a server redirect of
     * that navigation to another app (a tracker, "continue in the app") follows the tap. A scroll or a touch on Tab
     * Cast's own bars is no tap in the page, so it lets nothing through.
     */
    private var tapNavAt = 0L

    private fun now() = android.os.SystemClock.uptimeMillis()

    /** A main-page redirect follows a tap in the page that started a navigation just before (once per tap). */
    private fun redirectFollowsTap(): Boolean {
        val at = tapNavAt
        if (at == 0L || now() - at >= TAP_FOLLOW_MS) return false
        tapNavAt = 0L
        return true
    }

    /** A page's link to another app, after a tap: say which app first (the page can't leave Tab Cast unasked). */
    private fun askToOpen(i: Intent) {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            AppLog.i("page link not asked about: the browser is going away"); return
        }
        if (asking?.isShowing == true) { AppLog.i("page link not asked about: a question is already open"); return }
        if (refusedAt != 0L && now() - refusedAt < TAP_FOLLOW_MS) {
            AppLog.i("page link not asked about: the user said Cancel just now"); return
        }
        val app = PageLinks.appName(this, i)
        asking = dialog("Open in $app?").setMessage("The page wants to open $app. Tab Cast stays open behind it.")
            .setPositiveButton("Open") { _, _ ->
                try { startActivity(i) } catch (e: Exception) { // none installed, or the app doesn't take links from others
                    AppLog.i("page link: $app not opened: ${e.javaClass.simpleName}")
                    Toast.makeText(this, "No app on this tablet opens this link.", Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton("Cancel") { _, _ -> refusedAt = now() }.show()
    }

    /** A main-page link to another app was refused: said once per page (the user may have tapped and seen nothing). */
    private var refusalShown = false

    private fun exitFullscreen() {
        customView?.let { fullscreen.removeView(it) }
        customView = null
        fullscreen.visibility = View.GONE
        customCb?.onCustomViewHidden()
        customCb = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = catcher.intercept(request)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (url.startsWith("tabcast:")) {
                if (request.isForMainFrame && !startAction(url)) AppLog.i("ignored a tabcast: link that isn't from the start page")
                return true
            }
            if (Urls.isHttp(url)) {
                if (request.isForMainFrame && catcher.blocksNavigation(url)) {
                    AppLog.i("blocked an ad page (filter lists): ${url.take(160)}")
                    Toast.makeText(this@BrowserActivity, "Blocked an ad page (${Urls.host(url)})", Toast.LENGTH_SHORT).show()
                    return true
                }
                if (request.isForMainFrame && request.hasGesture() && !request.isRedirect) tapNavAt = now()
                if (request.isForMainFrame && applyRuleUa(url)) { view.loadUrl(url); return true }
                return false
            }
            // intent: and other apps' links: only after a tap in the page itself, never into Tab Cast, and asked first.
            // A server redirect (a tracker, "continue in the app") of a navigation the user's tap started has no gesture
            // of its own: that tap counts.
            val tapped = request.hasGesture() || (request.isRedirect && request.isForMainFrame && redirectFollowsTap())
            when (val d = PageLinks.decide(this@BrowserActivity, url, request.isForMainFrame, tapped)) {
                is PageLinks.Refuse -> {
                    AppLog.i("page link not opened (${url.substringBefore(':').take(20)}:): ${d.why}")
                    if (request.isForMainFrame && !d.quiet && !refusalShown) {
                        refusalShown = true
                        Toast.makeText(this@BrowserActivity, "The page tried to open another app; nothing was opened", Toast.LENGTH_SHORT).show()
                    }
                }
                // An intent: link's web address: the same ad-page check as any other navigation of the page.
                is PageLinks.LoadHere -> if (catcher.blocksNavigation(d.url)) {
                    AppLog.i("blocked an ad page (filter lists, an intent link's address): ${d.url.take(160)}")
                    Toast.makeText(this@BrowserActivity, "Blocked an ad page (${Urls.host(d.url)})", Toast.LENGTH_SHORT).show()
                } else go(d.url)
                is PageLinks.Ask -> askToOpen(d.intent)
            }
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            catcher.newPage(url)
            refusedAt = 0L; refusalShown = false
            if (Urls.isHttp(url)) urlBar.setText(url)
            progress.visibility = View.VISIBLE
            pageProgress = 0
            renderBars()
        }

        override fun onPageFinished(view: WebView, url: String) {
            progress.visibility = View.INVISIBLE
            pageProgress = 100
            renderBars()
            if (Urls.isHttp(url)) {
                TabCastApp.prefs.lastUrl = url
                TabCastApp.prefs.lastTitle = view.title
                catcher.maybeAutoYt(url)
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (Urls.isHttp(url) && !urlBar.hasFocus()) urlBar.setText(url)
            if (Urls.isHttp(url)) catcher.maybeAutoYt(url)
        }

        /**
         * Android killed the page's renderer (on 2 GB, typically low memory while yt-dlp runs) or it crashed.
         * Unhandled, WebView then kills the whole app, which is what happened in v0.1.0.
         */
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            AppLog.i("page renderer gone (${if (detail.didCrash()) "crashed" else "stopped by Android, low memory"}); reopening the browser")
            rendererDeaths = RendererGuard.record(rendererDeaths, android.os.SystemClock.elapsedRealtime())
            rendererCrashed = detail.didCrash()
            webDead = true
            (view.parent as? ViewGroup)?.removeView(view)
            try { view.destroy() } catch (_: Throwable) {}
            recreate()
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) {
            progress.setProgressCompat(p, true)
            progress.visibility = if (p < 100) View.VISIBLE else View.INVISIBLE
            pageProgress = p
            renderBars()
        }

        override fun onReceivedTitle(view: WebView, title: String?) = renderBars()

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            customView?.let { exitFullscreen() }
            customView = view
            customCb = callback
            fullscreen.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            fullscreen.visibility = View.VISIBLE
            WindowCompat.getInsetsController(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        override fun onHideCustomView() = exitFullscreen()
    }
}

/**
 * A redirect this soon after a tap's navigation follows that tap, and a Cancel holds this long (a page's own activation
 * from one tap lasts about as long).
 */
private const val TAP_FOLLOW_MS = 5_000L

/** Which remote the one "Remote" opens. */
internal object Remotes {
    /**
     * True = the Tab Cast TV remote, false = the remote for a cast (FCast/Chromecast). A cast wins; a page, film or
     * mirroring on Tab Cast TV comes next; with nothing on, the TV remote when a Tab Cast TV is paired (it shows what the
     * TV has open, also from another device, and can check the TV for updates).
     */
    fun tvRemote(casting: Boolean, mirroring: Boolean, tvSession: Boolean, tvPaired: Boolean): Boolean = when {
        casting -> false
        mirroring || tvSession -> true
        else -> tvPaired
    }
}
