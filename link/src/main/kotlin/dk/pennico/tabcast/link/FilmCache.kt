// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 0.4.0, Tab Cast TV: the rolling cache of a film the tablet serves (FileServer). The TV plays from here, so the
 * tablet can sleep as soon as the TV holds enough.
 *
 * The file is kept as fixed-size chunks (`dir/c000123`, each written from its start, so a chunk's length on disk is
 * how much of it is there; a restarted app picks them up again). A downloader thread fetches, with HTTP Range requests
 * and at most [rateBitsPerSec], in this order: the chunk the player reads (it waits for it); the first and last chunk
 * (container headers and index); then forward from the play position to the end; then, if there is room, what lies
 * before it, so a film that fits ends up entirely on the TV. The first chunk and the last two (an index often starts
 * before the last chunk) are never evicted.
 *
 * It stays within [budget] (what it holds + the TV's free space - a safety margin, computed by the caller): to fetch something
 * ahead it first evicts what is furthest behind the read position (keeping [keepBehind] bytes behind it for short
 * rewinds), then what is furthest ahead of the chunk it needs, and, only for the chunk the player waits for, the bytes
 * kept behind. It never evicts to fill in behind. When even the chunk the player waits for doesn't fit,
 * [Stats.noRoom] says so.
 *
 * When the tablet doesn't answer (asleep, out of range) it retries with backoff (1 s … 15 s) forever; the player only
 * waits once it reaches the end of what is here ([Stats.waiting]) and goes on by itself when the bytes come.
 *
 * [read] blocks until the bytes at that position are here (or the thread is interrupted / the cache closed): it is
 * the player's data source.
 */
class FilmCache(
    val dir: File,
    /** Where the tablet serves the film; replaced when the tablet serves it again after a restart (same film, new path). */
    @Volatile var url: String,
    val size: Long,
    /** Bytes the film may use, given what it holds now (the caller adds the disk's free space minus a margin). */
    private val budget: (Long) -> Long,
    @Volatile var rateBitsPerSec: Long = 20_000_000,
    private val log: (String) -> Unit = {},
    val chunkSize: Int = 4 shl 20,
    private val keepBehind: Long = 96L shl 20,
    private val open: (String, Long) -> InputStream = ::httpFrom,
) {
    val chunks: Int = ((size + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
    private val filled = LongArray(chunks)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var closed = false
    @Volatile private var cached = 0L
    @Volatile private var head = 0L
    @Volatile private var waitingSince = 0L
    @Volatile private var failures = 0
    @Volatile private var lastError: String? = null
    @Volatile private var downloaded = 0L
    @Volatile private var budgetFull = false
    /** The chunk at the read position doesn't fit in the budget even after evicting all that may go. */
    @Volatile private var starved = false
    /** Counts the read position's moves to another chunk (a seek, or playback going on), so the downloader notices. */
    @Volatile private var headMoves = 0
    private var thread: Thread? = null
    private var readerFile: Pair<Int, RandomAccessFile>? = null
    private val readerLock = Any()

    /** The clock and the pause of the download cap (tests replace them to check the cap without waiting). */
    internal var nanoTime: () -> Long = System::nanoTime
    internal var sleepMs: (Long) -> Unit = { Thread.sleep(it) }

    init {
        dir.mkdirs()
        for (i in 0 until chunks) {
            val f = file(i)
            if (f.exists()) {
                val len = f.length()
                if (len > chunkLen(i)) f.delete() else filled[i] = len
            }
        }
        cached = filled.sum()
    }

    /** What the TV holds and how the download goes (polled once a second for STATUS). */
    data class Stats(
        val size: Long,
        val cached: Long,
        val complete: Boolean,
        /** Bytes from the read position on that are here without a gap. */
        val aheadBytes: Long,
        val head: Long,
        /** The player waits for bytes and the tablet doesn't answer. */
        val waiting: Boolean,
        /** The player waits for bytes (the download is on its way). */
        val loading: Boolean,
        val failures: Int,
        val lastError: String?,
        val downloaded: Long,
        /** Nothing more can be fetched ahead until the play position moves on (the cache is full). */
        val full: Boolean,
        /** The player waits for bytes the budget has no room for (the TV's disk is too full): see [lacksRoom]. */
        val noRoom: Boolean = false,
    )

    fun stats(): Stats = lock.withLock {
        val now = System.currentTimeMillis()
        val waitingNow = waitingSince > 0 && now - waitingSince > 1500
        Stats(size, cached, isComplete(), aheadFrom(head), head, waitingNow && failures > 0, waitingNow, failures, lastError,
            downloaded, budgetFull, starved && waitingNow)
    }

    private fun isComplete() = (0 until chunks).all { filled[it] == chunkLen(it) }

    private fun aheadFrom(pos: Long): Long {
        if (pos >= size) return 0
        var i = (pos / chunkSize).toInt()
        var have = filled[i] - (pos - i.toLong() * chunkSize)
        if (have <= 0) return 0
        while (filled[i] == chunkLen(i) && i + 1 < chunks) {
            i++
            have += filled[i]
            if (filled[i] < chunkLen(i)) break
        }
        return have
    }

    fun start() {
        if (thread != null) return
        thread = Thread({ downloadLoop() }, "film-cache").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1; start() }
    }

    fun close() {
        closed = true
        lock.withLock { changed.signalAll() }
        thread?.interrupt()
        synchronized(readerLock) { readerFile?.second?.let { runCatching { it.close() } }; readerFile = null }
    }

    /** Closes and removes everything on disk for this film. */
    fun delete() {
        close()
        thread?.join(2000)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    // ------------------------------------------------------------------------------------------------- reading

    /**
     * Up to [len] bytes at [pos] (fewer when a chunk ends or only part of it is here); -1 at the end of the file.
     * Blocks until something is there.
     */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
        if (pos >= size) return -1
        if (len == 0) return 0
        val i = (pos / chunkSize).toInt()
        val inChunk = pos - i.toLong() * chunkSize
        val avail: Int
        lock.withLock {
            moveHead(pos)
            while (filled[i] <= inChunk) {
                if (closed) throw IOException("film cache closed")
                if (waitingSince == 0L) { waitingSince = System.currentTimeMillis(); changed.signalAll() }
                try { changed.await(500, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("interrupted while waiting for the film")
                }
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("interrupted while waiting for the film")
            }
            waitingSince = 0
            avail = minOf(len.toLong(), filled[i] - inChunk).toInt()
        }
        synchronized(readerLock) {
            val raf = readerFile?.takeIf { it.first == i }?.second ?: run {
                readerFile?.second?.let { runCatching { it.close() } }
                RandomAccessFile(file(i), "r").also { readerFile = i to it }
            }
            raf.seek(inChunk)
            val n = raf.read(buf, off, avail)
            if (n <= 0) throw IOException("chunk $i shorter than expected")
            return n
        }
    }

    private fun moveHead(pos: Long) {
        val before = (head / chunkSize).toInt()
        head = pos
        if ((pos / chunkSize).toInt() != before) { headMoves++; changed.signalAll() }
    }

    // ---------------------------------------------------------------------------------------------- downloading

    private fun file(i: Int) = File(dir, "c%06d".format(i))
    private fun chunkLen(i: Int): Long = minOf(chunkSize.toLong(), size - i.toLong() * chunkSize)
    private fun headChunk() = (head / chunkSize).toInt().coerceIn(0, chunks - 1)

    /**
     * The chunk to fetch next, after making room for it; -1 when there is nothing to do or no room. Called with the
     * lock held.
     */
    private fun planNext(): Int {
        val h = headChunk()
        val b = budget(cached)
        fun need(c: Int) = chunkLen(c) - filled[c]
        fun fits(c: Int) = cached + need(c) <= b
        budgetFull = false
        starved = false
        // The read position's chunk, then the container's head and tail, then forward from the read position.
        val ahead = sequence {
            yield(h)
            yield(0)
            yield(chunks - 1)
            for (c in h + 1 until chunks) yield(c)
        }.firstOrNull { filled[it] < chunkLen(it) }
        if (ahead != null) {
            if (fits(ahead) || evictFor(ahead, need(ahead), b)) return ahead
            budgetFull = true
            starved = ahead == h
            return -1
        }
        // Everything from the read position to the end is here: fill in behind while there is room (no eviction).
        for (c in 0 until h) if (filled[c] < chunkLen(c)) return if (fits(c)) c else { budgetFull = true; -1 }
        return -1
    }

    /**
     * Frees room for [need] bytes of chunk [target]: furthest behind first (beyond what is kept for rewinds), then
     * furthest ahead of [target], and only when the player waits for [target] (a small budget) what is kept behind,
     * furthest first. The first chunk and the last two (container headers and index) stay, as do the read position's
     * and [target].
     */
    private fun evictFor(target: Int, need: Long, budget: Long): Boolean {
        val h = headChunk()
        val keep = (keepBehind / chunkSize).toInt()
        val pinned = setOf(0, chunks - 2, chunks - 1, h, target)
        while (cached + need > budget) {
            val behind = (0 until (h - keep).coerceAtLeast(0)).firstOrNull { filled[it] > 0 && it !in pinned }
            val victim = behind ?: (chunks - 1 downTo target + 1).firstOrNull { filled[it] > 0 && it !in pinned }
                ?: (0 until h).takeIf { target == h }?.firstOrNull { filled[it] > 0 && it !in pinned } ?: return false
            evict(victim)
        }
        return true
    }

    private fun evict(i: Int) {
        synchronized(readerLock) {
            if (readerFile?.first == i) { readerFile?.second?.let { runCatching { it.close() } }; readerFile = null }
        }
        file(i).delete()
        cached -= filled[i]
        filled[i] = 0
    }

    private fun downloadLoop() {
        var backoff = 1000L
        while (!closed) {
            val target = lock.withLock { planNext() }
            if (target < 0) {
                lock.withLock { if (!closed) try { changed.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {} }
                continue
            }
            try {
                fetchFrom(target)
                if (failures > 0) log("film: the tablet answers again after $failures failed tries")
                failures = 0
                lastError = null
                backoff = 1000
            } catch (e: Exception) {
                if (closed) break
                failures++
                lastError = e.message ?: e.javaClass.simpleName
                if (failures == 1 || failures % 20 == 0) log("film: can't fetch from the tablet ($lastError); try $failures, next in ${backoff / 1000} s")
                lock.withLock { if (!closed) try { changed.await(backoff, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {} }
                backoff = (backoff * 2).coerceAtMost(15_000)
            }
        }
    }

    /**
     * One HTTP request from where chunk [first] is missing bytes on: writes it, and goes on into the following chunks
     * while they are still what [planNext] wants next. Returns when the plan changes (the player jumped elsewhere, the
     * cache is full) or the file ends. The plan is looked at after the read position moves to another chunk, at least
     * every [PLAN_CHECK_MS] and every megabyte, so a seek is served after the cap's current pause at any download limit.
     */
    private fun fetchFrom(first: Int) {
        var cur = first
        val start = cur.toLong() * chunkSize + filled[cur]
        val input = open(url, start)
        var raf = RandomAccessFile(file(cur), "rw").apply { seek(filled[cur]) }
        val buf = ByteArray(64 shl 10)
        // The cap's average runs from the request's start, at the rate it started with; a new rate (the tablet sent the
        // film again with another download limit) starts it over, so an old backlog never becomes one long pause.
        var rate = rateBitsPerSec
        var t0 = nanoTime()
        var sent = 0L
        var sinceCheck = 0L
        var seenMoves = headMoves
        var checkedAt = t0
        try {
            while (!closed) {
                val room = chunkLen(cur) - filled[cur]
                val n = input.read(buf, 0, minOf(buf.size.toLong(), room).toInt())
                if (n < 0) throw IOException("the tablet's stream ended early")
                raf.write(buf, 0, n)
                lock.withLock { filled[cur] += n; cached += n; changed.signalAll() }
                downloaded += n
                if (rateBitsPerSec != rate) { rate = rateBitsPerSec; t0 = nanoTime(); sent = 0 }
                sent += n
                sinceCheck += n
                if (!throttle(t0, sent, rate, cur)) return
                val moves = headMoves
                val now = nanoTime()
                if (moves != seenMoves || now - checkedAt >= PLAN_CHECK_MS * 1_000_000) {
                    seenMoves = moves
                    checkedAt = now
                    sinceCheck = 0
                    if (!stillWanted(cur)) return
                }
                if (filled[cur] == chunkLen(cur)) {
                    raf.close()
                    val next = cur + 1
                    val go = lock.withLock { next < chunks && filled[next] == 0L && planNext() == next }
                    if (!go) return
                    cur = next
                    raf = RandomAccessFile(file(cur), "rw")
                    sinceCheck = 0
                } else if (sinceCheck >= 1 shl 20) {
                    sinceCheck = 0
                    if (lock.withLock { planNext() } != cur) return
                }
            }
        } finally {
            runCatching { raf.close() }
            runCatching { input.close() }
        }
    }

    /**
     * Keeps the average since [t0] at or under [rate] (a home router hung under full load), pausing at most
     * [MAX_PAUSE_MS] at a time. Between pauses it looks whether the player now wants other bytes (a seek, the chunk it
     * waits for) or the rate changed: false when the plan moved away from this request (the caller ends it).
     */
    private fun throttle(t0: Long, bytes: Long, rate: Long, cur: Int): Boolean {
        var ms = capPauseMs(bytes, rate, nanoTime() - t0)
        while (ms > 0 && !closed) {
            sleepMs(minOf(ms, MAX_PAUSE_MS))
            if (rateBitsPerSec != rate) return true
            ms = capPauseMs(bytes, rate, nanoTime() - t0)
            if (ms > 0 && !stillWanted(cur)) return false
        }
        return true
    }

    /** This request's next bytes are still what [planNext] wants: the rest of chunk [cur], or the next one. */
    private fun stillWanted(cur: Int): Boolean = lock.withLock {
        planNext() == if (filled[cur] < chunkLen(cur)) cur else cur + 1
    }

    companion object {
        /** A Range request from [from] on; checks the server really starts there. */
        fun httpFrom(url: String, from: Long): InputStream {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 15_000
            c.setRequestProperty("Range", "bytes=$from-")
            c.setRequestProperty("Accept-Encoding", "identity")
            val code = c.responseCode
            val ok = code == 206 && c.getHeaderField("Content-Range")?.startsWith("bytes $from-") == true || code == 200 && from == 0L
            if (!ok) { c.disconnect(); throw IOException("HTTP $code for bytes $from-") }
            return c.inputStream
        }

        /**
         * How long the download cap pauses after [bytes] went out in one request over [elapsedNs], at [rate] bits per
         * second (0: no cap). In floating point: whole films go through one request, and bytes * 8e9 passes Long's
         * range after about 1.15 GB.
         */
        internal fun capPauseMs(bytes: Long, rate: Long, elapsedNs: Long): Long {
            if (rate <= 0) return 0
            val dueNs = bytes.toDouble() * 8e9 / rate
            val aheadNs = dueNs - elapsedNs
            return if (aheadNs > 2e6) (aheadNs / 1e6).toLong() else 0
        }

        /**
         * What is kept free on the TV's disk: a quarter of what the film may use (what it holds + the free space), at
         * least 256 MB, so other apps and Android's own updates keep room on a big disk too.
         */
        fun marginFor(total: Long): Long = maxOf(256L shl 20, total / 4)

        /**
         * What [FilmCache] may use on a disk with [usable] bytes free while it already holds [cached]: keep [margin]
         * free.
         */
        fun budgetFor(cached: Long, usable: Long, margin: Long = marginFor(cached + usable)): Long =
            (cached + usable - margin).coerceAtLeast(0)

        /** The longest one pause of the download cap; the downloader looks at its plan between pauses. */
        internal const val MAX_PAUSE_MS = 1000L

        /** The longest the downloader goes without looking at its plan while it fetches (also at a low download limit). */
        internal const val PLAN_CHECK_MS = 500L

        /** Below this a film doesn't start well: the TV says its disk is too full. */
        const val MIN_BUDGET: Long = 64L shl 20

        /**
         * The TV's disk is too full for the film: its [budget] is under [MIN_BUDGET] (and under the whole film), or the
         * player waits for bytes there is no room for ([Stats.noRoom]). Never once the whole film is here.
         */
        fun lacksRoom(stats: Stats, budget: Long): Boolean =
            !stats.complete && (stats.noRoom || budget < minOf(MIN_BUDGET, stats.size))
    }
}
