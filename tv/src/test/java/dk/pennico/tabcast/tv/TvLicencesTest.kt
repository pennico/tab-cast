// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import dk.pennico.tabcast.LicencesActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The start screen's "Licences and source code" sidebar item: the D-pad reaches it, OK opens the page (a WebView that
 * takes the focus, so the D-pad scrolls it) and Back closes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class TvLicencesTest {
    @Before fun setUp() {
        TvUpdates.autoCheck = false
        TvActivity.port = 0
        WebRemote.PORT_SETTING = 0
    }

    private fun View.all(): List<View> = listOf(this) + ((this as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } } ?: emptyList())

    @Test fun startScreenOpensTheLicencesPage() {
        val c = Robolectric.buildActivity(TvActivity::class.java).setup().visible()
        val tv = c.get()
        shadowOf(Looper.getMainLooper()).idle()
        val item = tv.window.decorView.all().filterIsInstance<TextView>().first { it.text.toString() == "Licences and source code" }
        assertTrue("D-pad focusable", item.isFocusable && item.visibility == View.VISIBLE)
        item.requestFocus()
        assertTrue(item.isFocused)
        item.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        item.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
        val next = shadowOf(tv).nextStartedActivity
        assertEquals(LicencesActivity::class.java.name, next?.component?.className)

        val p = Robolectric.buildActivity(LicencesActivity::class.java, next).setup().visible()
        val page = p.get()
        shadowOf(Looper.getMainLooper()).idle()
        val web = page.window.decorView.all().filterIsInstance<WebView>().firstOrNull()
        assertNotNull(web)
        // Robolectric's WebView has no size, so it can't take the focus here; on the TV it does (LicencesActivity asks
        // for it): it is the page's only focusable view, also in touch mode, so the D-pad lands on it and scrolls it.
        assertTrue("the page takes the D-pad", web!!.isFocusable && web.isFocusableInTouchMode)
        assertEquals(listOf(web), page.window.decorView.all().filter { it.isFocusable })
        val html = shadowOf(web).lastLoadDataWithBaseURL.data
        for (t in listOf("Source code: <a href=\"https://github.com/pennico/tab-cast\">", "AndroidX Media3", "Guava", "failureaccess"))
            assertTrue("$t on the page", html.contains(t))
        page.pressBack()
        assertTrue("Back closes it", page.isFinishing)
        p.pause().stop().destroy()
        c.pause().stop().destroy()
    }

    @Suppress("DEPRECATION")
    private fun android.app.Activity.pressBack() {
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
    }
}
