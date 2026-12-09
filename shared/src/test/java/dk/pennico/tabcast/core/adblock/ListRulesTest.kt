// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core.adblock

import dk.pennico.tabcast.core.adblock.FilterEngine.Level.AGGRESSIVE
import dk.pennico.tabcast.core.adblock.FilterEngine.Level.STANDARD
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.ALLOW
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.BLOCK
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.NONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Real lines of the shipped lists: what players need (request types, embedded frames, redirects) and matcher cost. */
class ListRulesTest {
    companion object {
        private val dir = File("src/main/assets/filters")
        private val built by lazy {
            FilterLists.build(FilterLists.parseManifest(File(dir, "lists.txt").readText())) { File(dir, "$it.txt").takeIf { f -> f.exists() }?.bufferedReader() }
        }
        val engine: FilterEngine get() = built.first

        /** The line of a shipped list that contains [part] (the test fails if the lists dropped it). */
        fun line(part: String): String = dir.listFiles { f -> f.name.endsWith(".txt") }!!.asSequence()
            .flatMap { it.readLines().asSequence() }.first { part in it }
    }

    private fun only(vararg lines: String) = FilterBuilder().apply { lines.forEach { addLine(it) } }.build()

    private fun FilterEngine.v(url: String, type: Int, page: String, frame: String? = null) =
        check(FilterEngine.Request(url, type, page, frame), STANDARD)

    /** What the app infers for a request a player makes by XHR/fetch (no range, Accept any). */
    private fun guessed(url: String) = T.of(url, mapOf("Accept" to "*/*"), false)

    @Test fun playerXhrIsNotTakenForAMediaElement() {
        // ||minutemediaservices.com^$third-party, with @@||vms-videos.minutemediaservices.com^$xmlhttprequest,domain=si.com
        val playlist = "https://vms-videos.minutemediaservices.com/abc123/playlist.m3u8"
        assertEquals(ALLOW, engine.v(playlist, guessed(playlist), "https://www.si.com/nfl/video"))
        // @@||getpublica.com/playlist.m3u8$xmlhttprequest (against a host block)
        val publica = only("||getpublica.com^\$third-party", line("@@||getpublica.com/playlist.m3u8\$xmlhttprequest"))
        val u2 = "https://ads.getpublica.com/playlist.m3u8?x=1"
        assertEquals(ALLOW, publica.v(u2, guessed(u2), "https://news.example.org/"))
        // $media rules for ad videos: a <video> loading the ad is blocked, a player's segment by XHR isn't
        val ad = "https://dniadops-a.akamaihd.net/video-assets/spot-1.mp4"
        val page = "https://www.dplay.dk/videoer/x"
        line("||dniadops-a.akamaihd.net/video-assets/*.mp4\$media,domain=dplay.dk")
        assertEquals(BLOCK, engine.v(ad, T.of(ad, mapOf("Range" to "bytes=0-"), false), page))
        assertEquals(NONE, engine.v(ad, guessed(ad), page))
        // $media,redirect=<media stub> rules: never a block for the page's own stream
        for ((u, p) in listOf(
            "https://vod-a.akamaihd.net/vod/show/ep1/1080p/seg-12.ts" to "https://www.7tv.de/serien/x",
            "https://v.vikicdn.example/v/abc/seg_5.m4s?expire=1764000000&sig=x" to "https://www.viki.com/videos/1",
            "https://content.uplynk.example/x/seg00012.mp4" to "https://abc.go.com/watch/x",
        )) {
            assertEquals(u, NONE, engine.v(u, guessed(u), p))
            assertEquals(u, NONE, engine.v(u, T.XHR, p))
        }
    }

    @Test fun exceptionsForEmbeddedPlayers() {
        // ||imasdk.googleapis.com^ and @@||imasdk.googleapis.com/js/sdkloader/ima3.js$domain=…|geo.dailymotion.com|…
        val ima = "https://imasdk.googleapis.com/js/sdkloader/ima3.js"
        val news = "https://news.example.org/article"
        assertTrue(line("@@||imasdk.googleapis.com/js/sdkloader/ima3.js\$domain=").contains("|geo.dailymotion.com|"))
        assertEquals(BLOCK, engine.v(ima, T.SCRIPT, news))
        assertEquals(ALLOW, engine.v(ima, T.SCRIPT, news, "https://geo.dailymotion.com/player/x.html"))
        // @@||g.doubleclick.net/gampad/ads?*.crunchyroll.com$xmlhttprequest,domain=imasdk.googleapis.com
        val ads = "https://pubads.g.doubleclick.net/gampad/ads?iu=/1/x&url=https://www.crunchyroll.com/watch/x"
        assertEquals(BLOCK, engine.v(ads, T.XHR, "https://www.crunchyroll.com/watch/x"))
        assertEquals(ALLOW, engine.v(ads, T.XHR, "https://www.crunchyroll.com/watch/x", "https://imasdk.googleapis.com/js/core/bridge3.html"))
        // blocks are as strong as before: an ad frame's own requests and other hosts stay blocked
        val adFrame = "https://tpc.googlesyndication.com/safeframe/1-0-40/html/container.html"
        for (u in listOf("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://www.google-analytics.com/analytics.js")) {
            assertEquals(u, BLOCK, engine.v(u, T.SCRIPT, news, adFrame))
            assertEquals(u, BLOCK, engine.v(u, T.SCRIPT, news, "https://geo.dailymotion.com/player/x.html"))
        }
    }

    @Test fun redirectRulesOnTheLists() {
        val b = built.second
        // simple resources (noopjs, nooptext, 1x1.gif, …) are kept; script shims and media stubs are skipped
        assertTrue(b.stats.toString(), (b.stats["network.redirect"] ?: 0) >= 100)
        assertTrue(b.stats.toString(), (b.stats["network.redirect-rule"] ?: 0) >= 50)
        assertTrue(b.stats.toString(), (b.stats["skipped.redirect-resource"] ?: 0) >= 50)
        // ||imasdk.googleapis.com/js/sdkloader/ima3.js$script,redirect=google-ima.js,domain=nrl.com (and viki.com)
        val ima = "https://imasdk.googleapis.com/js/sdkloader/ima3.js"
        for (site in listOf("nrl.com", "viki.com")) {
            val l = dir.listFiles()!!.asSequence().filter { it.name.startsWith("ubo-") }.flatMap { it.readLines().asSequence() }
                .first { it.startsWith("||imasdk.googleapis.com/js/sdkloader/ima3.js\$script,redirect=google-ima.js,domain=$site") }
            assertEquals(l, NONE, only(l).v(ima, T.SCRIPT, "https://www.$site/"))
        }
        // a real noopjs rule answers an empty script instead of an error
        val noop = line("||go.oclasrv.com/apu.php\$script,redirect=noopjs")
        val url = "https://go.oclasrv.com/apu.php?zoneid=1"
        val r = FilterEngine.Request(url, T.SCRIPT, "https://news.example.org/")
        assertEquals(noop, BLOCK, engine.check(r, STANDARD))
        assertEquals(noop, Redirect.NOOP_JS, engine.redirectFor(r))
        // a plain host block stays a plain block
        assertNull(engine.redirectFor(FilterEngine.Request("https://securepubads.g.doubleclick.net/tag/js/gpt.js", T.SCRIPT, "https://news.example.org/")))
    }

    /** URLs that repeat the early parts of a 4-star rule and miss its last part made the old matcher take seconds. */
    @Test fun matcherIsLinear() {
        val rule = line("/?p=%2F*&h=https%3A%2F%2F*&r=&sid=*&qs=*&cid=")
        val one = only(rule)
        var pat: Triple<ByteArray, Int, Int>? = null
        var flags = 0
        one.forEachPattern { p, o, n, f -> pat = Triple(p, o, n); flags = f }
        val (p, o, n) = pat!!
        for (reps in listOf(10, 20, 40, 80, 400)) {
            val url = ("https://img.example.net/?p=%2Fx" + "&h=https%3A%2F%2Fa&r=&sid=1&qs=2".repeat(reps) + "&end=1").lowercase()
            val hr = Domains.hostRange(url)
            val miss = Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, FilterEngine.STEP_BUDGET)
            assertEquals(Pattern.NO_MATCH, miss and 3L)
            // steps grow with the URL, not exponentially: a few compares per character
            assertTrue("${miss ushr 2} steps for ${url.length} chars", miss ushr 2 < 4L * Pattern.COMPARE * url.length)
            val hit = Pattern.scan(p, o, n, flags, "$url&cid=1", hr.first, hr.last + 1, FilterEngine.STEP_BUDGET)
            assertEquals(Pattern.MATCH, hit and 3L)
        }
        // the whole engine on them (first party, Aggressive), also a 13 kB one: a generous bound (tens of ms here), the
        // old matcher took 20 s on the 2.6 kB one
        val lists = engine // built before the clock starts
        val t0 = System.nanoTime()
        for (reps in listOf(10, 20, 40, 80, 400)) {
            val url = "https://img.example.net/?p=%2Fx" + "&h=https%3A%2F%2Fa&r=&sid=1&qs=2".repeat(reps) + "&end=1"
            assertNotEquals(BLOCK, lists.check(FilterEngine.Request(url, T.IMAGE, "https://img.example.net/page"), AGGRESSIVE))
            assertEquals(BLOCK, one.check(FilterEngine.Request("$url&cid=1", T.IMAGE, "https://img.example.net/page"), AGGRESSIVE))
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("ADBLOCK crafted URLs: $ms ms")
        assertTrue("crafted URLs took $ms ms", ms < 2000)
    }

    /** A token the URL repeats has its rules tried once: the set of tried token slots. */
    @Test fun tokenSlotsOnce() {
        val set = SlotSet()
        for (i in 0 until 1000) assertTrue(set.add(i * 7))
        for (i in 0 until 1000) assertFalse(set.add(i * 7))
        assertTrue(set.add(1))
    }

    /** A URL that needs more than the step budget doesn't match (instead of stalling the page's loading). */
    @Test fun matcherGivesUp() {
        val one = only("/a*b*c*d*e^")
        var pat: Triple<ByteArray, Int, Int>? = null
        var flags = 0
        one.forEachPattern { p, o, n, f -> pat = Triple(p, o, n); flags = f }
        val (p, o, n) = pat!!
        val url = "https://x.example/" + "a/b/c/d/".repeat(50) + "e/"
        val hr = Domains.hostRange(url)
        assertEquals(Pattern.MATCH, Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, FilterEngine.STEP_BUDGET) and 3L)
        assertEquals(Pattern.GAVE_UP, Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, 10) and 3L)
    }

    /** Characters skipped while looking for where a part may start count as steps too. */
    @Test fun skippedCharactersCount() {
        val one = only("/zq-ad*x")
        var pat: Triple<ByteArray, Int, Int>? = null
        var flags = 0
        one.forEachPattern { p, o, n, f -> pat = Triple(p, o, n); flags = f }
        val (p, o, n) = pat!!
        val url = "https://img.example.net/" + "a".repeat(100_000) + "/zq-ad/x"
        val hr = Domains.hostRange(url)
        val all = Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, FilterEngine.STEP_BUDGET)
        assertEquals(Pattern.MATCH, all and 3L)
        assertTrue("${all ushr 2} steps for ${url.length} chars", all ushr 2 >= (url.length - 10) * Pattern.SKIP)
        assertEquals(Pattern.GAVE_UP, Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, 1000) and 3L)
        // the same for a later part
        val later = only("/ad/*zq-x")
        later.forEachPattern { pp, oo, nn, f ->
            val u2 = "https://img.example.net/ad/" + "b".repeat(100_000) + "zq-x"
            val h2 = Domains.hostRange(u2)
            assertEquals(Pattern.MATCH, Pattern.scan(pp, oo, nn, f, u2, h2.first, h2.last + 1, FilterEngine.STEP_BUDGET) and 3L)
            assertEquals(Pattern.GAVE_UP, Pattern.scan(pp, oo, nn, f, u2, h2.first, h2.last + 1, 1000) and 3L)
        }
    }

    /** A long URL made of pieces of real list rules (each piece matches a token's rules) costs one budget per request. */
    private fun crafted(size: Int, start: String = "https://img.example.net/x?"): String {
        val pats = ArrayList<String>()
        for (f in dir.listFiles { f -> f.name.endsWith(".txt") && f.name != "lists.txt" }!!.sortedBy { it.name }) for (l in f.readLines()) {
            if (l.length <= 6 || l.startsWith("!") || l.startsWith("@@") || l.startsWith("|") || l.contains("#")) continue
            val p = l.substringBefore('$')
            if (p.startsWith("/") && p.endsWith("/")) continue
            pats += p.replace("*", "").replace("^", "").dropLast(1)
        }
        val sb = StringBuilder(start)
        var i = 0
        while (sb.length < size) sb.append(pats[i++ % pats.size]).append('&')
        return sb.toString()
    }

    @Test fun longCraftedUrlStaysWithinOneBudget() {
        val lists = engine // built before the clock starts
        val url = crafted(100_000)
        val t0 = System.nanoTime()
        val r = FilterEngine.Request(url, T.IMAGE, "https://img.example.net/page")
        val v = lists.check(r, AGGRESSIVE)
        val red = lists.redirectFor(r)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("ADBLOCK ${url.length} chars of rule pieces: $v, $red, ${r.stepsUsed} steps, $ms ms")
        // every pass (blocks, exceptions, redirect) stops at its own budget
        assertTrue("gave up", r.gaveUp)
        val most = FilterEngine.STEP_BUDGET + FilterEngine.EXCEPTION_BUDGET + FilterEngine.REDIRECT_BUDGET
        assertTrue("${r.stepsUsed} steps", r.stepsUsed < most + 3L * url.length)
        // a generous bound (a few ms here; it took about 2 s before the budget was per request)
        assertTrue("$ms ms", ms < 1000)
    }

    /**
     * A long URL that uses up the block pass's budget keeps the block it already found: a host-list rule is found
     * first, and running out later only means an important rule may have been missed.
     */
    @Test fun blockPassStopKeepsTheBlockFound() {
        val page = "https://news.example.org/"
        // the shipped lists: an ad server on a host list (||adnxs.com^) with a long query of rule pieces
        line("||adnxs.com^")
        for (size in listOf(8_000, 16_000, 64_000)) {
            val url = crafted(size, "https://ib.adnxs.com/ut/v3?")
            val r = FilterEngine.Request(url, T.SCRIPT, page)
            assertEquals("${url.length} chars", BLOCK, engine.check(r, STANDARD))
            if (size >= 16_000) assertTrue("${url.length} chars: block pass ran out", r.gaveUp)
        }
        // a redirect rule's neutral answer stays too
        line("||go.oclasrv.com/apu.php\$script,redirect=noopjs")
        val r = FilterEngine.Request(crafted(64_000, "https://go.oclasrv.com/apu.php?zoneid=1&"), T.SCRIPT, page)
        assertEquals(BLOCK, engine.check(r, STANDARD))
        assertEquals(Redirect.NOOP_JS, engine.redirectFor(r))
        // a small list whose block pass surely runs out: 3000 rules that each scan the whole long query
        val rules = (0 until 3000).map { "/bx$it-*/zz^\$script,document" }
        val e = only(
            "||ads.example.net^", "||pop.example.net^\$document", "@@||ads.example.net/ok/", "||red.example.net^\$script,redirect=noopjs",
            *rules.toTypedArray(),
        )
        val q = (0 until 3000).joinToString("&") { "bx$it-=1" } + "&" + "y".repeat(20_000) + "&zz"
        val long = FilterEngine.Request("https://ads.example.net/a.js?$q", T.SCRIPT, page)
        assertEquals(BLOCK, e.check(long, STANDARD))
        assertTrue("block pass ran out", long.gaveUp)
        // the redirect answer has its own budget too
        val red = FilterEngine.Request("https://red.example.net/a.js?$q", T.SCRIPT, page)
        assertEquals(BLOCK, e.check(red, STANDARD))
        assertTrue("block pass ran out", red.gaveUp)
        assertEquals(Redirect.NOOP_JS, e.redirectFor(red))
        // the exceptions still get looked at
        assertEquals(ALLOW, e.check(FilterEngine.Request("https://ads.example.net/ok/a.js?$q", T.SCRIPT, page), STANDARD))
        // and a navigation to an ad page stays blocked
        assertTrue("long navigation", e.blocksDocument("https://pop.example.net/a.html?$q", page))
    }

    /** When the exception pass runs out of budget after a block was found, the request passes. */
    @Test fun budgetStopNeverBlocks() {
        val exceptions = (0 until 3000).map { "@@/ex$it-*/zz^\$script,document" }
        val e = only("||ads.example.net^", "||pop.example.net^\$document", "||strong.example.net^\$important", *exceptions.toTypedArray())
        val q = (0 until 3000).joinToString("&") { "ex$it-=1" } + "&" + "y".repeat(20_000) + "&zz"
        val page = "https://news.example.org/"
        val r = FilterEngine.Request("https://ads.example.net/a.js?$q", T.SCRIPT, page)
        assertEquals(NONE, e.check(r, STANDARD))
        assertTrue("gave up", r.gaveUp && r.stopped)
        // an important block needs no exception pass
        assertEquals(BLOCK, e.check(FilterEngine.Request("https://strong.example.net/a.js?$q", T.SCRIPT, page), STANDARD))
        // a short URL to the same host: blocked as before
        assertEquals(BLOCK, e.check(FilterEngine.Request("https://ads.example.net/a.js?ex1-=1", T.SCRIPT, page), STANDARD))
        assertEquals(ALLOW, e.check(FilterEngine.Request("https://ads.example.net/ex1-/zz/", T.SCRIPT, page), STANDARD))
        // the same for a navigation to an ad page
        assertFalse("long navigation", e.blocksDocument("https://pop.example.net/a.html?$q", page))
        assertTrue("short navigation", e.blocksDocument("https://pop.example.net/a.html", page))
    }

    /** Everyday URLs, long tracking ones included, stay far below the budget. */
    @Test fun everydayUrlsStayFarBelowTheBudget() {
        val track = "https://www.google-analytics.com/g/collect?v=2&tid=G-ABC123&gtm=45je&_p=1&cid=1.2&ul=en-us&sr=1920x1080" +
            "&dl=" + java.net.URLEncoder.encode("https://news.example.org/a/" + "long-article-title-".repeat(20) + "?utm_source=x&utm_medium=y", "UTF-8") +
            "&dt=" + "Article%20title%20".repeat(40) + "&en=page_view&_ee=1&ep.content_group=news&" + "ep.x=1&".repeat(100)
        val urls = listOf(
            "https://securepubads.g.doubleclick.net/gampad/ads?iu=/1/x&sz=300x250&url=https%3A%2F%2Fnews.example.org%2F" + "&cust_params=a%3D1".repeat(60),
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js?client=ca-pub-1",
            "https://cdn.example-cdn.net/static/js/chunk-12.min.js?v=12", "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
            "https://video.example.com/hls/seg-0001.ts?token=" + "a1b2c3".repeat(200), track,
        )
        var most = 0L
        for (u in urls) {
            for (t in listOf(T.SCRIPT, T.XHR, T.IMAGE, T.MEDIA_OR_XHR)) {
                val r = FilterEngine.Request(u, t, "https://news.example.org/")
                engine.check(r, AGGRESSIVE)
                engine.redirectFor(r)
                assertFalse(u, r.gaveUp)
                most = maxOf(most, r.stepsUsed)
            }
        }
        println("ADBLOCK everyday URLs: at most $most steps")
        assertTrue("$most steps", most < FilterEngine.STEP_BUDGET / 16)
    }

    /** The linear matcher answers like the plain recursive one on every pattern of the shipped lists. */
    @Test fun matcherAgreesWithReference() {
        val corpus = listOf(
            "https://www.example.com/", "https://securepubads.g.doubleclick.net/tag/js/gpt.js?network=1",
            "https://www.google-analytics.com/analytics.js", "https://cdn.example-cdn.net/static/js/chunk-12.min.js?v=12",
            "https://img.example.net/ads/banner-300x250.png", "https://news.example.org/ad/track?id=1&ref=https%3A%2F%2Fx.example%2F",
            "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8", "https://video.example.com/hls/seg-0001.ts?token=abc",
            "https://api.example.com/v1/collect?event=pageview&ts=1", "https://pixel.example.com/p.gif?u=x&e=imp",
            "https://example.com/wp-content/plugins/ads/ad.js", "https://a.example/b/c/d/e/f/g?h=i^j",
        )
        var n = 0
        var hits = 0
        engine.forEachPattern { p, o, len, f ->
            val text = String(p, o, len, Charsets.ISO_8859_1)
            val made = text.replace("*", "x/").replace('^', '/')
            val texts = corpus + listOf("https://h.example/$made", "https://$made", "https://h.example/$made/z", "https://h.example/" + made.dropLast(1))
            for (u in texts) {
                val s = if (f and FilterEngine.F_MATCH_CASE != 0) u else u.lowercase()
                val hr = Domains.hostRange(s)
                val want = Reference.matches(p, o, len, f, s, hr.first, hr.last + 1)
                val got = Pattern.matches(p, o, len, f, s, hr.first, hr.last + 1)
                assertEquals("pattern '$text' flags $f on $s", want, got)
                if (got) hits++
                n++
            }
        }
        assertTrue("$n checks, $hits matches", n > 100_000 && hits > 10_000)
    }

    /** The plain recursive matcher (exponential on crafted URLs), kept as the reference for [matcherAgreesWithReference]. */
    private object Reference {
        private fun sep(c: Char) = !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

        fun matches(p: ByteArray, o: Int, n: Int, flags: Int, s: String, hostStart: Int, hostEnd: Int): Boolean {
            val end = o + n
            if (n == 0) return true
            val first = star(p, o, end)
            return when {
                flags and FilterEngine.F_ANCHOR_HOST != 0 -> (hostStart until hostEnd).any { pos ->
                    (pos == hostStart || s[pos - 1] == '.') && seg(p, o, first, end, s, pos).let { it >= 0 && rest(p, first, end, flags, s, it) }
                }
                flags and FilterEngine.F_ANCHOR_START != 0 -> seg(p, o, first, end, s, 0).let { it >= 0 && rest(p, first, end, flags, s, it) }
                else -> (0..s.length).any { pos -> seg(p, o, first, end, s, pos).let { it >= 0 && rest(p, first, end, flags, s, it) } }
            }
        }

        private fun star(p: ByteArray, from: Int, end: Int): Int {
            for (i in from until end) if (p[i] == '*'.code.toByte()) return i
            return end
        }

        private fun seg(p: ByteArray, a: Int, b: Int, end: Int, s: String, pos: Int): Int {
            var i = pos
            for (k in a until b) {
                val c = p[k].toInt().toChar()
                if (c == '^') {
                    if (i == s.length) return if (k == end - 1) i else -1
                    if (!sep(s[i])) return -1
                } else if (i >= s.length || s[i] != c) return -1
                i++
            }
            return i
        }

        private fun rest(p: ByteArray, at: Int, end: Int, flags: Int, s: String, pos: Int): Boolean {
            if (at >= end) return flags and FilterEngine.F_ANCHOR_END == 0 || pos == s.length
            val a = at + 1
            val b = star(p, a, end)
            if (a == b) return if (a >= end) true else rest(p, b, end, flags, s, pos)
            return (pos..s.length).any { q -> seg(p, a, b, end, s, q).let { it >= 0 && rest(p, b, end, flags, s, it) } }
        }
    }
}
