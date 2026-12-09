// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A relay session fetches only from its own cast. Whoever learns a relay URL (it travels in plain HTTP on the Wi-Fi)
 * must not be able to use it to read other sites with the browser's cookies or to reach devices on the local network.
 */
class RelaySessionTest {
    private val seen = CopyOnWriteArrayList<String>()
    private val jarAsked = CopyOnWriteArrayList<String>()
    private lateinit var cast: FakeHttp
    private lateinit var other: FakeHttp
    private lateinit var relay: RelayServer

    @Before fun setUp() {
        cast = FakeHttp { _, path, h ->
            seen += "cast $path cookie=${h["cookie"]}"
            when (path) {
                "/master.m3u8" -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nmedia.m3u8\n".toByteArray())
                "/media.m3u8" -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    ("#EXTM3U\n#EXTINF:10,\nseg0.ts\n#EXTINF:10,\nhttp://localhost:${other.port}/cdn/seg1.ts\n#EXT-X-ENDLIST\n").toByteArray())
                "/seg0.ts" -> FakeHttp.Resp(200, "video/mp2t", ByteArray(100))
                "/away.mp4" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "http://localhost:${other.port}/cdn/film.mp4"))
                else -> FakeHttp.Resp(404, "text/plain", "nope".toByteArray())
            }
        }
        other = FakeHttp { _, path, h ->
            seen += "other $path cookie=${h["cookie"]}"
            FakeHttp.Resp(200, if (path.endsWith(".ts")) "video/mp2t" else "video/mp4", "private bytes".toByteArray())
        }
        relay = RelayServer()
        relay.start(0)
    }

    @After fun tearDown() { relay.stop(); cast.close(); other.close() }

    private val castBase get() = "http://127.0.0.1:${cast.port}"
    private val hp get() = "127.0.0.1:${relay.port}"

    /** A session opened as the tablet opens one: the page's headers (with its own Cookie) and the browser's cookie jar. */
    private fun session(): RelayServer.Session {
        val jar = mapOf("localhost:${other.port}" to "webmail=JAR-SECRET", "127.0.0.1:${cast.port}" to "player=CAST-OK")
        return relay.open(mapOf("Referer" to "https://video.example/watch", "Cookie" to "page_login=PAGE-SECRET")) { u ->
            jarAsked += u
            jar[URL(u).authority]
        }
    }

    private fun get(url: String): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        val code = c.responseCode
        val body = (if (code >= 400) c.errorStream else c.inputStream)?.readBytes() ?: ByteArray(0)
        return code to body
    }

    /** The URL an attacker builds from a sniffed relay URL: same session id, another upstream. */
    private fun forged(s: RelayServer.Session, upstream: String) = RelayServer.relayUrl(hp, s.id, upstream)

    @Test fun anotherHostIsRefusedWithoutContactOrCookie() {
        val s = session()
        assertEquals(404, get(relay.url(hp, s, "$castBase/nothing-here")).first) // the cast itself is served
        for (target in listOf("http://localhost:${other.port}/mail/inbox", "http://127.0.0.1:${other.port}/admin")) {
            val (code, body) = get(forged(s, target))
            assertEquals(target, 403, code)
            assertFalse(String(body).contains("private"))
        }
        assertTrue(seen.toString(), seen.none { it.startsWith("other") })
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun playlistHostsArePartOfTheCast() {
        val s = session()
        val (code, master) = get(relay.url(hp, s, "$castBase/master.m3u8"))
        assertEquals(200, code)
        val media = get(String(master).lines().first { it.startsWith("http") }).second.let { String(it) }
        val segs = media.lines().filter { it.startsWith("http") }
        assertEquals(2, segs.size)
        assertEquals(200, get(segs[0]).first)
        // A host the playlist names is fetched, with the browser's cookies for it but never the page's own Cookie.
        val (c1, b1) = get(segs[1])
        assertEquals(200, c1)
        assertEquals("private bytes", String(b1))
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=webmail=JAR-SECRET"))
        assertTrue(seen.toString(), seen.none { it.contains("PAGE-SECRET") })
    }

    @Test fun redirectTargetJoinsTheCast() {
        val s = session()
        assertEquals(403, get(forged(s, "http://localhost:${other.port}/cdn/film.mp4")).first)
        // A redirect of an allowed fetch is followed (with the browser's cookies for its host), and its host is part
        // of the cast from then on (a DASH manifest that moved is asked for again at its new place).
        val (code, body) = get(relay.url(hp, s, "$castBase/away.mp4"))
        assertEquals(200, code)
        assertEquals("private bytes", String(body))
        assertTrue(seen.toString(), seen.contains("other /cdn/film.mp4 cookie=webmail=JAR-SECRET"))
        assertEquals(200, get(forged(s, "http://localhost:${other.port}/cdn/film.mp4")).first)
    }

    @Test fun pageCookieGoesOnlyToThePageAndTheStream() {
        val s = relay.open(mapOf("Referer" to "https://video.example/watch", "Cookie" to "page_login=PAGE-SECRET")) { null }
        assertEquals(200, get(relay.url(hp, s, "$castBase/master.m3u8")).first)
        assertTrue(seen.toString(), seen.contains("cast /master.m3u8 cookie=page_login=PAGE-SECRET"))
        val media = String(get(relay.url(hp, s, "$castBase/media.m3u8")).second)
        assertEquals(200, get(media.lines().last { it.startsWith("http") }).first)
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=null"))
    }

    @Test fun localNetworkIsRefusedWhenTheCastIsOnTheInternet() {
        // The cast's host counts as a public address; "localhost" stays what it is.
        relay.resolve = { h ->
            if (h == "127.0.0.1") listOf(InetAddress.getByAddress(h, byteArrayOf(203.toByte(), 0, 113, 7)))
            else InetAddress.getAllByName(h).toList()
        }
        val s = session()
        val media = String(get(relay.url(hp, s, "$castBase/media.m3u8")).second)
        val segs = media.lines().filter { it.startsWith("http") }
        assertEquals(200, get(segs[0]).first)
        assertEquals(403, get(segs[1]).first) // named by the playlist, but on the local network
        assertEquals(403, get(relay.url(hp, s, "$castBase/away.mp4")).first) // a redirect into the local network
        assertTrue(seen.toString(), seen.none { it.startsWith("other") })
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun localNetworkIsFineWhenTheCastIsOnIt() {
        val s = session()
        val media = String(get(relay.url(hp, s, "$castBase/media.m3u8")).second)
        assertEquals(200, get(media.lines().last { it.startsWith("http") }).first)
    }

    @Test fun localAddresses() {
        fun v4(vararg b: Int) = InetAddress.getByAddress(ByteArray(4) { b[it].toByte() })
        fun a(s: String) = InetAddress.getByName(s)
        val local = listOf(v4(127, 0, 0, 1), v4(10, 9, 8, 7), v4(172, 16, 0, 9), v4(192, 168, 77, 9), v4(169, 254, 1, 9),
            v4(100, 64, 0, 9), v4(0, 0, 0, 0), v4(224, 0, 0, 251), v4(255, 255, 255, 255),
            a("::1"), a("fe80::9"), a("fd00::9"), InetAddress.getByAddress(ByteArray(16) { i ->
                when (i) { 10, 11 -> -1; 12 -> 192.toByte(); 13 -> 168.toByte(); 14 -> 77; 15 -> 9; else -> 0 }
            }))
        for (x in local) assertTrue(x.toString(), RelayServer.isLocalAddress(x))
        val public = listOf(v4(203, 0, 113, 7), v4(198, 51, 100, 9), v4(100, 128, 0, 9), v4(172, 32, 0, 9), a("2001:db8::9"))
        for (x in public) assertFalse(x.toString(), RelayServer.isLocalAddress(x))
    }

    @Test fun endpoints() {
        assertEquals("cdn.example:443", RelayServer.endpoint("https://cdn.example/a"))
        assertEquals("cdn.example:443", RelayServer.endpoint("https://user@CDN.example:443/a?b"))
        assertEquals("cdn.example:80", RelayServer.endpoint("http://cdn.example/a"))
        assertEquals("cdn.example:8080", RelayServer.endpoint("http://cdn.example:8080"))
        assertEquals("[::1]:8080", RelayServer.endpoint("http://[::1]:8080/x"))
        assertEquals("[::1]:80", RelayServer.endpoint("http://[::1]/x"))
    }

    @Test fun idleSessionEnds() {
        var now = 1_000_000L
        relay.clock = { now }
        val s = session()
        val u = relay.url(hp, s, "$castBase/seg0.ts")
        now += relay.idleLimitMs - 1
        assertEquals(200, get(u).first) // a long pause, then playback goes on
        now += relay.idleLimitMs + 1
        assertEquals(404, get(u).first)
        assertTrue(seen.toString(), seen.count { it.startsWith("cast /seg0.ts") } == 1)
    }

    @Test fun tooManyHeadersCloseTheConnection() {
        val s = session()
        val path = relay.url(hp, s, "$castBase/seg0.ts").substringAfter(hp)
        fun ask(headers: String): String = Socket("127.0.0.1", relay.port).use { sock ->
            sock.soTimeout = 5000
            sock.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $hp\r\n${headers}Connection: close\r\n\r\n".toByteArray())
            try { String(sock.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (e: IOException) { "" }
        }
        assertTrue(ask((1..50).joinToString("") { "X-H$it: v\r\n" }).startsWith("HTTP/1.1 200"))
        assertFalse(ask((1..101).joinToString("") { "X-H$it: v\r\n" }).startsWith("HTTP/1.1 200"))
        val big = "x".repeat(4000)
        assertFalse(ask((1..9).joinToString("") { "X-H$it: $big\r\n" }).startsWith("HTTP/1.1 200"))
        assertEquals(1, seen.count { it.startsWith("cast /seg0.ts") })
    }

    @Test fun slowRequestHeadIsCutOff() {
        relay.headDeadlineMs = 200
        val done = CountDownLatch(1)
        Socket("127.0.0.1", relay.port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            out.write("GET /x/".toByteArray())
            // One byte now and then: each read is quick, only the whole head takes too long.
            val drip = thread(isDaemon = true) {
                try {
                    while (!done.await(50, TimeUnit.MILLISECONDS)) { out.write('a'.code); out.flush() }
                } catch (_: Exception) {}
            }
            try {
                assertEquals(-1, sock.getInputStream().read())
            } catch (e: SocketTimeoutException) {
                fail("the relay kept a dripping request head open")
            } catch (_: IOException) {
                // reset by the relay: cut off as well
            } finally {
                done.countDown()
                drip.join(2000)
            }
        }
    }

    @Test fun extraConnectionsAreRefused() {
        val idle = (1..RelayServer.MAX_CONNECTIONS).map { Socket("127.0.0.1", relay.port) }
        try {
            Socket("127.0.0.1", relay.port).use { sock ->
                sock.soTimeout = 5000
                val answer = try { String(sock.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (e: SocketTimeoutException) { null }
                assertTrue("an extra connection was kept waiting", answer != null && answer.startsWith("HTTP/1.1 503"))
            }
        } finally { idle.forEach { it.close() } }
    }

    @Test fun unseededSessionFetchesNothing() {
        val s = relay.open(emptyMap())
        assertEquals(403, get(forged(s, "$castBase/seg0.ts")).first)
        assertNull(seen.firstOrNull())
    }
}
