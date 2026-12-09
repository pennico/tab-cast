// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tvlink

import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pairing with a fake Tab Cast TV: a code typed after the TV closed the unpaired link (the question stayed open a long
 * time) still pairs, as the tablet connects again first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvLinkPairTest {
    private var tv: LinkServer? = null
    private val unpaired = CopyOnWriteArrayList<Peer>()

    private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @After fun stop() {
        TvLink.disconnect()
        TvLink.tokenStore = null
        TvLink.tokenSave = null
        tv?.stop()
    }

    @Test fun aCodeTypedAfterTheTvClosedTheLinkStillPairs() {
        lateinit var s: LinkServer
        s = LinkServer(0, "fake-tv", helloAck = { mapOf("name" to "Test TV", "acks" to 1) },
            isAuthorized = { it["token"] == "good" }) { p ->
            if (!p.authorized) {
                unpaired += p
                p.onMessage = { m ->
                    if (m.type == Wire.PAIR) {
                        if (m.kv()["pin"] == "123456") { p.sendKv(Wire.PAIR_RESULT, "ok" to true, "token" to "good"); s.promote(p) }
                        else p.sendKv(Wire.PAIR_RESULT, "ok" to false, "tries" to 4, "error" to "wrong code")
                    }
                }
            }
        }
        s.start(); tv = s
        var saved: String? = null
        TvLink.tokenStore = { saved }
        TvLink.tokenSave = { saved = it }
        TvLink.port = s.localPort
        assertEquals(TvLink.NEEDS_PAIRING, runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
        assertTrue(waitFor { unpaired.size == 1 })
        unpaired.single().close()                      // the TV gave up waiting for the code
        assertTrue(waitFor { !TvLink.connected })
        val r = runBlocking { TvLink.pair("123 456") }
        assertTrue("pairing failed: ${(r as? TvLink.PairOutcome.Failed)?.why}", r is TvLink.PairOutcome.Ok)
        assertEquals("good", saved)
        assertTrue(TvLink.connected)
        assertEquals(2, unpaired.size)
    }
}
