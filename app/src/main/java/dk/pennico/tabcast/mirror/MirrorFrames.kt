// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/**
 * The encoded frames on their way to the TV. Pure (the link is three functions), so it is unit-tested.
 *
 * Live frames go through the link's newest-kept queue ([live]: false when the Wi-Fi was behind and a waiting frame was
 * dropped). After a drop the TV can't decode the next frames, so they are held back ([needKey]) until a key frame.
 *
 * The frames since the last key frame are kept. When the TV asks for a key frame and the encoder won't make one soon
 * (a still screen makes no new frames, so no key frame either), they are sent again ([replay]). 0.5.4: the replay goes
 * through the link's queue that never drops ([sure]); before, it went through the newest-kept queue, which dropped all
 * but the last few frames of it, the key frame first, so the TV never got its picture back. It goes a few frames per
 * [step] so the TV's short picture queue isn't overrun, and frames the encoder makes meanwhile join its end, so the
 * order never changes. It starts only when no live frame waits on the link ([backlog]): those would arrive after it.
 */
class MirrorFrames(
    private val live: (ByteArray, Boolean, Long) -> Boolean,
    private val sure: (ByteArray, Boolean, Long) -> Boolean,
    private val backlog: () -> Int,
    private val keepMax: Int = 90,
    private val perStep: Int = 3,
) {
    private class Frame(val data: ByteArray, val key: Boolean, val ptsUs: Long)

    /** The frames since the last key frame (empty when there is none, or too many came since). */
    private val gop = ArrayList<Frame>()
    /** The next frame of a replay, or -1. */
    private var next = -1
    var needKey = true; private set
    var sent = 0L; private set
    var sentBytes = 0L; private set
    /** Live frames dropped on the Wi-Fi. */
    var drops = 0; private set
    val replaying: Boolean get() = next >= 0
    /** Frames a replay would send. */
    val kept: Int get() = gop.size

    /** A new encoder: its first frame is a key frame; nothing before it can be sent again. */
    fun reset() { gop.clear(); next = -1; needKey = true }

    /**
     * A frame from the encoder. True when the TV lost the thread here (dropped on the Wi-Fi, or a replay that can't
     * go on): ask the encoder for a key frame.
     */
    fun encoded(data: ByteArray, key: Boolean, ptsUs: Long): Boolean {
        val f = Frame(data, key, ptsUs)
        if (key) {
            // A key frame needs nothing before it: a replay still going is no longer needed.
            gop.clear(); next = -1; needKey = false
        }
        if (key || gop.isNotEmpty()) {
            if (gop.size < keepMax) gop += f
            else {
                gop.clear()
                if (next >= 0) { next = -1; needKey = true; return true }
            }
        }
        if (next >= 0 || needKey) return false // joins the replay / waits for the key frame
        sent++; sentBytes += data.size
        if (!live(data, key, ptsUs)) { drops++; needKey = true; return true }
        return false
    }

    /** A replay can start now (or is going). */
    val canReplay: Boolean get() = replaying || (gop.isNotEmpty() && backlog() == 0)

    /** Starts sending the kept frames again (call [step] until it says false). False when it can't (see [canReplay]). */
    fun replay(): Boolean {
        if (replaying) return true
        if (!canReplay) return false
        next = 0; needKey = false
        return true
    }

    /** Sends the next few frames of a replay; true while more are left (call again after a short pause). */
    fun step(): Boolean {
        repeat(perStep) {
            if (next < 0 || next >= gop.size) { next = -1; return false }
            val f = gop[next++]
            if (!sure(f.data, f.key, f.ptsUs)) { next = -1; needKey = true; return false }
            sent++; sentBytes += f.data.size
        }
        if (next >= gop.size) next = -1
        return next >= 0
    }
}
