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
        val handler = AppLog.crashHandler({ _, e -> handedOn = e })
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

    /** An exception whose stack can't be turned into text (as when the heap is full). */
    private class UnprintableError : RuntimeException("no room") {
        override fun printStackTrace(s: java.io.PrintWriter) = throw OutOfMemoryError("no room for the stack")
        override fun printStackTrace(s: java.io.PrintStream) = throw OutOfMemoryError("no room for the stack")
        override fun getStackTrace(): Array<StackTraceElement> = throw OutOfMemoryError("no room for the stack")
    }

    @Test fun aCrashWhoseStackCannotBeWrittenStillPutsTheLinesBeforeItInTheFile() {
        val f = File(tmp.root, "oom.log")
        AppLog.start(f)
        AppLog.clear()
        AppLog.i("before the crash")
        var flushes = 0
        var handedOn: Throwable? = null
        val handler = AppLog.crashHandler({ _, e -> handedOn = e }) { ms -> flushes++; AppLog.flush(ms) }
        val boom = UnprintableError()
        handler.uncaughtException(Thread("player"), boom)
        assertTrue(handedOn === boom)
        assertEquals("the handler waits for the file once", 1, flushes)
        val lines = f.readLines()
        assertTrue(lines.toString(), lines.size >= 2)
        assertTrue(lines.toString(), lines[0].endsWith("  before the crash"))
        assertTrue(lines.toString(), lines[1].endsWith("  CRASH on player: " + UnprintableError::class.java.name))
    }

    /** A wrapper with [n] frames of its own around [cause]. */
    private fun wrapper(n: Int, cause: Throwable) = RuntimeException("Unable to start activity", cause).apply {
        stackTrace = Array(n) { StackTraceElement("android.os.Looper", "loopOnce$it", "Looper.java", 100 + it) }
    }

    @Test fun aLongCrashKeepsTheCauseAtTheEnd() {
        val npe = NullPointerException("the real bug").apply {
            stackTrace = arrayOf(StackTraceElement("dk.pennico.tabcast.tv.Player", "start", "Player.kt", 42)) +
                Array(80) { StackTraceElement("kotlinx.coroutines.Dispatch", "run$it", "Dispatch.kt", it) }
        }
        val crash = wrapper(200, wrapper(150, npe))
        assertTrue(crash.stackTraceToString().length > 8_000)
        val text = AppLog.crashText(crash)
        assertTrue(text.length.toString(), text.length <= 4_000)
        assertTrue(text, text.startsWith("java.lang.RuntimeException: Unable to start activity"))
        assertTrue(text, text.contains("Caused by: java.lang.NullPointerException: the real bug\n" +
            "\tat dk.pennico.tabcast.tv.Player.start(Player.kt:42)"))

        // Through the handler into the file.
        val f = File(tmp.root, "long.log")
        AppLog.start(f)
        AppLog.clear()
        AppLog.crashHandler({ _, _ -> }).uncaughtException(Thread("main"), crash)
        assertTrue(f.readText(), f.readText().contains("Caused by: java.lang.NullPointerException: the real bug"))
    }

    /** About [len]-character frames, as player, browser and coroutine code has. */
    private fun longFrames(n: Int, len: Int = 120) = Array(n) {
        val cls = "androidx.media3.exoplayer.source.chunk." + "Long".repeat((len - 70) / 4) + "Loader"
        StackTraceElement(cls, "load$it", "Loader.java", 1000 + it)
    }

    @Test fun aLongCrashWithLongFramesKeepsTheRootCauseAndNoQuery() {
        val url = "https://cdn.example.com/v/seg12.ts?token=secret7" + "&sig=" + "s".repeat(300)
        val root = java.io.IOException("Response 403 for $url").apply { stackTrace = longFrames(40) }
        val middle = RuntimeException("dispatch failed", root).apply { stackTrace = longFrames(40) }
        val crash = IllegalStateException("playback failed", middle).apply { stackTrace = longFrames(40) }
        val text = AppLog.crashText(crash)
        assertTrue(text.length.toString(), text.length <= 4_010)
        assertTrue(text, text.contains("Caused by: java.io.IOException: Response 403 for https://cdn.example.com/v/seg12.ts?…"))
        assertTrue(text, text.startsWith("java.lang.IllegalStateException: playback failed"))
        val logged = AppLog.scrub(text)
        assertFalse(logged, logged.contains("secret7"))
        assertFalse(logged, logged.contains("token="))
        assertFalse(logged, logged.contains("sig="))
    }

    @Test fun aVeryDeepChainWithLongMessagesIsCutBetweenLines() {
        var t: Throwable = java.io.IOException("the root at https://cdn.example.com/r.m3u8?token=secret8" + "&x=1".repeat(120))
            .apply { stackTrace = longFrames(30) }
        repeat(40) { t = RuntimeException("wrap $it at https://cdn.example.com/w$it.m3u8?token=secret9" + "&y=2".repeat(110), t)
            .apply { stackTrace = longFrames(30) } }
        val text = AppLog.crashText(t)
        assertTrue(text.length.toString(), text.length <= 4_010)
        val lines = text.lines()
        // Every line is whole: a header, a frame, a "more"/"left out" note or the cut mark.
        for (l in lines) assertTrue(l, l.startsWith("java.") || l.startsWith("Caused by: ") || l.startsWith("\tat ") ||
            l.startsWith("\t... ") || l.startsWith("... ") || l == "…")
        assertTrue(text, lines.contains("…"))
        assertTrue(text, lines.any { it.startsWith("Caused by: java.io.IOException: the root at https://cdn.example.com/r.m3u8?…") })
        assertFalse(text, AppLog.scrub(text).contains("secret"))
    }

    @Test fun aShortCrashKeepsItsWholeStack() {
        val frame = StackTraceElement("dk.pennico.tabcast.tv.Player", "start", "Player.kt", 42)
        val e = IllegalStateException("short", NullPointerException("inner").apply { stackTrace = arrayOf(frame) })
            .apply { stackTrace = arrayOf(frame, frame) }
        assertEquals(e.stackTraceToString(), AppLog.crashText(e))
    }

    @Test fun aVeryDeepCauseChainStillEndsWithTheRootCause() {
        var t: Throwable = NullPointerException("the root")
        repeat(60) { t = wrapper(20, t) }
        val text = AppLog.crashText(t)
        assertTrue(text.length.toString(), text.length <= 4_010)
        assertTrue(text, text.startsWith("java.lang.RuntimeException: Unable to start activity"))
        assertTrue(text, text.contains("Caused by: java.lang.NullPointerException: the root"))
    }

    @Test fun withoutAnEarlierHandlerTheCrashIsPrintedToStderr() {
        val err = java.io.ByteArrayOutputStream()
        val saved = System.err
        System.setErr(java.io.PrintStream(err, true))
        try {
            AppLog.crashHandler(null) { true }.uncaughtException(Thread("worker"), IllegalStateException("lost thread"))
        } finally {
            System.setErr(saved)
        }
        val printed = err.toString()
        assertTrue(printed, printed.startsWith("Exception in thread \"worker\" java.lang.IllegalStateException: lost thread"))
        assertTrue(printed, printed.contains("at dk.pennico.tabcast.AppLogTest"))
    }

    @Test fun turningTheDetailedLogOffRewritesBothFilesWithoutFullAddresses() {
        val f = File(tmp.root, "p.log")
        val w = LogWriter(f, 1_000)
        repeat(12) { w.add("cast https://cdn.example.com/v$it.m3u8?token=secret$it&sig=x".padEnd(99, '.')) }
        w.drain()
        val old = File(tmp.root, "p.old.log")
        assertTrue(old.readText().contains("token=secret"))
        val before = old.readLines().size to f.readLines().size
        w.add("queued https://cdn.example.com/late.m3u8?token=secretLate")
        w.redactFiles()
        w.add("after")
        w.drain()
        val all = old.readText() + f.readText()
        assertFalse(all, all.contains("secret"))
        assertEquals(before.first, old.readLines().size)
        assertEquals(listOf("cast https://cdn.example.com/v0.m3u8?…"), old.readLines().take(1).map { it.trimEnd('.') })
        assertEquals("queued https://cdn.example.com/late.m3u8?…", f.readLines()[before.second])
        assertEquals("after", f.readLines().last())
        assertFalse(File(tmp.root, "p.log.tmp").exists())
    }

    @Test fun turningTheDetailedLogOffAlsoRewritesTheSavedReports() {
        val f = File(tmp.root, "t.log")
        val report = File(tmp.root, "reports/20261201-120000/tablet.txt").apply { parentFile!!.mkdirs() }
        report.writeText("what failed: it stopped\n--- log ---\ncast to https://cdn.example.com/v.m3u8?token=secret10")
        val tv = File(report.parentFile, "tv.txt").apply { writeText("film https://tv.example/f.mp4#t=secret11\n") }
        val w = LogWriter(f, 100_000)
        w.add("line")
        w.redactFiles()
        w.drain()
        assertEquals(listOf("what failed: it stopped", "--- log ---", "cast to https://cdn.example.com/v.m3u8?…"),
            report.readLines())
        assertEquals(listOf("film https://tv.example/f.mp4#…"), tv.readLines())
    }

    @Test fun filesFromBeforeTheSwitchAreRewrittenOnceAtTheFirstStart() {
        val f = File(tmp.root, "u.log").apply { writeText("cast to https://cdn.example.com/a.m3u8?token=secret12\n") }
        val old = File(tmp.root, "u.old.log").apply { writeText("cast to https://cdn.example.com/b.m3u8?token=secret13\n") }
        val report = File(tmp.root, "reports/20261101-120000/tablet.txt").apply { parentFile!!.mkdirs() }
        report.writeText("https://cdn.example.com/c.m3u8?token=secret14\n")
        val w = LogWriter(f, 100_000)
        w.redactOnce { false }
        w.add("fresh")
        w.drain()
        assertEquals(listOf("cast to https://cdn.example.com/a.m3u8?…", "fresh"), f.readLines())
        assertEquals(listOf("cast to https://cdn.example.com/b.m3u8?…"), old.readLines())
        assertEquals(listOf("https://cdn.example.com/c.m3u8?…"), report.readLines())
        assertTrue(w.marker.exists())

        // Once: a later start leaves lines written while the log was detailed alone.
        f.appendText("detailed https://cdn.example.com/d.m3u8?token=kept\n")
        val w2 = LogWriter(f, 100_000)
        w2.redactOnce { false }
        w2.drain()
        assertTrue(f.readText().contains("token=kept"))
    }

    @Test fun theFirstStartRewriteWaitsWhileTheLogIsDetailed() {
        val f = File(tmp.root, "v.log").apply { writeText("cast to https://cdn.example.com/a.m3u8?token=kept2\n") }
        val w = LogWriter(f, 100_000)
        w.redactOnce { true }
        w.drain()
        assertTrue(f.readText().contains("token=kept2"))
        assertFalse(w.marker.exists()) // the next start with the switch off does it
        val w2 = LogWriter(f, 100_000)
        w2.redactOnce { false }
        w2.drain()
        assertFalse(f.readText().contains("token="))
    }

    @Test fun appLogRewritesTheFilesOfAnOlderVersionAtItsStart() {
        val f = File(tmp.root, "w.log").apply { writeText("cast to https://cdn.example.com/a.m3u8?token=secret15\n") }
        AppLog.start(f)
        AppLog.i("started")
        assertTrue(AppLog.flush(5_000))
        val lines = f.readLines()
        assertEquals("cast to https://cdn.example.com/a.m3u8?…", lines[0])
        assertTrue(lines[1], lines[1].endsWith("  started"))
    }

    @Test fun turningTheDetailedLogOffReachesTheAppLogFile() {
        val f = File(tmp.root, "q.log")
        AppLog.start(f)
        AppLog.clear()
        AppLog.detailed = true
        AppLog.i("cast to https://cdn.example.com/v.m3u8?token=secret6")
        assertTrue(AppLog.flush(5_000))
        assertTrue(f.readText().contains("secret6"))
        AppLog.detailed = false
        AppLog.i("next")
        assertTrue(AppLog.flush(5_000))
        val lines = f.readLines()
        assertFalse(lines.toString(), lines.any { it.contains("secret") })
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].endsWith("  cast to https://cdn.example.com/v.m3u8?…"))
        assertTrue(lines[1], lines[1].endsWith("  next"))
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
