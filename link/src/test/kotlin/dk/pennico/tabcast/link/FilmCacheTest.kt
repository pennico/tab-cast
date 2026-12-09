// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 0.4.0: the tablet's FileServer and the TV's FilmCache over real HTTP on localhost. */
class FilmCacheTest {
    private val server = FileServer()
    private val dirs = ArrayList<File>()
    private val caches = ArrayList<FilmCache>()

    @After fun tearDown() {
        caches.forEach { it.close() }
        server.stop()
        dirs.forEach { it.deleteRecursively() }
    }

    private class Bytes(val data: ByteArray) : FileServer.Source {
        override val size get() = data.size.toLong()
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len.toLong(), data.size - pos).toInt()
            System.arraycopy(data, pos.toInt(), buf, off, n)
            return n
        }
    }

    private fun film(size: Int, seed: Long = 1) = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun serve(data: ByteArray, name: String = "Film (2026).mkv"): String {
        val port = server.start()
        val e = server.add(name, "video/x-matroska", Bytes(data))
        return server.url("127.0.0.1:$port", e)
    }

    private fun cache(url: String, size: Long, budget: Long = Long.MAX_VALUE / 4, chunk: Int = 256 shl 10,
                      keepBehind: Long = 512L shl 10, rate: Long = 0,
                      open: (String, Long) -> java.io.InputStream = FilmCache::httpFrom,
                      dir: File? = null, setup: (FilmCache) -> Unit = {}): FilmCache {
        val d = dir ?: Files.createTempDirectory("film").toFile().also { dirs += it }
        return FilmCache(d, url, size, { _ -> budget }, rate, {}, chunk, keepBehind, open).also { caches += it; setup(it); it.start() }
    }

    /** A cache folder that already holds [chunks] of [data] (as after an earlier start of the film). */
    private fun heldChunks(data: ByteArray, chunk: Int, chunks: List<Int>): File {
        val d = Files.createTempDirectory("film").toFile().also { dirs += it }
        for (i in chunks) {
            val from = i * chunk
            File(d, "c%06d".format(i)).writeBytes(data.copyOfRange(from, minOf(data.size, from + chunk)))
        }
        return d
    }

    /** Reads [len] bytes at [pos] through the cache (blocking, like the player). */
    private fun FilmCache.readFully(pos: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = read(pos + got, out, got, len - got)
            if (n < 0) break
            got += n
        }
        return out.copyOf(got)
    }

    private fun waitFor(ms: Long = 10_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out"); Thread.sleep(20) }
    }

    // ------------------------------------------------------------------------------------------------ FileServer

    @Test fun serverRangesAndSecrecy() {
        val data = film(100_000)
        val url = serve(data)
        fun get(u: String, range: String?): Pair<Int, ByteArray> {
            val c = URL(u).openConnection() as HttpURLConnection
            range?.let { c.setRequestProperty("Range", it) }
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0)
            if (code == 206) assertTrue(c.getHeaderField("Content-Range")!!.endsWith("/100000"))
            return code to body
        }
        assertEquals(200, get(url, null).first)
        assertArrayEquals(data, get(url, null).second)
        val (c1, b1) = get(url, "bytes=10-19")
        assertEquals(206, c1); assertArrayEquals(data.copyOfRange(10, 20), b1)
        assertArrayEquals(data.copyOfRange(99_000, 100_000), get(url, "bytes=99000-").second)
        assertArrayEquals(data.copyOfRange(99_990, 100_000), get(url, "bytes=-10").second)
        assertEquals(416, get(url, "bytes=200000-").first)
        // Only the random path is served.
        val port = server.port
        assertEquals(404, get("http://127.0.0.1:$port/", null).first)
        assertEquals(404, get("http://127.0.0.1:$port/f/" + "0".repeat(32) + "/x.mkv", null).first)
        assertTrue(url.contains("Film%20%282026%29.mkv"))
    }

    @Test fun rangeParsing() {
        assertEquals(0L to 9L, Http.parseRange("bytes=0-9", 100))
        assertEquals(90L to 99L, Http.parseRange("bytes=90-200", 100))
        assertEquals(50L to 99L, Http.parseRange("bytes=50-", 100))
        assertEquals(0L to 99L, Http.parseRange("bytes=-500", 100))
        assertEquals(Http.BAD_RANGE, Http.parseRange("bytes=100-", 100))
        assertNull(Http.parseRange("items=1-2", 100))
    }

    // ------------------------------------------------------------------------------------------------- FilmCache

    @Test fun wholeFilmEndsUpOnTheTv() {
        val data = film(3_000_000)
        val c = cache(serve(data), data.size.toLong())
        assertArrayEquals(data.copyOfRange(0, 1000), c.readFully(0, 1000))
        waitFor { c.stats().complete }
        val s = c.stats()
        assertEquals(data.size.toLong(), s.cached)
        assertArrayEquals(data, c.readFully(0, data.size))
        // Random reads anywhere.
        val r = Random(7)
        repeat(50) {
            val p = r.nextInt(data.size - 5000)
            assertArrayEquals(data.copyOfRange(p, p + 5000), c.readFully(p.toLong(), 5000))
        }
        assertEquals(-1, c.read(data.size.toLong(), ByteArray(10), 0, 10))
    }

    @Test fun restartedAppKeepsWhatItHad() {
        val data = film(1_500_000)
        val url = serve(data)
        val c = cache(url, data.size.toLong())
        waitFor { c.stats().complete }
        c.close()
        // Same folder, the tablet gone: everything still reads.
        val again = FilmCache(c.dir, url, data.size.toLong(), { _ -> Long.MAX_VALUE / 4 }, 0, {}, 256 shl 10, 512L shl 10,
            { _, _ -> throw IOException("tablet asleep") }).also { caches += it }
        assertTrue(again.stats().complete)
        assertArrayEquals(data, again.readFully(0, data.size))
    }

    @Test fun filmBiggerThanTheCacheRollsThrough() {
        val data = film(6_000_000)
        val budget = 2_000_000L
        val c = cache(serve(data), data.size.toLong(), budget = budget, chunk = 128 shl 10, keepBehind = 256L shl 10)
        val maxSeen = AtomicLong()
        val watch = Thread { while (!Thread.currentThread().isInterrupted) { maxSeen.accumulateAndGet(c.stats().cached, ::maxOf); try { Thread.sleep(5) } catch (_: InterruptedException) { break } } }
        watch.start()
        // The player reads the container's tail first (an index), then plays from the start to the end.
        assertArrayEquals(data.copyOfRange(data.size - 4000, data.size), c.readFully(data.size - 4000L, 4000))
        var pos = 0
        while (pos < data.size) {
            val n = minOf(64 * 1024, data.size - pos)
            assertArrayEquals("at $pos", data.copyOfRange(pos, pos + n), c.readFully(pos.toLong(), n))
            pos += n
        }
        watch.interrupt(); watch.join()
        assertTrue("cache stayed within its budget (max ${maxSeen.get()})", maxSeen.get() <= budget)
        assertFalse(c.stats().complete)
        // Short rewind: still here.
        assertArrayEquals(data.copyOfRange(data.size - 200_000, data.size - 100_000), c.readFully(data.size - 200_000L, 100_000))
    }

    @Test fun tabletAsleepThenBack() {
        val data = film(2_000_000)
        val url = serve(data)
        val down = AtomicBoolean(false)
        val opened = AtomicLong()
        val c = cache(url, data.size.toLong(), chunk = 128 shl 10, open = { u, from ->
            if (down.get()) throw IOException("no route to host")
            opened.incrementAndGet()
            val s = FilmCache.httpFrom(u, from)
            // The tablet falls asleep mid-stream once 700 kB are on the TV.
            object : java.io.InputStream() {
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (down.get()) throw IOException("connection reset")
                    return s.read(b, off, len)
                }
                override fun close() = s.close()
            }
        }, rate = 4_000_000)
        assertArrayEquals(data.copyOfRange(0, 100_000), c.readFully(0, 100_000))
        waitFor { c.stats().cached >= 700_000 }
        down.set(true)
        // The player goes on up to what the TV holds, then waits ("Waiting for the tablet")...
        val held = c.stats().aheadBytes
        assertTrue(held > 0)
        val result = AtomicLong(-1)
        val reader = Thread { result.set(c.readFully(0, data.size).size.toLong()) }
        reader.start()
        waitFor(15_000) { c.stats().waiting }
        assertTrue(c.stats().failures > 0)
        // ...and resumes by itself when the tablet answers again.
        down.set(false)
        reader.join(20_000)
        assertEquals(data.size.toLong(), result.get())
        assertFalse(c.stats().waiting)
        assertArrayEquals(data, c.readFully(0, data.size))
    }

    /** The cap, on the cache's own clock (it moves only when the cap pauses): 1 MB at 4 Mbit/s takes 2 s. */
    @Test fun rateCap() {
        val data = film(1_000_000)
        val clock = AtomicLong()
        val paused = AtomicLong()
        val c = cache(serve(data), data.size.toLong(), rate = 4_000_000, setup = { fc ->
            fc.nanoTime = { clock.get() }
            fc.sleepMs = { ms -> paused.addAndGet(ms); clock.addAndGet(ms * 1_000_000) }
        })
        waitFor { c.stats().complete }
        assertTrue("paused ${paused.get()} ms", paused.get() in 1980..2000)
        assertArrayEquals(data, c.readFully(0, data.size))
    }

    /** The cap keeps working however much one request has sent (a whole film goes through one). */
    @Test fun rateCapPastOnePointOneFiveGigabytes() {
        val rate = 20_000_000L // 400 ns a byte
        for (bytes in listOf(1_000_000_000L, 1_150_000_000L, 1_160_000_000L, 2_000_000_000L, 40_000_000_000L)) {
            val due = bytes * 400
            assertEquals("$bytes bytes, 1 s early", 1000L, FilmCache.capPauseMs(bytes, rate, due - 1_000_000_000L))
            assertEquals("$bytes bytes, on time", 0L, FilmCache.capPauseMs(bytes, rate, due))
        }
        assertEquals(0L, FilmCache.capPauseMs(2_000_000_000L, 0, 0))
        // Within 2 ms of the cap: no pause.
        assertEquals(0L, FilmCache.capPauseMs(1_000_000L, rate, 400_000_000L - 1_500_000))
    }

    @Test fun jumpAheadFetchesThereFirst() {
        val data = film(4_000_000)
        val chunk = 128 shl 10
        val opened = CopyOnWriteArrayList<Long>()
        val c = cache(serve(data), data.size.toLong(), chunk = chunk, rate = 8_000_000, // about 4 s for all of it
            open = { u, from -> opened += from; FilmCache.httpFrom(u, from) })
        assertArrayEquals(data.copyOfRange(0, 1000), c.readFully(0, 1000))
        // A seek to 75 %: a request starts there, and the cache holds far less than the 3 MB before it.
        assertArrayEquals(data.copyOfRange(3_000_000, 3_010_000), c.readFully(3_000_000, 10_000))
        assertTrue("requests from $opened", opened.any { it / chunk == 3_000_000L / chunk })
        val s = c.stats()
        assertTrue("downloaded ${s.downloaded}", s.downloaded < 2_000_000)
        assertFalse(s.complete)
    }

    @Test fun budgetMath() {
        val mb = 1L shl 20
        // A quarter of what the film may use stays free, at least 256 MB, at most 1 GB.
        assertEquals(3L shl 30, FilmCache.budgetFor(1L shl 30, 3L shl 30))
        assertEquals(3L shl 30, FilmCache.budgetFor(0, 4L shl 30))
        assertEquals((99L shl 30), FilmCache.budgetFor(0, 100L shl 30))
        assertEquals(1536 * mb, FilmCache.budgetFor(0, 2L shl 30))
        assertEquals(256 * mb, FilmCache.budgetFor(0, 512 * mb))
        assertEquals(644 * mb, FilmCache.budgetFor(0, 900 * mb))
        assertEquals(644 * mb, FilmCache.budgetFor(300 * mb, 600 * mb))
        assertEquals(0L, FilmCache.budgetFor(0, 100 * mb))
        assertEquals(256 * mb, FilmCache.marginFor(0))
        assertEquals(1L shl 30, FilmCache.marginFor(1L shl 40))
    }

    /** 900 MB free and nothing of the film here yet: it starts (the old fixed 1 GB margin left it no room at all). */
    @Test fun aTvWithLessThanAGigabyteFreeStarts() {
        val size = 8L shl 20
        val free = 900L shl 20
        val d = Files.createTempDirectory("film").toFile().also { dirs += it }
        val c = FilmCache(d, "http://tablet/", size, { cached -> FilmCache.budgetFor(cached, free) }, 0, {},
            open = { _, from -> java.io.ByteArrayInputStream(ByteArray((size - from).toInt())) }).also { caches += it; it.start() }
        val got = AtomicLong(-2)
        val reader = Thread { got.set(try { c.read(0, ByteArray(1000), 0, 1000).toLong() } catch (e: Exception) { -3 }) }
        reader.start()
        reader.join(5000)
        assertFalse("the player's first read is still blocked", reader.isAlive)
        assertEquals(1000L, got.get())
        assertFalse(FilmCache.lacksRoom(c.stats(), FilmCache.budgetFor(c.stats().cached, free)))
        waitFor { c.stats().complete }
        assertFalse(FilmCache.lacksRoom(c.stats(), 0))
    }

    /** No room at all: the cache says so (the TV tells the user) instead of a silent "loading". */
    @Test fun tooFullADiskIsReported() {
        val size = 8L shl 20
        val free = 100L shl 20
        val budget = FilmCache.budgetFor(0, free)
        assertEquals(0L, budget)
        val d = Files.createTempDirectory("film").toFile().also { dirs += it }
        val opened = AtomicLong()
        val c = FilmCache(d, "http://tablet/", size, { cached -> FilmCache.budgetFor(cached, free) }, 0, {},
            open = { _, from -> opened.incrementAndGet(); java.io.ByteArrayInputStream(ByteArray((size - from).toInt())) })
            .also { caches += it; it.start() }
        assertTrue(FilmCache.lacksRoom(c.stats(), budget))
        val reader = Thread { try { c.read(0, ByteArray(1000), 0, 1000) } catch (_: Exception) {} }
        reader.start()
        waitFor { c.stats().noRoom }
        val s = c.stats()
        assertTrue(s.full); assertTrue(s.loading); assertFalse(s.waiting)
        assertEquals(0L, opened.get())
        c.close(); reader.join(2000)
    }

    /** The budget is full of pinned chunks and the player waits for another one: no room, said once it waits. */
    @Test fun noRoomForTheReadPositionIsReported() {
        val data = film(40 * 1024)
        val chunk = 1024
        val held = listOf(0, 38, 39)
        val c = cache("http://tablet/", data.size.toLong(), budget = 3L * chunk, chunk = chunk, keepBehind = 0,
            open = { _, _ -> throw IOException("not needed") }, dir = heldChunks(data, chunk, held))
        // Reading what is here leaves room for nothing else, but isn't a problem.
        assertArrayEquals(data.copyOfRange(0, chunk), c.readFully(0, chunk))
        assertFalse(c.stats().noRoom)
        val reader = Thread { try { c.readFully(20L * chunk, 10) } catch (_: Exception) {} }
        reader.start()
        waitFor { c.stats().noRoom }
        assertTrue(FilmCache.lacksRoom(c.stats(), 3L * chunk))
        c.close(); reader.join(2000)
    }

    /** A budget smaller than what is kept behind for rewinds: the rewind bytes give way, the film plays on. */
    @Test fun aSmallBudgetGivesUpTheRewindBytes() {
        val data = film(3 shl 20)
        val chunk = 128 shl 10
        val c = cache(serve(data), data.size.toLong(), budget = 6L * chunk, chunk = chunk, keepBehind = 1L shl 20)
        val got = AtomicReference<ByteArray>()
        val reader = Thread { got.set(c.readFully(0, data.size)) }
        reader.start()
        reader.join(10_000)
        assertFalse("the player stalled at ${c.stats().head}", reader.isAlive)
        assertArrayEquals(data, got.get())
        c.close()
    }

    /**
     * A container's index that starts before the last chunk (Matroska Cues near the end of the file) stays on the TV
     * when the cache is full: preparing the film again doesn't need the tablet.
     */
    @Test fun theLastTwoChunksStay() {
        val chunk = 128 shl 10
        val chunks = 40
        val data = film((chunks - 1) * chunk + 1000)
        val url = serve(data)
        val opened = CopyOnWriteArrayList<Long>()
        // Here from before: the start, what follows it, and the index across the last two chunks. The budget is full.
        val held = listOf(0, 1, 2, 3, 4, 5, chunks - 2, chunks - 1)
        val c = cache(url, data.size.toLong(), budget = held.size.toLong() * chunk, chunk = chunk, keepBehind = 256L shl 10,
            open = { u, from -> opened += from; FilmCache.httpFrom(u, from) }, dir = heldChunks(data, chunk, held))
        // The player is at the start, the download wants chunk 6 next: nothing may go for it.
        waitFor { c.stats().full }
        val tail = data.size - 50_000
        assertArrayEquals(data.copyOfRange(tail, data.size), c.readFully(tail.toLong(), 50_000))
        assertTrue("requests from $opened", opened.none { it / chunk == (chunks - 2).toLong() })
        assertArrayEquals(data.copyOfRange(0, 6 * chunk), c.readFully(0, 6 * chunk))
    }
}
