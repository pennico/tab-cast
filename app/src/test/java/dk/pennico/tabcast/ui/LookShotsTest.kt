// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.TextView
import dk.pennico.tabcast.Bookmark
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.cast.Device
import dk.pennico.tabcast.cast.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 0.6 look: the browser window at the Tab S2's sizes (landscape: sidebar shown; portrait: folded away, the toggle
 * shows it). Also draws them to build/look-shots/ (Robolectric native graphics; the page itself, a WebView, stays blank).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LookShotsTest {
    private fun View.allTexts(): List<String> = when {
        visibility != View.VISIBLE -> emptyList()
        this is TextView -> listOf(text.toString())
        this is android.view.ViewGroup -> (0 until childCount).flatMap { getChildAt(it).allTexts() }
        else -> emptyList()
    }

    private fun shot(v: View, name: String) {
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File("build/look-shots").mkdirs()
        File("build/look-shots/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun browser(): BrowserActivity {
        TabCastApp.devices.add(Device("Living room TV", Protocol.FCAST, "192.0.2.10"))
        TabCastApp.devices.add(Device("Kitchen", Protocol.CHROMECAST, "192.0.2.11"))
        TabCastApp.prefs.defaultDevice = TabCastApp.devices.all().first().key
        TabCastApp.prefs.bookmarks = listOf(Bookmark("Archive", "https://archive.org/"))
        return Robolectric.buildActivity(BrowserActivity::class.java).setup().visible().get()
    }

    @Test @Config(qualifiers = "w1024dp-h768dp-land-xhdpi")
    fun landscapeHasTheSidebar() {
        val a = browser()
        val texts = a.window.decorView.allTexts()
        for (t in listOf("Cast", "This page", "A file", "The tablet's screen", "TVs", "Living room TV", "Kitchen", "More", "Settings", "Cast"))
            assertTrue("$t in $texts", t in texts)
        assertTrue("LCD idle line: $texts", "Ready to cast to Living room TV" in texts)
        shot(a.window.decorView, "tablet-landscape")
    }

    @Test @Config(qualifiers = "w768dp-h1024dp-port-xhdpi")
    fun portraitFoldsTheSidebar() {
        val a = browser()
        assertTrue("This page" !in a.window.decorView.allTexts())
        shot(a.window.decorView, "tablet-portrait")
        a.findViewById<View>(android.R.id.content).rootView.findViewWithText("Show or hide the list on the left")!!.performClick()
        assertTrue("This page" in a.window.decorView.allTexts())
    }

    @Test @Config(qualifiers = "w1024dp-h768dp-land-xhdpi")
    fun tvItemChoosesTheTv() {
        val a = browser()
        a.window.decorView.findViewWithText("Kitchen")!!.performClick()
        assertEquals("Kitchen", CastFlow.defaultDevice()?.name)
    }

    private fun View.findViewWithText(t: String): View? {
        val out = ArrayList<View>()
        findViewsWithText(out, t, View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        return out.firstOrNull { (it as? TextView)?.text?.toString() == t || it.contentDescription?.toString() == t }
    }

    @Test @Config(qualifiers = "w1024dp-h768dp-land-xhdpi")
    fun remoteScreen() {
        TabCastApp.devices.add(Device("Living room TV", Protocol.FCAST, "192.0.2.10"))
        val a = Robolectric.buildActivity(RemoteActivity::class.java).setup().visible().get()
        shot(a.window.decorView, "tablet-remote")
    }
}
