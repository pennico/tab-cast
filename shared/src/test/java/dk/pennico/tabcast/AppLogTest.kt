// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

/** The app log: web addresses without their query strings, the background file writer, rotation, report folders. */
class AppLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun reset() { AppLog.detailed = false; AppLog.clear() }

    // --- Redaction ---

    @Test fun queryStringIsReplaced() {
        assertEquals("cast to https://cdn.example.com/v/a.m3u8?… (relay)",
            AppLog.redact("cast to https://cdn.example.com/v/a.m3u8?token=abc&exp=9 (relay)"))
    }

    @Test fun fragmentIsReplaced() {
        assertEquals("open https://example.com/watch#…", AppLog.redact("open https://example.com/watch#access_token=xyz"))
        assertEquals("open https://example.com/w?…", AppLog.redact("open https://example.com/w?a=1#b"))
    }

    @Test fun severalAddressesInOneLine() {
        val s = AppLog.redact("probe http://a.example/x.mp4?sig=1 | HTTPS://B.example/y/z.m3u8?k=2 and https://c.example/plain")
        assertEquals("probe http://a.example/x.mp4?… | HTTPS://B.example/y/z.m3u8?… and https://c.example/plain", s)
    }

    @Test fun otherTextStaysAsItIs() {
        for (t in listOf("what? nothing here", "scan found 2 TVs: a?b=c", "file: content://media/external/video/1?x=2",
                "ws://tv.example/link?x=1", "film \"Holiday?\": 12 MB", "")) {
            assertEquals(t, AppLog.redact(t))
        }
    }

    @Test fun dataUrlsStayAsTheyAre() {
        val t = "image data:image/png;base64,iVBORw0KGgo?AAA= done"
        assertEquals(t, AppLog.redact(t))
    }

    @Test fun veryLongAddressesAreCutAtTheQuery() {
        val long = "https://cdn.example.com/" + "p/".repeat(5_000) + "v.m3u8?" + "t=1&".repeat(50_000)
        val r = AppLog.redact("cast to $long end")
        assertEquals("cast to https://cdn.example.com/" + "p/".repeat(5_000) + "v.m3u8?… end", r)
    }

    @Test fun logLinesAreRedactedUnlessDetailed() {
        AppLog.clear()
        AppLog.i("cast to https://cdn.example.com/v.m3u8?token=secret1")
        AppLog.e("probe https://cdn.example.com/v.mp4?sig=secret2 failed", RuntimeException("GET https://x.example/a?k=secret3"))
        assertFalse(AppLog.text(), AppLog.text().contains("secret"))
        assertTrue(AppLog.text(), AppLog.text().contains("cast to https://cdn.example.com/v.m3u8?…"))
        assertTrue(AppLog.text(), AppLog.text().contains("GET https://x.example/a?…"))

        AppLog.detailed = true
        AppLog.i("cast to https://cdn.example.com/v.m3u8?token=kept")
        assertTrue(AppLog.text().contains("?token=kept"))
        assertEquals("a?b https://x.example/?q=1", AppLog.scrub("a?b https://x.example/?q=1"))
    }

    @Test fun turningTheDetailedLogOffRemovesFullAddressesFromTheRing() {
        AppLog.clear()
        AppLog.detailed = true
        AppLog.i("cast to https://cdn.example.com/v.m3u8?token=secret4")
        AppLog.i("scan found 2 TVs")
        AppLog.detailed = false
        val lines = AppLog.text().lines()
        assertFalse(AppLog.text(), AppLog.text().contains("secret"))
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].endsWith("  cast to https://cdn.example.com/v.m3u8?…"))
        assertTrue(lines[1], lines[1].endsWith("  scan found 2 TVs"))
    }

    // --- The file writer ---

    @Test fun writerKeepsTheOrderAndFlushWaitsForTheFile() {
        val f = File(tmp.root, "t.log")
        val w = LogWriter(f, 100_000_000, capacity = 10_000) // room for every line however late the thread starts
        w.start()
        repeat(5_000) { w.add("line $it") }
        assertTrue(w.flush(5_000))
        assertEquals(0L, w.dropped.get())
        assertEquals((0 until 5_000).map { "line $it" }, f.readLines())
        w.add("after")
        assertTrue(w.flush(5_000))
        assertEquals("after", f.readLines().last())
        w.stop()
    }

    @Test fun appLogWritesTheFileInTheBackground() {
        val f = File(tmp.root, "app.log")
        AppLog.start(f)
        AppLog.clear()
        assertTrue(AppLog.flush(5_000))
        AppLog.i("one https://example.com/a?t=1")
        AppLog.i("two")
        assertTrue(AppLog.flush(5_000))
        val lines = f.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].endsWith("  one https://example.com/a?…"))
        assertTrue(lines[1], lines[1].endsWith("  two"))
        assertEquals(f.absolutePath, AppLog.path())
        AppLog.clear()
        assertTrue(AppLog.flush(5_000))
        assertEquals(0L, f.length())
    }

    @Test fun aBusyWriterStillPutsLinesInTheFileEveryFewLines() {
        val f = File(tmp.root, "b.log")
        val w = LogWriter(f, 100_000_000, capacity = 1_000) // not started: the test runs it item by item
        repeat(200) { w.add("busy $it") }
        repeat(64) { assertTrue(w.runOne()) } // the queue never empties on the way
        assertEquals((0 until 64).map { "busy $it" }, f.readLines())
        w.drain()
        assertEquals(200, f.readLines().size)
    }

    @Test fun aCrashIsLoggedAndTheLinesBeforeItReachTheFile() {
        val f = File(tmp.root, "c.log")
        AppLog.start(f)
        AppLog.clear()
        AppLog.i("before the crash")
        var handedOn: Throwable? = null
        val handler = AppLog.crashHandler { _, e -> handedOn = e }
        val boom = IllegalStateException("broke at https://cdn.example.com/v.m3u8?token=secret5")
        handler.uncaughtException(Thread("player"), boom)
        assertTrue(handedOn === boom)
        val lines = f.readLines() // no flush here: the handler waited for the file
        assertTrue("the crash line is not in the file: $lines", lines.size >= 2)
        assertTrue(lines.toString(), lines[0].endsWith("  before the crash"))
        assertTrue(lines.toString(), lines[1].contains("  CRASH on player: java.lang.IllegalStateException: broke at " +
            "https://cdn.example.com/v.m3u8?…"))
        assertTrue(lines.toString(), lines.any { it.contains("at dk.pennico.tabcast.AppLogTest") })
        assertFalse(lines.toString(), lines.any { it.contains("secret") })
    }

    @Test fun clearAlsoDeletesTheMovedAsideFile() {
        val f = File(tmp.root, "o.log")
        val w = LogWriter(f, 1_000)
        repeat(25) { w.add("x".repeat(99) + it) }
        w.drain()
        val old = File(tmp.root, "o.old.log")
        assertTrue(old.exists())
        w.clear()
        w.add("after")
        w.drain()
        assertFalse(old.exists())
        assertEquals(listOf("after"), f.readLines())
    }

    @Test fun aFullQueueDropsAndCountsInsteadOfWaiting() {
        val f = File(tmp.root, "d.log")
        val w = LogWriter(f, 100_000_000, capacity = 10) // not started: nothing takes lines out
        repeat(25) { w.add("l$it") }
        assertEquals(15L, w.dropped.get())
        w.drain()
        w.add("next")
        w.drain()
        val lines = f.readLines()
        assertEquals((0 until 10).map { "l$it" }, lines.take(10))
        assertTrue(lines[10], lines[10].startsWith("(15 log lines were not written"))
        assertEquals("next", lines[11])
    }

    @Test fun flushGivesUpWhenTheWriterDoesNotRun() {
        val w = LogWriter(File(tmp.root, "n.log"), 1_000, capacity = 4)
        assertFalse(w.flush(20))
    }

    @Test fun theFileMovesAsideWhenItPassesTheLimitWhileRunning() {
        val f = File(tmp.root, "r.log")
        val w = LogWriter(f, 1_000)
        repeat(25) { w.add("x".repeat(99) + it) } // ~100 bytes each: over 1000 bytes after 10 lines
        w.drain()
        val old = File(tmp.root, "r.old.log")
        assertTrue(old.exists())
        assertTrue(f.length() <= 1_000)
        assertTrue(old.length() in 1_001..1_200)
        assertTrue(f.readLines().last().endsWith("24"))
    }

    @Test fun aBigFileFromBeforeMovesAsideAtTheFirstLine() {
        val f = File(tmp.root, "s.log")
        f.writeText("y".repeat(2_000))
        val w = LogWriter(f, 1_000)
        w.add("fresh")
        w.drain()
        assertEquals(listOf("fresh"), f.readLines())
        assertEquals(2_000L, File(tmp.root, "s.old.log").length())
    }

    @Test fun manyThreadsLoggingDoNotLoseLinesInTheRingOrFile() {
        val f = File(tmp.root, "m.log")
        AppLog.start(f)
        AppLog.clear()
        val go = CountDownLatch(1)
        val threads = (0 until 4).map { t ->
            Thread { go.await(); repeat(100) { AppLog.i("t$t-$it") } }.apply { start() }
        }
        go.countDown()
        threads.forEach { it.join(5_000) }
        assertTrue(AppLog.flush(5_000))
        val file = f.readLines().map { it.substringAfter("  ") }
        val ring = AppLog.text().lines().map { it.substringAfter("  ") }
        assertEquals(400, file.size)
        assertEquals(ring, file) // the file has the ring's order
        for (t in 0 until 4) assertEquals((0 until 100).map { "t$t-$it" }, file.filter { it.startsWith("t$t-") })
    }

    // --- Report folders ---

    @Test fun onlyTheNewestReportsAreKept() {
        val base = tmp.newFolder("reports")
        val names = (1..12).map { "202611%02d-120000".format(it) }
        names.shuffled().forEach { File(base, it).mkdirs(); File(base, "$it/tablet.txt").writeText("x") }
        File(base, "stray.txt").writeText("not a folder")
        assertEquals(2, AppLog.pruneReports(base, AppLog.KEEP_REPORTS))
        assertEquals(names.drop(2), base.listFiles()!!.filter { it.isDirectory }.map { it.name }.sorted())
        assertTrue(File(base, "stray.txt").exists())
        assertEquals(0, AppLog.pruneReports(base, AppLog.KEEP_REPORTS))
    }

    @Test fun theNewReportIsNeverPruned() {
        val base = tmp.newFolder("reports2")
        (1..10).forEach { File(base, "202611%02d-120000".format(it)).mkdirs() }
        val fresh = File(base, "19700101-000000").apply { mkdirs() } // a wrong clock: oldest by name
        AppLog.pruneReports(base, 10, keep = fresh)
        assertTrue(fresh.exists())
        assertEquals(10, base.listFiles()!!.size)
        assertFalse(File(base, "20261101-120000").exists())
    }

    @Test fun noReportsFolderIsFine() {
        assertEquals(0, AppLog.pruneReports(File(tmp.root, "missing"), 10))
    }
}
