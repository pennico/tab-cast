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

    private fun req(url: String, main: Boolean, gesture: Boolean) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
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
        assertEquals("https://victim.example/account", shadowOf(web).lastLoadedUrl)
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
}
