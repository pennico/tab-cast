// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tvlink

import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Pairing
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pairing with a fake Tab Cast TV that shows codes like the real one (a new code on an unpaired connect unless one is
 * still valid, each valid for [Pairing.PIN_MS]): a code typed after the TV closed the unpaired link still pairs while
 * it is valid, as the tablet connects again first; an expired one is not sent (it would use up a try) and the tablet
 * asks for the new code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvLinkPairTest {
    private var tv: LinkServer? = null
    private val unpaired = CopyOnWriteArrayList<Peer>()
    private val pinsSent = CopyOnWriteArrayList<String>()
    @Volatile private var now = 1_000_000L
    private val pairing = Pairing(object : Pairing.Store {
        override fun load() = emptyList<Pairing.Device>()
        override fun save(devices: List<Pairing.Device>) {}
    }, clock = { now }, random = object : java.security.SecureRandom() {
        private var n = 0
        override fun nextInt(bound: Int) = n++ % bound       // codes 100000, 100001, ...: never the same twice
    })

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @After fun stop() {
        TvLink.disconnect()
        TvLink.tokenStore = null
        TvLink.tokenSave = null
        TvLink.clock = android.os.SystemClock::elapsedRealtime
        tv?.stop()
    }

    /** A fake TV that answers PAIR the way Tab Cast TV does. */
    private fun startTv(): LinkServer {
        lateinit var s: LinkServer
        s = LinkServer(0, "fake-tv", helloAck = { mapOf("name" to "Test TV", "acks" to 1) },
            isAuthorized = { pairing.check(it["token"]) != null }) { p ->
            if (!p.authorized) {
                unpaired += p
                pairing.showPin("a tablet wants to pair", fromDevice = true)
                p.onMessage = { m ->
                    if (m.type == Wire.PAIR) {
                        val pin = m.kv()["pin"] ?: ""
                        pinsSent += pin
                        when (val r = pairing.pair(pin, "tablet", "tablet")) {
                            is Pairing.Result.Ok -> { p.sendKv(Wire.PAIR_RESULT, "ok" to true, "token" to r.token); s.promote(p) }
                            is Pairing.Result.Wrong -> p.sendKv(Wire.PAIR_RESULT, "ok" to false, "tries" to r.triesLeft, "error" to "wrong code")
                            is Pairing.Result.Locked -> p.sendKv(Wire.PAIR_RESULT, "ok" to false, "wait" to r.seconds, "error" to "too many wrong codes")
                            Pairing.Result.NoPin -> {
                                pairing.showPin("a tablet wants to pair", fromDevice = true)
                                p.sendKv(Wire.PAIR_RESULT, "ok" to false, "error" to "no code on the TV; a new one is shown if possible")
                            }
                        }
                    }
                }
            }
        }
        s.start(); tv = s
        return s
    }

    private var saved: String? = null

    /** Connects unpaired; the TV then shows a code, returned. */
    private fun connectUnpaired(): String {
        val s = startTv()
        TvLink.tokenStore = { saved }
        TvLink.tokenSave = { saved = it }
        TvLink.clock = { now }
        TvLink.port = s.localPort
        assertEquals(TvLink.NEEDS_PAIRING, runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
        assertTrue(waitFor { unpaired.size == 1 })
        return pairing.currentPin ?: throw AssertionError("the TV shows no code")
    }

    @Test fun aCodeTypedAfterTheTvClosedTheLinkStillPairs() {
        val code = connectUnpaired()
        now += Pairing.PIN_MS / 2
        unpaired.single().close()                      // the TV closed the link (or the Wi-Fi dropped it)
        assertTrue(waitFor { !TvLink.connected })
        val r = runBlocking { TvLink.pair(code.chunked(3).joinToString(" ")) }
        assertTrue("pairing failed: ${(r as? TvLink.PairOutcome.Failed)?.why}", r is TvLink.PairOutcome.Ok)
        assertTrue(saved != null && pairing.check(saved) != null)
        assertTrue(TvLink.connected)
        assertEquals(2, unpaired.size)
    }

    @Test fun anExpiredCodeIsNotSentAndTheNewOneIsAskedFor() {
        val old = connectUnpaired()
        now += LinkServer.UNPAIRED_MS                  // the TV gave up waiting; the code ran out a minute before
        unpaired.single().close()
        assertTrue(waitFor { !TvLink.connected })
        val r = runBlocking { TvLink.pair(old) }
        assertTrue("got $r", r is TvLink.PairOutcome.Failed)
        assertEquals(TvLink.CODE_EXPIRED, (r as TvLink.PairOutcome.Failed).why)
        assertEquals("the old code wasn't checked (no try used up)", emptyList<String>(), pinsSent)
        assertEquals(2, unpaired.size)                 // connected again: the TV shows a new code
        val fresh = pairing.currentPin
        assertNotNull(fresh)
        assertNotEquals(old, fresh)
        val ok = runBlocking { TvLink.pair(fresh!!) }
        assertTrue("pairing failed: ${(ok as? TvLink.PairOutcome.Failed)?.why}", ok is TvLink.PairOutcome.Ok)
        assertEquals(listOf(fresh), pinsSent)
        assertTrue(TvLink.connected)
    }
}
