// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import dk.pennico.tabcast.core.HlsFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The saved TV didn't answer at its address: only a receiver with the same name takes its place without asking; the
 * only other device answering on the port (a neighbour's receiver) is never taken silently.
 */
class MovedTvTest {
    private val saved = Device("Living room", Protocol.FCAST, "192.0.2.10")

    @Test fun sameNameElsewhereIsAdopted() {
        val c = MovedTv.choose(saved, listOf(Device("Living room", Protocol.FCAST, "192.0.2.23")))
        assertEquals(MovedTv.Choice.Adopt(saved.copy(host = "192.0.2.23")), c)
    }

    @Test fun theOnlyOtherReceiverIsAskedAboutNotTaken() {
        val stranger = Device("TV 192.0.2.40", Protocol.FCAST, "192.0.2.40")
        assertEquals(MovedTv.Choice.Ask(stranger), MovedTv.choose(saved, listOf(stranger)))
    }

    @Test fun theNameMatchWinsOverOthers() {
        val other = Device("Kitchen", Protocol.FCAST, "192.0.2.41")
        val mine = Device("Living room", Protocol.FCAST, "192.0.2.42")
        assertEquals(MovedTv.Choice.Adopt(saved.copy(host = "192.0.2.42")), MovedTv.choose(saved, listOf(other, mine)))
    }

    @Test fun nothingWhenNoneOrStillAtItsAddress() {
        assertNull(MovedTv.choose(saved, emptyList()))
        assertNull(MovedTv.choose(saved, listOf(Device("Chromecast", Protocol.CHROMECAST, "192.0.2.50"))))
        assertNull(MovedTv.choose(saved, listOf(saved, Device("Kitchen", Protocol.FCAST, "192.0.2.41"))))
    }

    @Test fun theQuestionSaysWhatWasFound() {
        val q = MovedTv.question(saved, Device("Kitchen", Protocol.FCAST, "192.0.2.41"))
        assertEquals("Your TV wasn't found at its address (Living room, 192.0.2.10). Found Kitchen at 192.0.2.41: use it?", q)
    }

    // ---------------------------------------------------------------------------- the remote's quality line

    private val master = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
        low.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=30000000,RESOLUTION=3840x2160,CODECS="hvc1.2.4.L153.B0,mp4a.40.2"
        uhd.m3u8
    """.trimIndent()

    @Test fun qualityLineOnlyWhenTheFilterReachesTheTv() {
        val r = HlsFilter.filter(master, HlsFilter.Limits(maxHeight = 1080, maxFps = 60, h264Only = true))
        check(r.changed) { "the test master must lose a variant: ${r.note}" }
        assertEquals(r.note, qualityNote(r, filtered = true))
        assertEquals("all qualities sent (no relay)", qualityNote(r, filtered = false))
        assertNull(qualityNote(null, filtered = true))
    }
}
