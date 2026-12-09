// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dk.pennico.tabcast.AppLog
import dk.pennico.tabcast.core.CatchSession
import dk.pennico.tabcast.core.JsEvent
import dk.pennico.tabcast.core.Kind
import dk.pennico.tabcast.core.Prober
import dk.pennico.tabcast.core.SiteRule
import dk.pennico.tabcast.core.SiteRules
import dk.pennico.tabcast.core.StreamInfo
import dk.pennico.tabcast.core.YtDlpPicker
import dk.pennico.tabcast.core.adblock.FilterEngine
import dk.pennico.tabcast.core.adblock.FilterEngine.Level
import dk.pennico.tabcast.core.adblock.T
import dk.pennico.tabcast.core.Urls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.Collections

/** What [WebCatcher] needs from the app it runs in (Tab Cast on the tablet, Tab Cast TV). Read on the main thread. */
interface CatcherHost {
    /** Pages may start their own video (no "user gesture required"). */
    val pageAutoplay: Boolean
    /** Ad/tracker blocking level for a page (its site's own setting, else the app's). Main thread. */
    fun adLevel(pageUrl: String): Level
    val desktopMode: Boolean
    fun rules(): List<SiteRule>
    /** The WebView's user agent changed (the tablet reuses it for stream requests). */
    fun userAgentChanged(ua: String) {}
    /** yt-dlp on a page, where the app has it (the tablet); null on the TV. */
    val ytdlp: (suspend (ctx: Context, url: String, rules: List<SiteRule>, referer: String?, onStep: (String) -> Unit) -> YtDlpPicker.Result)?
        get() = null
}

/**
 * Makes a WebView catch media: injects assets/inject.js at document start into every frame, listens to its messages,
 * and watches every request in shouldInterceptRequest. Results go into [session] (one per page).
 */
class WebCatcher(private val ctx: Context, private val web: WebView, private val scope: CoroutineScope,
                 private val host: CatcherHost) {
    @Volatile var session: CatchSession = CatchSession("about:blank")
        private set
    var onChange: (() -> Unit)? = null
    var onPageTitle: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var pending = false
    private val probed: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val diagSeen: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val probeSem = Semaphore(3)
    // Frames' reply channels (main thread): the main frame's, the playing frame's, and every frame's (for commands to
    // all frames; a page with very many frames keeps the [MAX_FRAMES] that spoke last, plus the main and playing ones).
    private var topReply: JavaScriptReplyProxy? = null
    private var playingReply: JavaScriptReplyProxy? = null
    private val replies = LinkedHashSet<JavaScriptReplyProxy>()
    private var rules: List<SiteRule> = emptyList()
    private val ruleHandlers = ArrayList<ScriptHandler>()
    private var injectHandler: ScriptHandler? = null
    private val injectJs: String by lazy { ctx.assets.open("inject.js").bufferedReader().use { it.readText() } }
    private var docStart = false

    val desktopUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    lateinit var mobileUa: String
        private set

    @SuppressLint("SetJavaScriptEnabled")
    fun setup() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        // false: pages may start their own video. With true (v0.1.0) every play() not tied to a fresh tap was refused,
        // and many players (the hls.js demo among them) never started on the tablet.
        s.mediaPlaybackRequiresUserGesture = !host.pageAutoplay
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false)
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        // Web pages only: no file:// or content:// URLs (the start page is HTML text, the apps' assets don't need it).
        // The file-URL cross-access settings stay at their safe defaults (off).
        s.allowFileAccess = false
        s.allowContentAccess = false
        // "; wv" marks an app WebView; some sites then refuse logins or serve worse players. Look like Chrome.
        mobileUa = s.userAgentString.replace("; wv)", ")").replace(Regex("""\sVersion/\d+\.\d+"""), "")
        host.userAgentChanged(mobileUa)
        applyUa(host.desktopMode)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        // Each WebView capability is optional: if one is missing or fails, catching degrades instead of crashing.
        var listener = false
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(web, "tabcast", setOf("*")) { _, message: WebMessageCompat, sourceOrigin: Uri, isMainFrame, reply ->
                    onMessage(message.data, reply, Source(sourceOrigin.toString(), isMainFrame))
                }
                listener = true
            }
        } catch (t: Throwable) { AppLog.e("web message listener", t) }
        if (!listener) {
            web.addJavascriptInterface(object {
                @JavascriptInterface fun postMessage(s: String) { main.post { onMessage(s, null) } }
            }, "TabCastJs")
        }
        try {
            docStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            if (docStart) injectHandler = WebViewCompat.addDocumentStartJavaScript(web, injectJs, setOf("*"))
        } catch (t: Throwable) { docStart = false; AppLog.e("document-start script", t) }
        val wv = try { WebViewCompat.getCurrentWebViewPackage(ctx)?.versionName } catch (t: Throwable) { null }
        AppLog.i("WebView $wv; message listener: $listener; document-start script: $docStart")
        reloadRules()

        try {
            if (serviceWorkerHooks()) synchronized(WebCatcher) {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(serviceWorkerHook)
                serviceWorkerOwner = serviceWorkerHook
            }
        } catch (t: Throwable) { AppLog.e("service worker interception", t) }
    }

    /**
     * The process-wide service-worker hook. Runs on a Chromium network thread, not tied to any WebView: same hook as
     * the page's, never touches the WebView. It holds its catcher weakly, so a closed screen isn't kept alive by it.
     */
    internal class ServiceWorkerHook(catcher: WebCatcher) : ServiceWorkerClientCompat() {
        private val ref = WeakReference(catcher)
        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
            ref.get()?.intercept(request, serviceWorker = true)
    }

    internal val serviceWorkerHook = ServiceWorkerHook(this)

    @Volatile var disposed = false
        private set

    /**
     * The screen is closing (or its WebView is being replaced): stop catching, drop the callbacks into it and the
     * page scripts, and take the service-worker hook back if it is still this catcher's. Main thread, before
     * WebView.destroy().
     */
    fun dispose() {
        if (disposed) return
        disposed = true
        onChange = null; onPageTitle = null; onVideoState = null; onPageVideoProblem = null
        main.removeCallbacksAndMessages(null)
        pending = false
        yt?.job?.cancel(); yt = null
        forgetFrames()
        ruleHandlers.forEach { try { it.remove() } catch (_: Throwable) {} }
        ruleHandlers.clear()
        try { injectHandler?.remove() } catch (_: Throwable) {}
        injectHandler = null
        synchronized(WebCatcher) {
            if (serviceWorkerOwner === serviceWorkerHook) {
                serviceWorkerOwner = null
                try {
                    if (serviceWorkerHooks()) ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(NoServiceWorkerHook)
                } catch (t: Throwable) { AppLog.e("service worker interception", t) }
            }
        }
    }

    companion object {
        /** At most this many frames' reply channels are kept per page. */
        private const val MAX_FRAMES = 64

        /** The hook set on the process-wide service-worker controller last (it has one for all WebViews). */
        private var serviceWorkerOwner: ServiceWorkerHook? = null

        private fun serviceWorkerHooks() = WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)

        private object NoServiceWorkerHook : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
        }
    }

    fun applyUa(desktop: Boolean) {
        web.settings.userAgentString = if (desktop) desktopUa else mobileUa
        userAgent = web.settings.userAgentString
        host.userAgentChanged(userAgent)
    }

    /**
     * The WebView's user agent, for request hooks. Set on the main thread (here and by BrowserActivity's rule UA);
     * read on network threads, which must never call the WebView (v0.1.0 crashed on every site with a service worker:
     * "All WebView methods must be called on the same thread").
     */
    @Volatile var userAgent: String = ""

    /** (Re)register site-rule scripts: each in its own document-start script, so a broken rule only breaks itself. */
    fun reloadRules() {
        rules = host.rules()
        ruleHandlers.forEach { try { it.remove() } catch (_: Exception) {} }
        ruleHandlers.clear()
        if (!docStart) return
        for (r in rules) {
            val body = r.script ?: continue
            val js = "(window.__tabcastRules=window.__tabcastRules||[]).push({m:${JSONObject.quote(r.match.pattern)}," +
                "n:${JSONObject.quote(r.name)},f:function(){\n$body\n}});"
            try { ruleHandlers += WebViewCompat.addDocumentStartJavaScript(web, js, setOf("*")) } catch (e: Throwable) { AppLog.e("rule ${r.name}", e) }
        }
    }

    fun rulesFor(url: String): List<SiteRule> = SiteRules.forUrl(rules, url).let { r ->
        if (rules.isEmpty()) SiteRules.forUrl(host.rules(), url) else r
    }

    /** Called by the activity when the main frame starts a new document. */
    fun newPage(url: String) {
        if (Urls.stripFragment(url) == Urls.stripFragment(session.pageUrl)) return
        if (adRequests.get() > 0 && adLevel != Level.OFF) AppLog.i("ad blocking: ${adSummary()}")
        adBlocked.set(0); adRequests.set(0)
        forgetFrames()
        probed.clear()
        diagSeen.clear()
        yt?.let { if (Urls.stripFragment(it.pageUrl) != Urls.stripFragment(url)) { it.job?.cancel(); yt = null } }
        session = CatchSession(url, rulesFor(url)).also { it.listener = { changed() } }
        refreshAdLevel()
        changed()
        if (!docStart && Urls.isHttp(url)) web.evaluateJavascript(injectJs, null)
    }

    private fun changed() {
        if (pending) return
        pending = true
        main.postDelayed({ pending = false; onChange?.invoke() }, 250)
    }

    /** The page's own player, reported once a second while it plays (Tab Cast TV's remote): position, duration, paused. */
    var onVideoState: ((pos: Double, dur: Double?, paused: Boolean) -> Unit)? = null

    /** Ad blocking for the current page: its level, page-level exceptions, and what was blocked. */
    @Volatile var adLevel: Level = Level.OFF
        private set
    @Volatile private var adPageFlags = 0
    private val adBlocked = java.util.concurrent.atomic.AtomicInteger()
    private val adRequests = java.util.concurrent.atomic.AtomicInteger()
    val blockedCount: Int get() = adBlocked.get()
    val requestCount: Int get() = adRequests.get()
    /** The page's own video reported an error or a refused play() (Tab Cast TV suggests a lower ad-blocking level). */
    var onPageVideoProblem: ((String) -> Unit)? = null

    /** Re-reads the page's level after the user changed it (then reload the page). */
    fun refreshAdLevel() {
        val url = session.pageUrl
        adLevel = if (Urls.isHttp(url)) host.adLevel(url) else Level.OFF
        adPageFlags = AdBlock.engine?.pageFlags(url) ?: 0
        if (adPageFlags and FilterEngine.PAGE_ALLOWED != 0) adLevel = Level.OFF
    }

    /** A main-frame navigation to a known ad/malware page (pop-unders): the app refuses it. */
    fun blocksNavigation(url: String): Boolean {
        val e = AdBlock.engine ?: return false
        if (adLevel == Level.OFF || !Urls.isHttp(url)) return false
        return e.blocksDocument(url, session.pageUrl)
    }

    /** One line about the current page's blocking, for the log. */
    fun adSummary(): String = "${adBlocked.get()} of ${adRequests.get()} requests blocked on ${Urls.host(session.pageUrl)} (${adLevel.label})"

    /** Key (see [JsEvent.frameKey]) of the frame whose video played last: where player commands go. */
    @Volatile internal var playingFrame: String? = null
        private set

    /** Keeps [reply] as the newest frame channel; past [MAX_FRAMES] the oldest other than the main and playing go. */
    private fun remember(reply: JavaScriptReplyProxy) {
        replies.remove(reply)
        replies += reply
        if (replies.size <= MAX_FRAMES) return
        val it = replies.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p !== topReply && p !== playingReply) { it.remove(); return }
        }
    }

    private fun forgetFrames() {
        topReply = null; playingReply = null; playingFrame = null
        replies.clear()
    }

    /** Where a message came from, as the WebView reports it (null on the old JavaScript-interface path). */
    internal class Source(val origin: String, val isMainFrame: Boolean)

    internal fun onMessage(data: String?, reply: JavaScriptReplyProxy?, source: Source? = null) {
        if (disposed) return
        if (data != null && data.contains("\"t\":\"state\"")) {
            try {
                val o = org.json.JSONObject(data)
                if (o.optString("t") == "state") {
                    onVideoState?.invoke(o.optDouble("pos", 0.0), o.optDouble("dur").takeIf { !it.isNaN() }, o.optBoolean("paused", true))
                    return
                }
            } catch (_: Exception) {}
        }
        if (data != null && reply != null && (data.contains("\"t\":\"css?\"") || data.contains("\"t\":\"keys\""))) { cosmetic(data, reply, source); return }
        val parsed = JsEvent.parse(data ?: return) ?: return
        val e = if (source == null) parsed else parsed.fromSource(source.origin, source.isMainFrame, session.pageUrl)
        // Only the main frame's message sets the page's reply channel, and only a frame's own "play" makes it the one
        // player commands go to: an ad frame (about:blank, srcdoc, sandboxed) can't take the page's or a player's.
        if (reply != null) {
            if (source?.isMainFrame == true) topReply = reply
            remember(reply)
            // The playing frame loaded a new document (next episode, a reload): its new channel takes the commands.
            // Only a frame whose own origin is known (or the main frame) can; about:blank, srcdoc and sandboxed can't.
            if (source != null && playingFrame != null && playingReply !== reply) {
                val key = JsEvent.frameKey(source.origin, source.isMainFrame, parsed.frameUrl)
                if (key == playingFrame && (source.isMainFrame || Urls.isHttp(key))) playingReply = reply
            }
        }
        if (e.type == "play") {
            val key = if (source != null) JsEvent.frameKey(source.origin, source.isMainFrame, parsed.frameUrl)
                else e.frameUrl?.let { Urls.origin(it) }
            // A sandboxed frame takes the commands only from another sandboxed frame (or when nothing played yet).
            if (key != null && (!e.opaqueFrame || playingFrame.let { it == null || it.startsWith("opaque:") })) {
                playingFrame = key
                playingReply = reply
            }
        }
        if (e.type == "diag") {
            val msg = try { org.json.JSONObject(data).optString("msg") } catch (_: Exception) { "" }
            if (msg.startsWith("video error") || msg.startsWith("play() refused: NotSupported")) onPageVideoProblem?.invoke(msg)
            if (msg.isNotEmpty() && diagSeen.size < 30 && diagSeen.add(msg)) AppLog.i("page video (${Urls.host(e.frameUrl ?: "")}): $msg")
            return
        }
        session.onJs(e)
        if (e.type == "page" && e.top) e.title?.let { onPageTitle?.invoke(it) }
    }

    /**
     * Element hiding: a frame asks for its CSS at document start ("css?"), and at Aggressive sends the classes/ids it
     * has ("keys") to get the generic rules that apply to them. Answered through the frame's own reply channel.
     */
    private fun cosmetic(data: String, reply: JavaScriptReplyProxy, source: Source?) {
        val eng = AdBlock.engine ?: return
        try {
            val o = JSONObject(data)
            val claimed = JsEvent(type = "css", frameUrl = o.optString("frame").ifEmpty { null }, top = o.optBoolean("top"))
            val checked = if (source == null) claimed else claimed.fromSource(source.origin, source.isMainFrame, session.pageUrl)
            val frame = checked.frameUrl ?: ""
            val frameHost = (if (checked.frameUrl == claimed.frameUrl) o.optString("host") else "").ifEmpty { Urls.host(frame) }
            val level = if (checked.top && Urls.isHttp(frame)) host.adLevel(frame) else adLevel
            if (level == Level.OFF || adPageFlags and FilterEngine.PAGE_ALLOWED != 0) return
            val sels = if (o.optString("t") == "css?") eng.specificSelectors(frameHost, level, adPageFlags)
            else {
                val a = o.optJSONArray("k") ?: return
                eng.genericSelectors(frameHost, (0 until a.length()).map { a.optString(it) }, level, adPageFlags)
            }
            if (sels.isNotEmpty()) reply.postMessage("css:" + AdBlock.css(sels))
            if (o.optString("t") == "css?" && level == Level.AGGRESSIVE && adPageFlags and FilterEngine.PAGE_GENERICHIDE == 0) reply.postMessage("keys:on")
        } catch (t: Throwable) { AppLog.e("element hiding", t) }
    }

    /** Ask every frame to rescan (before opening the Cast list) or to pause its videos (after casting). */
    fun command(cmd: String) {
        val to = LinkedHashSet(replies)
        topReply?.let { to += it }
        playingReply?.let { to += it }
        for (p in to) try { p.postMessage(cmd) } catch (_: Exception) {}
        if (to.isEmpty()) web.evaluateJavascript("window.__tabcastCommand && window.__tabcastCommand(${JSONObject.quote(cmd)})", null)
    }

    /** A player command (play, toggle, seek:<s>, seekby:<s>) for the frame whose video played last, else every frame. */
    fun commandPlaying(cmd: String) {
        val p = playingReply
        if (p == null) command(cmd) else try { p.postMessage(cmd) } catch (_: Exception) { command(cmd) }
    }

    /** The playing video fills the screen inside the page (CSS, no gesture needed); [restoreInPage] undoes it. */
    fun maximizeInPage() {
        commandPlaying("maximize")
        // An embedded player of another origin: the top page makes its iframe fill the screen (found by that origin).
        val o = playingFrame
        if (o != null && Urls.isHttp(o) && !o.equals(Urls.origin(session.pageUrl), ignoreCase = true))
            topReply?.let { try { it.postMessage("maximize:$o") } catch (_: Exception) {} }
                ?: web.evaluateJavascript("window.__tabcastCommand && window.__tabcastCommand(${JSONObject.quote("maximize:$o")})", null)
    }

    fun restoreInPage() = command("restore")

    private val interceptErrors = java.util.concurrent.atomic.AtomicInteger()

    /** Headers of a redirect rule's neutral answer: any page may read it (scripts, XHR), nothing is cached. */
    private val neutralHeaders = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")

    /**
     * Request hook for the page (WebViewClient) and its service workers (ServiceWorkerClient). Called on Chromium's
     * network threads: it must not touch [web]. A failure here is logged and the request passes through untouched.
     */
    fun intercept(request: WebResourceRequest, serviceWorker: Boolean = false): WebResourceResponse? = try {
        if (disposed) null else interceptImpl(request, serviceWorker)
    } catch (t: Throwable) {
        if (interceptErrors.incrementAndGet() <= 5) AppLog.e("request hook failed (request passed through)", t)
        null
    }

    private fun interceptImpl(request: WebResourceRequest, serviceWorker: Boolean): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        val top = request.isForMainFrame && !serviceWorker
        if (!top) {
            adRequests.incrementAndGet()
            val eng = AdBlock.engine
            val level = adLevel
            if (eng != null && level != Level.OFF && Urls.isHttp(url)) {
                val headers = request.requestHeaders
                // the frame that asked (its Referer), so list exceptions for embedded players apply
                val frame = headers?.let { CatchSession.frameFromHeaders(it) }
                val r = FilterEngine.Request(url, T.of(url, headers, false), session.pageUrl, frame)
                if (eng.check(r, level) == FilterEngine.Verdict.BLOCK) {
                    adBlocked.incrementAndGet()
                    // a redirect rule's neutral answer (an empty script, a transparent GIF, …) keeps the page working
                    val red = eng.redirectFor(r)
                        ?: return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    return WebResourceResponse(red.mime, red.encoding, 200, "OK", neutralHeaders, red.open())
                }
            }
        }
        if (!top) {
            val h = HashMap(request.requestHeaders ?: emptyMap())
            if (h.keys.none { it.equals("User-Agent", true) }) h["User-Agent"] = userAgent
            session.onRequest(url, h)
        }
        return null
    }

    /** A yt-dlp run for the current page or a player embedded in it. Fields are read on the main thread. */
    class YtJob(val url: String, val pageUrl: String, val auto: Boolean, val key: String? = null) {
        private val t0 = android.os.SystemClock.elapsedRealtime()
        @Volatile var step: String = "starting"
        @Volatile var running = true
        @Volatile var error: String? = null
        @Volatile var found: String? = null
        var job: kotlinx.coroutines.Job? = null
        val seconds: Long get() = (android.os.SystemClock.elapsedRealtime() - t0) / 1000
    }

    /** The page's yt-dlp run (one at a time), shown on the Cast button and in the Cast list. Main thread. */
    var yt: YtJob? = null
        private set

    /**
     * Runs yt-dlp on [url] in the background and adds what it finds to the Cast list. User-visible progress and a
     * logged outcome (in v0.1.0 a YouTube run in the browser went on for minutes with no trace).
     */
    fun runYt(url: String, auto: Boolean = false, key: String? = null) {
        if (host.ytdlp == null) return
        val cur = yt
        if (cur != null && cur.url == url && (cur.running || cur.found != null)) return
        cur?.job?.cancel()
        val page = session.pageUrl
        val j = YtJob(url, page, auto, key)
        yt = j
        val rs = (rulesFor(url) + rulesFor(page)).distinct()
        val referer = if (Urls.stripFragment(url) != Urls.stripFragment(page)) page else null
        AppLog.i("browser: yt-dlp ${if (auto) "started by itself" else "asked"} for $url")
        changed()
        j.job = scope.launch {
            try {
                val resolve = host.ytdlp ?: error("no yt-dlp in this app")
                val r = resolve(ctx, url, rs, referer) { st -> j.step = st; changed() }
                if (yt !== j || Urls.stripFragment(session.pageUrl) != Urls.stripFragment(page)) return@launch
                val maxH = r.picks.mapNotNull { it.height }.maxOrNull()
                for ((i, p) in r.picks.take(3).withIndex()) {
                    val master = p.kind == Kind.DASH || p.note.contains("all qualities")
                    val info = StreamInfo(p.kind, isMaster = master, maxHeight = if (master) maxH else p.height,
                        durationSec = r.durationSec, live = r.live)
                    addExternal(p.url, p.kind, "yt-dlp", p.headers, r.title, r.thumb, info, bonus = 80 - i * 10)
                }
                j.found = r.title ?: "a video"
                AppLog.i("browser: yt-dlp found \"${j.found}\" in ${j.seconds} s; it is first in the Cast list")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                j.error = e.message ?: e.javaClass.simpleName
                AppLog.i("browser: yt-dlp gave nothing for $url after ${j.seconds} s: ${j.error}")
            } finally {
                j.running = false
                changed()
            }
        }
    }

    /** Pages of sites whose rule has "ytdlpAuto" (YouTube/Vimeo video pages) start yt-dlp without being asked. */
    fun maybeAutoYt(url: String) {
        if (!Urls.isHttp(url) || host.ytdlp == null) return
        val m = rulesFor(url).firstNotNullOfOrNull { r -> r.ytdlpAuto?.find(url) } ?: return
        // The video, not the URL: YouTube adds and drops parameters on the same video.
        val key = Urls.host(url).removePrefix("www.").removePrefix("m.") + "|" + m.value.trimStart('?', '&')
        val cur = yt
        if (cur != null && cur.key == key && (cur.running || cur.found != null)) return
        // Single-page sites (m.youtube.com) move to the next video without loading a new page.
        if (Urls.stripFragment(url) != Urls.stripFragment(session.pageUrl)) newPage(url)
        runYt(Urls.stripFragment(url), auto = true, key = key)
    }

    /** How a candidate is probed; tests replace it. Runs on an IO thread. */
    internal var prober: (url: String, kind: Kind, headers: Map<String, String>) -> StreamInfo = { u, k, h ->
        Prober.probe(u, k, h) { CookieManager.getInstance().getCookie(it) }
    }

    /**
     * Probe the best few candidates that haven't been probed (when the Cast list opens), and the first file of each
     * group of numbered files that is hidden as pieces only by its names: big ones (episodes) come back once probed.
     */
    fun probeTop(n: Int = 6) {
        val s = session
        for (c in s.ranked().take(n) + s.numberedToProbe()) {
            if (c.info?.httpStatus != null || c.info?.error != null) continue
            if (c.ad || !probed.add(c.url)) continue
            scope.launch(Dispatchers.IO) {
                probeSem.withPermit {
                    val hdr = c.headers.toMutableMap()
                    if (hdr.keys.none { it.equals("User-Agent", true) }) hdr["User-Agent"] = mobileUa
                    val info: StreamInfo = prober(c.url, c.kind, hdr)
                    s.updateInfo(c.url, info)
                    AppLog.i("probe ${c.kind}${if (info.isMaster) " master" else ""} ${info.maxHeight ?: ""} status=${info.httpStatus} ${info.error ?: ""} ${c.url.take(160)}")
                }
            }
        }
    }

    fun addExternal(url: String, kind: Kind, via: String, headers: Map<String, String>, title: String?, thumb: String?, info: StreamInfo?, bonus: Int) {
        session.add(url, kind, via, session.pageUrl, headers, System.currentTimeMillis(), title = title, thumb = thumb, info = info)
        session.get(url)?.let { if (bonus != 0) session.boost(url, bonus) }
    }
}
