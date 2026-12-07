// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0.6.1 : a failing mirroring decoder is made again after a growing pause, and not at all after 5 in 10 s. */
class DecoderRestartsTest {
    @Test fun pausesGrowAndMirroringStopsAfterFiveFailures() {
        val r = DecoderRestarts()
        assertEquals(listOf(200L, 400L, 800L, 1600L), (0 until 4).map { r.failed(it * 1000L) })
        assertNull("the fifth failure within 10 s stops it", r.failed(4500))
    }

    @Test fun oldFailuresDontCount() {
        val r = DecoderRestarts()
        repeat(4) { r.failed(it * 1000L) }
        // 20 s later only this one counts: a short pause again.
        assertEquals(200L, r.failed(30_000))
        assertEquals(400L, r.failed(31_000))
    }
}
