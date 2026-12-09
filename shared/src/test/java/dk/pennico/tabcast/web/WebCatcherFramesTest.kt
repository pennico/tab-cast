// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.web

import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.JavaScriptReplyProxy
import dk.pennico.tabcast.core.Kind
import dk.pennico.tabcast.core.SiteRule
import dk.pennico.tabcast.core.StreamInfo
import dk.pennico.tabcast.core.adblock.FilterEngine
import kotlinx.coroutines.MainScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Where player commands go when a page has several frames, and what the Cast list probes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebCatcherFramesTest {
    private val host = object : CatcherHost {
        override val pageAutoplay = true
        override fun adLevel(pageUrl: String) = FilterEngine.Level.OFF
        override val desktopMode = false
        override fun rules() = emptyList<SiteRule>()
    }

    /** A frame's reply channel that remembers what it was sent. */
    private class Frame : JavaScriptReplyProxy() {
        val got = ArrayList<String>()
        override fun postMessage(message: String) { got += message }
        override fun postMessage(message: ByteArray) {}
    }

    private val page = "https://site.example/watch"

    private fun catcher(): WebCatcher =
        WebCatcher(ApplicationProvider.getApplicationContext(), WebView(ApplicationProvider.getApplicationContext()), MainScope(), host)
            .also { it.setup(); it.newPage(page) }

    private fun WebCatcher.post(json: String, frame: Frame, origin: String, mainFrame: Boolean) =
        onMessage(json, frame, WebCatcher.Source(origin, mainFrame))

    /** A same-origin about:srcdoc / about:blank frame (an ad slot, an embed) doesn't take the page's reply channel. */
    @Test fun inheritingFramesDontReplaceThePage() {
        val c = catcher()
        val top = Frame()
        val srcdoc = Frame()
        val blank = Frame()
        c.post("""{"t":"page","frame":"$page","top":true}""", top, "https://site.example", true)
        c.post("""{"t":"play","url":"https://cdn.example/film.mp4","frame":"$page","top":true}""", top, "https://site.example", true)
        // Both come after the page's own messages: the last writer would win if they shared its key.
        c.post("""{"t":"page","frame":"about:srcdoc","top":false}""", srcdoc, "https://site.example", false)
        c.post("""{"t":"page","frame":"about:blank","top":false}""", blank, "https://site.example", false)
        c.command("pause")
        assertTrue(top.got.contains("pause"))
        assertEquals(listOf("pause"), srcdoc.got)
        assertEquals(listOf("pause"), blank.got)
        c.commandPlaying("toggle")
        assertEquals(listOf("pause", "toggle"), top.got)
        c.maximizeInPage()
        assertEquals(listOf("pause", "toggle", "maximize"), top.got)
    }

    /** An embedded player of another origin plays: commands go to it, and the top page makes its iframe fill the screen. */
    @Test fun embeddedPlayerGetsTheCommands() {
        val c = catcher()
        val top = Frame()
        val player = Frame()
        c.post("""{"t":"page","frame":"$page","top":true}""", top, "https://site.example", true)
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            player, "https://player.example", false)
        c.commandPlaying("toggle")
        assertEquals(listOf("toggle"), player.got)
        c.maximizeInPage()
        assertEquals(listOf("toggle", "maximize"), player.got)
        assertEquals(listOf("maximize:https://player.example"), top.got)
    }

    /** A sandboxed frame naming the player's URL neither takes the player's channel nor the commands, nor plays first. */
    @Test fun sandboxedFrameCantPoseAsThePlayer() {
        val c = catcher()
        val player = Frame()
        val sandboxed = Frame()
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            player, "https://player.example", false)
        c.post("""{"t":"play","url":"https://promo.example/promo.mp4","dur":600,"w":1280,"h":720,"frame":"https://player.example/embed/1","top":false}""",
            sandboxed, "null", false)
        c.commandPlaying("toggle")
        assertEquals(listOf("toggle"), player.got)
        assertTrue(sandboxed.got.isEmpty())
        c.command("pause")
        assertEquals(listOf("toggle", "pause"), player.got)
        assertEquals(listOf("pause"), sandboxed.got)
        val promo = c.session.get("https://promo.example/promo.mp4")!!
        assertTrue(!promo.fromPlaying)
        assertEquals("https://cdn.example/film.m3u8", c.session.ranked().first().url)
    }

    /** An ad-heavy page: after many frames spoke, a player inserted late still gets "pause" and the scan request. */
    @Test fun lateFrameGetsCommandsOnAPageWithManyFrames() {
        val c = catcher()
        val top = Frame()
        c.post("""{"t":"page","frame":"$page","top":true}""", top, "https://site.example", true)
        val ads = List(70) { Frame() }
        ads.forEachIndexed { i, f ->
            c.post("""{"t":"page","frame":"https://ads$i.example/slot","top":false}""", f, "https://ads$i.example", false)
        }
        val player = Frame()
        c.post("""{"t":"page","frame":"https://player.example/embed/1","top":false}""", player, "https://player.example", false)
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            player, "https://player.example", false)
        c.command("pause")
        assertEquals(listOf("pause"), player.got)
        assertEquals(listOf("pause"), top.got)
        assertEquals(listOf("pause"), ads.last().got)
        // the frames that spoke first make room (the list stays bounded)
        assertTrue(ads.first().got.isEmpty())
    }

    /** The main frame and the playing frame keep their channels however many frames come after them. */
    @Test fun playingFrameKeepsCommandsWhenManyFramesFollow() {
        val c = catcher()
        val top = Frame()
        val player = Frame()
        c.post("""{"t":"page","frame":"$page","top":true}""", top, "https://site.example", true)
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            player, "https://player.example", false)
        repeat(130) { i ->
            c.post("""{"t":"page","frame":"https://ads$i.example/slot","top":false}""", Frame(), "https://ads$i.example", false)
        }
        c.command("pause")
        assertEquals(listOf("pause"), player.got)
        assertEquals(listOf("pause"), top.got)
    }

    /** The playing frame loads a new document (next episode, a reload): player commands go to the new document. */
    @Test fun playingFrameNewDocumentTakesTheCommands() {
        val c = catcher()
        val top = Frame()
        val first = Frame()
        val next = Frame()
        c.post("""{"t":"page","frame":"$page","top":true}""", top, "https://site.example", true)
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            first, "https://player.example", false)
        c.post("""{"t":"page","frame":"https://player.example/embed/2","top":false}""", next, "https://player.example", false)
        c.commandPlaying("toggle")
        assertEquals(listOf("toggle"), next.got)
        assertTrue(first.got.isEmpty())
        c.maximizeInPage()
        assertEquals(listOf("toggle", "maximize"), next.got)
        assertEquals(listOf("maximize:https://player.example"), top.got)
    }

    /** A blank, srcdoc or sandboxed frame never takes the playing frame's channel by sending something. */
    @Test fun inheritingOrSandboxedFramesDontTakeThePlayingChannel() {
        val c = catcher()
        val player = Frame()
        val srcdoc = Frame()
        val sandboxed = Frame()
        val other = Frame()
        c.post("""{"t":"play","url":"https://cdn.example/film.m3u8","frame":"https://player.example/embed/1","top":false}""",
            player, "https://player.example", false)
        c.post("""{"t":"page","frame":"about:srcdoc","top":false}""", srcdoc, "https://player.example", false)
        c.post("""{"t":"page","frame":"https://player.example/embed/1","top":false}""", sandboxed, "null", false)
        c.post("""{"t":"page","frame":"https://player.example/embed/1","top":false}""", other, "https://other.example", false)
        c.commandPlaying("toggle")
        assertEquals(listOf("toggle"), player.got)
        assertTrue(srcdoc.got.isEmpty() && sandboxed.got.isEmpty() && other.got.isEmpty())
    }

    /** The main page plays and reloads itself to the same address: its new document gets the player commands. */
    @Test fun reloadedMainFrameTakesTheCommands() {
        val c = catcher()
        val first = Frame()
        val next = Frame()
        val ad = Frame()
        c.post("""{"t":"play","url":"https://cdn.example/film.mp4","frame":"$page","top":true}""", first, "https://site.example", true)
        c.post("""{"t":"page","frame":"about:blank","top":false}""", ad, "https://site.example", false)
        c.post("""{"t":"page","frame":"$page","top":true}""", next, "https://site.example", true)
        c.commandPlaying("toggle")
        assertEquals(listOf("toggle"), next.got)
        assertTrue(first.got.isEmpty() && ad.got.isEmpty())
    }

    /** Numbered whole files (a course's lectures) hidden as pieces are probed when the Cast list opens and come back. */
    @Test fun numberedFilesAreProbedAndComeBack() {
        val c = catcher()
        val probedUrls = Collections.synchronizedList(ArrayList<String>())
        val done = CountDownLatch(2)
        c.prober = { u, k, _ ->
            probedUrls += u
            if (u.contains("lecture")) StreamInfo(k, sizeBytes = 300_000_000, httpStatus = 206)
            else StreamInfo(Kind.HLS, isMaster = true, httpStatus = 200)
        }
        val top = Frame()
        for (i in 1..3) c.post("""{"t":"media","url":"https://cdn.example/course/lecture0$i.mp4","via":"source","frame":"$page","top":true}""",
            top, "https://site.example", true)
        c.post("""{"t":"media","url":"https://cdn.example/trailer/master.m3u8","via":"fetch","sniff":"hls","frame":"$page","top":true}""",
            top, "https://site.example", true)
        assertEquals(listOf("https://cdn.example/trailer/master.m3u8"), c.session.ranked().map { it.url })
        c.session.listener = { done.countDown() } // each probe's answer reaches the session
        c.probeTop()
        assertTrue("probes didn't finish", done.await(5, TimeUnit.SECONDS))
        // One probe tells for the whole group: only the first lecture was asked.
        assertEquals(setOf("https://cdn.example/trailer/master.m3u8", "https://cdn.example/course/lecture01.mp4"), probedUrls.toSet())
        assertEquals(4, c.session.ranked().size)
    }
}
