// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.cast.Device
import dk.pennico.tabcast.cast.Protocol
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * The browser opens only web addresses from other apps, and a page's links to other apps (intent:, market:, …)
 * only after a tap in the page itself, never into Tab Cast's own screens, and only once the user said yes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class BrowserLinksTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<TabCastApp>()

    /** A TV is set up, so the first-start "Set up your TV" question doesn't show. */
    @Before fun tv() {
        TabCastApp.devices.add(Device("TV", Protocol.FCAST, "192.0.2.10"))
    }

    private fun webOf(a: BrowserActivity): WebView =
        BrowserActivity::class.java.getDeclaredField("web").apply { isAccessible = true }.get(a) as WebView

    private fun req(url: String, main: Boolean, gesture: Boolean, redirect: Boolean = false) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = redirect
        override fun hasGesture() = gesture
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    private fun open(url: String) = Robolectric.buildActivity(BrowserActivity::class.java,
        Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, url)).setup()

    @Test fun anotherAppsNonWebAddressIsNotLoaded() {
        val c = open("https://victim.example/")
        val web = webOf(c.get())
        assertEquals("https://victim.example/", shadowOf(web).lastLoadedUrl)
        for (bad in listOf("javascript:document.title='x'", "content://media/external/video/media/1",
                "file:///data/data/dk.pennico.tabcast/shared_prefs/x.xml")) {
            c.newIntent(Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, bad))
            assertEquals("not loaded: $bad", "https://victim.example/", shadowOf(web).lastLoadedUrl)
        }
        // A web address in the same extra still opens.
        c.newIntent(Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, "https://example.org/b"))
        assertEquals("https://example.org/b", shadowOf(web).lastLoadedUrl)
        // A non-web extra is passed over: the intent's own web address opens.
        c.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/c")).setClass(ctx, BrowserActivity::class.java)
            .putExtra(BrowserActivity.EXTRA_URL, "javascript:document.title='x'"))
        assertEquals("https://example.org/c", shadowOf(web).lastLoadedUrl)
        c.get().go("javascript:alert(1)")
        assertEquals("https://example.org/c", shadowOf(web).lastLoadedUrl)
    }

    @Test fun aFrameLinkIntoTabCastCannotRunScriptInThePage() {
        val c = open("https://victim.example/account")
        val a = c.get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        val chain = "intent://victim.example/#Intent;scheme=https;package=dk.pennico.tabcast;S.url=javascript%3Adocument.title%3D'owned';end"
        for ((main, gesture) in listOf(false to false, false to true, true to false, true to true)) {
            assertTrue(client.shouldOverrideUrlLoading(web, req(chain, main, gesture)))
            assertNull("nothing started (main=$main tap=$gesture)", shadowOf(a).nextStartedActivity)
        }
        // The main page may follow the link's web address like any navigation: the page's extra (the script) is gone.
        val loaded = shadowOf(web).lastLoadedUrl
        assertTrue(loaded, loaded == "https://victim.example/account" || loaded == "https://victim.example/")
    }

    @Test fun aVideoLinkIntoTabCastIsNotCastWithoutAsking() {
        val a = open("https://news.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        // No package: it would still resolve to Tab Cast's "Cast to TV", which casts a direct link at once.
        for (film in listOf("intent://media.example/film.mp4#Intent;scheme=https;type=video/mp4;package=dk.pennico.tabcast;end",
                "intent://media.example/film.mp4#Intent;scheme=https;type=video/mp4;end")) {
            assertTrue(client.shouldOverrideUrlLoading(web, req(film, main = true, gesture = true)))
            assertNull(film, shadowOf(a).nextStartedActivity)
            assertNull(film, ShadowDialog.getLatestDialog()?.takeIf { it.isShowing })
        }
    }

    @Test fun otherAppsOpenOnlyAfterATapInThePageAndAYes() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        for (link in listOf("market://details?id=x", "intent://scan/#Intent;scheme=zxing;package=com.example.scanner;end")) {
            assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = false, gesture = false)))
            assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = false, gesture = true)))
            assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = true, gesture = false)))
            assertNull("no app without a tap in the page: $link", shadowOf(a).nextStartedActivity)
            assertNull(ShadowDialog.getLatestDialog()?.takeIf { it.isShowing })
        }
        assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true)))
        assertNull("asked first", shadowOf(a).nextStartedActivity)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing)
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val started = shadowOf(a).nextStartedActivity
        assertNotNull(started)
        assertEquals("market://details?id=x", started!!.dataString)
    }

    @Test fun thePagesExtrasAndGrantsDontReachTheOtherApp() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        val link = "intent://scan/#Intent;scheme=zxing;package=com.example.scanner;launchFlags=0x3;S.url=javascript:1;S.x=y;end"
        assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = true, gesture = true)))
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val started = shadowOf(a).nextStartedActivity!!
        assertEquals("com.example.scanner", started.`package`)
        assertNull(started.extras)
        assertEquals(0, started.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        assertTrue(started.hasCategory(Intent.CATEGORY_BROWSABLE))
    }

    @Test fun anIntentLinksWebFallbackOpensInThePage() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        val link = "intent://item/#Intent;scheme=shopapp;package=com.example.shop;S.browser_fallback_url=https%3A%2F%2Fshop.example%2Fitem;end"
        assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = false, gesture = false)))
        assertEquals("not from a frame inside the page", "https://shop.example/", shadowOf(web).lastLoadedUrl)
        assertTrue(client.shouldOverrideUrlLoading(web, req(link, main = true, gesture = false)))
        assertEquals("https://shop.example/item", shadowOf(web).lastLoadedUrl)
        assertNull(shadowOf(a).nextStartedActivity)
    }

    @Test fun castToTvTakesNoFileLinks() {
        val f = File(ctx.dataDir, "shared_prefs/private.xml").apply { parentFile!!.mkdirs(); writeText("<map/>") }
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(f), "video/mp4")
        assertEquals(emptyList<String>(), ctx.packageManager.queryIntentActivities(view, 0)
            .map { it.activityInfo.name }.filter { it.startsWith(ctx.packageName) })
        // The share form can still carry one: refused with a message, nothing cast.
        val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, Uri.fromFile(f))
            .setClass(ctx, FileShareActivity::class.java)
        Robolectric.buildActivity(FileShareActivity::class.java, send).setup()
        val d = ShadowDialog.getLatestDialog() as android.app.Dialog
        assertTrue(d.isShowing)
        val msg = d.findViewById<android.widget.TextView>(android.R.id.message).text.toString()
        assertTrue(msg, msg.startsWith("This file can't be cast from here."))
    }

    private fun showing() = ShadowDialog.getShownDialogs().count { it.isShowing }

    /** One tap lets a page navigate again and again for a few seconds: one question at a time, none after Cancel. */
    @Test fun aPageCantStackQuestions() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        repeat(5) { assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true))) }
        assertEquals(1, showing())
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, showing())
        assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true)))
        assertEquals("no more questions from this page after Cancel", 0, showing())
        assertNull(shadowOf(a).nextStartedActivity)
        // The next page may ask again.
        client.onPageStarted(web, "https://shop.example/other", null)
        assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true)))
        assertEquals(1, showing())
    }

    /** The browser's own kinds of address (a download made in the page, an empty page) are no other app. */
    @Test fun browserInternalAddressesAreNotOfferedAsAnotherApp() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        for (u in listOf("about:blank", "blob:https://shop.example/0b7e-11", "data:text/plain,hi", "file:///sdcard/x.mp4",
                "content://media/external/video/media/1", "intent://x/#Intent;scheme=file;end")) {
            assertTrue(client.shouldOverrideUrlLoading(web, req(u, main = true, gesture = true)))
            assertEquals(u, 0, showing())
            assertNull(u, shadowOf(a).nextStartedActivity)
        }
    }

    /** An "open in a browser" intent link to a web address, tapped: it opens here (it did nothing). */
    @Test fun anIntentLinkToAWebAddressOpensInThePage() {
        val a = open("https://news.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        assertTrue(client.shouldOverrideUrlLoading(web, req("intent://example.com/path#Intent;scheme=https;end", main = true, gesture = true)))
        assertEquals("https://example.com/path", shadowOf(web).lastLoadedUrl)
        assertNull(shadowOf(a).nextStartedActivity)
        assertEquals(0, showing())
    }

    /**
     * A tracker's redirect to an app right after the user's tap on a link in the page is asked about; without such a
     * tap it is refused, and said so. A scroll or a touch on the browser's own bars is no tap in the page.
     */
    @Test fun aRedirectRightAfterATapCountsAsTapped() {
        val c = open("https://shop.example/")
        val a = c.get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        val toApp = req("market://details?id=x", main = true, gesture = false, redirect = true)
        assertTrue(client.shouldOverrideUrlLoading(web, toApp))
        assertEquals("no tap: refused", 0, showing())
        assertEquals("The page tried to open another app; nothing was opened", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        // The user scrolls the page (or touches the address bar): the page's redirect still has no tap behind it.
        a.dispatchTouchEvent(android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        assertTrue(client.shouldOverrideUrlLoading(web, toApp))
        assertEquals("a touch that started no navigation lets nothing through", 0, showing())
        // A tap on a link in the page: its navigation's redirect to the app is asked about.
        assertFalse(client.shouldOverrideUrlLoading(web, req("https://track.example/r", main = true, gesture = true)))
        assertTrue(client.shouldOverrideUrlLoading(web, toApp))
        assertEquals("asked after the tap", 1, showing())
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNotNull(shadowOf(a).nextStartedActivity)
        // One tap, one redirect: the page can't use it again.
        assertTrue(client.shouldOverrideUrlLoading(web, toApp))
        assertEquals("the tap was used", 0, showing())
        // A tap's navigation long ago doesn't count either.
        assertFalse(client.shouldOverrideUrlLoading(web, req("https://track.example/r", main = true, gesture = true)))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertTrue(client.shouldOverrideUrlLoading(web, toApp))
        assertEquals("too long after the tap", 0, showing())
        assertNull(shadowOf(a).nextStartedActivity)
    }

    /** After Cancel the page can't ask again on the same tap, but a later tap of the user's own on an app link is asked. */
    @Test fun aLaterTapAfterCancelIsAskedAgain() {
        val a = open("https://shop.example/").get()
        val web = webOf(a)
        val client = shadowOf(web).webViewClient
        assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true)))
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(client.shouldOverrideUrlLoading(web, req("market://details?id=x", main = true, gesture = true)))
        assertEquals("not again on the same tap", 0, showing())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertTrue(client.shouldOverrideUrlLoading(web, req("tel:+4512345678", main = true, gesture = true)))
        assertEquals("the user's own later tap is asked about", 1, showing())
    }

    /**
     * A video link another app (or a page in another browser, after one tap anywhere) opens with Tab Cast: nothing is
     * cast until the user says yes.
     */
    @Test fun aVideoLinkFromAnotherAppIsCastOnlyAfterAYes() {
        dk.pennico.tabcast.cast.CastManager.connectForTest = { throw java.io.IOException("no TV in the test") }
        try {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://video.example/clip.mp4"), "video/mp4")
                .setClass(ctx, ShareActivity::class.java)
            val a = Robolectric.buildActivity(ShareActivity::class.java, view).setup().get()
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(d.isShowing)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("nothing cast yet", dk.pennico.tabcast.cast.CastManager.state.value.media?.url != "https://video.example/clip.mp4")
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            val end = System.currentTimeMillis() + 5000
            while (dk.pennico.tabcast.cast.CastManager.state.value.media?.url != "https://video.example/clip.mp4" && System.currentTimeMillis() < end) {
                shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(20)
            }
            assertEquals("cast after the yes", "https://video.example/clip.mp4", dk.pennico.tabcast.cast.CastManager.state.value.media?.url)
            // No to the next one: the dialog closes, nothing more.
            val c2 = Robolectric.buildActivity(ShareActivity::class.java, view).setup()
            val q = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().last {
                it.isShowing && it.findViewById<android.widget.TextView>(android.R.id.message)?.text?.contains("clip.mp4") == true }
            q.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(c2.get().isFinishing)
            assertTrue(a.url != null)
        } finally {
            dk.pennico.tabcast.cast.CastManager.connectForTest = null
            dk.pennico.tabcast.cast.CastManager.stop()
        }
    }

    /** Links whose address isn't a plain web one but that still lead into Tab Cast are refused, not asked about. */
    @Test fun aTappedLinkIntoTabCastWithoutAWebAddressIsRefused() {
        // "http:" without "//" is no web address to load here, yet it resolves to "Cast to TV"; the market link names
        // Tab Cast's package.
        for (l in listOf("intent:media.example/film.mp4#Intent;scheme=http;type=video/mp4;end",
                "intent://x/#Intent;scheme=market;package=dk.pennico.tabcast;S.url=javascript:1;end")) {
            val a = open("https://shop.example/").get()
            val web = webOf(a)
            assertTrue(l, shadowOf(web).webViewClient.shouldOverrideUrlLoading(web, req(l, main = true, gesture = true)))
            assertEquals(l, 0, showing())
            assertNull(l, shadowOf(a).nextStartedActivity)
            ShadowDialog.reset()
        }
    }
}
