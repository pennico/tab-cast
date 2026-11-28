// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The browser's start page (v0.1.1): the user's sites as large tiles, recent casts with "Cast again",
 * the test pages folded away. Plain HTML + CSS, no scripts, nothing loaded from the network except recent-cast
 * thumbnails. 0.6: the app's look (light only): grey gradient buttons, striped lists with a blue selection, the LCD strip.
 *
 * Actions are `tabcast://<action>?...&k=<token>` links that BrowserActivity handles; the per-render [Model.token]
 * means no other page can trigger them. Colour tokens on :root (the values of shared Look.kt), system font stack,
 * 44 px minimum touch targets.
 */
object StartPage {
    data class Site(val title: String, val url: String)
    data class Recent(val title: String, val pageUrl: String?, val mediaUrl: String, val thumb: String?, val time: Long, val tv: String?)
    data class Model(
        val token: String,
        val sites: List<Site>,
        val tests: List<Site>,
        val recent: List<Recent>,
        val tv: String?,
        val nowPlaying: String?,
        val lastPage: Site?,
        val now: Long = System.currentTimeMillis(),
        /** 0.5.0: show "Mirror screen" among the big actions. */
        val mirror: Boolean = false,
    )

    fun esc(s: String): String = buildString(s.length + 16) {
        for (c in s) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;"); '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    /** A stable colour per site, readable with a white letter in both themes. */
    fun hue(host: String): Int = Math.floorMod(host.removePrefix("www.").hashCode(), 360)

    private fun letter(title: String, host: String): String =
        (title.firstOrNull { it.isLetterOrDigit() } ?: host.removePrefix("www.").firstOrNull() ?: '?').uppercaseChar().toString()

    fun ago(then: Long, now: Long): String {
        val m = (now - then) / 60_000
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            m < 24 * 60 -> "${m / 60} h ago"
            m < 7 * 24 * 60 -> "${m / (24 * 60)} d ago"
            else -> SimpleDateFormat("d MMM", Locale.ENGLISH).format(Date(then))
        }
    }

    private const val CAST_SVG = """<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M21 3H3c-1.1 0-2 .9-2 2v3h2V5h18v14h-7v2h7c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zM1 18v3h3c0-1.66-1.34-3-3-3zm0-4v2c2.76 0 5 2.24 5 5h2c0-3.87-3.13-7-7-7zm0-4v2c4.97 0 9 4.03 9 9h2c0-6.08-4.93-11-11-11z"/></svg>"""
    private const val MORE_SVG = """<svg viewBox="0 0 24 24" width="22" height="22" fill="currentColor" aria-hidden="true"><circle cx="5" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="19" cy="12" r="2"/></svg>"""
    private const val PLAY_SMALL = """<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>"""
    private const val MENU_SVG = """<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" style="vertical-align:-3px" aria-label="menu"><circle cx="12" cy="5" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="12" cy="19" r="2"/></svg>"""
    private const val PAGE_SVG = """<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20zm6.9 6h-2.9a15.7 15.7 0 0 0-1.4-3.6A8 8 0 0 1 18.9 8zM12 4c.8 1.2 1.5 2.5 1.9 4h-3.8c.4-1.5 1.1-2.8 1.9-4zM4.3 14a8 8 0 0 1 0-4h3.4a16.5 16.5 0 0 0 0 4H4.3zm.8 2h2.9c.3 1.3.8 2.5 1.4 3.6A8 8 0 0 1 5.1 16zM8 8H5.1a8 8 0 0 1 4.3-3.6C8.8 5.5 8.3 6.7 8 8zm4 12c-.8-1.2-1.5-2.5-1.9-4h3.8c-.4 1.5-1.1 2.8-1.9 4zm2.3-6H9.7a14.7 14.7 0 0 1 0-4h4.6a14.7 14.7 0 0 1 0 4zm.3 5.6c.6-1.1 1.1-2.3 1.4-3.6h2.9a8 8 0 0 1-4.3 3.6zm1.7-5.6a16.5 16.5 0 0 0 0-4h3.4a8 8 0 0 1 0 4h-3.4z"/></svg>"""
    private const val FILE_SVG = """<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M4 4h10l6 6v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2zm9 1.5V11h5.5L13 5.5zM8 13v6l5-3-5-3z"/></svg>"""
    private const val MIRROR_SVG = """<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M4 3h9a2 2 0 0 1 2 2v3h-2V5H4v12h5v2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2zm8 7h8a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2h-8a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2zm0 2v7h8v-7h-8z"/></svg>"""
    private const val PLAY_SVG = """<svg viewBox="0 0 24 24" width="40" height="40" fill="currentColor" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>"""

    private const val CSS = """
:root{--fg:#15171a;--muted:#555b63;--line:#d3d8df;--edge:#a8a8a8;--accent:#3c6fb8;--sel-top:#6fa2dc;--sel-bottom:#3c6fb8;--sel-line:#2f5c9c;
--row-b:#edf3fd;--btn-line:#777;--glyph:#262626;--ok:#3f9b48;--lcd-top:#f4f6e8;--lcd-bottom:#d9ddc5;--lcd-line:#8b8f79;--lcd-ink:#1f2118;--lcd-dim:#4c5040;
--sans:system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif}
*{box-sizing:border-box}html{-webkit-text-size-adjust:100%}
body{margin:0;background:#fff;color:var(--fg);font:15px/1.4 var(--sans);-webkit-tap-highlight-color:transparent}
a{color:inherit;text-decoration:none}
.wrap{max-width:1040px;margin:0 auto;padding:18px 22px 40px}
header{display:flex;align-items:center;gap:14px;flex-wrap:wrap}
.logo{width:46px;height:46px;border-radius:50%;border:1px solid var(--btn-line);background:radial-gradient(circle at 50% 30%,#fff 0,#fdfdfd 35%,#c6c6c6 100%);
box-shadow:inset 0 1px 0 #fff,0 1px 1px rgb(0 0 0/.25);color:var(--accent);display:grid;place-items:center;flex:none}
.logo svg{width:24px;height:24px}
.brand h1{margin:0;font-size:21px;font-weight:700}
.brand p{margin:1px 0 0;color:var(--muted);font-size:14px}
.pills{margin-left:auto;display:flex;gap:8px;flex-wrap:wrap}
.pill,.btn,.chip{display:inline-flex;align-items:center;gap:8px;border:1px solid var(--btn-line);background:linear-gradient(#fefefe,#cfcfcf);
box-shadow:inset 0 1px 0 #fff;color:var(--glyph);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.pill{min-height:40px;max-width:340px;padding:0 16px;border-radius:20px;font-size:14px}
.pill svg{flex:none;width:16px;height:16px}
.pill.cta{background:linear-gradient(var(--sel-top),var(--sel-bottom));border-color:var(--sel-line);color:#fff;font-weight:600}
.pill:active,.btn:active,.chip:active{background:linear-gradient(#d0d0d0,#a8a8a8)}
.dot{width:9px;height:9px;border-radius:50%;background:var(--ok);box-shadow:inset 0 -1px 1px rgb(0 0 0/.3);flex:none}
form{margin:18px 0 0;display:flex}
input[type=search]{flex:1;height:44px;border-radius:22px;border:1px solid #8f959c;background:#fff;color:var(--fg);padding:0 20px;font:inherit;font-size:16px;
box-shadow:inset 0 1px 3px rgb(0 0 0/.22);outline:none;-webkit-appearance:none}
input[type=search]:focus{border-color:var(--accent);box-shadow:inset 0 1px 3px rgb(0 0 0/.22),0 0 0 3px rgb(60 111 184/.35)}
input::placeholder{color:#767c84}
.acts{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px;margin-top:16px}
.act{display:flex;align-items:center;gap:14px;min-height:76px;padding:12px 16px;border-radius:10px;border:1px solid #9a9a9a;
background:linear-gradient(#fefefe,#e2e2e2);box-shadow:inset 0 1px 0 #fff,0 1px 1px rgb(0 0 0/.15)}
.act:active{background:linear-gradient(var(--sel-top),var(--sel-bottom));color:#fff;border-color:var(--sel-line)}
.act:active span,.act:active svg{color:#fff}
.act svg{width:34px;height:34px;flex:none;color:var(--accent)}
.act b{display:block;font-size:17px;font-weight:650}
.act span{display:block;color:var(--muted);font-size:13px;margin-top:1px}
.cont{display:flex;align-items:center;justify-content:center;gap:10px;margin-top:14px;min-height:44px;padding:0 16px;border-radius:7px;
border:1px solid var(--lcd-line);background:linear-gradient(var(--lcd-top),var(--lcd-bottom));box-shadow:inset 0 1px 3px rgb(0 0 0/.25);color:var(--lcd-ink);font-size:15px}
.cont b{font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.cont span{color:var(--lcd-dim);flex:none}
section{margin-top:22px;border:1px solid var(--line);border-radius:6px;overflow:hidden}
.sh{display:flex;align-items:center;justify-content:space-between;min-height:40px;padding:0 6px 0 12px;background:linear-gradient(#f7f7f7,#dcdcdc);border-bottom:1px solid var(--edge)}
.sh h2{margin:0;font-size:12px;font-weight:700;letter-spacing:.06em;text-transform:uppercase;color:#4b535e}
.btn{justify-content:center;min-height:30px;padding:0 12px;border-radius:4px;font-size:13px}
.grid,.cards{display:block}
.tw,.card{position:relative;border-bottom:1px solid #e3e7ec}
.tw:nth-child(even),.card:nth-child(even){background:var(--row-b)}
.tw:last-child,.card:last-child{border-bottom:0}
.tile{display:flex;align-items:center;gap:12px;min-height:54px;padding:6px 56px 6px 12px}
.tile:active,.card>a:active{background:linear-gradient(var(--sel-top),var(--sel-bottom));color:#fff}
.tile:active .tt span,.card>a:active .meta{color:#fff}
.av{width:34px;height:34px;border-radius:8px;display:grid;place-items:center;font-size:17px;font-weight:700;color:#fff;flex:none;box-shadow:inset 0 -1px 2px rgb(0 0 0/.25)}
.tt{min-width:0;display:flex;align-items:baseline;gap:12px;flex:1}
.tt b{font-size:16px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.tt span{color:var(--muted);font-size:13px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-left:auto}
.more{position:absolute;top:5px;right:6px;width:44px;height:44px;border-radius:22px;display:grid;place-items:center;color:var(--muted)}
.empty{padding:20px 16px;color:var(--muted);font-size:15px;line-height:1.5}
.empty b{color:var(--fg)}
.card{display:flex;align-items:center}
.card>a{flex:1;min-width:0;display:flex;align-items:center;gap:12px;padding:6px 12px}
.thumb{width:104px;aspect-ratio:16/9;flex:none;background:#e3e6ea;border:1px solid var(--line);position:relative;display:grid;place-items:center;color:#8e9298;overflow:hidden}
.thumb svg{width:26px;height:26px}
.thumb img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.cb{min-width:0}
.cb b{font-size:15px;font-weight:600;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.meta{color:var(--muted);font-size:13px;margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.ca{padding:0 10px;flex:none}
details{margin-top:24px;border-top:1px solid var(--line);padding-top:6px}
summary{list-style:none;color:var(--muted);font-size:14px;min-height:44px;display:flex;align-items:center;gap:8px}
summary::-webkit-details-marker{display:none}
summary:before{content:"";width:0;height:0;border:5px solid transparent;border-left:7px solid var(--muted);margin-right:-2px}
details[open] summary:before{border:5px solid transparent;border-top:7px solid var(--muted);margin-top:5px}
.chips{display:flex;flex-wrap:wrap;gap:8px;margin:4px 0 6px}
.chip{min-height:40px;padding:0 14px;border-radius:20px;font-size:14px}
.tip{margin-top:22px;color:var(--muted);font-size:13px}
@media (max-width:640px){.wrap{padding:14px 12px 32px}.pills{margin-left:0}.tt{flex-direction:column;gap:0}.tt span{margin-left:0}}
"""

    fun html(m: Model): String {
        val k = enc(m.token)
        fun act(a: String, i: Int? = null) = "tabcast://$a?" + (if (i != null) "i=$i&" else "") + "k=$k"
        val sb = StringBuilder(8192)
        sb.append("""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">""")
        sb.append("""<meta name="color-scheme" content="light"><title>Tab Cast</title><style>""").append(CSS).append("</style></head><body><div class=wrap>")

        // Header: brand, TV status, what's playing.
        sb.append("<header><div class=logo>").append(CAST_SVG).append("</div><div class=brand><h1>Tab Cast</h1>")
        sb.append("<p>Play videos on the TV.</p></div><div class=pills>")
        if (m.nowPlaying != null) {
            sb.append("<a class=pill href=\"").append(act("remote")).append("\">").append(PLAY_SMALL).append("On the TV: ").append(esc(m.nowPlaying)).append("</a>")
        }
        if (m.tv != null) sb.append("<a class=pill href=\"").append(act("tvs")).append("\"><span class=dot></span>").append(esc(m.tv)).append("</a>")
        else sb.append("<a class=\"pill cta\" href=\"").append(act("tvs")).append("\">Set up your TV</a>")
        sb.append("</div></header>")

        sb.append("<form action=\"tabcast://go\" method=get><input type=hidden name=k value=\"").append(esc(m.token))
        sb.append("\"><input type=search id=q name=q placeholder=\"Search or type a web address\" autocomplete=off enterkeyhint=go></form>")

        // 0.4.0 (light UI review): the big actions first.
        sb.append("<div class=acts><label class=act for=q>").append(PAGE_SVG)
            .append("<div><b>Cast a page</b><span>Open a site, start its video, tap Cast</span></div></label>")
        sb.append("<a class=act href=\"").append(act("files")).append("\">").append(FILE_SVG)
            .append("<div><b>Cast a file</b><span>A video on the tablet</span></div></a>")
        if (m.mirror) sb.append("<a class=act href=\"").append(act("mirror")).append("\">").append(MIRROR_SVG)
            .append("<div><b>Mirror screen</b><span>Whatever the tablet shows, on the TV</span></div></a>")
        sb.append("</div>")

        m.lastPage?.let { p ->
            sb.append("<a class=cont href=\"").append(esc(p.url)).append("\"><span>Continue:</span><b>").append(esc(p.title))
                .append("</b><span>").append(esc(Urls.host(p.url))).append("</span></a>")
        }

        // The user's sites.
        sb.append("<section><div class=sh><h2>Your sites</h2><a class=btn href=\"").append(act("add")).append("\">+ Add</a></div>")
        if (m.sites.isEmpty()) {
            sb.append("<div class=empty><b>Add the sites you watch videos on.</b><br>Open a site and choose <b>").append(MENU_SVG).append(" → Add to start page</b>, ")
            sb.append("or tap <b>+ Add</b> and type its address.</div>")
        } else {
            sb.append("<div class=grid>")
            for ((i, s) in m.sites.withIndex()) {
                val host = Urls.host(s.url)
                sb.append("<div class=tw><a class=tile href=\"").append(esc(s.url)).append("\"><div class=av style=\"background:hsl(")
                    .append(hue(host)).append(" 48% 42%)\">").append(esc(letter(s.title, host))).append("</div><div class=tt><b>")
                    .append(esc(s.title)).append("</b><span>").append(esc(host.removePrefix("www."))).append("</span></div></a>")
                    .append("<a class=more href=\"").append(act("edit", i)).append("\" aria-label=\"Edit ").append(esc(s.title)).append("\">")
                    .append(MORE_SVG).append("</a></div>")
            }
            sb.append("</div>")
        }
        sb.append("</section>")

        // Recent casts.
        if (m.recent.isNotEmpty()) {
            sb.append("<section><div class=sh><h2>Recently on the TV</h2><a class=btn href=\"").append(act("clear-recent")).append("\">Clear</a></div><div class=cards>")
            for ((i, r) in m.recent.withIndex()) {
                val open = r.pageUrl ?: r.mediaUrl
                val host = Urls.host(open).removePrefix("www.")
                sb.append("<div class=card><a href=\"").append(esc(open)).append("\"><div class=thumb>").append(PLAY_SVG)
                if (r.thumb != null && Urls.isHttp(r.thumb)) {
                    sb.append("<img src=\"").append(esc(r.thumb)).append("\" alt=\"\" loading=lazy referrerpolicy=no-referrer onerror=\"this.remove()\">")
                }
                sb.append("</div><div class=cb><b>").append(esc(r.title)).append("</b><div class=meta>").append(esc(host)).append(" · ")
                    .append(ago(r.time, m.now))
                if (r.tv != null) sb.append(" · ").append(esc(r.tv))
                sb.append("</div></div></a><div class=ca><a class=btn href=\"").append(act("recast", i)).append("\">Cast again</a></div></div>")
            }
            sb.append("</div></section>")
        }

        // Test pages, out of the way.
        sb.append("<details><summary>Test pages: check that casting works</summary><div class=chips>")
        for (t in m.tests) sb.append("<a class=chip href=\"").append(esc(t.url)).append("\">").append(esc(t.title)).append("</a>")
        sb.append("<a class=chip href=\"").append(act("tvs")).append("\">TV test video</a></div></details>")

        sb.append("<p class=tip>From Brave, VLC or any app: <b>Share → Cast to TV</b> sends a page or a video straight to the TV.</p>")
        sb.append("</div></body></html>")
        return sb.toString()
    }

    /** Parses a `tabcast://action?i=..&k=..` link; null unless the token matches. */
    fun parseAction(url: String, token: String): Pair<String, Map<String, String>>? {
        if (!url.startsWith("tabcast://")) return null
        val rest = url.removePrefix("tabcast://")
        val action = rest.substringBefore('?').trimEnd('/')
        val q = rest.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        if (q["k"] != token) return null
        return action to q
    }
}
