// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.link.Wire.Status
import dk.pennico.tabcast.tvlink.TvLink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * While Tab Cast TV shows the tablet's mirrored screen, the media notification offers only Stop: Back, Pause and
 * Forward would go to an empty page on the TV and do nothing. The same buttons come back for a page or film.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class CastServiceMirrorTest {
    private lateinit var tv: LinkServer
    @Volatile private var tablet: Peer? = null
    private val cmds = CopyOnWriteArrayList<String>()

    private fun pump(ms: Long = 3000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (cond()) return true; Thread.sleep(15) }
        return cond()
    }

    @Before fun fakeTv() {
        TvLink.disconnect()
        tv = LinkServer(0, "fake-tv", helloAck = { mapOf("name" to "Test TV", "acks" to 1) }) { p ->
            tablet = p
            p.onMessage = { m -> if (m.type == Wire.CMD) cmds += m.kv()["c"].orEmpty() }
        }
        tv.start()
        TvLink.port = tv.localPort
        assertNull(runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
        assertTrue(pump { tablet != null })
    }

    @After fun stop() {
        TvLink.disconnect()
        TvLink.port = Wire.PORT
        tv.stop()
    }

    private fun status(vararg kv: Pair<String, Any?>) {
        tablet!!.sendKv(Wire.STATUS, *kv)
        val mode = kv.first { it.first == Status.MODE }.second
        assertTrue(pump { TvLink.state.value.mode == mode })
    }

    private fun actions(): List<String> {
        val nm = ApplicationProvider.getApplicationContext<TabCastApp>().getSystemService(NotificationManager::class.java)
        return shadowOf(nm).getNotification(7)!!.actions.orEmpty().map { it.title.toString() }
    }

    @Test fun mirroringOffersOnlyStopAndIgnoresPlayPauseAndSeek() {
        TvLink.startSession("the remote shows what the TV has open")
        status(Status.MODE to "mirror")
        val c = Robolectric.buildService(CastService::class.java).create()
        pump { false.also { Thread.sleep(50) } }
        assertEquals(listOf("Stop"), actions())
        val s = c.get()
        val ctx = ApplicationProvider.getApplicationContext<TabCastApp>()
        for (a in listOf(CastService.A_TOGGLE, CastService.A_BACK, CastService.A_FWD))
            s.onStartCommand(Intent(ctx, CastService::class.java).setAction(a), 0, 1)
        Thread.sleep(500)
        assertEquals("nothing sent to the TV", emptyList<String>(), cmds.toList())

        // A film on the TV: the buttons are back, and they work.
        status(Status.MODE to "player", Status.PLAYING to true, Status.POS to 60.0, Status.DUR to 600.0)
        assertTrue(pump { actions() == listOf("Back 10 s", "Pause", "Forward 30 s", "Stop") })
        s.onStartCommand(Intent(ctx, CastService::class.java).setAction(CastService.A_TOGGLE), 0, 2)
        assertTrue("pause sent ($cmds)", pump { cmds.contains(Wire.Cmd.PAUSE) })
        c.destroy()
    }
}
