// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The update swaps the yt-dlp file only while no yt-dlp run is going, and a waiting swap never holds back a new run
 * (a share or a Cast tap would wait for it, and a quick run could time out before yt-dlp even started).
 */
class YtDlpRunsTest {
    /** One run going in another thread until [done] counts down; [started] once it holds the file. */
    private fun runGoing(runs: YtDlpRuns, done: CountDownLatch): CountDownLatch {
        val started = CountDownLatch(1)
        Thread { runs.run { started.countDown(); done.await() } }.apply { isDaemon = true; start() }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        return started
    }

    @Test fun theSwapWaitsForTheRunGoingAndNewRunsStartMeanwhile() {
        val runs = YtDlpRuns(pollMs = 20)
        val first = CountDownLatch(1)
        runGoing(runs, first)
        val swapped = AtomicBoolean(false)
        var result = false
        val updater = Thread { result = runs.swapWhenIdle(5_000) { swapped.set(true) } }.apply { start() }
        Thread.sleep(200)
        assertFalse("not swapped while a run goes", swapped.get())
        // A new run (a share, a Cast tap) starts at once, not behind the waiting swap.
        val second = CountDownLatch(1)
        val t0 = System.nanoTime()
        runGoing(runs, second)
        assertTrue("the new run started at once", System.nanoTime() - t0 < 500_000_000L)
        first.countDown()
        Thread.sleep(200)
        assertFalse("still a run going", swapped.get())
        second.countDown()
        updater.join(3_000)
        assertTrue("swapped once no run goes", swapped.get())
        assertTrue(result)
        assertEquals("runs go on after the swap", 7, runs.run { 7 })
    }

    @Test fun runsThatGoOnTooLongLeaveTheFileAlone() {
        val runs = YtDlpRuns(pollMs = 20)
        val done = CountDownLatch(1)
        runGoing(runs, done)
        val swapped = AtomicBoolean(false)
        assertFalse(runs.swapWhenIdle(300) { swapped.set(true) })
        assertFalse(swapped.get())
        done.countDown()
        assertTrue(runs.swapWhenIdle(2_000) { swapped.set(true) })
        assertTrue(swapped.get())
    }
}
