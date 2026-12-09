// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core.adblock

import dk.pennico.tabcast.core.adblock.FilterEngine.Level.STANDARD
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.ALLOW
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.BLOCK
import dk.pennico.tabcast.core.adblock.FilterEngine.Verdict.NONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Request types a player may use, the requesting frame as a context for exceptions, redirect rules, list updates. */
class FilterContextTest {
    private fun engine(vararg lines: String): FilterEngine = FilterBuilder().apply { lines.forEach { addLine(it) } }.build()

    private fun FilterEngine.v(url: String, type: Int, page: String, frame: String? = null) =
        check(FilterEngine.Request(url, type, page, frame), STANDARD)

    private val news = "https://news.example.org/a"

    @Test fun mediaThatMayBeXhr() {
        val e = engine("||ads.example^\$media", "||all.example^", "||cdn.example^\$third-party",
            "@@||cdn.example/live/\$xmlhttprequest", "||x.example^\$xmlhttprequest", "||m.example^\$media,xmlhttprequest")
        // a $media rule (ad videos in a <video>) hits a media element's load, not what may be a player's XHR
        assertEquals(BLOCK, e.v("https://ads.example/ad.mp4", T.MEDIA, news))
        assertEquals(NONE, e.v("https://ads.example/ad.mp4", T.MEDIA_OR_XHR, news))
        // rules covering both still block
        assertEquals(BLOCK, e.v("https://all.example/seg-1.ts", T.MEDIA_OR_XHR, news))
        assertEquals(BLOCK, e.v("https://m.example/seg-1.ts", T.MEDIA_OR_XHR, news))
        // an XHR exception applies to what may be an XHR, not to a sure media element load
        assertEquals(ALLOW, e.v("https://cdn.example/live/x.m3u8", T.MEDIA_OR_XHR, news))
        assertEquals(BLOCK, e.v("https://cdn.example/live/x.m3u8", T.MEDIA, news))
        // an XHR-only rule doesn't block what may be a media element's load
        assertEquals(NONE, e.v("https://x.example/a.m3u8", T.MEDIA_OR_XHR, news))
        assertEquals(BLOCK, e.v("https://x.example/a.m3u8", T.XHR, news))
        // the other mixed guesses (script/XHR/beacon) keep blocking on any type they may be
        assertEquals(BLOCK, e.v("https://x.example/collect", T.UNKNOWN, news))
    }

    @Test fun frameWidensExceptionsOnly() {
        val e = engine("||ima.example^", "@@||ima.example/sdk/ima.js\$domain=player.example",
            "||ads.example^\$domain=player.example", "||cdn.player.example^\$third-party",
            "@@||cdn.player.example/lib/\$first-party")
        val frame = "https://embed.player.example/video/x"
        // the exception names the embedded player's site: it applies to the player frame's request
        assertEquals(BLOCK, e.v("https://ima.example/sdk/ima.js", T.SCRIPT, news))
        assertEquals(ALLOW, e.v("https://ima.example/sdk/ima.js", T.SCRIPT, news, frame))
        assertEquals(BLOCK, e.v("https://ima.example/other.js", T.SCRIPT, news, frame))
        // blocks keep the top page: a domain= block for the frame's site doesn't apply on another page
        assertEquals(NONE, e.v("https://ads.example/x.js", T.SCRIPT, news, frame))
        assertEquals(BLOCK, e.v("https://ads.example/x.js", T.SCRIPT, "https://www.player.example/", null))
        // a third-party block stays third-party by the top page, even from a frame of the request's own site
        assertEquals(BLOCK, e.v("https://cdn.player.example/ad.js", T.SCRIPT, news, frame))
        // a first-party exception applies when the frame is of the request's site
        assertEquals(BLOCK, e.v("https://cdn.player.example/lib/p.js", T.SCRIPT, news))
        assertEquals(ALLOW, e.v("https://cdn.player.example/lib/p.js", T.SCRIPT, news, frame))
        // a frame of the page's own host is the page
        assertEquals(BLOCK, e.v("https://ima.example/sdk/ima.js", T.SCRIPT, news, "https://news.example.org/embed"))
        assertNull(FilterEngine.Request("https://ima.example/x", T.SCRIPT, news, news).frameHost)
    }

    @Test fun redirectRules() {
        val b = FilterBuilder()
        listOf(
            "||ads.example^\$script,redirect=noopjs",
            "||pix.example^\$image,redirect=1x1.gif:5",
            "||png.example^\$image,redirect=2x2-transparent.png",
            "||ima.example/ima3.js\$script,redirect=google-ima.js,domain=site.example",
            "||cdn.example/ad.mp4\$media,redirect=noopmp4-1s",
            "||t.example^\$script,redirect-rule=noopjs",
            "||t.example/x/",
            "||plain.example^",
            "@@||t.example^\$redirect-rule",
        ).forEach { b.addLine(it) }
        val e = b.build()
        fun red(url: String, type: Int, page: String = news): Redirect? {
            val r = FilterEngine.Request(url, type, page)
            assertEquals(url, BLOCK, e.check(r, STANDARD))
            return e.redirectFor(r)
        }
        val js = red("https://ads.example/a.js", T.SCRIPT)
        assertEquals(Redirect.NOOP_JS, js)
        assertEquals("application/javascript", js!!.mime)
        assertEquals(0, js.size)
        assertEquals(Redirect.GIF_1X1, red("https://pix.example/p?x=1", T.IMAGE))
        assertEquals(Redirect.PNG_2X2, red("https://png.example/p", T.IMAGE))
        assertNull(red("https://plain.example/a.js", T.SCRIPT))
        // a script shim or a media stub isn't built in: the rule is skipped, not turned into a plain block
        assertEquals(NONE, e.v("https://ima.example/ima3.js", T.SCRIPT, "https://www.site.example/"))
        assertEquals(NONE, e.v("https://cdn.example/ad.mp4", T.MEDIA, news))
        // a redirect-rule never blocks by itself; it gives another rule's block its neutral answer
        assertEquals(NONE, e.v("https://t.example/y.js", T.SCRIPT, news))
        assertEquals(Redirect.NOOP_JS, red("https://t.example/x/y.js", T.SCRIPT))
        assertEquals(2, b.stats["skipped.redirect-resource"])
        assertEquals(1, b.stats["skipped.redirect-exception"])
        assertEquals(3, b.stats["network.redirect"])
        assertEquals(1, b.stats["network.redirect-rule"])
        assertFalse(e.blockedHost("t.example"))
        // the cache keeps them
        val buf = ByteArrayOutputStream()
        e.write(DataOutputStream(buf))
        val c = FilterEngine.read(DataInputStream(ByteArrayInputStream(buf.toByteArray())))
        assertEquals(Redirect.GIF_1X1, c.redirectFor(FilterEngine.Request("https://pix.example/p", T.IMAGE, news)))
        assertEquals(NONE, c.check(FilterEngine.Request("https://t.example/y.js", T.SCRIPT, news), STANDARD))
    }

    @Test fun redirectResources() {
        assertEquals(Redirect.NOOP_JS, Redirect.of("noop.js"))
        assertEquals(Redirect.NOOP_JS, Redirect.of("noopjs:10"))
        assertEquals(Redirect.NOOP_TEXT, Redirect.of("nooptext"))
        assertEquals(Redirect.NOOP_CSS, Redirect.of("abp-resource:blank-css"))
        assertNull(Redirect.of("google-ima.js"))
        assertNull(Redirect.of("noopmp3-0.1s"))
        assertNull(Redirect.of("googletagservices_gpt.js:5"))
        for (r in Redirect.entries) {
            assertTrue(r.names.all { Redirect.of(it) == r })
            if (r.mime.startsWith("image/")) {
                val w = r.names[0].substringBefore('x').toInt()
                val h = r.names[0].substringAfter('x').takeWhile { it.isDigit() }.toInt()
                assertEquals(w to h, imageSize(r.open().readBytes()))
                assertNull(r.encoding)
            } else assertEquals("utf-8", r.encoding)
        }
    }

    /** Width and height of a GIF or of a fully transparent RGBA PNG (chunk CRCs and pixel data checked), else fails. */
    private fun imageSize(b: ByteArray): Pair<Int, Int> {
        val bb = java.nio.ByteBuffer.wrap(b)
        if (String(b, 0, 6, Charsets.ISO_8859_1) == "GIF89a") {
            bb.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x3b, b.last().toInt())
            return bb.getShort(6).toInt() to bb.getShort(8).toInt()
        }
        assertEquals("\u0089PNG\r\n\u001a\n", String(b, 0, 8, Charsets.ISO_8859_1))
        var at = 8
        var size = 0 to 0
        val idat = ByteArrayOutputStream()
        while (at < b.size) {
            val len = bb.getInt(at)
            val type = String(b, at + 4, 4, Charsets.ISO_8859_1)
            val crc = java.util.zip.CRC32().apply { update(b, at + 4, 4 + len) }.value
            assertEquals("$type CRC", crc, bb.getInt(at + 8 + len).toLong() and 0xffffffffL)
            if (type == "IHDR") { size = bb.getInt(at + 8) to bb.getInt(at + 12); assertEquals(8, b[at + 16].toInt()); assertEquals(6, b[at + 17].toInt()) }
            if (type == "IDAT") idat.write(b, at + 8, len)
            at += 12 + len
            if (type == "IEND") break
        }
        assertEquals(b.size, at)
        val raw = java.util.zip.InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).readBytes()
        assertEquals(size.second * (1 + 4 * size.first), raw.size)
        assertTrue("transparent", raw.all { it.toInt() == 0 })
        return size
    }

    @Test fun listUpdateDoneOnlyWhenNothingIsMissing() {
        val lists = listOf(FilterLists.Entry("a", "", ""), FilterLists.Entry("b", "", ""), FilterLists.Entry("dl", "", "", shipped = false))
        val none: (String) -> Boolean = { false }
        assertTrue(FilterLists.updateComplete(lists, setOf("a", "b", "dl"), none))
        // nothing came (no internet behind the Wi-Fi): try again soon
        assertFalse(FilterLists.updateComplete(lists, emptySet(), none))
        assertFalse(FilterLists.updateComplete(lists, emptySet()) { true })
        // the download-only list never came
        assertFalse(FilterLists.updateComplete(lists, setOf("a", "b"), none))
        // it came last week, and a shipped list failed this time: done
        assertTrue(FilterLists.updateComplete(lists, setOf("a", "b")) { it == "dl" })
        assertTrue(FilterLists.updateComplete(lists, setOf("dl"), none))
    }

    /**
     * The app's update loop on a fake clock: [arrives] says whether a list's download works on a given try. Returns
     * the downloads per list, the recompiles, the waits between tries and the try count until the update is done.
     */
    private class Run(val downloads: Map<String, Int>, val recompiles: Int, val waits: List<Long>, val tries: Int)

    private fun runUpdate(lists: List<FilterLists.Entry>, arrives: (String, Int) -> Boolean): Run {
        val downloads = HashMap<String, Int>()
        val have = HashSet<String>()
        var recompiles = 0
        val waits = ArrayList<Long>()
        var now = 1_000_000L
        var retry: FilterLists.Retry? = null
        var tries = 0
        while (true) {
            tries++
            assertTrue("tries never end", tries <= 10)
            val fetched = HashSet<String>()
            for (l in FilterLists.toFetch(lists, retry)) {
                downloads[l.name] = (downloads[l.name] ?: 0) + 1
                if (arrives(l.name, tries)) { fetched += l.name; have += l.name }
            }
            if (fetched.isNotEmpty()) recompiles++
            // what the app keeps on disk between tries
            retry = FilterLists.Retry.decode(FilterLists.afterTry(lists, retry, fetched, now) { it in have }?.encode()) ?: break
            assertTrue(retry.due(retry.nextAt))
            assertFalse(retry.due(retry.nextAt - 1))
            waits += retry.nextAt - now
            now = retry.nextAt
        }
        return Run(downloads, recompiles, waits, tries)
    }

    @Test fun aListThatNeverComesIsRetriedAloneThenWaitsForNextWeek() {
        val lists = listOf(FilterLists.Entry("a", "", ""), FilterLists.Entry("b", "", ""), FilterLists.Entry("dl", "", "", shipped = false))
        val h = 3600_000L
        // the download-only list's host never answers: the others come once, one recompile, three short retries of
        // that list alone, then the update is done until next week
        val never = runUpdate(lists) { name, _ -> name != "dl" }
        assertEquals(mapOf("a" to 1, "b" to 1, "dl" to 4), never.downloads)
        assertEquals(1, never.recompiles)
        assertEquals(listOf(6 * h, 12 * h, 24 * h), never.waits)
        assertEquals(4, never.tries)
        // it comes on the second try: a second recompile, done
        val late = runUpdate(lists) { name, t -> name != "dl" || t == 2 }
        assertEquals(mapOf("a" to 1, "b" to 1, "dl" to 2), late.downloads)
        assertEquals(2, late.recompiles)
        assertEquals(listOf(6 * h), late.waits)
        // nothing comes (no internet behind the Wi-Fi): every list is tried each time, never a recompile
        val offline = runUpdate(lists) { _, _ -> false }
        assertEquals(mapOf("a" to 4, "b" to 4, "dl" to 4), offline.downloads)
        assertEquals(0, offline.recompiles)
        // a shipped list that fails once while the rest comes: done at once, as before
        val oneFails = runUpdate(lists) { name, _ -> name != "a" }
        assertEquals(1, oneFails.tries)
    }

    @Test fun retryStateSurvivesARestartAndAClockSetBack() {
        val r = FilterLists.Retry(2, setOf("easylist", "ubo-filters"), 1_700_000_000_000L)
        val back = FilterLists.Retry.decode(r.encode())!!
        assertEquals(2, back.tries)
        assertEquals(setOf("easylist", "ubo-filters"), back.fetched)
        assertEquals(r.nextAt, back.nextAt)
        assertEquals(emptySet<String>(), FilterLists.Retry.decode(FilterLists.Retry(1, emptySet(), 5).encode())!!.fetched)
        assertNull(FilterLists.Retry.decode(""))
        assertNull(FilterLists.Retry.decode("x y"))
        // a next try further ahead than any wait means the clock moved back: it is due now
        assertTrue("due after a clock set back", r.due(r.nextAt - FilterLists.RETRY_DELAYS_MS.last() - 1))
        assertFalse(r.due(r.nextAt - 3600_000L))
    }
}
