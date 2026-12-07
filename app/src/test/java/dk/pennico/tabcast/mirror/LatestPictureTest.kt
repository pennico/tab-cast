// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import dk.pennico.tabcast.mirror.LatestPicture.Offer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The newest picture from the screen waits for the encoder: the last change before a still screen always goes. */
class LatestPictureTest {
    private val ms = 1_000_000L
    private val closed = mutableListOf<String>()
    private val queued = mutableListOf<String>()
    private var busy = false
    private val encoder: (String) -> Offer = { p -> if (busy) Offer.BUSY else { queued += p; Offer.QUEUED } }
    private fun pictures(keepLast: Boolean = false) = LatestPicture<String>(27 * ms, keepLast) { closed += it }

    @Test fun aPictureInItsSlotGoesAtOnce() {
        val l = pictures()
        assertEquals(-1L, l.arrived("a", 0, encoder))
        assertEquals(listOf("a"), queued)
        assertTrue("kept until a newer one is taken", closed.isEmpty())
        assertFalse(l.waiting)
        l.arrived("b", 30 * ms, encoder)
        assertEquals(listOf("a"), closed)
    }

    /** 60 Hz screen: the second picture comes 16 ms after the first; it waits for its slot instead of being lost. */
    @Test fun aPictureTooSoonWaitsForItsSlot() {
        val l = pictures()
        l.arrived("a", 0, encoder)
        assertEquals(11 * ms, l.arrived("b", 16 * ms, encoder))
        assertTrue(l.waiting)
        assertEquals(listOf("a"), queued)
        // The screen is still now: no new picture comes. The retry at the slot sends the last change.
        assertEquals(-1L, l.retry(27 * ms, encoder))
        assertEquals(listOf("a", "b"), queued)
        assertFalse(l.waiting)
    }

    @Test fun aNewerPictureReplacesTheWaitingOne() {
        val l = pictures()
        l.arrived("a", 0, encoder)
        l.arrived("b", 10 * ms, encoder)
        l.arrived("c", 20 * ms, encoder)
        assertEquals(listOf("b"), closed) // b never went: c replaced it (a, taken, is kept as the last one)
        l.retry(27 * ms, encoder)
        assertEquals(listOf("a", "c"), queued)
    }

    /** The encoder has no free input buffer: the picture waits until it has (or a new encoder is ready). */
    @Test fun aBusyEncoderGetsThePictureLater() {
        val l = pictures()
        busy = true
        assertEquals(0L, l.arrived("a", 0, encoder))
        assertTrue(l.waiting)
        assertTrue(closed.isEmpty())
        busy = false
        assertEquals(-1L, l.retry(5 * ms, encoder))
        assertEquals(listOf("a"), queued)
    }

    @Test fun aBadPictureIsDropped() {
        val l = pictures()
        assertEquals(-1L, l.arrived("a", 0) { Offer.BAD })
        assertFalse(l.waiting)
        assertEquals(listOf("a"), closed)
    }

    @Test fun clearClosesWhatWaits() {
        val l = pictures(keepLast = true)
        l.arrived("a", 0, encoder)
        l.arrived("b", 5 * ms, encoder)
        l.clear()
        assertEquals(setOf("a", "b"), closed.toSet())
        assertFalse(l.waiting)
    }

    /** The re-feed test option: on a still screen the last picture goes again, no sooner than asked. */
    @Test fun refeedSendsTheLastPictureAgainOnAStillScreen() {
        val l = pictures(keepLast = true)
        l.arrived("a", 0, encoder)
        assertTrue(closed.isEmpty()) // kept for the re-feed
        assertFalse(l.refeed(100 * ms, 200 * ms, encoder))
        assertTrue(l.refeed(200 * ms, 200 * ms, encoder))
        assertFalse(l.refeed(300 * ms, 200 * ms, encoder))
        assertTrue(l.refeed(400 * ms, 200 * ms, encoder))
        assertEquals(listOf("a", "a", "a"), queued)
        l.arrived("b", 500 * ms, encoder)
        assertEquals(listOf("a"), closed) // the older last one is closed when a new one is taken
    }

    /**
     * The encoder is lost on the picture it just took (the last change before a still screen: a switch toggled): the
     * next encoder gets that picture, else the TV keeps the state before the change.
     */
    @Test fun thePictureALostEncoderTookGoesToTheNextOne() {
        val l = pictures()
        l.arrived("a", 0, encoder)
        l.arrived("switch on", 40 * ms, encoder)
        assertEquals(listOf("a", "switch on"), queued)
        // The encoder fails on it; a new one is ready.
        assertTrue(l.resend())
        assertFalse("not closed before the new encoder had it", "switch on" in closed)
        assertEquals(-1L, l.retry(41 * ms, encoder)) // no frame slot to wait for with a new encoder
        assertEquals(listOf("a", "switch on", "switch on"), queued)
        assertFalse(l.waiting)
    }

    /** A newer picture waiting for the new encoder goes instead of the old one. */
    @Test fun aWaitingPictureWinsOverTheLastOneTaken() {
        val l = pictures()
        l.arrived("a", 0, encoder)
        busy = true
        l.arrived("b", 40 * ms, encoder)
        busy = false
        assertTrue(l.resend())
        l.retry(41 * ms, encoder)
        assertEquals(listOf("a", "b"), queued)
        assertFalse(l.waiting)
        assertEquals(listOf("a"), closed)
    }

    @Test fun noRefeedWithoutTheOption() {
        val l = pictures()
        l.arrived("a", 0, encoder)
        assertFalse(l.refeed(1_000 * ms, 200 * ms, encoder))
        assertEquals(listOf("a"), queued)
    }
}
