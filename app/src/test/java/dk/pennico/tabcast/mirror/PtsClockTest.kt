// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The encoder's timestamps: one frame time apart, whatever happened between the pictures. */
class PtsClockTest {
    /** A still screen between two pictures leaves no jump (the hardware encoder was lost right after one). */
    @Test fun timestampsAreEvenHoweverFarApartThePicturesAre() {
        val c = PtsClock(0, 30)
        val pts = (0 until 4).map { if (it == 2) Thread.sleep(120); c.take() }
        assertEquals(listOf(0L, 33_333L, 66_666L, 99_999L), pts)
    }

    /** The encoder after a loss goes on where the last one stopped. */
    @Test fun theNextEncoderGoesOn() {
        val a = PtsClock(0, 30)
        repeat(10) { a.take() }
        val b = PtsClock(a.nextUs, 15)
        val last = 9 * 33_333L
        assertTrue(b.nextUs > last)
        assertEquals(a.nextUs, b.take())
        assertEquals(a.nextUs + 66_666L, b.take())
    }

    /** Looking at the next timestamp doesn't use it up. */
    @Test fun everyBufferGetsItsOwn() {
        val c = PtsClock(5_000, 30)
        assertEquals(c.nextUs, c.nextUs)
        val pts = (0 until 100).map { c.take() }
        assertEquals(pts.size, pts.toSet().size)
    }
}
