// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tvlink

import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire.Cmd
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * The TV link outside a session closes a while after its last user (no STATUS/PING every second for hours), and
 * during a session a TV that stays away is retried every few minutes after the first 10, not four times a minute.
 * A fake Tab Cast TV that goes away (its port closed, or a port that drops every connection).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvLinkIdleTest {
    private var tv: LinkServer? = null
    private var dropper: ServerSocket? = null
    @Volatile private var tablet: Peer? = null
    private var silent: ServerSocket? = null
    private val slow = ArrayList<ServerSocket>()

    private fun startTv(port: Int = 0): LinkServer =
        LinkServer(port, "fake-tv", helloAck = { mapOf("name" to "Test TV", "acks" to 1) }) { p -> tablet = p }
            .also { it.start(); tv = it }

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    private fun connect() {
        TvLink.port = tv!!.localPort
        assertNull(runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
    }

    /**
     * In place of the TV: a port that takes every connection and closes it at once (counted). The tablet is pointed
     * at it (a port of its own: rebinding the TV's port can fail while its old connections close).
     */
    private fun dropEveryConnection(): AtomicInteger {
        val n = AtomicInteger()
        val s = ServerSocket().apply { bind(InetSocketAddress(0)) }
        dropper = s
        TvLink.port = s.localPort
        Thread {
            while (!s.isClosed) { val c = try { s.accept() } catch (e: Exception) { break }; n.incrementAndGet(); c.close() }
        }.apply { isDaemon = true }.start()
        return n
    }

    @After fun stop() {
        TvLink.disconnect()
        TvLink.idleCloseMs = 60_000L
        TvLink.connectGraceMs = 5 * 60_000L
        silent?.close()
        slow.forEach { it.close() }; slow.clear()
        TvLink.clock = android.os.SystemClock::elapsedRealtime
        tv?.stop()
        dropper?.close()
    }

    @Test fun unusedLinkClosesAfterItsLastUser() {
        TvLink.idleCloseMs = 300
        startTv(); connect()
        TvLink.use("remote")
        Thread.sleep(800)
        assertTrue("open while the remote shows it", TvLink.connected)
        TvLink.release("remote")
        assertTrue("closed after the last user let it go", waitFor { !TvLink.connected })
        assertTrue("the TV sees the link end", waitFor { tablet?.closed == true })
        // The remote opened again: the link comes back by itself.
        TvLink.use("remote")
        assertTrue("reconnected on demand", waitFor { TvLink.connected })
        TvLink.release("remote")
    }

    @Test fun aSessionKeepsTheLinkOpenUntilItEnds() {
        TvLink.idleCloseMs = 300
        startTv(); connect()
        TvLink.startSession("test")
        TvLink.use("remote"); TvLink.release("remote")
        Thread.sleep(800)
        assertTrue("open during the session", TvLink.connected)
        TvLink.endSession("test")
        assertTrue("closed after the session ended", waitFor { !TvLink.connected })
    }

    @Test fun aClosedTvPortIsSeenAsRefused() {
        val t = startTv(); connect()
        TvLink.startSession("test")
        assertFalse(TvLink.state.value.refused)
        t.stop() // Tab Cast TV closed: the TV is there, nothing listens on the port
        assertTrue("the reconnect sees the refusal (${TvLink.state.value})", waitFor { TvLink.state.value.refused })
        assertTrue(TvLink.isRefused(java.net.ConnectException("failed to connect: ECONNREFUSED (Connection refused)")))
        assertFalse(TvLink.isRefused(java.net.SocketTimeoutException("connect timed out")))
    }

    @Test fun firstTenMinutesRetryFast() {
        val t = startTv(); connect()
        TvLink.startSession("test")
        val tries = dropEveryConnection()
        t.stop()
        Thread.sleep(5000)
        assertTrue("tries after 1, 2 and 4 s (${tries.get()})", tries.get() >= 3)
    }

    @Test fun afterTenMinutesDownRetryEveryFewMinutesButACommandTriesAtOnce() {
        val t = startTv(); connect()
        TvLink.startSession("test")
        // Every look at the clock is 11 minutes later: the link has been down for more than 10 min at the first try.
        var now = 1_000_000L
        TvLink.clock = { now.also { now += 11 * 60_000L } }
        val tries = dropEveryConnection()
        t.stop()
        assertTrue(waitFor { tries.get() >= 1 })
        Thread.sleep(4000)
        assertEquals("one try, the next minutes later", 1, tries.get())
        TvLink.command(Cmd.PAUSE)
        assertTrue("a command doesn't wait minutes for the next try", waitFor(3000) { tries.get() >= 2 })
    }

    /** A link connected for something that then didn't happen (a PIN or capture question cancelled) closes by itself. */
    @Test fun aLinkNobodyWentOnToUseCloses() {
        TvLink.connectGraceMs = 300
        startTv(); connect()
        assertTrue("closed after the grace", waitFor { !TvLink.connected })
    }

    @Test fun aLinkInUseIsNotClosedByTheGrace() {
        TvLink.connectGraceMs = 300
        startTv(); connect()
        TvLink.use("remote")
        Thread.sleep(800)
        assertTrue(TvLink.connected)
        TvLink.release("remote")
    }

    /**
     * An older connect (to a TV that doesn't answer) fails after a newer one has connected: it must not mark the working
     * link as down (the remote said "Not connected", a cast was ended as unreachable).
     */
    @Test fun anOlderConnectThatFailsLaterLeavesTheNewLinkAlone() {
        // Takes the connection but never answers the handshake: the connect fails after its 3 s read timeout.
        val s = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        silent = s
        TvLink.port = s.localPort
        var old: String? = null
        val t = Thread { old = runBlocking { TvLink.connect("127.0.0.1", "Old TV") } }.apply { start() }
        Thread.sleep(300)
        startTv(); connect()
        t.join(10_000)
        assertFalse(t.isAlive)
        assertNull("the old connect answers with the newer link to the same TV: $old", old)
        val st = TvLink.state.value
        assertTrue("still connected ($st)", st.connected && TvLink.connected)
        assertNull(st.error)
        assertEquals("Test TV", st.tvName)
    }

    /**
     * In place of the TV: a port that takes a connection, waits [delayMs], then passes it on to the fake TV (a slow
     * Wi-Fi, a TV that answers late).
     */
    private fun slowWayToTheTv(delayMs: Long): ServerSocket {
        val s = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        slow += s
        Thread {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: Exception) { break }
                Thread {
                    Thread.sleep(delayMs)
                    val up = java.net.Socket("127.0.0.1", tv!!.localPort)
                    fun pump(i: java.io.InputStream, o: java.io.OutputStream, other: java.net.Socket) = Thread {
                        try { i.copyTo(o) } catch (_: Exception) {} finally { try { other.close() } catch (_: Exception) {} }
                    }.apply { isDaemon = true; start() }
                    pump(c.getInputStream(), up.getOutputStream(), up); pump(up.getInputStream(), c.getOutputStream(), c)
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true }.start()
        return s
    }

    /**
     * A connect that a newer one (the reconnect loop's, another screen's) replaced while it was on its way succeeds
     * too: its caller gets the newer one's working link, not "isn't answering", and that link stays up.
     */
    @Test fun aReplacedConnectAnswersWithTheNewerLink() {
        startTv()
        TvLink.port = slowWayToTheTv(600).localPort
        var old: String? = "not answered"
        val t = Thread { old = runBlocking { TvLink.connect("127.0.0.1", "Test TV") } }.apply { start() }
        Thread.sleep(300)
        TvLink.port = slowWayToTheTv(1200).localPort
        // The newer connect, still on its way when the first one is through.
        assertNull(runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
        t.join(10_000)
        assertFalse(t.isAlive)
        assertNull("the replaced connect answers with the working link: $old", old)
        assertTrue("still connected (${TvLink.state.value})", TvLink.connected && TvLink.state.value.connected)
        assertNull(TvLink.state.value.error)
    }

    /** A link already open (its last user just left) asked for again, then not used: it still closes by itself. */
    @Test fun anOpenLinkAskedForAgainButNotUsedCloses() {
        TvLink.connectGraceMs = 300
        startTv(); connect()
        TvLink.use("remote")
        TvLink.idleCloseMs = 60_000L
        TvLink.release("remote") // closes in a minute ...
        connect() // ... but Cast a file asked for it again (a TV too old for files, a question cancelled)
        assertTrue("closed after the grace, not left open", waitFor(3000) { !TvLink.connected })
    }

    @Test fun backOffStretchesToMinutes() {
        assertEquals(2000L, TvLink.nextWait(1000, 60_000))
        assertEquals(15_000L, TvLink.nextWait(15_000, 9 * 60_000L))
        assertEquals(60_000L, TvLink.nextWait(15_000, TvLink.SLOW_AFTER_MS))
        assertEquals(5 * 60_000L, TvLink.nextWait(4 * 60_000L, 3 * 3600_000L))
    }
}
