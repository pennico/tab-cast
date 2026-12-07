// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import dk.pennico.tabcast.mirror.EncoderRequests.Answer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the sender changes the running encoder's settings and how it answers the TV's key-frame asks. */
class EncoderRequestsTest {
    /** The TV asks about once a second while it waits: every ask gets an answer, not only the first. */
    @Test fun everyAskOnAStillScreenIsAnswered() {
        val r = EncoderRequests()
        for (t in listOf(10_000L, 11_000L, 12_000L, 13_000L)) assertEquals(Answer.REPLAY, r.tvAsks(t, 0, canReplay = true))
    }

    @Test fun asksCloserThanASecondAreAnsweredOnce() {
        val r = EncoderRequests()
        assertEquals(Answer.REPLAY, r.tvAsks(10_000, 0, true))
        assertEquals(Answer.NONE, r.tvAsks(10_100, 0, true))
        assertEquals(Answer.NONE, r.tvAsks(10_800, 0, true))
        assertEquals(Answer.REPLAY, r.tvAsks(10_950, 0, true))
    }

    @Test fun aMovingScreenGetsAKeyFrameFromTheEncoder() {
        val r = EncoderRequests()
        assertEquals(Answer.KEY_FRAME, r.tvAsks(10_000, 9_900, canReplay = true))
        assertEquals(Answer.KEY_FRAME, r.tvAsks(11_000, 10_950, canReplay = true))
    }

    @Test fun aStillScreenWithNothingToReplayAsksTheEncoder() {
        assertEquals(Answer.KEY_FRAME, EncoderRequests().tvAsks(10_000, 0, canReplay = false))
    }

    /** Setting changes off: the encoder is never asked; replays answer, else its own key-frame interval does. */
    @Test fun withSettingChangesOffTheEncoderIsNeverAsked() {
        val r = EncoderRequests(setParameters = false)
        assertEquals(Answer.REPLAY, r.tvAsks(10_000, 9_990, canReplay = true))
        assertEquals(Answer.WAIT, r.tvAsks(11_000, 10_990, canReplay = false))
        assertEquals(-1L, r.keyFrameIn(20_000))
        assertNull(r.lowerBitrate(50, 3_000_000))
    }

    @Test fun keyFramesAreAskedForAtMostAboutOnceASecond() {
        val r = EncoderRequests()
        assertEquals(0L, r.keyFrameIn(10_000))
        assertEquals(600L, r.keyFrameIn(10_300))
        assertEquals(0L, r.keyFrameIn(10_900))
    }

    @Test fun theBitrateIsHalvedOnceAfterTenDrops() {
        val r = EncoderRequests()
        assertNull(r.lowerBitrate(10, 3_000_000))
        assertEquals(1_500_000, r.lowerBitrate(11, 3_000_000))
        assertNull(r.lowerBitrate(40, 3_000_000))
    }
}
