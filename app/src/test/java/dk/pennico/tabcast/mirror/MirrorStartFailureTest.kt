// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * A Mirror screen start that fails (here: Android's capture token is missing) is said on the tablet, with the next
 * step, as a toast and a notification that stays: the user was already told "open what you want to show".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class MirrorStartFailureTest {
    @Test fun aFailedStartIsShownOnTheTablet() {
        val ctx = ApplicationProvider.getApplicationContext<TabCastApp>()
        val noToken = Intent(ctx, MirrorService::class.java).putExtra(MirrorService.EXTRA_CODE, -1)
        val c = Robolectric.buildService(MirrorService::class.java, noToken).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(MirrorService.state.value.running)
        val toast = ShadowToast.getTextOfLatestToast()
        assertNotNull("a toast says it", toast)
        assertTrue(toast, toast.startsWith("Mirror screen couldn't start. Android didn't let Tab Cast capture the screen ("))
        assertTrue(toast, toast.contains("Tap Mirror screen again"))
        val shown = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications
            .single { it.extras.getString(Notification.EXTRA_TITLE) == "Mirror screen couldn't start" }
        assertTrue(shown.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("Tap Mirror screen again"))
        assertEquals("the service ended itself", true, shadowOf(c.get()).isStoppedBySelf)
        c.destroy()
    }
}
