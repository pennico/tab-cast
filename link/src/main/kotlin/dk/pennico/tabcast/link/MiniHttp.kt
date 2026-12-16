// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A small HTTP/1.1 server for Tab Cast TV's web remote (0.3.0): GET/POST, keep-alive (the page polls), bounded header
 * and body sizes, a bounded thread pool. Enough for a few phones and Macs on a home Wi-Fi, nothing more.
 *
 * Limits: at most [MAX_CONNECTIONS] connections at a time and [MAX_PER_ADDRESS] from one device (more get 503 at
 * once), [IDLE_MS] between requests on a kept-alive connection, [HEAD_MS] for a request (head and body) once its first
 * byte came, and [WRITE_MS] to write an answer (a client that stops reading is cut off). Nothing that goes wrong on a
 * connection leaves its thread (on Android that would end the app).
 *
 * Checks before [handler] sees a request (all on by default):
 * - [hostAllowed]: the Host header must name this device the way a local network does (an IP address, localhost, a
 *   name without dots or a local-network name such as `tv.local`), never a web site's name: a page on the internet
 *   can't reach this server by pointing its own name at a local address (DNS rebinding). 421 otherwise.
 * - [sameOriginPosts]: a POST whose Origin header (browsers send it) names another host than Host is refused (403).
 * - [jsonPosts]: a POST with a body must say `Content-Type: application/json` (415 otherwise): another web site can't
 *   send that without a CORS preflight, which this server never grants. Empty POSTs need no type.
 */
class MiniHttp(private val port: Int, private val handler: (Req) -> Resp, private val log: (String) -> Unit = {}) {

    class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>,
              val body: ByteArray, val remote: String) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun cookie(name: String): String? = header("cookie")?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
        fun text(): String = String(body, Charsets.UTF_8)
    }

    class Resp(val status: Int, val type: String, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
        companion object {
            fun text(status: Int, s: String, type: String = "text/plain; charset=utf-8", headers: Map<String, String> = emptyMap()) =
                Resp(status, type, s.toByteArray(Charsets.UTF_8), headers)
            fun json(status: Int, s: String, headers: Map<String, String> = emptyMap()) = text(status, s, "application/json; charset=utf-8", headers)
        }
    }

    /** Which Host headers are served (the host part, without port, lower case). A request without Host is served. */
    @Volatile var hostAllowed: (String) -> Boolean = ::isLocalName
    @Volatile var sameOriginPosts = true
    @Volatile var jsonPosts = true
    internal var idleMs = IDLE_MS
    internal var headMs = HEAD_MS
    internal var writeMs = WRITE_MS
    /** Open connections per device. */
    private val perAddress = ConcurrentHashMap<InetAddress, Int>()
    /** Connections open now. */
    internal val openConnections: Int get() = perAddress.values.sum()

    /** Makes the listening socket (tests make its accept() fail). */
    internal var newServerSocket: () -> ServerSocket = { ServerSocket() }
    @Volatile private var server: ServerSocket? = null
    private val pool = ThreadPoolExecutor(0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "web-remote").apply { isDaemon = true }
    }
    private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "web-remote-deadline").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    val localPort: Int get() = server?.localPort ?: port

    fun start() {
        val s = newServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        Thread({
            while (!s.isClosed) {
                val c = s.acceptNext(log = { log("web remote: $it") }) ?: break
                val from = c.inetAddress
                try {
                    if (perAddress.merge(from, 1, Int::plus)!! > MAX_PER_ADDRESS) throw IllegalStateException("this device has its share")
                    pool.execute { try { serveSafely(c) } finally { release(from) } }
                } catch (e: Throwable) {
                    // This device has its share, all threads are busy (or none to be had): say so at once instead of queueing it.
                    release(from)
                    try { c.soTimeout = 1000; c.getOutputStream().write(BUSY) } catch (_: Throwable) {}
                    try { c.close() } catch (_: Throwable) {}
                }
            }
        }, "web-remote-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        pool.shutdownNow()
        watchdog.shutdownNow()
    }

    private fun release(from: InetAddress) {
        perAddress.compute(from) { _, n -> if (n == null || n <= 1) null else n - 1 }
    }

    private fun serveSafely(c: Socket) {
        try {
            serve(c)
        } catch (e: Throwable) {
            // A dropped connection (reset, broken pipe) or anything else: this connection ends, never the app.
            if (e !is IOException) log("web remote: $e")
        } finally {
            try { c.close() } catch (_: Throwable) {}
        }
    }

    private fun serve(sock: Socket) {
        sock.soTimeout = idleMs
        sock.tcpNoDelay = true
        val inp = BufferedInputStream(sock.getInputStream(), 16 shl 10)
        val out = sock.getOutputStream()
        val remote = (sock.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
        var served = 0
        while (served < 200) {
            // Wait (up to the idle time) for the next request, then give the whole request a deadline of its own.
            inp.mark(1)
            if (inp.read() < 0) return
            inp.reset()
            val timer = watchdog.schedule({ try { sock.close() } catch (_: IOException) {} }, headMs.toLong(), TimeUnit.MILLISECONDS)
            val req = try { read(inp, remote) } catch (e: Exception) { return } finally { timer.cancel(false) } ?: return
            val resp = refusal(req) ?: try { handler(req) } catch (e: Exception) { log("web remote ${req.path}: $e"); Resp.text(500, "error") }
            val close = req.header("connection")?.equals("close", true) == true
            // A blocking write never times out by itself: a client that doesn't read would hold this thread for good.
            val writing = watchdog.schedule({ try { sock.close() } catch (_: IOException) {} }, writeMs.toLong(), TimeUnit.MILLISECONDS)
            try { write(out, resp, close, req.method == "HEAD") } finally { writing.cancel(false) }
            served++
            if (close) return
        }
    }

    /** The answer for a request the checks above refuse, or null. */
    private fun refusal(r: Req): Resp? {
        val host = r.header("host")
        if (host != null && !hostAllowed(hostOnly(host).lowercase())) return Resp.text(421, "unknown host")
        if (r.method == "POST") {
            val origin = r.header("origin")
            if (sameOriginPosts && origin != null && (host == null || !sameHost(origin, host))) return Resp.text(403, "cross-site request")
            val type = r.header("content-type")?.substringBefore(';')?.trim()
            if (jsonPosts && r.body.isNotEmpty() && !type.equals("application/json", true)) return Resp.text(415, "send JSON")
        }
        return null
    }

    private fun readLine(inp: InputStream, max: Int): String? {
        val b = ByteArrayOutputStream(128)
        while (true) {
            val c = inp.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
            if (b.size() > max) throw IllegalStateException("line too long")
        }
        return b.toString("ISO-8859-1")
    }

    private fun read(inp: InputStream, remote: String): Req? {
        val line = readLine(inp, 8192) ?: return null
        val parts = line.split(' ')
        if (parts.size < 3) throw IllegalStateException("bad request line")
        val headers = HashMap<String, String>()
        var total = 0
        while (true) {
            val h = readLine(inp, 8192) ?: break
            if (h.isEmpty()) break
            total += h.length
            if (total > 32 shl 10 || headers.size > 100) throw IllegalStateException("headers too big")
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0 || len > MAX_BODY) throw IllegalStateException("body too big")
        val body = ByteArray(len)
        var n = 0
        while (n < len) { val r = inp.read(body, n, len - n); if (r < 0) break; n += r }
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        return Req(parts[0].uppercase(), path, query, headers, body, remote)
    }

    private fun write(out: OutputStream, r: Resp, close: Boolean, head: Boolean) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n")
        sb.append("Content-Type: ").append(r.type).append("\r\n")
        sb.append("Content-Length: ").append(r.body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Referrer-Policy: no-referrer\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append(if (close) "Connection: close\r\n" else "Connection: keep-alive\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (!head) out.write(r.body)
        out.flush()
    }

    private fun reason(s: Int) = when (s) {
        200 -> "OK"; 204 -> "No Content"; 302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 415 -> "Unsupported Media Type"
        421 -> "Misdirected Request"; 423 -> "Locked"; 429 -> "Too Many Requests"; 503 -> "Service Unavailable"
        else -> if (s >= 500) "Server Error" else "OK"
    }

    companion object {
        const val MAX_BODY = 64 shl 10
        const val MAX_CONNECTIONS = 16
        /** Connections one device may hold (a browser opens up to 6 to one server). */
        const val MAX_PER_ADDRESS = 6
        /** A kept-alive connection with no new request for this long is closed (the page polls several times a second). */
        const val IDLE_MS = 5_000
        /** A request must arrive whole within this time once its first byte came. */
        const val HEAD_MS = 10_000
        /** An answer must be written within this time (the largest, the page itself, takes milliseconds on a Wi-Fi). */
        const val WRITE_MS = 30_000
        private val BUSY = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)

        /** "host", "host:port", "[v6]:port" -> the host part (without brackets). */
        internal fun hostOnly(h: String): String {
            val v = h.trim()
            if (v.startsWith("[")) return v.substringAfter('[').substringBefore(']')
            return if (v.count { it == ':' } == 1) v.substringBefore(':') else v
        }

        private fun sameHost(origin: String, host: String): Boolean {
            val o = origin.trim().substringAfter("://", "").trimEnd('/')
            return o.isNotEmpty() && o.equals(host.trim(), ignoreCase = true)
        }

        /**
         * A name only a local network gives this device: an IPv4 or IPv6 address, localhost, a name without dots, or
         * one under .local (mDNS), .home.arpa, .internal or .lan. Not a web site's name.
         */
        fun isLocalName(host: String): Boolean {
            val h = host.trimEnd('.').lowercase()
            if (h.isEmpty()) return false
            if (isIpv4(h) || (':' in h && h.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' || it == '%' })) return true
            if (!h.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' }) return false
            if ('.' !in h) return true
            return LOCAL_SUFFIXES.any { h.endsWith(it) }
        }

        private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".home.arpa", ".internal", ".lan")

        private fun isIpv4(h: String): Boolean {
            val p = h.split('.')
            return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
        }
    }
}
