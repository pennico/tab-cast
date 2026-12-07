// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.tvlink.TvLink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.time.Duration

/**
 * A film on Tab Cast TV whose TV goes away (the TV app closed: its port refuses): the tablet lets go of its wake and
 * Wi-Fi locks after 10 minutes and ends the cast after 2 hours, with a line in the notifications, instead of holding
 * both for days. Fake clock for the cast service; a fake Tab Cast TV that closes its port.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class CastServiceAwayTest {
    private var tv: LinkServer? = null

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @After fun stop() {
        TvLink.disconnect()
        CastService.clock = android.os.SystemClock::elapsedRealtime
        TvLink.port = Wire.PORT
        tv?.stop()
    }

    @Test fun locksGoAfterTenMinutesAndTheCastEndsAfterTwoHoursRefused() {
        val ctx = ApplicationProvider.getApplicationContext<TabCastApp>()
        val t = LinkServer(0, "fake-tv", helloAck = { mapOf("name" to "Test TV", "acks" to 1) }) { }.also { it.start(); tv = it }
        TvLink.port = t.localPort
        assertNull(runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
        TvLink.startSession("film")
        var now = 1_000_000L
        CastService.clock = { now }
        val c = Robolectric.buildService(CastService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        val wake = ShadowPowerManager.getLatestWakeLock()
        assertTrue("locks on while the TV plays", wake.isHeld)

        t.stop() // Tab Cast TV closed on the TV
        assertTrue("the link sees the refusal", waitFor { TvLink.state.value.refused && !TvLink.connected })
        now += 9 * 60_000L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertTrue("still on after 9 min", wake.isHeld)
        now += 2 * 60_000L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertFalse("off after 10 min unreachable", wake.isHeld)
        assertTrue("the session goes on meanwhile", TvLink.session)

        now += 2 * 3600_000L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertFalse("the session ended", TvLink.session)
        assertTrue("the service ended itself", shadowOf(c.get()).isStoppedBySelf)
        val line = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications
            .map { it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() }
        assertTrue("a plain line says why ($line)", line.any { it == "The TV couldn't be reached for 2 h. Cast it again when the TV is on." })
        c.destroy()
    }
}
