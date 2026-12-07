// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import dk.pennico.tabcast.mirror.EncoderRequests.Answer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the sender changes the running encoder's settings and how it answers the TV's key-frame asks. */
class EncoderRequestsTest {
    /** The TV asks about once a second while it waits: every ask gets an answer, not only the first. */
    @Test fun everyAskOnAStillScreenIsAnswered() {
        val r = EncoderRequests()
        for (t in listOf(10_000L, 11_000L, 12_000L, 13_000L)) assertEquals(Answer.REPLAY, r.tvAsks(t, 0, canReplay = true))
    }

    /** Asks closer than a second are answered once per gap, the later ones when it ends: none is lost. */
    @Test fun asksCloserThanASecondAreAnsweredWhenTheGapEnds() {
        val r = EncoderRequests()
        assertEquals(Answer.REPLAY, r.tvAsks(10_000, 0, true))
        assertEquals(Answer.LATER, r.tvAsks(10_100, 0, true))
        assertEquals(800L, r.laterMs)
        assertEquals(Answer.LATER, r.tvAsks(10_800, 0, true))
        assertEquals(100L, r.laterMs)
        assertEquals(Answer.REPLAY, r.tvAsks(10_950, 0, true))
    }

    /**
     * A replay still on its way (a slow Wi-Fi, or the TV's queue ran over during it): the ask is put again shortly,
     * not answered with a second copy behind the first, and not dropped either.
     */
    @Test fun anAskDuringAReplayIsAnsweredOnceItHasGone() {
        val r = EncoderRequests()
        assertEquals(Answer.REPLAY, r.tvAsks(10_000, 0, canReplay = true))
        assertEquals(Answer.LATER, r.tvAsks(11_000, 0, canReplay = false, replayBusy = true))
        assertEquals(300L, r.laterMs)
        assertEquals(Answer.REPLAY, r.tvAsks(11_300, 0, canReplay = true, replayBusy = false))
        // On a moving screen the encoder's key frame doesn't wait for the replay.
        assertEquals(Answer.KEY_FRAME, r.tvAsks(12_300, 12_250, canReplay = false, replayBusy = true))
    }

    /**
     * An ask waiting for its turn when a replay for held frames starts (or a key frame goes) is answered by it: it
     * isn't put again as a second replay behind the first.
     */
    @Test fun aReplayForHeldFramesAnswersAWaitingAsk() {
        val r = EncoderRequests()
        assertEquals(Answer.REPLAY, r.tvAsks(10_000, 0, canReplay = true))
        assertFalse("the replay answered it", r.tvWaiting)
        assertEquals(Answer.LATER, r.tvAsks(10_500, 0, canReplay = true))
        assertTrue("owed, put again later", r.tvWaiting)
        assertEquals(Answer.REPLAY, r.heldFrames(10_600, 0, needKey = true, canReplay = true))
        assertFalse("the held frames' replay answered the waiting ask", r.tvWaiting)
        assertEquals(Answer.LATER, r.heldFrames(10_700, 0, needKey = true, canReplay = false))
        assertEquals(Answer.KEY_FRAME, r.tvAsks(12_000, 11_990, canReplay = false))
        assertTrue(r.tvWaiting)
        r.keyFrameSent()
        assertFalse(r.tvWaiting)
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

    /**
     * Frames held after a drop on the Wi-Fi when the screen goes still: the TV doesn't know it missed them and won't
     * ask, the encoder makes no key frame without a new picture. They go with a replay; while the screen moves, look
     * again shortly; once a key frame came, stop looking.
     */
    @Test fun framesHeldOnAStillScreenGoWithAReplay() {
        val r = EncoderRequests()
        assertEquals(Answer.LATER, r.heldFrames(10_000, 9_900, needKey = true, canReplay = true))
        assertEquals(300L, r.laterMs)
        assertEquals(Answer.REPLAY, r.heldFrames(10_300, 9_900, needKey = true, canReplay = true))
        assertEquals("live frames still wait on the link", Answer.LATER, r.heldFrames(10_300, 9_900, needKey = true, canReplay = false))
        assertEquals(Answer.WAIT, r.heldFrames(10_600, 9_900, needKey = false, canReplay = true))
        // Also with setting changes off (no key frame is ever asked for).
        assertEquals(Answer.REPLAY, EncoderRequests(setParameters = false).heldFrames(10_300, 9_900, needKey = true, canReplay = true))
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
