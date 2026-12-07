// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import dk.pennico.tabcast.cast.TvAway.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A cast whose TV can't be reached: the locks go after 10 min, the cast ends after 2 h (refused) or 6 h. */
class TvAwayTest {
    private var now = 1_000_000L
    private val away = TvAway { now }
    private fun min(m: Long) { now += m * 60_000 }

    @Test fun locksGoAfterTenMinutesAndComeBackWithTheTv() {
        assertEquals(Step.NONE, away.check(away = true, refused = false))
        min(9)
        assertEquals(Step.NONE, away.check(away = true, refused = false))
        min(1)
        assertEquals(Step.LOCKS_OFF, away.check(away = true, refused = false))
        assertTrue(away.locksOff)
        min(5)
        assertEquals("said once", Step.NONE, away.check(away = true, refused = false))
        assertEquals(Step.LOCKS_ON, away.check(away = false, refused = false))
        assertFalse(away.locksOff)
        assertEquals(Step.NONE, away.check(away = false, refused = false))
    }

    @Test fun aShortDropStartsTheClockAgain() {
        away.check(away = true, refused = false)
        min(8)
        away.check(away = false, refused = false)
        away.check(away = true, refused = false)
        min(8)
        assertEquals("8 min since it went away again", Step.NONE, away.check(away = true, refused = false))
    }

    @Test fun refusedEndsAfterTwoHours() {
        away.check(away = true, refused = true)
        min(119)
        away.check(away = true, refused = true)
        assertEquals(Step.NONE, away.check(away = true, refused = true))
        min(1)
        assertEquals(Step.END, away.check(away = true, refused = true))
        assertEquals("2 h", TvAway.span(away.awayMs()))
    }

    @Test fun noAnswerEndsAfterSixHours() {
        away.check(away = true, refused = false)
        min(120)
        away.check(away = true, refused = false)
        min(239)
        assertEquals("not after 2 h when the TV only doesn't answer", Step.NONE, away.check(away = true, refused = false))
        min(1)
        assertEquals(Step.END, away.check(away = true, refused = false))
    }
}
