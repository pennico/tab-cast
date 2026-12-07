// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.cast.Device
import dk.pennico.tabcast.cast.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The browser after its page's renderer is gone: the page is reopened after a low-memory stop, but not after a
 * crash or a second loss within a minute (no reload loop). And the page is paused while the browser is not shown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class BrowserRendererTest {
    @Before fun tv() {
        TabCastApp.devices.add(Device("TV", Protocol.FCAST, "192.0.2.10"))
        TabCastApp.prefs.lastUrl = "https://video.example/watch"
    }

    private fun webOf(a: BrowserActivity): WebView =
        BrowserActivity::class.java.getDeclaredField("web").apply { isAccessible = true }.get(a) as WebView

    private fun gone(crashed: Boolean) = object : android.webkit.RenderProcessGoneDetail() {
        override fun didCrash() = crashed
        override fun rendererPriorityAtExit() = 0
    }

    @Test fun lossesAreCountedWithinAMinute() {
        val one = RendererGuard.record(LongArray(0), 100_000)
        assertArrayEquals(longArrayOf(100_000), one)
        assertTrue(RendererGuard.reopen(one, crashed = false))
        assertFalse("a crash isn't reopened by itself", RendererGuard.reopen(one, crashed = true))
        val two = RendererGuard.record(one, 130_000)
        assertFalse("second loss within a minute", RendererGuard.reopen(two, crashed = false))
        val later = RendererGuard.record(two, 200_000)
        assertArrayEquals("older losses are forgotten", longArrayOf(200_000), later)
        assertTrue(RendererGuard.reopen(later, crashed = false))
    }

    /** The renderer is gone: the browser recreates itself (Robolectric runs recreate() through the controller). */
    private fun afterLoss(c: ActivityController<BrowserActivity>, crashed: Boolean): ActivityController<BrowserActivity> {
        val before = c.get()
        val web = webOf(before)
        assertTrue(shadowOf(web).webViewClient.onRenderProcessGone(web, gone(crashed)))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNotSame("a fresh browser", before, c.get())
        return c
    }

    @Test fun aLowMemoryStopReopensThePageOnceThenAsks() {
        val first = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val second = afterLoss(first, crashed = false)
        assertEquals("reopened", "https://video.example/watch", shadowOf(webOf(second.get())).lastLoadedUrl)
        assertNull(ShadowDialog.getLatestDialog()?.takeIf { it.isShowing })
        val third = afterLoss(second, crashed = false).get()
        assertNull("not reopened the second time within a minute", shadowOf(webOf(third)).lastLoadedUrl)
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(d.isShowing)
        assertEquals("Reload", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("https://video.example/watch", shadowOf(webOf(third)).lastLoadedUrl)
    }

    @Test fun aCrashIsNotReopenedByItself() {
        val first = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val second = afterLoss(first, crashed = true).get()
        assertNull(shadowOf(webOf(second)).lastLoadedUrl)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
    }

    @Test fun thePageIsPausedWhileTheBrowserIsNotShown() {
        val c = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val web = shadowOf(webOf(c.get()))
        assertTrue(web.wasOnResumeCalled())
        assertFalse(web.wasOnPauseCalled())
        c.pause().stop()
        assertTrue(web.wasOnPauseCalled())
    }
}
