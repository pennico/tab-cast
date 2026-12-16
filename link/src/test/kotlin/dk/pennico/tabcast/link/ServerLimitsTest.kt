// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import org.junit.After
import org.junit.Assume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Raw HTTP over a socket: the status code of the answer, or -1 when the server closed without one. */
private fun rawStatus(port: Int, request: String, timeoutMs: Int = 3000): Int = Socket("127.0.0.1", port).use { s ->
    s.soTimeout = timeoutMs
    s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
    val line = try { s.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine() } catch (e: IOException) { null }
    line?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: -1
}

/** True when the server closes [s] (end of stream or reset) within [ms]; false when it is still open then. */
private fun closedWithin(s: Socket, ms: Int): Boolean {
    s.soTimeout = ms
    return try {
        while (true) { if (s.getInputStream().read() < 0) return true }
        @Suppress("UNREACHABLE_CODE") false
    } catch (e: java.net.SocketTimeoutException) { false } catch (e: IOException) { true }
}

/** A connection from the local address [from] (127.0.0.x); the test is skipped where only 127.0.0.1 works. */
private fun connectFrom(from: String, port: Int): Socket = try {
    Socket(InetAddress.getByName("127.0.0.1"), port, InetAddress.getByName(from), 0)
} catch (e: IOException) {
    Assume.assumeNoException("this system has no loopback address $from", e)
    throw e
}

private fun statusOf(s: Socket, request: String): Int {
    s.soTimeout = 3000
    s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
    val line = try { s.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine() } catch (e: IOException) { null }
    return line?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: -1
}

private fun waitFor(ms: Long = 5000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
    return cond()
}

class MiniHttpLimitsTest {
    private val servers = ArrayList<MiniHttp>()
    @After fun stop() { servers.forEach { it.stop() } }

    private fun server(handler: (MiniHttp.Req) -> MiniHttp.Resp = { r -> MiniHttp.Resp.text(200, "ok ${r.method}") }): MiniHttp =
        MiniHttp(0, handler).also { it.start(); servers += it }

    /** A client that resets the connection while its answer is written must not end the app (Android kills it on an uncaught exception). */
    @Test fun writeErrorsStayInTheirThread() {
        val uncaught = CopyOnWriteArrayList<String>()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught += "${t.name}: $e" }
        try {
            for (size in listOf(20_000, 2_000_000)) {
                val body = ByteArray(size)
                val reset = CountDownLatch(1)
                val answered = CountDownLatch(3)
                val h = server { _ -> reset.await(3, TimeUnit.SECONDS); answered.countDown(); MiniHttp.Resp(200, "text/html", body) }
                repeat(3) {
                    val s = Socket("127.0.0.1", h.localPort)
                    s.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray()); s.getOutputStream().flush()
                    Thread.sleep(50)
                    s.setSoLinger(true, 0); s.close()   // a reset before the answer is written
                }
                reset.countDown()
                assertTrue(answered.await(3, TimeUnit.SECONDS))
                Thread.sleep(300)   // the writes fail right after the handler returns
                assertEquals(200, rawStatus(h.localPort, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"))
            }
        } finally { Thread.setDefaultUncaughtExceptionHandler(old) }
        assertEquals(emptyList<String>(), uncaught)
    }

    /** accept() can fail for a moment (too many open files, a connection gone already): the server goes on listening. */
    @Test fun aFailedAcceptDoesNotEndTheServer() {
        val fails = java.util.concurrent.atomic.AtomicInteger(2)
        val h = MiniHttp(0, { MiniHttp.Resp.text(200, "ok") }).also { servers += it }
        h.newServerSocket = {
            object : java.net.ServerSocket() {
                override fun accept(): Socket = if (fails.getAndDecrement() > 0) throw java.net.SocketException("Too many open files") else super.accept()
            }
        }
        h.start()
        assertEquals(200, rawStatus(h.localPort, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"))
        assertTrue(fails.get() < 0)
    }

    /** Errors that stay don't spin or fill the log, and a closed socket ends the wait. */
    @Test fun acceptIsTriedAgainAfterAPauseUntilTheSocketCloses() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CountDownLatch(1)
        val ss = object : java.net.ServerSocket() {
            override fun accept(): Socket { calls.incrementAndGet(); throw java.net.SocketException("Too many open files") }
        }
        Thread { if (ss.acceptNext(log = { logs += it }, pauseMs = 50) == null) ended.countDown() }.start()
        assertTrue(waitFor { calls.get() >= 3 })
        assertEquals(1L, ended.count)
        ss.close()
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertEquals(logs.toString(), 1, logs.size)
    }

    /** Only names a local network gives the TV are served: a web site's name pointed at the TV (DNS rebinding) is not. */
    @Test fun hostMustBeALocalName() {
        val h = server()
        fun get(host: String) = rawStatus(h.localPort, "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
        for (ok in listOf("127.0.0.1", "192.0.2.10:46897", "[::1]:46897", "localhost:46897", "tv",
                "living-room-tv.local:46897", "tv.home.arpa", "TV.LOCAL")) assertEquals(ok, 200, get(ok))
        for (bad in listOf("rebind.attacker.example", "rebind.attacker.example:46897", "127.0.0.1.attacker.example",
                "example.com", "999.1.1.1", "tv.local.example.com")) assertEquals(bad, 421, get(bad))
        // HTTP/1.0 clients may send no Host at all
        assertEquals(200, rawStatus(h.localPort, "GET / HTTP/1.0\r\n\r\n"))
    }

    @Test fun postsMustBeSameOriginAndJson() {
        val h = server()
        fun post(headers: String, body: String) = rawStatus(h.localPort,
            "POST /api/x HTTP/1.1\r\nHost: 192.0.2.10:46897\r\n${headers}Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        assertEquals(200, post("Content-Type: application/json\r\n", "{}"))
        assertEquals(200, post("Origin: http://192.0.2.10:46897\r\nContent-Type: application/json; charset=utf-8\r\n", "{}"))
        assertEquals(403, post("Origin: http://attacker.example\r\nContent-Type: application/json\r\n", "{}"))
        assertEquals(403, post("Origin: null\r\nContent-Type: application/json\r\n", "{}"))
        assertEquals(415, post("Content-Type: text/plain\r\n", """{"pin":"123456"}"""))
        assertEquals(415, post("", """{"pin":"123456"}"""))
        assertEquals(200, post("", ""))                         // an empty POST needs no type
        // GETs are not affected by Origin or type
        assertEquals(200, rawStatus(h.localPort, "GET / HTTP/1.1\r\nHost: 192.0.2.10\r\nOrigin: http://attacker.example\r\nConnection: close\r\n\r\n"))
        // the checks can be turned off by the app
        h.sameOriginPosts = false; h.jsonPosts = false
        assertEquals(200, post("Origin: http://attacker.example\r\nContent-Type: text/plain\r\n", "{}"))
    }

    /** A request that drips in is cut off at its deadline, not kept for 20 s per byte. */
    @Test fun aDrippingRequestIsCutOff() {
        val h = MiniHttp(0, { MiniHttp.Resp.text(200, "ok") }).also { it.headMs = 300; it.start(); servers += it }
        Socket("127.0.0.1", h.localPort).use { s ->
            val o = s.getOutputStream()
            var closed = false
            val t0 = System.nanoTime()
            // one byte every 50 ms: each read gets a byte long before any timeout, only the deadline ends it
            for (c in "GET / HTTP/1.1\r\nX-Slow: " + "a".repeat(200)) {
                try { o.write(c.code); o.flush() } catch (e: IOException) { closed = true; break }
                if (closedWithin(s, 50)) { closed = true; break }
            }
            assertTrue("still open after ${(System.nanoTime() - t0) / 1_000_000} ms", closed)
        }
    }

    /** Idle kept-alive connections end after a short time, and more connections than threads get 503 at once. */
    @Test fun connectionsAreBounded() {
        val h = server()
        val per = MiniHttp.MAX_PER_ADDRESS
        val held = (0 until MiniHttp.MAX_CONNECTIONS).map {
            connectFrom("127.0.0.${2 + it / per}", h.localPort).also { s -> s.getOutputStream().write("G".toByteArray()); s.getOutputStream().flush() }
        }
        try {
            assertTrue(waitFor { h.openConnections == MiniHttp.MAX_CONNECTIONS })
            connectFrom("127.0.0.${3 + MiniHttp.MAX_CONNECTIONS / per}", h.localPort).use { s ->
                assertEquals(503, statusOf(s, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"))
            }
        } finally { held.forEach { it.close() } }
        assertTrue(waitFor { h.openConnections == 0 })
        assertEquals(200, rawStatus(h.localPort, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"))
        // a kept-alive connection with nothing more to ask is closed after the idle time
        val idle = MiniHttp(0, { MiniHttp.Resp.text(200, "ok") }).also { it.idleMs = 200; it.start(); servers += it }
        Socket("127.0.0.1", idle.localPort).use { s ->
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            val inp = s.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\nok")) head.append(inp.read().toChar())
            assertTrue(closedWithin(s, 3000))
        }
    }

    /** One device can't take every connection: past its share it gets 503, another phone is still served. */
    @Test fun oneDeviceGetsItsShare() {
        val h = server()
        val held = (1..MiniHttp.MAX_PER_ADDRESS).map { connectFrom("127.0.0.2", h.localPort) }
        try {
            assertTrue(waitFor { h.openConnections == MiniHttp.MAX_PER_ADDRESS })
            connectFrom("127.0.0.2", h.localPort).use { s -> assertEquals(503, statusOf(s, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")) }
            connectFrom("127.0.0.3", h.localPort).use { s ->
                assertEquals(200, statusOf(s, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"))
            }
        } finally { held.forEach { it.close() } }
    }

    /** A client that sends requests and never reads the answers is cut off once an answer can't be written in time. */
    @Test fun aClientThatDoesntReadIsCutOff() {
        val body = ByteArray(16 shl 20)
        val h = MiniHttp(0, { MiniHttp.Resp(200, "text/html", body) }).also { it.writeMs = 200; it.start(); servers += it }
        val s = Socket().apply { receiveBufferSize = 4096; connect(java.net.InetSocketAddress("127.0.0.1", h.localPort)) }
        s.use {
            it.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".repeat(3).toByteArray())
            assertTrue(waitFor { h.openConnections == 1 })
            assertTrue("the connection stayed while nothing was read", waitFor { h.openConnections == 0 })
        }
    }

    @Test fun localNames() {
        assertTrue(MiniHttp.isLocalName("198.51.100.7"))
        assertTrue(MiniHttp.isLocalName("::1"))
        assertTrue(MiniHttp.isLocalName("fd00::1"))
        assertTrue(MiniHttp.isLocalName("tv.lan"))
        assertTrue(MiniHttp.isLocalName("tv.internal"))
        assertFalse(MiniHttp.isLocalName(""))
        assertFalse(MiniHttp.isLocalName("evil.example"))
        assertFalse(MiniHttp.isLocalName("1.2.3.4.nip.io"))
        assertFalse(MiniHttp.isLocalName("xn--tv.example"))
        assertEquals("::1", MiniHttp.hostOnly("[::1]:80"))
        assertEquals("tv.local", MiniHttp.hostOnly("tv.local:46897"))
    }
}

class FileServerLimitsTest {
    private val servers = ArrayList<FileServer>()
    @After fun stop() { servers.forEach { it.stop() } }

    private fun server(): FileServer = FileServer().also { it.start(0); servers += it }

    @Test fun requestHeadsAreBounded() {
        val f = server()
        val many = (1..101).joinToString("") { "X-$it: a\r\n" }
        assertEquals(-1, rawStatus(f.port, "GET /f/none/x HTTP/1.1\r\n$many\r\n"))
        val big = (1..40).joinToString("") { "X-$it: ${"a".repeat(1000)}\r\n" }
        assertEquals(-1, rawStatus(f.port, "GET /f/none/x HTTP/1.1\r\n$big\r\n"))
        val fine = (1..50).joinToString("") { "X-$it: a\r\n" }
        assertEquals(404, rawStatus(f.port, "GET /f/none/x HTTP/1.1\r\n${fine}Connection: close\r\n\r\n"))
    }

    @Test fun aDrippingHeadIsCutOff() {
        val f = server().also { it.headDeadlineMs = 300 }
        Socket("127.0.0.1", f.port).use { s ->
            val o = s.getOutputStream()
            var closed = false
            for (c in "GET /f/none/x HTTP/1.1\r\nX-Slow: " + "a".repeat(200)) {
                try { o.write(c.code); o.flush() } catch (e: IOException) { closed = true; break }
                if (closedWithin(s, 50)) { closed = true; break }
            }
            assertTrue(closed)
        }
    }

    /** A file of [size] zero bytes. */
    private class Zeros(override val size: Long) : FileServer.Source {
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int =
            if (pos >= size) -1 else minOf(len.toLong(), size - pos).toInt().also { buf.fill(0, off, off + it) }
    }

    @Test fun connectionsAreBounded() {
        val f = server().also { it.idleWaitMs = 60_000 }
        val per = FileServer.MAX_PER_ADDRESS
        val held = (0 until FileServer.MAX_CONNECTIONS).map { connectFrom("127.0.0.${2 + it / per}", f.port) }
        try {
            assertTrue(waitFor { f.openConnections == FileServer.MAX_CONNECTIONS })
            connectFrom("127.0.0.${3 + FileServer.MAX_CONNECTIONS / per}", f.port).use { s ->
                assertEquals(503, statusOf(s, "GET /f/none/x HTTP/1.1\r\n\r\n"))
            }
        } finally { held.forEach { it.close() } }
        assertTrue(waitFor { f.openConnections == 0 })
        assertEquals(404, rawStatus(f.port, "GET /f/none/x HTTP/1.1\r\nConnection: close\r\n\r\n"))
    }

    /** One device can't take every connection: past its share it gets 503, others are still served. */
    @Test fun oneDeviceGetsItsShare() {
        val f = server().also { it.idleWaitMs = 60_000 }
        val held = (1..FileServer.MAX_PER_ADDRESS).map { connectFrom("127.0.0.2", f.port) }
        try {
            assertTrue(waitFor { f.openConnections == FileServer.MAX_PER_ADDRESS })
            connectFrom("127.0.0.2", f.port).use { s -> assertEquals(503, statusOf(s, "GET /f/none/x HTTP/1.1\r\n\r\n")) }
            connectFrom("127.0.0.3", f.port).use { s ->
                assertEquals(404, statusOf(s, "GET /f/none/x HTTP/1.1\r\nConnection: close\r\n\r\n"))
            }
        } finally { held.forEach { it.close() } }
    }

    /** The device a film was cast to (it asked for its path) is served while others hold every connection. */
    @Test fun theDeviceAFilmWasCastToIsAlwaysServed() {
        val f = server().also { it.idleWaitMs = 60_000 }
        val e = f.add("film.mp4", "video/mp4", Zeros(1000))
        val get = "GET ${e.path} HTTP/1.1\r\nRange: bytes=0-9\r\nConnection: close\r\n\r\n"
        connectFrom("127.0.0.9", f.port).use { s -> assertEquals(206, statusOf(s, get)) }
        val per = FileServer.MAX_PER_ADDRESS
        val held = (0 until FileServer.MAX_CONNECTIONS).map { connectFrom("127.0.0.${2 + it / per}", f.port) }
        try {
            assertTrue(waitFor { f.openConnections == FileServer.MAX_CONNECTIONS })
            connectFrom("127.0.0.${3 + FileServer.MAX_CONNECTIONS / per}", f.port).use { s ->
                assertEquals(503, statusOf(s, "GET /f/none/x HTTP/1.1\r\n\r\n"))
            }
            for (i in 1..FileServer.MAX_PER_ADDRESS + 1) connectFrom("127.0.0.9", f.port).use { s -> assertEquals("try $i", 206, statusOf(s, get)) }
        } finally { held.forEach { it.close() } }
    }

    /** A connection that sends nothing holds its place for seconds, not a minute. */
    @Test fun aSilentConnectionEndsSoon() {
        val f = server().also { it.idleWaitMs = 200 }
        Socket("127.0.0.1", f.port).use { s -> assertTrue("still open", closedWithin(s, 3000)) }
        assertTrue(waitFor { f.openConnections == 0 })
    }

    /** A client that asks for a film and never reads is cut off once the answer stops moving, not kept for ever. */
    @Test fun aClientThatStopsReadingIsCutOff() {
        val f = server().also { it.writeStallMs = 200 }
        val e = f.add("film.mp4", "video/mp4", Zeros(256L shl 20))
        val s = Socket().apply { receiveBufferSize = 4096; connect(java.net.InetSocketAddress("127.0.0.1", f.port)) }
        s.use {
            it.getOutputStream().write("GET ${e.path} HTTP/1.1\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            assertTrue(waitFor { f.openConnections == 1 && e.bytesServed.get() > 0 })
            assertTrue("the stalled answer kept its connection (${e.bytesServed.get()} bytes out)", waitFor { f.openConnections == 0 })
            assertTrue(e.bytesServed.get() < 256L shl 20)
        }
    }
}
