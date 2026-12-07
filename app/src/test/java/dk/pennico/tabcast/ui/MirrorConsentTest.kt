// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.mirror.MirrorNotice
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
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast

/**
 * Android's "start casting?" question declined: the tablet says what mirroring needs instead of closing silently.
 * The "darken the tablet" permission can be allowed later from Settings › Mirror screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class MirrorConsentTest {
    private val app get() = ApplicationProvider.getApplicationContext<TabCastApp>()
    private fun View.all(): List<View> = listOf(this) + ((this as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } } ?: emptyList())
    private fun View.find(start: String) = all().filterIsInstance<TextView>().first { it.text.startsWith(start) }

    @Test fun aDeclinedConsentIsSaidWithTheNextStep() {
        for ((code, data) in listOf(Activity.RESULT_CANCELED to null, Activity.RESULT_OK to null)) {
            val a = Robolectric.buildActivity(MirrorActivity::class.java).setup().get()
            ShadowToast.reset()
            a.consentAnswered(code, data)
            assertEquals(MirrorNotice.CONSENT_REFUSED, ShadowToast.getTextOfLatestToast())
            assertTrue(a.isFinishing)
            assertNull("no mirroring started", shadowOf(app).nextStartedService)
        }
    }

    @Test fun settingsOffersTheDarkenPermissionAgain() {
        ShadowSettings.setCanDrawOverlays(false)
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val b = a.window.decorView.find("Darken the tablet while mirroring")
        assertEquals("Darken the tablet while mirroring (display over other apps): not allowed", b.text.toString())
        b.performClick()
        val opened: Intent? = shadowOf(a).nextStartedActivity
        assertNotNull("Android's page for the permission opens", opened)
        opened!!
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, opened.action)
        assertEquals("package:${a.packageName}", opened.dataString)
        ShadowSettings.setCanDrawOverlays(true)
        Robolectric.buildActivity(SettingsActivity::class.java).setup().get().let { s ->
            assertEquals("Darken the tablet while mirroring (display over other apps): allowed",
                s.window.decorView.find("Darken the tablet while mirroring").text.toString())
        }
    }
}
