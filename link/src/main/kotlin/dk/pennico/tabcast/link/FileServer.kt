// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 0.4.0 "Cast a file": the tablet serves a local file to Tab Cast TV as it is (no transcoding), over plain HTTP with
 * Range requests, so the TV can copy it into its rolling cache from any position and resume after a gap.
 *
 * Only paths with a live random id are served (`/f/<32 hex>/<name>`); nothing else on the tablet is reachable, so it
 * is not an open file server on the Wi-Fi. GET and HEAD; `Range: bytes=a-b`, `a-`, `-n`. Pure JVM (tested on the
 * server together with [FilmCache]).
 *
 * Limits: a request head of at most [Http.MAX_HEADERS] headers and [Http.MAX_HEAD] bytes that must arrive within
 * [headDeadlineMs] once it started; a connection without a (next) request ends after [idleWaitMs]; a connection whose
 * answer doesn't move for [writeStallMs] (the other side stopped reading) is closed. Devices that never asked for a
 * served file share [MAX_CONNECTIONS] connections, at most [MAX_PER_ADDRESS] each (more get 503 at once). A device that
 * asked for a file being served (it knew its random path: the TV it was cast to) is not held back by them.
 */
class FileServer(private val log: (String) -> Unit = {}) {
    /** What one cast serves: positional reads, safe from several threads at once (FileChannel.read(buf, pos)). */
    interface Source {
        val size: Long
        /** Reads up to [len] bytes at [pos] into [buf]; returns the number read, -1 at the end. */
        fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
        fun close() {}
    }

    class Entry(val id: String, val name: String, val mime: String, val source: Source) {
        val path: String get() = "/f/$id/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val bytesServed = AtomicLong()
        @Volatile var lastRequestAt = 0L
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val pool = ThreadPoolExecutor(0, MAX_THREADS, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "file-server").apply { isDaemon = true }
    }
    private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "file-server-deadline").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    /** The whole request head must arrive within this time once its first byte came. */
    internal var headDeadlineMs: Long = 10_000
    /** How long a connection may wait for its (next) request. */
    internal var idleWaitMs: Int = IDLE_WAIT_MS
    /** How long one write of an answer may stay stuck before the connection is closed. */
    internal var writeStallMs: Long = WRITE_STALL_MS
    /** Open connections per device, and how many of all come from devices not in [known]. */
    private val perAddress = ConcurrentHashMap<InetAddress, Int>()
    private val strangers = java.util.concurrent.atomic.AtomicInteger()
    /** Devices that asked for a file being served. */
    private val known: MutableSet<InetAddress> = ConcurrentHashMap.newKeySet()
    /** Connections open now. */
    internal val openConnections: Int get() = perAddress.values.sum()
    @Volatile private var server: ServerSocket? = null
    val bytesServed = AtomicLong()
    val port: Int get() = server?.localPort ?: -1
    val running: Boolean get() = server?.isClosed == false

    @Synchronized
    fun start(preferredPort: Int = 0): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val ss = try { ServerSocket(preferredPort) } catch (e: IOException) { ServerSocket(0) }
        server = ss
        Thread({ acceptLoop(ss) }, "file-server-accept").apply { isDaemon = true }.start()
        log("file server listening on ${ss.localPort}")
        return ss.localPort
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: IOException) {}
        server = null
        entries.values.forEach { runCatching { it.source.close() } }
        entries.clear()
        known.clear()
    }

    fun add(name: String, mime: String, source: Source): Entry {
        val e = Entry(randomId(), name.replace('/', '_'), mime, source)
        entries[e.id] = e
        return e
    }

    fun remove(e: Entry) {
        entries.remove(e.id)?.let { runCatching { it.source.close() } }
    }

    val count: Int get() = entries.size

    /** `http://<hostPort><path>`, [hostPort] = the tablet's Wi-Fi address and [port]. */
    fun url(hostPort: String, e: Entry) = "http://$hostPort${e.path}"

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = ss.acceptNext(log = { log("file server: $it") }) ?: break
            val from = s.inetAddress
            var stranger = false
            try {
                val mine = perAddress.merge(from, 1, Int::plus)!!
                stranger = from !in known
                val all = if (stranger) strangers.incrementAndGet() else 0
                if (stranger && (mine > MAX_PER_ADDRESS || all > MAX_CONNECTIONS)) throw Busy()
                val counted = stranger
                pool.execute { try { handle(s) } finally { release(from, counted) } }
            } catch (e: Throwable) {
                // This device has its share, all threads are busy, or none can be started: refuse this one, keep listening.
                release(from, stranger)
                try { s.soTimeout = 1000; s.getOutputStream().write(BUSY) } catch (_: Exception) {}
                try { s.close() } catch (_: Exception) {}
            }
        }
    }

    private class Busy : Exception()

    private fun release(from: InetAddress, stranger: Boolean) {
        perAddress.compute(from) { _, n -> if (n == null || n <= 1) null else n - 1 }
        if (stranger) strangers.decrementAndGet()
    }

    /** Runs [block] (a write) with the connection closed if it doesn't finish within [writeStallMs]. */
    private fun <T> guarded(sock: Socket, block: () -> T): T {
        val timer = watchdog.schedule({ try { sock.close() } catch (_: IOException) {} }, writeStallMs, TimeUnit.MILLISECONDS)
        try { return block() } finally { timer.cancel(false) }
    }

    /** What [serve] writes to: each write of the socket's stream has its own [writeStallMs]. */
    private inner class GuardedOutput(private val sock: Socket, private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) { guarded(sock) { out.write(b) } }
        override fun write(b: ByteArray, off: Int, len: Int) { guarded(sock) { out.write(b, off, len) } }
        override fun flush() { guarded(sock) { out.flush() } }
    }

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val out = BufferedOutputStream(GuardedOutput(sock, sock.getOutputStream()), 64 shl 10)
            while (true) {
                // Wait a short time for the next request, then give its head a deadline of its own.
                sock.soTimeout = idleWaitMs
                input.mark(1)
                if (input.read() < 0) break
                input.reset()
                sock.soTimeout = 30_000
                val timer = watchdog.schedule({ try { sock.close() } catch (_: IOException) {} }, headDeadlineMs, TimeUnit.MILLISECONDS)
                val req = try { Http.readRequest(input) } finally { timer.cancel(false) } ?: break
                val keep = serve(req, out, sock.inetAddress)
                out.flush()
                if (!keep || req.headers["connection"].equals("close", true)) break
            }
        } catch (_: SocketTimeoutException) {
        } catch (_: IOException) {
        } catch (e: Throwable) {
            // Nothing leaves a connection's thread (on Android that would end the app).
            log("file server: $e")
        } finally {
            try { sock.close() } catch (_: IOException) {}
        }
    }

    private fun serve(req: Http.Request, out: OutputStream, from: InetAddress): Boolean {
        val path = req.target.substringBefore('?')
        val parts = path.split('/')
        val e = if (parts.size >= 3 && parts[1] == "f") entries[parts[2]] else null
        if (e == null) return Http.simple(out, 404, "not found")
        known += from   // it knew the random path: the device the file was cast to
        if (req.method != "GET" && req.method != "HEAD") return Http.simple(out, 405, "method not allowed")
        e.lastRequestAt = System.currentTimeMillis()
        val size = e.source.size
        val range = req.headers["range"]?.let { Http.parseRange(it, size) }
        if (range == Http.BAD_RANGE) {
            Http.head(out, 416, listOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
            return true
        }
        val (from, to) = range ?: (0L to size - 1)
        val len = (to - from + 1).coerceAtLeast(0)
        val h = arrayListOf("Content-Type" to e.mime, "Content-Length" to len.toString(), "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store")
        if (range != null) h += "Content-Range" to "bytes $from-$to/$size"
        Http.head(out, if (range != null) 206 else 200, h)
        if (req.method == "HEAD" || len == 0L) return true
        val buf = ByteArray(64 shl 10)
        var pos = from
        val end = to + 1
        while (pos < end) {
            val n = e.source.read(pos, buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
            if (n <= 0) throw IOException("file shorter than its size ($pos of $size)")
            out.write(buf, 0, n)
            pos += n
            e.bytesServed.addAndGet(n.toLong())
            bytesServed.addAndGet(n.toLong())
        }
        return true
    }

    companion object {
        /** Connections from devices that never asked for a served file, all together and each. */
        const val MAX_CONNECTIONS = 16
        const val MAX_PER_ADDRESS = 4
        /** Threads in all: the shared connections and room for the devices films are cast to. */
        private const val MAX_THREADS = 2 * MAX_CONNECTIONS
        /** A connection without a (next) request is closed after this. */
        const val IDLE_WAIT_MS = 5_000
        /** An answer that doesn't move for this long (the other side stopped reading) ends its connection. */
        const val WRITE_STALL_MS = 30_000L
        private val BUSY = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        private val rnd = SecureRandom()
        fun randomId(): String = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}

/** The few HTTP/1.1 pieces [FileServer] needs (requests in, heads out, byte ranges). */
internal object Http {
    class Request(val method: String, val target: String, val headers: Map<String, String>)

    val BAD_RANGE = -1L to -1L

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 16_384) throw IOException("header line too long")
        }
    }

    const val MAX_HEADERS = 100
    const val MAX_HEAD = 32 shl 10

    /** One request head: at most [MAX_HEADERS] header lines and [MAX_HEAD] bytes in all, else IOException. */
    fun readRequest(input: InputStream): Request? {
        var line = readLine(input) ?: return null
        var total = line.length
        while (line.isEmpty()) {
            line = readLine(input) ?: return null
            total += line.length + 2
            if (total > MAX_HEAD) throw IOException("request head too large")
        }
        val parts = line.split(' ')
        if (parts.size < 2) throw IOException("bad request line")
        val headers = HashMap<String, String>()
        var count = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            total += h.length + 2
            if (++count > MAX_HEADERS || total > MAX_HEAD) throw IOException("request head too large")
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        return Request(parts[0].uppercase(), parts[1], headers)
    }

    /**
     * `bytes=a-b`, `bytes=a-`, `bytes=-n` against [size]: the inclusive range, null for no/unsupported range
     * (serve the whole file), [BAD_RANGE] when it can't be satisfied.
     */
    fun parseRange(h: String, size: Long): Pair<Long, Long>? {
        val v = h.trim()
        if (!v.startsWith("bytes=", true)) return null
        val spec = v.substring(6).split(',')[0].trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return try {
            if (a.isEmpty()) {
                val n = b.toLong()
                if (n <= 0 || size == 0L) BAD_RANGE else (size - minOf(n, size)) to size - 1
            } else {
                val from = a.toLong()
                val to = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1)
                if (from >= size || from > to) BAD_RANGE else from to to
            }
        } catch (e: NumberFormatException) { null }
    }

    fun head(out: OutputStream, code: Int, headers: List<Pair<String, String>>) {
        val sb = StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    fun simple(out: OutputStream, code: Int, msg: String): Boolean {
        val body = msg.toByteArray()
        head(out, code, listOf("Content-Type" to "text/plain", "Content-Length" to body.size.toString()))
        out.write(body)
        return true
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 206 -> "Partial Content"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
        416 -> "Range Not Satisfiable"; 503 -> "Service Unavailable"; else -> "Status"
    }
}
