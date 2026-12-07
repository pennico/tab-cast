// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * A cast that fails while it is set up (the TV is off) ends on the tablet too: no notification, wake lock or Wi-Fi
 * lock left on for hours. Stop during the set-up shows nothing afterwards, and a TV found elsewhere is never saved twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class CastSetupTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<TabCastApp>()
    private val tv = Device("Living room", Protocol.FCAST, "192.0.2.10")
    private val film = CastMedia("https://media.example/film.mp4", "video/mp4", emptyMap(), "Film", null, null)

    @After fun restore() {
        CastManager.connectForTest = null
        CastManager.scanForTest = null
        CastManager.stop()
    }

    private fun castServiceRunning(): Boolean {
        shadowOf(Looper.getMainLooper()).idle()
        val app = shadowOf(ctx)
        var started = 0
        while (true) { val i = app.nextStartedService ?: break; if (i.component?.className == CastService::class.java.name) started++ }
        var stopped = 0
        while (true) { val i = app.nextStoppedService ?: break; if (i.component?.className == CastService::class.java.name) stopped++ }
        return started > stopped
    }

    @Test fun aCastToATvThatIsOffEndsOnTheTablet() {
        CastManager.connectForTest = { throw IOException("Can't reach FCast at ${it.host}") }
        val r = runBlocking { CastManager.cast(tv, film) }
        assertEquals("Can't reach FCast at 192.0.2.10", r)
        val st = CastManager.state.value
        assertFalse("not marked as casting", st.active)
        assertEquals("the reason stays for the screen that asked", r, st.error)
        assertFalse("the cast service was stopped again", castServiceRunning())
    }

    /** Stop pressed while the TV was being reached: no "Couldn't cast" afterwards, and no search for another TV. */
    @Test fun stopDuringTheSetUpShowsNothingAfterwards() {
        var asked = false
        CastManager.connectForTest = { CastManager.stop(); throw IOException("Can't reach FCast at ${it.host}") }
        val r = runBlocking { CastManager.cast(tv, film) { _, _ -> asked = true; true } }
        assertEquals(CastManager.STOPPED, r)
        assertNull("no error shown for a cast the user stopped", CastManager.state.value.error)
        assertFalse(CastManager.state.value.active)
        assertFalse(asked)
    }

    /** Stop pressed while the network was searched for the TV: no "Use it?" question for the cast that is over. */
    @Test fun stopDuringTheSearchAsksNothing() {
        var asked = false
        CastManager.connectForTest = { throw IOException("Can't reach FCast at ${it.host}") }
        CastManager.scanForTest = { CastManager.stop(); listOf(Device("Bedroom", Protocol.FCAST, "192.0.2.77")) }
        // The question would be asked on the main thread: it runs here while the cast is set up in another one.
        var r: String? = "not done"
        val t = Thread { r = runBlocking { CastManager.cast(tv, film) { _, _ -> asked = true; true } } }.apply { start() }
        val end = System.currentTimeMillis() + 10_000
        while (t.isAlive && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
        assertFalse("the set-up ended", t.isAlive)
        assertEquals(CastManager.STOPPED, r)
        assertFalse("not asked about another TV", asked)
        assertNull(CastManager.state.value.error)
        assertFalse(CastManager.state.value.active)
    }

    /** "Use it" on another TV that is already saved: that entry stays, the missing one goes, nothing is listed twice. */
    @Test fun aFoundTvThatIsAlreadySavedIsNotSavedTwice() {
        val kitchen = Device("Kitchen", Protocol.FCAST, "192.0.2.41")
        TabCastApp.devices.add(tv); TabCastApp.devices.add(kitchen)
        TabCastApp.prefs.defaultDevice = tv.key
        CastManager.switchTo(tv, kitchen)
        assertEquals(listOf(kitchen), TabCastApp.devices.all())
        assertEquals(kitchen.key, TabCastApp.prefs.defaultDevice)
        // A TV that moved (not saved at its new address): its entry is replaced as before.
        val moved = kitchen.copy(host = "192.0.2.42")
        CastManager.switchTo(kitchen, moved)
        assertEquals(listOf(moved), TabCastApp.devices.all())
        assertTrue(TabCastApp.prefs.defaultDevice == moved.key)
    }
}
