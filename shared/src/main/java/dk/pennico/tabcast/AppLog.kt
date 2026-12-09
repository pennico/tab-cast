// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast

import android.content.Context
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * App log: logcat (tag TabCast, Tab Cast TV: TabCastTV), an in-memory ring for Settings > Log, and a file the Mac can
 * pull without root:
 *   adb pull /sdcard/Android/data/dk.pennico.tabcast/files/tabcast.log
 *   adb pull /sdcard/Android/data/dk.pennico.tabcast.tv/files/tabcast-tv.log
 *
 * Logging never waits for the disk: lines go to logcat and the ring at once, and one background thread appends them
 * to the file (a full queue drops lines and the file says how many). The file moves to `<name>.old.log` when it
 * passes 2 MB. Web addresses keep their scheme, host and path but lose their query and fragment (they can hold
 * sign-in tokens) unless [detailed] is on. A crash is logged, and the lines before it are written to the file,
 * before the app closes.
 */
object AppLog {
    private var TAG = "TabCast"
    private const val MAX = 600
    private const val MAX_FILE = 2_000_000L
    /** Report folders kept in `files/reports/` (the oldest go first). */
    const val KEEP_REPORTS = 10
    private val ring = ArrayDeque<String>()
    private var writer: LogWriter? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    /**
     * Keep full web addresses (query strings and fragments) in the log. Off by default; the apps persist it. Turning
     * it off also removes them from the lines already in the ring.
     */
    @Volatile var detailed = false
        set(v) {
            field = v
            if (!v) synchronized(this) {
                val lines = ring.map { redact(it) }
                ring.clear(); ring.addAll(lines)
            }
        }

    fun init(ctx: Context, name: String = "tabcast", tag: String = "TabCast") {
        TAG = tag
        start(File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "$name.log"))
        installCrashHandler()
    }

    private var crashHandlerInstalled = false

    /**
     * Logs an uncaught exception (`CRASH on <thread>: <stack>`) and waits briefly for the file to have it and the lines
     * before it, then hands the exception on to the handler that was there before (which closes the app).
     */
    @Synchronized
    internal fun installCrashHandler() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        Thread.setDefaultUncaughtExceptionHandler(crashHandler(Thread.getDefaultUncaughtExceptionHandler()))
    }

    internal fun crashHandler(prev: Thread.UncaughtExceptionHandler?) = Thread.UncaughtExceptionHandler { t, e ->
        try {
            i("CRASH on ${t.name}: " + e.stackTraceToString().take(4000))
            flush(500)
        } catch (_: Throwable) {}
        prev?.uncaughtException(t, e)
    }

    /** Logs to [file] from now on (also tests). */
    internal fun start(file: File, maxBytes: Long = MAX_FILE) {
        val w = LogWriter(file, maxBytes)
        synchronized(this) { writer?.stop(); writer = w }
        w.start()
    }

    @Synchronized
    fun i(msg: String) {
        val m = scrub(msg)
        Log.i(TAG, m)
        val line = fmt.format(Date()) + "  " + m
        ring.addLast(line)
        while (ring.size > MAX) ring.removeFirst()
        writer?.add(line)
    }

    fun e(msg: String, t: Throwable? = null) {
        // Logcat would print the throwable's message and causes as they are, full web addresses included.
        if (t == null || detailed) Log.e(TAG, scrub(msg), t)
        else Log.e(TAG, redact(msg + "\n" + t.stackTraceToString()))
        i("ERROR " + msg + (t?.let { ": ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    @Synchronized
    fun text(): String = ring.joinToString("\n")

    @Synchronized
    fun clear() { ring.clear(); writer?.clear() }

    /** Waits until the lines logged so far are in the file (at most [timeoutMs]); false when it took longer. */
    fun flush(timeoutMs: Long = 2000): Boolean = writer?.flush(timeoutMs) ?: true

    fun path(): String = writer?.file?.absolutePath ?: "-"

    /** [text] as the log would keep it: query strings and fragments of web addresses removed unless [detailed]. */
    fun scrub(text: String): String = if (detailed) text else redact(text)

    private val URL = Regex("""(?i)\bhttps?://[^\s"'<>`]+""")

    /**
     * Every http(s) address in [text] without its query string and fragment: `https://host/path?a=1#x` becomes
     * `https://host/path?…` (a fragment alone: `#…`). Other text, data: URLs included, stays as it is.
     */
    fun redact(text: String): String {
        if (text.indexOf("://") < 0) return text
        return URL.replace(text) { m ->
            val u = m.value
            val q = u.indexOf('?')
            val h = u.indexOf('#')
            when {
                q >= 0 && (h < 0 || q < h) -> u.substring(0, q) + "?…"
                h >= 0 -> u.substring(0, h) + "#…"
                else -> u
            }
        }
    }

    /**
     * A new folder for a "This didn't work" report, `files/reports/<time>/`, and only the newest [KEEP_REPORTS]
     * report folders kept.
     */
    fun newReportDir(ctx: Context): File {
        val base = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "reports")
        val dir = File(base, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()))
        dir.mkdirs()
        pruneReports(base, KEEP_REPORTS, keep = dir)
        return dir
    }

    /**
     * Deletes the oldest report folders in [base] (their names are their times, so name order is time order) until
     * [max] are left; [keep] is never deleted. Returns how many it deleted.
     */
    fun pruneReports(base: File, max: Int, keep: File? = null): Int {
        val dirs = base.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return 0
        var extra = dirs.size - max
        var n = 0
        for (d in dirs) {
            if (extra <= 0) break
            if (d == keep) continue
            if (d.deleteRecursively()) n++
            extra--
        }
        return n
    }
}

/**
 * Appends log lines to [file] on one daemon thread, in the order [add] got them. The queue holds [capacity] items;
 * more are dropped and counted ([dropped]), and the next written line says how many were lost. Past [maxBytes] the
 * file moves to `<name>.old.log` (replacing the older one) and a new file starts.
 */
internal class LogWriter(val file: File, private val maxBytes: Long, capacity: Int = 4096) {
    private companion object { const val FLUSH_EVERY = 64 }
    private val queue = LinkedBlockingQueue<Any>(capacity)
    // Where lines were lost: after the [gapAt]th queued line, [gapCount] lines (guarded by this).
    private var queued = 0L
    private var gapAt = 0L
    private var gapCount = 0L
    private var written = 0L // the writer thread's
    /** Lines dropped because the queue was full, since the start. */
    val dropped = AtomicLong()
    private var out: OutputStream? = null
    private var size = 0L
    private var sinceFlush = 0 // the writer thread's

    private object Clear
    private object Stop
    private class Flush { val done = CountDownLatch(1) }

    @Synchronized
    fun add(line: String) {
        if (queue.offer(line)) { queued++; return }
        dropped.incrementAndGet()
        if (gapCount == 0L) gapAt = queued
        gapCount++
    }

    fun clear() { if (!queue.offer(Clear)) queue.offer(Clear, 1, TimeUnit.SECONDS) }

    fun flush(timeoutMs: Long): Boolean {
        val f = Flush()
        val start = System.nanoTime()
        if (!queue.offer(f, timeoutMs, TimeUnit.MILLISECONDS)) return false
        val left = timeoutMs - (System.nanoTime() - start) / 1_000_000
        return f.done.await(left.coerceAtLeast(0), TimeUnit.MILLISECONDS)
    }

    fun start() {
        Thread({ loop() }, "AppLog writer").apply { isDaemon = true; start() }
    }

    /** Ends the thread after the lines queued so far. */
    fun stop() { queue.offer(Stop, 1, TimeUnit.SECONDS) }

    /** Runs the writer on the calling thread until the queue is empty (tests). */
    fun drain() { while (runOne()) Unit }

    /** Handles one queued item on the calling thread, as the writer thread would; false when there was none (tests). */
    fun runOne(): Boolean {
        val item = queue.poll() ?: return false
        if (item === Stop) return false
        step(item)
        return true
    }

    private fun loop() {
        while (true) {
            val item = try { queue.take() } catch (_: InterruptedException) { break }
            if (item === Stop) break
            step(item)
        }
        close(flushOnly = false)
    }

    /** Handles [item]; the file gets the buffered lines when the queue is empty, and every [FLUSH_EVERY] lines while it isn't. */
    private fun step(item: Any) {
        handle(item)
        if (++sinceFlush >= FLUSH_EVERY || queue.isEmpty()) { close(flushOnly = true); sinceFlush = 0 }
    }

    private fun handle(item: Any) {
        when (item) {
            is String -> { noteGap(); write(item + "\n"); written++ }
            Clear -> {
                close(flushOnly = false)
                try { file.writeText("") } catch (_: Exception) {}
                oldFile().delete()
                size = 0
            }
            is Flush -> { noteGap(); close(flushOnly = true); item.done.countDown() }
        }
    }

    /** Says in the file how many lines were lost, at the place they were lost. */
    private fun noteGap() {
        val n = synchronized(this) {
            if (gapCount == 0L || written < gapAt) return
            gapCount.also { gapCount = 0 }
        }
        write("($n log lines were not written: the log fell behind)\n")
    }

    private fun write(s: String) {
        try {
            val o = out ?: open()
            val b = s.toByteArray(Charsets.UTF_8)
            o.write(b)
            size += b.size
            if (size > maxBytes) rotate()
        } catch (_: Exception) { close(flushOnly = false) }
    }

    private fun open(): OutputStream {
        if (file.length() > maxBytes) rotate()
        size = file.length()
        return java.io.FileOutputStream(file, true).buffered(16_384).also { out = it }
    }

    private fun rotate() {
        close(flushOnly = false)
        file.renameTo(oldFile())
        size = 0
    }

    private fun oldFile() = File(file.parentFile, file.name.removeSuffix(".log") + ".old.log")

    private fun close(flushOnly: Boolean) {
        val o = out ?: return
        try { if (flushOnly) o.flush() else o.close() } catch (_: Exception) {}
        if (!flushOnly) out = null
    }
}
