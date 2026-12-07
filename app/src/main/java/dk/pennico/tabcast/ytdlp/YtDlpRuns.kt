// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Runs of yt-dlp and the update's swap of the yt-dlp file never overlap: a run reads the file by its name while it
 * goes ([run]), and the swap waits until no run is going ([swapWhenIdle]).
 *
 * The swap doesn't queue for the lock: a queued writer would hold back every new run behind the one going (a share or a
 * Cast tap would wait up to [swapWhenIdle]'s minute, counted against its own time limit). It looks again every
 * [pollMs] instead, so new runs start at once meanwhile.
 */
internal class YtDlpRuns(private val pollMs: Long = 250) {
    private val lock = ReentrantReadWriteLock()

    /** [block] while the yt-dlp file stays as it is (it waits only while a swap is going, a rename). */
    fun <T> run(block: () -> T): T {
        lock.readLock().lockInterruptibly()
        try { return block() } finally { lock.readLock().unlock() }
    }

    /** [swap] once no run is going, within [timeoutMs]; false (nothing done) when runs went on that long. */
    fun swapWhenIdle(timeoutMs: Long, swap: () -> Unit): Boolean {
        val w = lock.writeLock()
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!w.tryLock()) { // takes it only when free; never waits in line
            if (System.nanoTime() >= end) return false
            Thread.sleep(pollMs)
        }
        try { swap(); return true } finally { w.unlock() }
    }
}
