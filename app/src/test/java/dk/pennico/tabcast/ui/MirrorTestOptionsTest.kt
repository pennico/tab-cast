// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dk.pennico.tabcast.TabCastApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › Advanced › Mirroring test options: off by default, and each one switches without a new build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class MirrorTestOptionsTest {
    private fun View.all(): List<View> = listOf(this) + ((this as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } } ?: emptyList())
    private fun View.find(start: String) = all().filterIsInstance<TextView>().first { it.text.startsWith(start) }

    @Test fun theOptionsAreOffByDefaultAndSwitch() {
        val p = TabCastApp.prefs
        assertEquals("full", p.mirrorTier)
        assertFalse(p.mirrorNoSettingChanges)
        assertFalse(p.mirrorRefeed)
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val root = a.window.decorView
        assertEquals("Encoder settings: Full (constant bitrate, the default)", root.find("Encoder settings").text.toString())
        root.find("Never change the encoder's settings").performClick()
        root.find("On a still screen, send the last picture again").performClick()
        assertTrue(p.mirrorNoSettingChanges)
        assertTrue(p.mirrorRefeed)
        p.mirrorTier = "realtime"
        assertEquals("realtime", p.mirrorTier)
        p.mirrorTier = "something else"
        assertEquals("an unknown value falls back to the default", "full", p.mirrorTier)
    }
}
