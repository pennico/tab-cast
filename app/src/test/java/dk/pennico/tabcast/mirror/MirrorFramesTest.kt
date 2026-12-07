// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import dk.pennico.tabcast.link.Wire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The encoded frames on their way to the TV, over a fake link that behaves like the real one: a queue that drops
 * nothing and is sent first, and a newest-kept video queue (at most 6 waiting, the oldest goes).
 */
class MirrorFramesTest {
    private class Link {
        val control = ArrayDeque<String>()
        val latest = ArrayDeque<String>()
        /** What reached the TV, in order. */
        val wire = mutableListOf<String>()
        fun live(name: String): Boolean {
            var fine = true
            while (latest.size >= 6) { latest.removeFirst(); fine = false }
            latest.addLast(name); return fine
        }
        fun sure(name: String): Boolean { control.addLast(name); return true }
        /** Bytes written (every test frame is 10 bytes plus the link's header). */
        var written = 0L
        /** The link's writer sends what waits: the queue that drops nothing first. */
        fun write(n: Int = Int.MAX_VALUE) {
            repeat(n) { wire += (control.removeFirstOrNull() ?: latest.removeFirstOrNull() ?: return); written += 10 + Wire.HEADER }
        }
    }

    private val link = Link()
    private val names = HashMap<Int, String>()
    private fun data(name: String) = ByteArray(10).also { names[System.identityHashCode(it)] = name }
    private fun name(d: ByteArray) = names.getValue(System.identityHashCode(d))
    private val frames = MirrorFrames({ d, _, _ -> link.live(name(d)) }, { d, _, _ -> link.sure(name(d)) }, { link.latest.size }, { link.written })

    /** [write]: the link keeps up (its writer sends at once); false: the Wi-Fi is behind. */
    private fun encode(name: String, key: Boolean = false, write: Boolean = true) =
        frames.encoded(data(name), key, 0).also { if (write) link.write() }

    @Test fun liveFramesGoOnWithTheKeyFrameFirst() {
        encode("d0") // a new encoder's stream starts with a key frame: anything else waits
        encode("k1", key = true); encode("d1"); encode("d2")
        link.write()
        assertEquals(listOf("k1", "d1", "d2"), link.wire)
    }

    @Test fun afterADropOnTheWifiTheNextFramesWaitForAKeyFrame() {
        encode("k1", key = true, write = false)
        for (i in 1..5) encode("d$i", write = false)
        assertTrue("a key frame is asked for", encode("d6", write = false))
        assertEquals(1, frames.drops)
        assertFalse(encode("d7", write = false))
        link.write()
        encode("k2", key = true)
        assertEquals(listOf("d1", "d2", "d3", "d4", "d5", "d6", "k2"), link.wire)
    }

    /**
     * A still screen: the TV restarted its decoder and asks for a key frame; the encoder makes nothing without a new
     * picture, so the frames since the last key frame go again. All of them must arrive, the key frame first (before,
     * they went through the newest-kept queue: only the last 6 of 60 arrived, never the key frame).
     */
    @Test fun aReplayOnAStillScreenDeliversTheKeyFrameAndEveryFrameAfterIt() {
        encode("k", key = true)
        for (i in 1..59) encode("d$i")
        link.write()
        link.wire.clear()
        assertTrue(frames.replay())
        var steps = 0
        while (frames.step()) steps++
        link.write()
        assertEquals(listOf("k") + (1..59).map { "d$it" }, link.wire)
        assertEquals("a few frames per step", 19, steps)
        assertFalse(frames.replaying)
    }

    /** The screen moves during a replay: the new frames join its end, so they reach the TV after it, in order. */
    @Test fun framesMadeDuringAReplayFollowIt() {
        encode("k", key = true); encode("d1"); encode("d2"); encode("d3"); encode("d4")
        link.write(); link.wire.clear()
        assertTrue(frames.replay())
        frames.step() // k d1 d2
        encode("d5")
        while (frames.step()) {}
        encode("d6") // the replay is over: live again
        link.write()
        assertEquals(listOf("k", "d1", "d2", "d3", "d4", "d5", "d6"), link.wire)
    }

    /** Live frames still waiting on the link would arrive after the replay, out of order: no replay then. */
    @Test fun noReplayWhileLiveFramesWait() {
        encode("k", key = true, write = false); encode("d1", write = false)
        assertFalse(frames.canReplay)
        assertFalse(frames.replay())
        link.write()
        assertTrue(frames.replay())
    }

    @Test fun aNewKeyFrameEndsAReplay() {
        encode("k", key = true); for (i in 1..9) encode("d$i")
        link.write(); link.wire.clear()
        frames.replay(); frames.step() // k d1 d2
        encode("k2", key = true)
        assertFalse(frames.step())
        link.write()
        assertEquals(listOf("k", "d1", "d2", "k2"), link.wire)
    }

    /** Too many frames since the last key frame: nothing can be replayed until the next one. */
    @Test fun aLongRunWithoutKeyFrameCantBeReplayed() {
        val f = MirrorFrames({ _, _, _ -> true }, { _, _, _ -> true }, { 0 }, keepMax = 4)
        f.encoded(ByteArray(1), true, 0)
        repeat(3) { f.encoded(ByteArray(1), false, 0) }
        assertEquals(4, f.kept)
        f.encoded(ByteArray(1), false, 0)
        assertEquals(0, f.kept)
        assertFalse(f.replay())
        f.encoded(ByteArray(1), true, 0)
        assertTrue(f.replay())
    }

    @Test fun aNewEncoderStartsAgainFromItsKeyFrame() {
        encode("k", key = true); encode("d1")
        frames.reset()
        assertEquals(0, frames.kept)
        assertTrue(frames.needKey)
        encode("x") // not a key frame: held back
        link.write()
        assertEquals(listOf("k", "d1"), link.wire)
    }

    /**
     * A slow Wi-Fi: the TV asks again before the replay has reached it. No second copy is queued behind the first (the
     * queue that never drops would grow without end); once it has gone, a replay can start again.
     */
    @Test fun aReplayStillOnItsWayIsNotQueuedAgain() {
        encode("k", key = true); for (i in 1..8) encode("d$i")
        link.wire.clear()
        assertTrue(frames.replay())
        while (frames.step()) {}
        assertFalse(frames.replaying)
        assertTrue("its frames still wait on the link", frames.replayBusy)
        assertFalse(frames.canReplay)
        assertFalse(frames.replay())
        link.write(5)
        assertFalse("half of it has gone", frames.canReplay)
        link.write()
        assertFalse(frames.replayBusy)
        assertTrue(frames.replay())
        while (frames.step()) {}
        link.write()
        assertEquals(listOf("k") + (1..8).map { "d$it" } + listOf("k") + (1..8).map { "d$it" }, link.wire)
    }

    /**
     * A drop on the Wi-Fi at the end of a scroll, then a still screen: the held frames (the scroll's last position) go
     * out with a replay from the key frame; the TV never asks, as it doesn't know it missed anything.
     */
    @Test fun framesHeldAfterADropGoWithAReplay() {
        encode("k", key = true); encode("d1")
        for (i in 2..7) encode("d$i", write = false)
        assertTrue("dropped", encode("d8", write = false))
        assertFalse(encode("d9 (the last position)", write = false))
        link.write()
        assertTrue(frames.needKey)
        link.wire.clear()
        assertTrue(frames.replay())
        while (frames.step()) {}
        link.write()
        assertEquals(listOf("k") + (1..8).map { "d$it" } + "d9 (the last position)", link.wire)
        assertFalse(frames.needKey)
        encode("d10")
        assertEquals("live again", "d10", link.wire.last())
    }
}
