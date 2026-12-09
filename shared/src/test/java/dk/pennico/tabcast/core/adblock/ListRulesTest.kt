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
            val miss = Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, Pattern.MAX_STEPS)
            assertEquals(Pattern.NO_MATCH, miss and 3L)
            // steps grow with the URL, not exponentially: a few per character
            assertTrue("${miss ushr 2} steps for ${url.length} chars", miss ushr 2 < 4L * url.length)
            val hit = Pattern.scan(p, o, n, flags, "$url&cid=1", hr.first, hr.last + 1, Pattern.MAX_STEPS)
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

    /** A URL that needs more than the step cap doesn't match (instead of stalling the page's loading). */
    @Test fun matcherGivesUp() {
        val one = only("/a*b*c*d*e^")
        var pat: Triple<ByteArray, Int, Int>? = null
        var flags = 0
        one.forEachPattern { p, o, n, f -> pat = Triple(p, o, n); flags = f }
        val (p, o, n) = pat!!
        val url = "https://x.example/" + "a/b/c/d/".repeat(50) + "e/"
        val hr = Domains.hostRange(url)
        assertEquals(Pattern.MATCH, Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, Pattern.MAX_STEPS) and 3L)
        assertEquals(Pattern.GAVE_UP, Pattern.scan(p, o, n, flags, url, hr.first, hr.last + 1, 10) and 3L)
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
