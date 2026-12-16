// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core

import dk.pennico.tabcast.core.adblock.Domains
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A tiny HTTP relay that runs on the tablet. The TV fetches `http://<tablet>:<port>/x/<session>/<scheme>/<host>/<path>`;
 * the relay fetches the upstream URL with the page's headers and fresh cookies, adds CORS headers (the Chromecast's
 * Default Media Receiver needs them for HLS/DASH), and rewrites manifests so segments and keys also go through it.
 *
 * It is not an open proxy on the Wi-Fi: only paths with a live random session id are served, and a session fetches only
 * from its own cast: the stream's host, the page's host and the hosts its playlists name (each a host and port).
 * Redirects of those are followed within that one fetch, but their hosts don't join the cast (except the new host of
 * a DASH manifest that moved: the client asks for it and its relative references there). Anything else is refused
 * (403) without contacting it or looking up a cookie, and so is an address whose host part isn't plain (a backslash,
 * a second '@', a character outside RFC 3986 or outside ASCII), because the platform's HTTP stack and the browser's
 * cookie store might read another host out of it. Addresses on the local network (loopback, link-local, private,
 * carrier NAT) are refused too, unless the stream itself is on one.
 *
 * Connections: an address that asked for a live session (the TV) is limited only by [MAX_CONNECTIONS]. Addresses
 * that never did share [MAX_STRANGERS] connections, at most [MAX_PER_STRANGER] per device (an IPv4 address, an IPv6
 * /64, all IPv6 link-local addresses together), so another device on the Wi-Fi can't take the TV's places; and their
 * connection ends after a request for an unknown session, so it can't be held open with such requests.
 *
 * Cookies go only to the cast's own hosts: the browser's cookies to the page's and the stream's host and to the
 * hosts named by one of the cast's own playlists; the page's own Cookie header only to the page's and the stream's
 * host. A playlist is the cast's own when its exact address is: the stream's address, or one that an own master
 * playlist or DASH manifest names. Any other path on those hosts (anyone holding the relay URL may ask for one) is
 * fetched, but the hosts its playlist names get no cookies. A redirect to another host gets no cookies, except a
 * redirect of an own address within the same site (http to https, another port, or from www.site to cdn.site).
 * A session ends after [idleLimitMs] without requests (a transfer still running counts as activity).
 * Pure JVM (no Android imports) so it is unit-tested on the build server.
 */
class RelayServer(private val log: (String) -> Unit = {}) {

    /**
     * [masterFilter] rewrites HLS master playlists before they are served (quality limits for the TV).
     * [onlyManifest]: URIs inside served playlists point straight at the origin instead of back at the relay, so only
     * the playlist goes through the tablet (FCast, which sends the page's headers itself). [hits] counts requests.
     */
    class Session(
        val id: String,
        val headers: Map<String, String>,
        val cookies: (String) -> String?,
        val masterFilter: ((String) -> String)? = null,
        val onlyManifest: Boolean = false,
    ) {
        val hits = AtomicInteger()

        /** "host:port" of everything this session may fetch. */
        private val allowed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** "host:port" of the hosts that may get the browser's cookies: the cast's own (a subset of [allowed]). */
        private val withCookies: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /**
         * Exact addresses (see [ownKey]) of the cast's own playlists and manifests: the stream's address and what its
         * own master playlists and DASH manifests name. Only a playlist fetched from one of these gives the hosts it
         * names the browser's cookies, so a path an attacker picks on a cookie host never does.
         */
        private val own: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val staticCookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
        internal val upstreamHeaders: Map<String, String> = headers.filterKeys { !it.equals("Cookie", true) }
        private val pageHost: String? = (header("Referer") ?: header("Origin"))?.takeIf { Urls.isHttp(it) }?.let { Urls.host(it) }
        @Volatile internal var castHost: String? = null
            private set
        /** Whether the stream itself is on the local network (then local addresses are fine); null = not looked up yet. */
        @Volatile internal var castIsLocal: Boolean? = null
        /** When the last request started or ended (whichever is later). */
        internal val lastHit = AtomicLong()
        /** Requests of this session being served right now. */
        internal val active = AtomicInteger()

        init {
            (header("Referer") ?: header("Origin"))?.takeIf { Urls.isHttp(it) }?.let { allow(it, cookies = true) }
        }

        private fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value

        internal fun allows(url: String): Boolean = plainAuthority(url) && endpoint(url) in allowed

        /** [url]'s host may be fetched from now on; with [cookies], it may get the browser's cookies too. */
        internal fun allow(url: String, cookies: Boolean) {
            if (!plainAuthority(url)) return
            val e = endpoint(url)
            allowed += e
            if (cookies) withCookies += e
        }

        /** Whether [url] is on one of the cast's own hosts, which may get cookies. */
        internal fun cookiesGo(url: String): Boolean = plainAuthority(url) && endpoint(url) in withCookies

        /** Whether [url] is exactly one of the cast's own playlist or manifest addresses. */
        internal fun isOwn(url: String): Boolean = ownKey(url) in own

        /** [url] is one of the cast's own addresses from now on (a bounded number: a live stream refreshes for hours). */
        internal fun addOwn(url: String) {
            if (own.size < MAX_OWN) own += ownKey(url)
        }

        internal fun seedCast(url: String) {
            allow(url, cookies = true)
            addOwn(url)
            if (castHost == null) castHost = Urls.host(url)
        }

        /**
         * Whether [url]'s host belongs to the same site as the stream or the page: the same host (any scheme or port),
         * or a subdomain of the stream's or the page's host with a leading "www." removed (www.site.example ->
         * cdn.site.example). Never a subdomain of a single label, of an IP address or of a name under which anyone can
         * have a site ([Domains.isSharedSuffix]: co.uk, github.io).
         */
        internal fun sameSite(url: String): Boolean {
            val h = Urls.host(url)
            if (h.isEmpty()) return false
            return listOfNotNull(castHost, pageHost).any { base ->
                if (h == base) return@any true
                val b = base.removePrefix("www.")
                '.' in b && !b.startsWith("[") && !b.all { it.isDigit() || it == '.' } &&
                    !Domains.isSharedSuffix(b) && Urls.hostMatches(h, b)
            }
        }

        /** Without a request running, the last one started or ended more than [limit] ms before [now]. */
        internal fun idle(now: Long, limit: Long): Boolean = active.get() == 0 && now - lastHit.get() > limit

        /** The cookie for [url]: the browser's for that host, else the page's own only for the page and the stream. */
        internal fun cookieFor(url: String): String? {
            if (!cookiesGo(url)) return null
            val jar = cookies(url)?.takeIf { it.isNotBlank() }
            if (jar != null) return jar
            val h = Urls.host(url)
            return staticCookie?.takeIf { h == pageHost || h == castHost }
        }
    }

    /** An upstream the session may not fetch: answered with 403, nothing sent to it. */
    private class Refused(msg: String) : IOException(msg)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val pool = ThreadPoolExecutor(0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "relay").apply { isDaemon = true }
    }
    /** Open connections of addresses not in [known], per device ([deviceGroup]) and all together. */
    private val perStranger = ConcurrentHashMap<String, Int>()
    private val strangers = AtomicInteger()
    /** Addresses that asked for a live session: the TVs casts went to. */
    private val known: MutableSet<InetAddress> = ConcurrentHashMap.newKeySet()
    /** Connections open now from addresses that never asked for a live session. */
    internal val strangerConnections: Int get() = strangers.get()
    private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "relay-deadline").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    /** Host name -> addresses (replaceable in tests). */
    internal var resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
    /** Monotonic milliseconds (replaceable in tests). */
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }
    /** A session without requests for this long is closed (long enough for a paused film to resume). */
    internal var idleLimitMs: Long = 2 * 60 * 60 * 1000L
    /** The whole request head must arrive within this time once its first byte came. */
    internal var headDeadlineMs: Long = 10_000
    /** A connection without a request (a new one, or kept alive after one) is closed after this long. */
    internal var idleWaitMs: Int = 5_000
    /** What counts as a local address, and how the listening socket is made (replaceable in tests). */
    internal var isLocal: (InetAddress) -> Boolean = { isLocalAddress(it) }
    internal var newServerSocket: (Int) -> ServerSocket = { ServerSocket(it) }
    @Volatile private var server: ServerSocket? = null
    val bytesServed = AtomicLong()
    val requests = AtomicLong()
    @Volatile var lastError: String? = null
        private set

    val port: Int get() = server?.localPort ?: -1
    val running: Boolean get() = server?.isClosed == false

    @Synchronized
    fun start(preferredPort: Int = 0): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val ss = try { newServerSocket(preferredPort) } catch (e: IOException) { newServerSocket(0) }
        server = ss
        Thread({ acceptLoop(ss) }, "relay-accept").apply { isDaemon = true }.start()
        log("relay listening on ${ss.localPort}")
        return ss.localPort
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: IOException) {}
        server = null
        sessions.clear()
        known.clear()
    }

    fun open(headers: Map<String, String>, masterFilter: ((String) -> String)? = null, onlyManifest: Boolean = false,
             cookies: (String) -> String? = { null }): Session {
        val now = clock()
        sessions.values.removeIf { it.idle(now, idleLimitMs) }
        val s = Session(randomId(), headers, cookies, masterFilter, onlyManifest)
        s.lastHit.set(now)
        sessions[s.id] = s
        return s
    }

    fun close(id: String) { sessions.remove(id) }

    /**
     * Relay URL for [upstream] as seen from the TV, given the tablet address [hostPort] ("192.0.2.10:8642"). The first
     * [upstream] given for a session is its cast: the session may fetch from its host from then on.
     */
    fun url(hostPort: String, session: Session, upstream: String): String {
        session.seedCast(upstream)
        return relayUrl(hostPort, session.id, upstream)
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: Throwable) {
                if (ss.isClosed) break
                // Too many open files, a connection gone before it was taken: it passes, the relay stays.
                val why = "can't take a connection now: ${e.javaClass.simpleName}: ${e.message}"
                if (lastError != why) { lastError = why; log("relay: $why") }
                try { Thread.sleep(ACCEPT_PAUSE_MS) } catch (_: InterruptedException) { break }
                continue
            }
            val from = s.inetAddress
            val group = if (from in known) null else deviceGroup(from)
            if (group != null) {
                val mine = perStranger.merge(group, 1, Int::plus)!!
                if (strangers.incrementAndGet() > MAX_STRANGERS || mine > MAX_PER_STRANGER) {
                    // Devices that never asked for a live session have their share: refuse this one.
                    release(group)
                    busy(s)
                    continue
                }
            }
            try { pool.execute { try { handle(s, from) } finally { release(group) } } } catch (e: Throwable) {
                // All connection threads are busy, or none can be started: refuse this one, keep listening.
                release(group)
                busy(s)
            }
        }
    }

    private fun release(group: String?) {
        if (group == null) return
        perStranger.compute(group) { _, n -> if (n == null || n <= 1) null else n - 1 }
        strangers.decrementAndGet()
    }

    private fun busy(s: Socket) {
        try { s.getOutputStream().write(BUSY) } catch (_: IOException) {}
        try { s.close() } catch (_: IOException) {}
    }

    private class Request(val method: String, val target: String, val headers: Map<String, String>)

    private fun handle(sock: Socket, from: InetAddress) {
        try {
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            val out = BufferedOutputStream(sock.getOutputStream(), 65536)
            while (true) {
                // Wait a short time for the next request, then give its head a deadline of its own.
                sock.soTimeout = idleWaitMs
                input.mark(1)
                if (input.read() < 0) break
                input.reset()
                sock.soTimeout = 30_000
                val timer = watchdog.schedule({ try { sock.close() } catch (_: IOException) {} }, headDeadlineMs, TimeUnit.MILLISECONDS)
                val req = try { readRequest(input) } finally { timer.cancel(false) } ?: break
                requests.incrementAndGet()
                val keep = try { serve(req, out, from) } catch (e: IOException) {
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                    false
                } catch (e: Throwable) {
                    // A bug, an odd answer upstream or too little memory for one ends this connection, never the app.
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                    log("relay: $lastError")
                    false
                }
                out.flush()
                if (!keep || req.headers["connection"].equals("close", true)) break
            }
        } catch (_: Throwable) {
            // Mostly the TV closing its connection; whatever it is, it stays in this thread.
        } finally {
            try { sock.close() } catch (_: IOException) {}
        }
    }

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

    private fun readRequest(input: InputStream): Request? {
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

    private fun writeHead(out: OutputStream, code: Int, headers: List<Pair<String, String>>) {
        val sb = StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges, Content-Type\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun simple(out: OutputStream, code: Int, msg: String, keep: Boolean = true): Boolean {
        val body = msg.toByteArray()
        val h = mutableListOf("Content-Type" to "text/plain; charset=utf-8", "Content-Length" to body.size.toString())
        if (!keep) h += "Connection" to "close"
        writeHead(out, code, h)
        out.write(body)
        return keep
    }

    /** A fetch, and whether it is one of the cast's own: it started at an own address and every hop had cookies. */
    private class Fetch(val f: Http.Fetched, val own: Boolean)

    /**
     * Fetches [upstream] for [s]. Redirects of an allowed fetch are followed when their address is plain and passes
     * the local-network check; they get cookies only on the cast's own hosts and don't join the cast, except a
     * redirect of one of the cast's own addresses within the same site ([Session.sameSite]): that host joins the
     * cast with cookies (http to https on the stream's host, the site's own CDN host).
     */
    private fun fetch(upstream: String, s: Session, method: String, range: String?): Fetch {
        var own = s.isOwn(upstream) && s.cookiesGo(upstream)
        var first = true
        val f = Http.open(upstream, s.upstreamHeaders, { u -> s.cookieFor(u) }, method, range, beforeHop = { u ->
            if (!plainAuthority(u)) throw Refused("${Urls.host(u)} (the address's host part isn't plain)")
            val addresses = checkAddress(s, u)
            if (!first) {
                if (own && s.sameSite(u)) s.allow(u, cookies = true)
                own = own && s.cookiesGo(u)
            }
            first = false
            addresses
        }, credentialsGo = { u -> s.cookiesGo(u) })
        return Fetch(f, own)
    }

    /**
     * Refuses [url] when its host resolves to a local-network address and the cast itself is not on one. Only a
     * successful lookup of the cast's host is remembered: a failed one fails this request (502) and is tried again.
     * Returns the addresses that passed, for a plain http connection to use: a name that gives a public address here and
     * a local one a moment later (DNS rebinding) leads nowhere then. Null: no check was needed, or [url] has an address
     * instead of a name.
     */
    private fun checkAddress(s: Session, url: String): List<InetAddress>? {
        val castLocal = s.castIsLocal ?: (s.castHost?.let { h -> resolve(bare(h)).any { isLocal(it) } } ?: false)
            .also { s.castIsLocal = it }
        if (castLocal) return null
        val host = Urls.host(url)
        val found = resolve(bare(host))
        if (found.any { isLocal(it) }) throw Refused("$host is on the local network")
        return found.takeUnless { ':' in host || host.all { c -> c.isDigit() || c == '.' } }
    }

    /** The session for [sid] if it is open and not idle too long; counts the request. */
    private fun live(sid: String): Session? {
        val s = sessions[sid] ?: return null
        val now = clock()
        if (s.idle(now, idleLimitMs)) {
            sessions.remove(sid, s)
            log("relay: session closed after ${idleLimitMs / 60_000} min without requests")
            return null
        }
        s.lastHit.set(now)
        return s
    }

    private fun serve(req: Request, out: OutputStream, from: InetAddress): Boolean {
        // Only a device that asked for a live session keeps its connection open after an answer that serves nothing.
        val keep = from in known
        if (req.method == "OPTIONS") {
            val h = mutableListOf(
                "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                "Access-Control-Allow-Headers" to (req.headers["access-control-request-headers"] ?: "*"),
                "Access-Control-Max-Age" to "86400",
                "Content-Length" to "0",
            )
            if (!keep) h += "Connection" to "close"
            writeHead(out, 204, h)
            return keep
        }
        if (req.method != "GET" && req.method != "HEAD") return simple(out, 405, "method not allowed", keep)
        val parsed = parseTarget(req.target) ?: return simple(out, 404, "not found", keep = false)
        val (sid, upstream) = parsed
        val s = live(sid) ?: return simple(out, 404, "unknown or closed session", keep = false)
        known += from // it knew a live session's random id: the TV the cast went to
        s.active.incrementAndGet()
        try {
            return serveUpstream(req, out, s, sid, upstream)
        } finally {
            // A long transfer counts as activity: the idle time starts when it ends.
            s.lastHit.set(clock())
            s.active.decrementAndGet()
        }
    }

    private fun serveUpstream(req: Request, out: OutputStream, s: Session, sid: String, upstream: String): Boolean {
        if (!s.allows(upstream)) {
            log("relay: refused ${Urls.host(upstream)} (not part of this cast)")
            return simple(out, 403, "not part of this cast")
        }
        s.hits.incrementAndGet()
        val hostPort = req.headers["host"] ?: "127.0.0.1:$port"

        val fetched = try { fetch(upstream, s, req.method, req.headers["range"]) } catch (e: Refused) {
            log("relay: refused ${e.message}")
            return simple(out, 403, "not part of this cast")
        } catch (e: IOException) {
            lastError = "upstream ${Urls.host(upstream)}: ${e.message}"
            log("relay: $lastError")
            return simple(out, 502, "upstream error: ${e.message}", keep = false)
        }
        val f = fetched.f
        val conn = f.conn
        try {
            val ct = conn.contentType
            val raw: InputStream? = try { if (f.code >= 400) conn.errorStream else conn.inputStream } catch (e: IOException) { conn.errorStream }
            val body = BufferedInputStream(raw ?: java.io.ByteArrayInputStream(ByteArray(0)), 65536)

            var manifest: Kind? = null
            if (req.method == "GET" && f.code in 200..299) {
                val hinted = (Classify.fromMime(ct) ?: Classify.fromUrl(f.finalUrl))
                val generic = ct == null || ct.contains("text/") || ct.contains("octet-stream") || ct.contains("xml") ||
                    ct.contains("mpegurl") || ct.contains("dash")
                if (hinted == Kind.HLS || hinted == Kind.DASH || generic) {
                    body.mark(4096)
                    val peek = ByteArray(1024)
                    val n = readUpTo(body, peek)
                    body.reset()
                    val sniffed = Classify.sniff(peek, n)
                    if (sniffed == Kind.HLS || sniffed == Kind.DASH) manifest = sniffed
                }
            }

            if (manifest != null) {
                if (manifest == Kind.DASH && f.finalUrl != upstream) {
                    // Let the client re-request from the final location so relative references resolve there: the
                    // manifest's new host is part of the cast from now on (with cookies only if it already had them),
                    // and the new address is the cast's own when the old one was.
                    s.allow(f.finalUrl, cookies = false)
                    if (fetched.own) s.addOwn(f.finalUrl)
                    writeHead(out, 302, listOf("Location" to relayUrl(hostPort, sid, f.finalUrl), "Content-Length" to "0"))
                    return true
                }
                var text = String(readAll(body, 16 shl 20), Charsets.UTF_8)
                val filter = s.masterFilter
                if (manifest == Kind.HLS && filter != null && HlsFilter.isMaster(text)) text = filter(text)
                // The playlist's hosts are part of the cast; they get cookies only if it is one of the cast's own
                // playlists. What an own master playlist or manifest names (variants, renditions) is the cast's own too.
                val own = fetched.own
                val namesPlaylists = manifest == Kind.DASH || HlsFilter.isMaster(text) || !text.contains("#EXTINF")
                val map = if (s.onlyManifest) { abs: String -> abs } else { abs: String ->
                    s.allow(abs, cookies = own)
                    if (own && namesPlaylists) s.addOwn(abs)
                    relayUrl(hostPort, sid, abs)
                }
                val rewritten = if (manifest == Kind.HLS) ManifestRewriter.rewriteHls(text, f.finalUrl, map)
                else ManifestRewriter.rewriteDash(text, f.finalUrl, map)
                val bytes = rewritten.toByteArray(Charsets.UTF_8)
                writeHead(out, 200, listOf(
                    "Content-Type" to (ct ?: manifest.mime),
                    "Content-Length" to bytes.size.toString(),
                    "Cache-Control" to "no-cache",
                ))
                out.write(bytes)
                bytesServed.addAndGet(bytes.size.toLong())
                return true
            }

            val len = conn.getHeaderField("Content-Length")?.toLongOrNull()
            val h = mutableListOf<Pair<String, String>>()
            for (name in passHeaders) conn.getHeaderField(name)?.let { h += name to it }
            if (req.method == "HEAD") {
                writeHead(out, f.code, h)
                return true
            }
            if (len == null) h += "Connection" to "close"
            writeHead(out, f.code, h)
            val buf = ByteArray(65536)
            var left = len ?: Long.MAX_VALUE
            while (left > 0) {
                val r = body.read(buf, 0, if (left < buf.size) left.toInt() else buf.size)
                if (r < 0) break
                out.write(buf, 0, r)
                left -= r
                bytesServed.addAndGet(r.toLong())
            }
            return len != null && left == 0L
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** Connections served at once; more are refused. */
        internal const val MAX_CONNECTIONS = 24
        /** Connections that addresses which never asked for a live session hold at once, all together. */
        internal const val MAX_STRANGERS = 8
        /** Connections one such device may hold at once (a browser opens at most 6 to one server). */
        internal const val MAX_PER_STRANGER = 6

        /**
         * The device [a] counts as for the connection limits: an IPv4 address itself, an IPv6 address by its /64
         * (one device can take any number of addresses in it), every IPv6 link-local address as one.
         */
        internal fun deviceGroup(a: InetAddress): String {
            val b = a.address
            if (a !is Inet6Address) return a.hostAddress ?: b.joinToString(".") { (it.toInt() and 0xff).toString() }
            if (a.isLinkLocalAddress) return "fe80::/10"
            if ((0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1) {
                return (12 until 16).joinToString(".") { (b[it].toInt() and 0xff).toString() } // IPv4-mapped
            }
            return (0 until 8 step 2).joinToString(":") { Integer.toHexString(((b[it].toInt() and 0xff) shl 8) or (b[it + 1].toInt() and 0xff)) } + "::/64"
        }
        /** The pause after an error of accept(), so it can't spin. */
        private const val ACCEPT_PAUSE_MS = 200L
        private const val MAX_HEADERS = 100
        private const val MAX_HEAD = 32 shl 10
        private val BUSY = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)

        private val passHeaders = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag")

        fun relayUrl(hostPort: String, sid: String, upstream: String): String {
            val i = upstream.indexOf("://")
            require(i > 0) { "not absolute: $upstream" }
            return "http://$hostPort/x/$sid/${upstream.substring(0, i).lowercase()}/${upstream.substring(i + 3)}"
        }

        /** "/x/<sid>/<scheme>/<rest>" -> (sid, "scheme://rest"), or null. */
        fun parseTarget(target: String): Pair<String, String>? {
            if (!target.startsWith("/x/")) return null
            val rest = target.substring(3)
            val a = rest.indexOf('/')
            if (a <= 0) return null
            val sid = rest.substring(0, a)
            val b = rest.indexOf('/', a + 1)
            if (b < 0) return null
            val scheme = rest.substring(a + 1, b)
            if (scheme != "http" && scheme != "https") return null
            val tail = rest.substring(b + 1)
            if (tail.isEmpty()) return null
            return sid to "$scheme://$tail"
        }

        /** "host:port" of an absolute URL (the scheme's port when none is given). */
        internal fun endpoint(u: String): String {
            val auth = Urls.origin(u).substringAfter("://").substringAfterLast('@')
            val port = if (auth.startsWith("[")) auth.substringAfter("]").removePrefix(":") else auth.substringAfter(':', "")
            return Urls.host(u) + ":" + port.ifEmpty { if (Urls.scheme(u) == "https") "443" else "80" }
        }

        private fun bare(host: String) = host.removePrefix("[").removeSuffix("]")

        /** At most this many own addresses per session. */
        private const val MAX_OWN = 4096

        /**
         * [u] in the one form it has however a client writes it when asking for it again: scheme and host part in lower
         * case, no fragment, and the path and query as a browser-based receiver sends them. A space, a character outside
         * ASCII, a quote and the like are percent-encoded (UTF-8), an escaped letter, digit or "-._~" is decoded, the
         * hex digits of the other escapes are in upper case, a backslash in the path is a '/', and "." and ".."
         * segments are removed. An escaped '/', '?', '&', '=' and the like stays escaped: it means something else.
         */
        internal fun ownKey(u: String): String {
            val o = Urls.origin(u)
            val rest = Urls.stripFragment(u.substring(o.length))
            val q = rest.indexOf('?')
            val path = canonicalPart(if (q < 0) rest else rest.substring(0, q), inPath = true)
            val query = if (q < 0) "" else "?" + canonicalPart(rest.substring(q + 1), inPath = false)
            return o.lowercase() + Urls.normalizePath(path.ifEmpty { "/" }) + query
        }

        /** Characters that keep their meaning in a path or query and stay as they are (their escapes stay escaped). */
        private const val KEPT_CHARS = "/?:@!$&()*+,;="

        private fun canonicalPart(s: String, inPath: Boolean): String {
            val sb = StringBuilder(s.length + 8)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '%' && i + 2 < s.length && s[i + 1].isHex() && s[i + 2].isHex() -> {
                        val b = s.substring(i + 1, i + 3).toInt(16)
                        val d = b.toChar()
                        if (b < 0x80 && (d.isAsciiLetterOrDigit() || d in "-._~")) sb.append(d)
                        else sb.append('%').append(s.substring(i + 1, i + 3).uppercase())
                        i += 3
                        continue
                    }
                    c == '\\' && inPath -> sb.append('/')
                    c.isAsciiLetterOrDigit() || c in "-._~" || c in KEPT_CHARS -> sb.append(c)
                    else -> {
                        // Everything else, a lone '%' included, as UTF-8 escapes (a surrogate pair is one character).
                        val end = if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) i + 2 else i + 1
                        for (byte in s.substring(i, end).toByteArray(Charsets.UTF_8))
                            sb.append('%').append(HEX[(byte.toInt() shr 4) and 15]).append(HEX[byte.toInt() and 15])
                        i = end
                        continue
                    }
                }
                i++
            }
            return sb.toString()
        }

        private const val HEX = "0123456789ABCDEF"

        private const val USERINFO_CHARS = "-._~!$&'()*+,;=:%"

        /**
         * Whether [u] is an http(s) URL whose host part (between "://" and the first '/', '?' or '#') every parser
         * reads alike: at most one '@'; user info of RFC 3986 characters; a host of ASCII letters, digits, '-', '.'
         * and '_' or an IPv6 literal of hex digits, ':' and '.'; a port of 1 to 5 digits. A backslash, a tab, a '%' in
         * the host or a character outside ASCII would let Android's HTTP stack or the browser's cookie store see
         * another host than the relay's checks did.
         */
        internal fun plainAuthority(u: String): Boolean {
            if (!Urls.isHttp(u)) return false
            val auth = Urls.origin(u).substringAfter("://")
            val at = auth.indexOf('@')
            if (at != auth.lastIndexOf('@')) return false
            if (at >= 0) {
                val user = auth.substring(0, at)
                for ((i, c) in user.withIndex()) {
                    if (c.isAsciiLetterOrDigit() || c in USERINFO_CHARS) {
                        if (c == '%' && !(i + 2 < user.length && user[i + 1].isHex() && user[i + 2].isHex())) return false
                    } else return false
                }
            }
            val hostPort = auth.substring(at + 1)
            val host: String
            val port: String?
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) return false
                host = hostPort.substring(1, close)
                if (host.isEmpty() || host.any { !(it.isHex() || it == ':' || it == '.') }) return false
                val after = hostPort.substring(close + 1)
                port = if (after.isEmpty()) null else if (after.startsWith(":")) after.substring(1) else return false
            } else {
                host = hostPort.substringBefore(':')
                port = if (':' in hostPort) hostPort.substringAfter(':') else null
                if (host.isEmpty() || host.any { !(it.isAsciiLetterOrDigit() || it == '-' || it == '.' || it == '_') }) return false
            }
            if (port != null) {
                if (port.isEmpty() || port.length > 5 || port.any { it !in '0'..'9' }) return false
                if (port.toInt() !in 1..65535) return false
            }
            return true
        }

        private fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
        private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        /**
         * Whether [a] is on the local network or the device itself: loopback, link-local, private (RFC 1918, IPv6
         * unique-local and site-local), carrier-grade NAT (100.64/10), unspecified, multicast or reserved.
         * An IPv6 address that stands for an IPv4 one (NAT64, 6to4, IPv4-compatible) is as local as that one.
         */
        fun isLocalAddress(a: InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return true
            val b = a.address
            val x = b[0].toInt() and 0xff
            return when (a) {
                is Inet4Address -> {
                    val y = b[1].toInt() and 0xff
                    x == 0 || x >= 240 || (x == 100 && y in 64..127)
                }
                is Inet6Address -> (x and 0xfe) == 0xfc || embeddedV4(b)?.let { isLocalAddress(InetAddress.getByAddress(it)) } == true
                else -> false
            }
        }

        /**
         * The IPv4 address inside the IPv6 address [b]: NAT64 (64:ff9b::/96, and 64:ff9b:1::/48 with it in the last four
         * bytes), 6to4 (2002::/16) or IPv4-compatible (::/96); null for any other. A NAT64 prefix of the network's own can't
         * be told from other addresses.
         */
        private fun embeddedV4(b: ByteArray): ByteArray? {
            fun starts(vararg p: Int) = p.indices.all { (b[it].toInt() and 0xff) == p[it] }
            fun zero(from: Int, to: Int) = (from until to).all { b[it].toInt() == 0 }
            return when {
                starts(0x20, 0x02) -> b.copyOfRange(2, 6)
                starts(0, 0x64, 0xff, 0x9b) && (zero(4, 12) || starts(0, 0x64, 0xff, 0x9b, 0, 1)) -> b.copyOfRange(12, 16)
                zero(0, 12) -> b.copyOfRange(12, 16)
                else -> null
            }
        }

        private val rng = SecureRandom()
        private fun randomId(): String {
            val a = "abcdefghijkmnopqrstuvwxyz23456789"
            return (1..20).map { a[rng.nextInt(a.length)] }.joinToString("")
        }

        private fun readUpTo(input: InputStream, buf: ByteArray): Int {
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            return n
        }

        private fun readAll(input: InputStream, limit: Int): ByteArray {
            val bo = ByteArrayOutputStream()
            val buf = ByteArray(65536)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                bo.write(buf, 0, r)
                if (bo.size() > limit) throw IOException("manifest too large")
            }
            return bo.toByteArray()
        }

        private fun reason(code: Int) = when (code) {
            200 -> "OK"; 204 -> "No Content"; 206 -> "Partial Content"; 302 -> "Found"; 304 -> "Not Modified"
            400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
            416 -> "Range Not Satisfiable"; 502 -> "Bad Gateway"; else -> "Status"
        }
    }
}
