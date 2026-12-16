// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import org.junit.Assert.assertEquals
import org.junit.Test

/** What Mirror screen does after its encoder is lost (two levels: hardware, then software). */
class MirrorRecoveryTest {
    private fun started() = MirrorRecovery(2).apply { made() }

    @Test fun aLostEncoderIsMadeAgainAtTheSameLevel() {
        val r = started()
        assertEquals(0, r.lost(1_000, 30))
        assertEquals(0, r.lost(20_000, 30))
        assertEquals(2, r.lostTotal)
    }

    /** 0.5.4: the logged sessions that stopped after 13 s and 17 s (losses at 3, 10 and 12 s) now keep going. */
    @Test fun threeQuickLossesStayOnTheHardwareEncoder() {
        val r = started()
        assertEquals(0, r.lost(3_000, 90))
        assertEquals(0, r.lost(10_000, 200))
        assertEquals(0, r.lost(12_000, 40))
        assertEquals(0, r.level)
    }

    /** The other logged stop: losses 8-10 within 6 s, after six earlier ones. */
    @Test fun aBurstOfLossesAfterAnHourStaysOnTheHardwareEncoder() {
        val r = started()
        listOf(20_000L, 90_000L, 160_000L, 230_000L, 300_000L, 340_000L, 363_000L, 366_000L, 369_000L)
            .forEach { assertEquals(0, r.lost(it, 50)) }
    }

    /**
     * The three logged sessions that stopped (after 13 s, 17 s and 369 s), replayed with every loss time of their logs,
     * the ones the software encoder had included, as hardware losses: none of them stops now.
     */
    @Test fun theThreeLoggedSessionsKeepMirroring() {
        val sessions = listOf(
            listOf(3.0, 10.0, 12.0, 12.3, 13.0, 13.4),
            listOf(3.0, 9.0, 14.0, 14.3, 16.0, 17.0),
            listOf(4.0, 24.0, 104.0, 154.0, 165.0, 283.0, 294.0, 358.0, 361.0, 364.0, 364.5, 365.0, 369.0))
        for (losses in sessions) {
            val r = started()
            for (t in losses) assertEquals("loss at $t s", 0, r.lost((t * 1000).toLong(), 30))
        }
    }

    @Test fun thePauseGrowsWithTheLosses() {
        val r = started()
        r.lost(1_000, 10); assertEquals(300L, r.retryDelayMs())
        r.lost(2_000, 10); assertEquals(1_000L, r.retryDelayMs())
        r.lost(3_000, 10); assertEquals(2_000L, r.retryDelayMs())
        r.lost(3_500, 10); assertEquals(2_000L, r.retryDelayMs())
        // A minute later the old losses no longer count.
        r.lost(70_000, 10); assertEquals(300L, r.retryDelayMs())
    }

    @Test fun tenLossesWithinAMinuteStopWhenNoLowerLevelHasWorked() {
        val r = started()
        repeat(9) { i -> assertEquals(0, r.lost(1_000L + i * 1_000, 5)) }
        assertEquals(-1, r.lost(10_000, 5))
    }

    @Test fun lossesFarApartNeverGiveUp() {
        val r = started()
        repeat(50) { i -> assertEquals(0, r.lost(i * 10_000L, 20)) }
    }

    /** Each encoder takes 8 s to fail and makes no frame: never ten in a minute, and the TV shows nothing. */
    @Test fun anEncoderThatNeverMakesAFrameStopsMirroring() {
        val r = started()
        val levels = (0 until 5).map { r.lost(1_000L + it * 8_000, 0) }
        assertEquals(listOf(0, 0, 0, 0, -1), levels)
    }

    /** Five quick losses without a frame (another app takes the chip) aren't enough: the pause between them is short. */
    @Test fun aQuickBurstWithoutFramesIsNotEnoughToStop() {
        val r = started()
        repeat(6) { assertEquals(0, r.lost(1_000L + it * 2_000, 0)) }
    }

    @Test fun aFrameInBetweenStartsTheCountAgain() {
        val r = started()
        repeat(12) { assertEquals("loss $it", 0, r.lost(it * 10_000L, if (it % 4 == 3) 1 else 0)) }
    }

    /** A tablet without a hardware VP8 encoder: the software level is used from the start. */
    @Test fun atTheStartALevelWithNoEncoderIsSkipped() {
        val r = MirrorRecovery(2)
        assertEquals(1, r.absent())
        assertEquals(-1, r.absent())
    }

    /**
     * The hardware encoder exists but another app holds the video chip at the start: it is tried again, and mirroring
     * stops (busy) rather than falling back to software, which may never produce a frame.
     */
    @Test fun aBusyHardwareEncoderAtTheStartIsRetriedNotReplacedBySoftware() {
        val r = MirrorRecovery(2)
        assertEquals(0, r.unavailable())
        assertEquals(0, r.unavailable())
        assertEquals(-1, r.unavailable())
        assertEquals(0, r.level)
    }

    @Test fun aBusyHardwareEncoderThatFreesUpIsUsed() {
        val r = MirrorRecovery(2)
        assertEquals(0, r.unavailable())
        r.made()
        assertEquals(0, r.level)
    }

    /** That software level, once it has produced frames, is kept like the hardware one. */
    @Test fun aSoftwareOnlyTabletKeepsItsLevel() {
        val r = MirrorRecovery(2)
        assertEquals(1, r.absent()); r.made()
        assertEquals(1, r.lost(1_000, 15))
        assertEquals(1, r.lost(2_000, 15))
        assertEquals(1, r.lost(3_000, 15))
    }

    /** After the start, an encoder that can't be made again is retried before mirroring gives up. */
    @Test fun anEncoderThatCantBeMadeAgainIsRetried() {
        val r = started()
        assertEquals(0, r.lost(1_000, 30))
        assertEquals(0, r.unavailable())
        assertEquals(0, r.unavailable())
        assertEquals(-1, r.unavailable())
    }

    @Test fun aSuccessfulRetryResetsTheCount() {
        val r = started()
        r.lost(1_000, 30)
        assertEquals(0, r.unavailable()); assertEquals(0, r.unavailable())
        r.made()
        assertEquals(0, r.unavailable()); assertEquals(0, r.unavailable())
    }
}
