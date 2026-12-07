// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/**
 * When the sender changes the running encoder's settings (a key frame now, a lower bitrate) and how it answers the
 * TV's key-frame asks. Pure, so it is unit-tested.
 *
 * Each such change is a setParameters call on the codec, and the tablet's hardware encoder was lost a few seconds after
 * some of them (after a turn, after a pause); [setParameters] = false (a mirroring test option) makes none at all: key
 * frames then come only from the encoder's own key-frame interval, and a still screen is answered with a replay.
 *
 * 0.5.4: the TV asks again about once a second while it waits for a key frame. Every ask gets an answer, at most one
 * per [answerGapMs] (so a burst of asks doesn't become a burst of key frames): on a still screen (no new picture for
 * [stillMs]) the frames since the last key frame go again ([Answer.REPLAY]), as the encoder makes nothing without a
 * new picture; on a moving screen the encoder is asked for a key frame ([Answer.KEY_FRAME]). An ask that comes too
 * soon, or while an earlier replay is still on its way, is answered later ([Answer.LATER], in [laterMs]), not dropped:
 * a TV whose picture queue ran over asks only once.
 */
class EncoderRequests(val setParameters: Boolean = true, private val answerGapMs: Long = 900,
                      private val keyGapMs: Long = 900, private val stillMs: Long = 300, private val halveAfterDrops: Int = 10) {
    enum class Answer {
        /** Answered a moment ago, or a replay is still on its way: ask again in [laterMs]. */
        LATER,
        /** Send the frames since the last key frame again. */
        REPLAY,
        /** Ask the encoder for a key frame. */
        KEY_FRAME,
        /** Nothing to do now: the encoder's next key frame comes by itself. */
        WAIT,
    }

    private var lastAnswer = Long.MIN_VALUE / 2
    private var lastKey = Long.MIN_VALUE / 2
    private var halved = false

    /** After [Answer.LATER]: when to put the ask again. */
    var laterMs = 0L; private set

    /**
     * The TV asked for a key frame and nothing that answers it has gone yet (a later ask is still owed). A replay
     * answers it, also one started for held frames ([heldFrames]): the TV asking again on its own then gets the
     * next answer, not a second replay behind the first for an ask the first one already answered.
     */
    var tvWaiting = false; private set

    /** A key frame went to the TV (or a new encoder starts with one): no ask is owed any more. */
    fun keyFrameSent() { tvWaiting = false }

    /**
     * The TV asks for a key frame at [nowMs]; the screen last made a picture at [lastPictureMs]. [replayBusy]: an
     * earlier replay is still being sent (a new one would pile up behind it).
     */
    fun tvAsks(nowMs: Long, lastPictureMs: Long, canReplay: Boolean, replayBusy: Boolean = false): Answer {
        tvWaiting = true
        if (nowMs - lastAnswer < answerGapMs) { laterMs = lastAnswer + answerGapMs - nowMs; return Answer.LATER }
        val still = nowMs - lastPictureMs >= stillMs
        if ((still || !setParameters) && replayBusy) { laterMs = stillMs; return Answer.LATER }
        lastAnswer = nowMs
        if ((still || !setParameters) && canReplay) { tvWaiting = false; return Answer.REPLAY }
        return if (setParameters) Answer.KEY_FRAME else Answer.WAIT
    }

    /**
     * Frames are held after a drop on the Wi-Fi ([needKey]); the TV doesn't know it missed them, so it won't ask. Once
     * the screen is still (no key frame comes without a new picture) they go with a replay ([Answer.REPLAY]); until
     * then look again in [laterMs] ([Answer.LATER]); nothing held any more: [Answer.WAIT] (stop looking).
     */
    fun heldFrames(nowMs: Long, lastPictureMs: Long, needKey: Boolean, canReplay: Boolean): Answer {
        if (!needKey) return Answer.WAIT
        laterMs = stillMs
        if (nowMs - lastPictureMs >= stillMs && canReplay) { tvWaiting = false; return Answer.REPLAY }
        return Answer.LATER
    }

    /**
     * A key frame is wanted at [nowMs]: 0 = ask the encoder now, > 0 = not before that many ms (the last ask was just
     * now), -1 = never (setting changes are off).
     */
    fun keyFrameIn(nowMs: Long): Long {
        if (!setParameters) return -1
        val wait = lastKey + keyGapMs - nowMs
        if (wait > 0) return wait
        lastKey = nowMs
        return 0
    }

    /** [drops] live frames dropped on the Wi-Fi so far: the lower bitrate to set now, or null (once per mirroring). */
    fun lowerBitrate(drops: Int, bitrate: Int): Int? {
        if (halved || drops <= halveAfterDrops) return null
        halved = true
        return if (setParameters) bitrate / 2 else null
    }
}
