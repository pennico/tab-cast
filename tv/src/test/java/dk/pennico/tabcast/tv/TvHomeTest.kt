// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 0.6: the TV's start screen: the sites list has the D-pad focus, OK opens the page, the sections switch the list.
 * Also draws it to build/look-shots/tv-start.png at the TV's 960x540 dp.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvHomeTest {
    @Before fun setUp() {
        TvUpdates.autoCheck = false
        TvActivity.port = 0
        WebRemote.PORT_SETTING = 0
    }

    private fun View.allTexts(): List<String> = when {
        visibility != View.VISIBLE -> emptyList()
        this is TextView -> listOf(text.toString())
        this is android.view.ViewGroup -> (0 until childCount).flatMap { getChildAt(it).allTexts() }
        else -> emptyList()
    }

    @Test fun sitesListOpensWithOk() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        TvStart(ctx).apply {
            tabletSites = listOf(TvStart.Site("Big Buck Bunny", "https://archive.org/details/BigBuckBunny_124"),
                TvStart.Site("PeerTube video", "https://framatube.org/w/9c9de5e8-0a1e-484a-b099-e80766180a6d"))
            opened("https://www.ted.com/talks/sir_ken_robinson_do_schools_kill_creativity", "Do schools kill creativity?")
        }
        val c = Robolectric.buildActivity(TvActivity::class.java).setup().visible()
        val a = c.get()
        shadowOf(Looper.getMainLooper()).idle()
        val texts = a.window.decorView.allTexts()
        for (t in listOf("Tab Cast TV", "Ready", "Watch", "Sites", "Recent", "Test videos", "Paired devices", "Pair a device…",
            "Check for updates", "Big Buck Bunny", "archive.org"))
            assertTrue("$t in $texts", t in texts)
        val d = a.window.decorView
        val b = Bitmap.createBitmap(d.width, d.height, Bitmap.Config.ARGB_8888)
        d.draw(Canvas(b))
        File("build/look-shots").mkdirs()
        File("build/look-shots/tv-start.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }

        // The first row has the focus; OK opens it.
        a.home.focusFirst()
        shadowOf(Looper.getMainLooper()).idle()
        val focused = a.window.decorView.findFocus()
        assertTrue("focus on a row: $focused", focused != null && focused.isClickable)
        focused!!.performClick()
        assertEquals("page", a.mode)
        c.pause().stop().destroy()
    }

    @Test fun sectionsSwitchTheList() {
        val c = Robolectric.buildActivity(TvActivity::class.java).setup().visible()
        val a = c.get()
        a.home.show(TvHome.Section.TESTS, focusList = true)
        val texts = a.window.decorView.allTexts()
        assertTrue("test pages listed: $texts", TvStart.TESTS.all { it.title in texts })
        assertEquals(TvHome.Section.TESTS, a.home.section)
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        c.pause().stop().destroy()
    }
}
