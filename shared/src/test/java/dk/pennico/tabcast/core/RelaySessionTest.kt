// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
    /** The credential headers each server received: "<server> <path> auth=… token=…". */
    private val creds = CopyOnWriteArrayList<String>()
    private lateinit var cast: FakeHttp
    private lateinit var other: FakeHttp
    private lateinit var relay: RelayServer

    @Before fun setUp() {
        cast = FakeHttp { _, path, h ->
            seen += "cast $path cookie=${h["cookie"]}"
            creds += "cast $path auth=${h["authorization"]} token=${h["x-auth-token"]}"
            when (path) {
                "/master.m3u8" -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nmedia.m3u8\n".toByteArray())
                "/media.m3u8" -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    ("#EXTM3U\n#EXTINF:10,\nseg0.ts\n#EXTINF:10,\nhttp://localhost:${other.port}/cdn/seg1.ts\n#EXT-X-ENDLIST\n").toByteArray())
                "/seg0.ts" -> FakeHttp.Resp(200, "video/mp2t", ByteArray(100))
                "/away.mp4" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "http://localhost:${other.port}/cdn/film.mp4"))
                "/moved.m3u8" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "http://localhost:${other.port}/cdn/list.m3u8"))
                "/moved.mpd" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "http://localhost:${other.port}/cdn/stream.mpd"))
                "/bent.mp4" -> FakeHttp.Resp(302, "text/plain", ByteArray(0),
                    mapOf("Location" to "http://localhost:${other.port}\\@127.0.0.1:${cast.port}/seg0.ts"))
                "/ftp.mp4" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "ftp://ftp.example/film.mp4"))
                // The same host on another port (as http -> https would be).
                "/hop.m3u8" -> FakeHttp.Resp(302, "text/plain", ByteArray(0), mapOf("Location" to "http://127.0.0.1:${other.port}/cdn/list.m3u8"))
                // Playlists the cast never named, as anyone could put them on a host where uploads are possible.
                "/upload/x.m3u8" -> FakeHttp.Resp(200, "text/plain",
                    "#EXTM3U\n#EXTINF:1,\nhttp://localhost:${other.port}/mail/u/0/\n".toByteArray())
                // A master playlist that writes its variants' addresses in a form a browser cleans up before asking.
                "/odd/master.m3u8" -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nhttp://localhost:${other.port}/hls/720p vidéo.m3u8\n" +
                        "#EXT-X-STREAM-INF:BANDWIDTH=2000\nhttp://localhost:${other.port}/hls/a/../1080p.m3u8?t='x'\n").toByteArray())
                "/upload/master.m3u8" -> FakeHttp.Resp(200, "text/plain",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nhttp://localhost:${other.port}/cdn/v.m3u8\n".toByteArray())
                else -> FakeHttp.Resp(404, "text/plain", "nope".toByteArray())
            }
        }
        other = FakeHttp { _, path, h ->
            seen += "other $path cookie=${h["cookie"]}"
            creds += "other $path auth=${h["authorization"]} token=${h["x-auth-token"]}"
            when {
                // A playlist on another host that names yet another one (the same server under its address).
                path.substringBefore('?').endsWith(".m3u8") -> FakeHttp.Resp(200, "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXTINF:10,\nhttp://127.0.0.1:${other.port}/cdn/seg1.ts\n#EXT-X-ENDLIST\n".toByteArray())
                path.endsWith(".mpd") -> FakeHttp.Resp(200, "application/dash+xml",
                    "<MPD><Period><BaseURL>dash/</BaseURL><SegmentTemplate media=\"\$Number\$.m4s\"/></Period></MPD>".toByteArray())
                else -> FakeHttp.Resp(200, if (path.endsWith(".ts")) "video/mp2t" else "video/mp4", "private bytes".toByteArray())
            }
        }
        relay = RelayServer()
        relay.start(0)
    }

    @After fun tearDown() { relay.stop(); cast.close(); other.close() }

    private val castBase get() = "http://127.0.0.1:${cast.port}"
    private val hp get() = "127.0.0.1:${relay.port}"

    /** A session opened as the tablet opens one: the page's headers (with its own Cookie) and the browser's cookie jar. */
    private fun session(extra: Map<String, String> = emptyMap()): RelayServer.Session {
        val jar = mapOf("localhost:${other.port}" to "webmail=JAR-SECRET", "127.0.0.1:${cast.port}" to "player=CAST-OK",
            "127.0.0.1:${other.port}" to "bank=JAR-SECRET-2")
        return relay.open(mapOf("Referer" to "https://video.example/watch", "Cookie" to "page_login=PAGE-SECRET") + extra) { u ->
            jarAsked += u
            jar[URL(u).authority]
        }
    }

    private fun get(url: String): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.readTimeout = 20_000 // a relay that no longer answers fails the test instead of holding it up
        val code = c.responseCode
        val body = (if (code >= 400) c.errorStream else c.inputStream)?.readBytes() ?: ByteArray(0)
        return code to body
    }

    /** Sends one request line as it is (no client-side clean-up) and returns the status line. */
    private fun rawStatus(path: String): String = Socket("127.0.0.1", relay.port).use { sock ->
        sock.soTimeout = 5000
        sock.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $hp\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        val text = try { String(sock.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (e: IOException) { "" }
        text.substringBefore("\r\n")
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

    @Test fun redirectIsFollowedWithoutCookiesAndStaysOutOfTheCast() {
        val s = session()
        assertEquals(403, get(forged(s, "http://localhost:${other.port}/cdn/film.mp4")).first)
        // A redirect of an allowed fetch is followed, but its host gets no cookies (an open redirect on the cast's
        // host must not hand out the browser's cookies for any site) and is not part of the cast afterwards.
        val (code, body) = get(relay.url(hp, s, "$castBase/away.mp4"))
        assertEquals(200, code)
        assertEquals("private bytes", String(body))
        assertTrue(seen.toString(), seen.contains("other /cdn/film.mp4 cookie=null"))
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
        assertEquals(403, get(forged(s, "http://localhost:${other.port}/cdn/film.mp4")).first)
        assertEquals(1, seen.count { it.startsWith("other /cdn/film.mp4") })
    }

    /** The page's Authorization and token headers go where its cookies go, never to a host the cast didn't name. */
    @Test fun credentialHeadersStayWithTheCast() {
        val s = session(mapOf("Authorization" to "Bearer PAGE-TOKEN", "X-Auth-Token" to "T0K"))
        assertEquals(200, get(relay.url(hp, s, "$castBase/away.mp4")).first)
        assertTrue(creds.toString(), creds.contains("cast /away.mp4 auth=Bearer PAGE-TOKEN token=T0K"))
        assertTrue(creds.toString(), creds.contains("other /cdn/film.mp4 auth=null token=null"))
        // A playlist on the cast's host that the cast never named: the hosts it names get no credentials either.
        val (code, list) = get(forged(s, "$castBase/upload/x.m3u8"))
        assertEquals(200, code)
        assertEquals(200, get(String(list).lines().first { it.startsWith("http") }).first)
        assertTrue(creds.toString(), creds.contains("other /mail/u/0/ auth=null token=null"))
        assertTrue(creds.toString(), creds.none { it.startsWith("other") && (it.contains("PAGE-TOKEN") || it.contains("T0K")) })
    }

    /** Outside the relay (probing a candidate), a redirect to another origin drops them as a browser does. */
    @Test fun probeRedirectToAnotherOriginDropsCredentials() {
        val f = Http.open("$castBase/away.mp4", mapOf("Authorization" to "Bearer PAGE-TOKEN", "X-Auth-Token" to "T0K"))
        assertEquals(200, f.code)
        f.conn.disconnect()
        assertTrue(creds.toString(), creds.contains("cast /away.mp4 auth=Bearer PAGE-TOKEN token=T0K"))
        assertTrue(creds.toString(), creds.contains("other /cdn/film.mp4 auth=null token=null"))
        assertTrue(Http.isCredential("X-Api-Key") && Http.isCredential("authorization") && !Http.isCredential("Referer"))
    }

    @Test fun playlistBehindARedirectGivesItsHostsNoCookies() {
        val s = session()
        val (code, list) = get(relay.url(hp, s, "$castBase/moved.m3u8"))
        assertEquals(200, code)
        val seg = String(list).lines().first { it.startsWith("http") }
        assertTrue(seg, seg.contains("/http/127.0.0.1:${other.port}/cdn/seg1.ts"))
        // The segment is fetched (the playlist names it), but the playlist came from a redirect to another host, so
        // the hosts it names are not the cast's own: no cookies for them.
        assertEquals(200, get(seg).first)
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=null"))
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun playlistOnTheCastHostThatTheCastNeverNamedGivesNoCookies() {
        val s = session()
        assertEquals(200, get(relay.url(hp, s, "$castBase/master.m3u8")).first)
        // Anyone holding the relay URL may ask for another path on the stream's host. A playlist there names another
        // host: that host is fetched, but it doesn't get the browser's cookies.
        val (code, list) = get(forged(s, "$castBase/upload/x.m3u8"))
        assertEquals(200, code)
        val named = String(list).lines().first { it.startsWith("http") }
        assertTrue(named, named.contains("/http/localhost:${other.port}/mail/u/0/"))
        assertEquals(200, get(named).first)
        assertTrue(seen.toString(), seen.contains("other /mail/u/0/ cookie=null"))
        // Nor does a master playlist there make the playlists it names the cast's own.
        val variant = String(get(forged(s, "$castBase/upload/master.m3u8")).second).lines().first { it.startsWith("http") }
        val seg = String(get(variant).second).lines().first { it.startsWith("http") }
        assertEquals(200, get(seg).first)
        assertTrue(seen.toString(), seen.contains("other /cdn/v.m3u8 cookie=null"))
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=null"))
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun redirectOfTheStreamToItsOwnHostKeepsTheCookies() {
        val s = session()
        val (code, list) = get(relay.url(hp, s, "$castBase/hop.m3u8"))
        assertEquals(200, code)
        // The stream's address moves to the same host on another port: cookies go along, and to what its playlist names.
        assertTrue(seen.toString(), seen.contains("other /cdn/list.m3u8 cookie=bank=JAR-SECRET-2"))
        val seg = String(list).lines().first { it.startsWith("http") }
        assertEquals(200, get(seg).first)
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=bank=JAR-SECRET-2"))
    }

    @Test fun redirectOfAnotherPathOnTheStreamHostGetsNoCookies() {
        val s = session()
        assertEquals(200, get(relay.url(hp, s, "$castBase/seg0.ts")).first)
        // The same redirect, but from a path the cast never named: followed without cookies, and its playlist's hosts
        // get none either.
        val (code, list) = get(forged(s, "$castBase/hop.m3u8"))
        assertEquals(200, code)
        assertTrue(seen.toString(), seen.contains("other /cdn/list.m3u8 cookie=null"))
        assertEquals(200, get(String(list).lines().first { it.startsWith("http") }).first)
        assertTrue(seen.toString(), seen.contains("other /cdn/seg1.ts cookie=null"))
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun sameSite() {
        val s = RelayServer.Session("a", mapOf("Referer" to "https://www.site.example/watch"), { null })
        s.seedCast("https://media.other.example/api/stream/42.m3u8")
        for (u in listOf("https://cdn.site.example/hls/42/master.m3u8", "https://site.example/a", "http://www.site.example:8080/a",
                "https://a.b.site.example/", "http://media.other.example/b", "https://x.media.other.example/c"))
            assertTrue(u, s.sameSite(u))
        for (u in listOf("https://cdn.other.example/a", "https://notsite.example/", "https://site.example.evil.example/",
                "https://evil.example/", "https://example/"))
            assertFalse(u, s.sameSite(u))
        // A single label or an IP address has no subdomains of its own.
        val t = RelayServer.Session("b", mapOf("Referer" to "http://www.localhost/"), { null })
        t.seedCast("http://192.0.2.1/x.m3u8")
        assertTrue(t.sameSite("https://192.0.2.1:8443/y"))
        assertTrue(t.sameSite("https://www.localhost/y"))
        assertFalse(t.sameSite("http://a.192.0.2.1/"))
        assertFalse(t.sameSite("http://cdn.localhost/"))
        // Nor does a name under which other people have their sites.
        for ((page, other) in listOf("https://www.gov.uk/watch" to "https://other.gov.uk/", "https://co.uk/" to "https://shop.co.uk/",
                "https://www.github.io/" to "https://someone.github.io/", "https://pages.dev/a" to "https://someone.pages.dev/"))
            assertFalse(other, RelayServer.Session("c", mapOf("Referer" to page), { null }).sameSite(other))
        // A site below such a name keeps its own subdomains.
        for ((page, own) in listOf("https://www.tv.co.uk/watch" to "https://cdn.tv.co.uk/", "https://me.github.io/" to "https://cdn.me.github.io/"))
            assertTrue(own, RelayServer.Session("d", mapOf("Referer" to page), { null }).sameSite(own))
    }

    @Test fun ownAddresses() {
        assertEquals("https://cdn.example/a/B.m3u8?X=1", RelayServer.ownKey("HTTPS://CDN.Example/a/B.m3u8?X=1#t"))
        val s = RelayServer.Session("a", emptyMap(), { null })
        s.seedCast("https://cdn.example/v/master.m3u8")
        assertTrue(s.isOwn("https://CDN.example/v/master.m3u8#x"))
        assertFalse(s.isOwn("https://cdn.example/v/other.m3u8"))
        assertFalse(s.isOwn("https://cdn.example/V/master.m3u8"))
    }

    @Test fun ownAddressesInTheFormABrowserSends() {
        val s = RelayServer.Session("a", emptyMap(), { null })
        s.seedCast("https://cdn.example/hls/720p vidéo.m3u8")
        s.seedCast("https://cdn.example/hls/a/./b/../../1080p.m3u8?t='x' y")
        s.seedCast("https://cdn.example/%7Euser/%2fkeep%3f.m3u8")
        s.seedCast("https://cdn.example/dir\\list.m3u8")
        // Spaces, characters outside ASCII and quotes arrive escaped, dot segments removed, unreserved escapes decoded.
        assertTrue(s.isOwn("https://cdn.example/hls/720p%20vid%C3%A9o.m3u8"))
        assertTrue(s.isOwn("https://cdn.example/hls/720p%20vid%c3%a9o.m3u8"))
        assertTrue(s.isOwn("https://cdn.example/hls/1080p.m3u8?t=%27x%27%20y"))
        assertTrue(s.isOwn("https://cdn.example/hls/%2E/1080p.m3u8?t=%27x%27%20y"))
        assertTrue(s.isOwn("https://cdn.example/~user/%2Fkeep%3F.m3u8"))
        assertTrue(s.isOwn("https://cdn.example/dir/list.m3u8"))
        // An escaped '/' or '?' still means something else than the plain one, and the query stays apart from the path.
        assertFalse(s.isOwn("https://cdn.example/~user//keep%3F.m3u8"))
        assertFalse(s.isOwn("https://cdn.example/~user/%2Fkeep?.m3u8"))
        assertFalse(s.isOwn("https://cdn.example/hls/1080p.m3u8?t=%27x%27%2520y"))
        assertFalse(s.isOwn("https://cdn.example/hls/720p+vid%C3%A9o.m3u8"))
        assertEquals("https://cdn.example/a%25b/%2541", RelayServer.ownKey("https://cdn.example/a%b/%2541"))
    }

    @Test fun variantAskedForInTheFormABrowserSendsKeepsTheCookies() {
        val s = session()
        val (code, master) = get(relay.url(hp, s, "$castBase/odd/master.m3u8"))
        assertEquals(200, code)
        val variants = String(master).lines().filter { it.startsWith("http") }
        assertEquals(variants.toString(), 2, variants.size)
        // The receiver asks for the variants the way a browser writes their addresses: escaped, without "..".
        val asked = listOf(
            variants[0].replace(" ", "%20").replace("é", "%C3%A9"),
            variants[1].replace("/a/../", "/").replace("'", "%27"),
        )
        for (v in asked) {
            val (c, list) = get(v)
            assertEquals(v, 200, c)
            // The variant is one of the cast's own, so the host its segments are on gets the browser's cookies.
            val seg = String(list).lines().first { it.startsWith("http") }
            assertEquals(200, get(seg).first)
        }
        assertTrue(seen.toString(), seen.contains("other /hls/720p%20vid%C3%A9o.m3u8 cookie=webmail=JAR-SECRET"))
        assertTrue(seen.toString(), seen.contains("other /hls/1080p.m3u8?t=%27x%27 cookie=webmail=JAR-SECRET"))
        assertEquals(seen.toString(), 2, seen.count { it == "other /cdn/seg1.ts cookie=bank=JAR-SECRET-2" })
        assertTrue(seen.toString(), seen.none { it.contains("PAGE-SECRET") })
    }

    @Test fun movedDashManifestIsAskedForAgainAtItsNewAddress() {
        val s = session()
        val (code, mpd) = get(relay.url(hp, s, "$castBase/moved.mpd"))
        assertEquals(200, code)
        assertTrue(String(mpd), String(mpd).contains("<BaseURL>dash/</BaseURL>"))
        // Its relative references resolve at the new address, so that host is fetched from (without cookies).
        assertEquals(200, get(forged(s, "http://localhost:${other.port}/cdn/dash/1.m4s")).first)
        assertTrue(seen.toString(), seen.filter { it.startsWith("other") }.all { it.endsWith("cookie=null") })
        assertTrue(seen.toString(), seen.contains("other /cdn/dash/1.m4s cookie=null"))
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains(":${other.port}") })
    }

    @Test fun hostPartThatParsersReadDifferentlyIsRefused() {
        val s = session()
        assertEquals(200, get(relay.url(hp, s, "$castBase/seg0.ts")).first)
        seen.clear(); jarAsked.clear()
        // Java reads the host after the '@'; Android's HTTP stack and the browser's cookie store end the host at the
        // backslash and would connect to (and look up cookies for) the host before it.
        val bent = "http://localhost:${other.port}\\@127.0.0.1:${cast.port}/seg0.ts"
        assertEquals("HTTP/1.1 403 Forbidden", rawStatus(forged(s, bent).substringAfter(hp)))
        for (odd in listOf("http://a@b@127.0.0.1:${cast.port}/seg0.ts", "http://127.0.0.1:${cast.port}\t/seg0.ts",
                "http://127.0.0.1:${cast.port}%2f/seg0.ts", "http://127.0.0.1:0${cast.port}x/seg0.ts")) {
            assertEquals(odd, "HTTP/1.1 403 Forbidden", rawStatus(forged(s, odd).substringAfter(hp)))
        }
        // The same through a redirect of an allowed fetch.
        assertEquals("HTTP/1.1 403 Forbidden", rawStatus(relay.url(hp, s, "$castBase/bent.mp4").substringAfter(hp)))
        assertTrue(seen.toString(), seen.none { it.contains("/seg0.ts") || it.startsWith("other") })
        assertTrue(jarAsked.toString(), jarAsked.none { it.contains("\\") || it.contains(":${other.port}") })
    }

    @Test fun plainAuthorities() {
        for (u in listOf("https://cdn.example/a", "http://user:pa%20ss@CDN.example:8080/a?b#c", "http://[::1]:8080/x",
                "https://a_b-c.example", "http://192.0.2.1/x\\y", "https://cdn.example?q=\\@x"))
            assertTrue(u, RelayServer.plainAuthority(u))
        for (u in listOf("https://evil.example\\@cdn.example/a", "https://a@b@cdn.example/", "https://cdn.example:/a",
                "https://cdn.example:99999/a", "https://cdn.example:8o/a", "https://c\u00f6n.example/", "https://cdn.exa%6dple/",
                "https://[fe80::1%25eth0]/", "https://[::1]x/", "https://us er@cdn.example/", "https://cdn.example\t/",
                "https:///a", "https://@/a", "ftp://cdn.example/a", "https://us%2@cdn.example/"))
            assertFalse(u, RelayServer.plainAuthority(u))
    }

    @Test fun redirectToAnotherKindOfAddressFailsOnlyThatRequest() {
        val s = session()
        assertEquals("HTTP/1.1 502 Bad Gateway", rawStatus(relay.url(hp, s, "$castBase/ftp.mp4").substringAfter(hp)))
        assertEquals(200, get(relay.url(hp, s, "$castBase/seg0.ts")).first)
    }

    @Test fun redirectToAnotherKindOfAddressIsAnIoError() {
        // The prober and the playlist check use the same redirect code; they expect IOException for a dead end.
        val e = try { Http.open("$castBase/ftp.mp4", emptyMap()).conn.disconnect(); null } catch (x: Exception) { x }
        assertTrue("$e", e is IOException)
    }

    @Test fun anErrorInOneRequestEndsOnlyThatConnection() {
        val s = relay.open(mapOf("Referer" to "https://video.example/watch")) { throw IllegalStateException("cookie store gone") }
        val u = relay.url(hp, s, "$castBase/seg0.ts")
        assertEquals("", rawStatus(u.substringAfter(hp)))
        assertTrue(relay.lastError.toString(), relay.lastError?.contains("IllegalStateException") == true)
        val t = relay.open(emptyMap())
        assertEquals(200, get(relay.url(hp, t, "$castBase/seg0.ts")).first)
    }

    /** Too little memory for one request, or a class that fails to load: not an Exception, and still only that connection. */
    @Test fun anErrorThatIsNoExceptionEndsOnlyThatConnection() {
        val uncaught = CopyOnWriteArrayList<String>()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += "$e" } // on Android this ends the app
        try {
            val s = relay.open(mapOf("Referer" to "https://video.example/watch")) { throw OutOfMemoryError("test") }
            assertEquals("", rawStatus(relay.url(hp, s, "$castBase/seg0.ts").substringAfter(hp)))
            assertTrue(relay.lastError.toString(), relay.lastError?.contains("OutOfMemoryError") == true)
            val t = relay.open(emptyMap())
            assertEquals(200, get(relay.url(hp, t, "$castBase/seg0.ts")).first)
        } finally { Thread.setDefaultUncaughtExceptionHandler(old) }
        assertEquals(emptyList<String>(), uncaught.toList())
    }

    /** accept() can fail for a moment (too many open files): the relay goes on listening. */
    @Test fun aFailedAcceptDoesNotEndTheRelay() {
        relay.stop()
        val fails = java.util.concurrent.atomic.AtomicInteger(2)
        relay.newServerSocket = { port ->
            object : java.net.ServerSocket(port) {
                override fun accept(): Socket = if (fails.getAndDecrement() > 0) throw java.net.SocketException("Too many open files") else super.accept()
            }
        }
        relay.start(0)
        val s = session()
        assertEquals(200, get(relay.url(hp, s, "$castBase/seg0.ts")).first)
        assertTrue(fails.get() < 0)
    }

    /**
     * A plain http fetch goes to the address that was checked, not to a second lookup's (DNS rebinding). Only the
     * relay's own lookup knows this name, so the fetch works only when its answer is used.
     */
    @Test fun plainHttpGoesToTheCheckedAddress() {
        var host: String? = null
        val site = FakeHttp { _, _, h -> host = h["host"]; FakeHttp.Resp(200, "video/mp2t", ByteArray(7)) }
        try {
            var lookups = 0
            relay.isLocal = { false } // the stand-in's loopback address counts as one on the internet
            relay.resolve = { h -> assertEquals("cast.invalid", h); lookups++; listOf(InetAddress.getByName("127.0.0.1")) }
            val s = session()
            val (code, body) = get(relay.url(hp, s, "http://cast.invalid:${site.port}/seg.ts"))
            assertEquals(relay.lastError, 200, code)
            assertEquals(7, body.size)
            assertEquals("cast.invalid:${site.port}", host) // the server still sees the name
            assertEquals("the cast's own check and the request's", 2, lookups)
        } finally { site.close() }
    }

    /** The first address of a name may not answer (no IPv6 here): the next one is tried, and the last error is thrown. */
    @Test fun theNextCheckedAddressIsTriedWhenOneDoesNotAnswer() {
        val v4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val v6 = InetAddress.getByName("::1")
        java.net.ServerSocket(0, 5, v4).use { ss -> // listens on 127.0.0.1 only: ::1 refuses
            thread(isDaemon = true) {
                ss.accept().use { c ->
                    c.getInputStream().read(ByteArray(4096))
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            val url = "http://cast.invalid:${ss.localPort}/seg.ts"
            assertEquals(200, Http.open(url, emptyMap(), connectTimeout = 2000, beforeHop = { listOf(v6, v4) }).code)
            assertTrue(try { Http.open(url, emptyMap(), connectTimeout = 2000, beforeHop = { listOf(v6) }); false } catch (e: IOException) { true })
        }
    }

    @Test fun failedLookupOfTheCastIsTriedAgain() {
        var calls = 0
        relay.resolve = { h ->
            if (++calls == 1) throw java.net.UnknownHostException(h) // the first lookup times out
            InetAddress.getAllByName(h).toList()
        }
        val s = session()
        val u = relay.url(hp, s, "$castBase/seg0.ts")
        assertEquals(502, get(u).first)
        // The stream is on the local network: once the lookup works, it plays.
        assertEquals(200, get(u).first)
        assertEquals(200, get(u).first)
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
            }),
            // The private address above and loopback inside IPv6 addresses: NAT64, 6to4, IPv4-compatible.
            a("64:ff9b::c0a8:4d09"), a("64:ff9b:1::c0a8:4d09"), a("64:ff9b::7f00:1"), a("2002:c0a8:4d09::1"), a("2002:7f00:1::"), a("::c0a8:4d09"))
        for (x in local) assertTrue(x.toString(), RelayServer.isLocalAddress(x))
        val public = listOf(v4(203, 0, 113, 7), v4(198, 51, 100, 9), v4(100, 128, 0, 9), v4(172, 32, 0, 9), a("2001:db8::9"),
            a("64:ff9b::cb00:7107"), a("2002:cb00:7107::1"), a("64:ff9b:1::cb00:7107"))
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

    @Test fun longTransferKeepsTheSessionOpen() {
        var now = 1_000_000L
        relay.clock = { now }
        val hold = CountDownLatch(1)
        val asked = CountDownLatch(1)
        var n = 0
        // A film server whose first answer comes slowly, as a film streamed over one long request does.
        val slow = java.net.ServerSocket(0)
        thread(isDaemon = true) {
            while (!slow.isClosed) {
                val c = try { slow.accept() } catch (e: IOException) { break }
                val first = ++n == 1
                thread(isDaemon = true) {
                    c.use { sock ->
                        val inp = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (inp.readLine()?.isNotEmpty() == true) { /* request head */ }
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: 20\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(ByteArray(10)); out.flush()
                        if (first) { asked.countDown(); hold.await(10, TimeUnit.SECONDS) }
                        out.write(ByteArray(10)); out.flush()
                    }
                }
            }
        }
        try {
            val s = session()
            val u = relay.url(hp, s, "http://127.0.0.1:${slow.localPort}/film.mp4")
            var got = -1
            val film = thread { got = get(u).second.size }
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            now += relay.idleLimitMs + 1 // the film has been streaming for longer than the idle limit
            assertEquals(200, get(u).first) // a seek still works
            hold.countDown()
            film.join(5000)
            assertEquals(20, got)
            // The idle time counts from the end of the last request.
            now += relay.idleLimitMs - 1
            assertEquals(200, get(u).first)
            now += relay.idleLimitMs + 1
            assertEquals(404, get(u).first)
        } finally { hold.countDown(); slow.close() }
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

    /** A connection to the relay from the local address [from] (127.0.0.x); the test is skipped where only 127.0.0.1 works. */
    private fun connectFrom(from: String): Socket = try {
        Socket(InetAddress.getByName("127.0.0.1"), relay.port, InetAddress.getByName(from), 0)
    } catch (e: IOException) {
        org.junit.Assume.assumeNoException("this system has no loopback address $from", e)
        throw e
    }

    private fun answerOf(sock: Socket): String? {
        sock.soTimeout = 5000
        return try { String(sock.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (e: SocketTimeoutException) { null }
    }

    /** Sends one request for [path] on [sock] (closing it afterwards) and returns the answer. */
    private fun ask(sock: Socket, path: String): String? {
        sock.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $hp\r\nConnection: close\r\n\r\n".toByteArray())
        return answerOf(sock)
    }

    @Test fun extraConnectionsAreRefused() {
        relay.idleWaitMs = 20_000
        val path = relay.url(hp, session(), "$castBase/seg0.ts").substringAfter(hp)
        connectFrom("127.0.0.5").use { sock -> assertTrue(ask(sock, path)?.startsWith("HTTP/1.1 200") == true) }
        val idle = (1..RelayServer.MAX_CONNECTIONS).map { connectFrom("127.0.0.5") }
        try {
            connectFrom("127.0.0.5").use { sock ->
                val answer = answerOf(sock)
                assertTrue("an extra connection was kept waiting", answer != null && answer.startsWith("HTTP/1.1 503"))
            }
        } finally { idle.forEach { it.close() } }
    }

    @Test fun devicesWithoutASessionShareAFewConnections() {
        relay.idleWaitMs = 20_000
        val path = relay.url(hp, session(), "$castBase/seg0.ts").substringAfter(hp)
        val per = RelayServer.MAX_PER_STRANGER
        // The TV asks for the cast once.
        connectFrom("127.0.0.5").use { sock -> assertTrue(ask(sock, path)?.startsWith("HTTP/1.1 200") == true) }
        val held = ArrayList<Socket>()
        try {
            // Closed connections give their places back.
            for (i in 1..per * 2) {
                connectFrom("127.0.0.2").use { sock -> assertTrue("request $i", ask(sock, "/x/nope/http/a/")?.startsWith("HTTP/1.1 404") == true) }
            }
            repeat(per) { held += connectFrom("127.0.0.2") }
            connectFrom("127.0.0.2").use { sock ->
                val answer = answerOf(sock)
                assertTrue("a device got more than its share: $answer", answer != null && answer.startsWith("HTTP/1.1 503"))
            }
            repeat(RelayServer.MAX_STRANGERS - per) { held += connectFrom("127.0.0.3") }
            connectFrom("127.0.0.4").use { sock ->
                val answer = answerOf(sock)
                assertTrue("devices without a session got more than their share: $answer", answer != null && answer.startsWith("HTTP/1.1 503"))
            }
            // The TV is still served.
            connectFrom("127.0.0.5").use { sock -> assertTrue(ask(sock, path)?.startsWith("HTTP/1.1 200") == true) }
        } finally { held.forEach { it.close() } }
    }

    @Test fun theTvIsServedWhileAnotherDeviceHoldsConnectionsFromTwoAddresses() {
        relay.idleWaitMs = 20_000
        val path = relay.url(hp, session(), "$castBase/seg0.ts").substringAfter(hp)
        // The TV asks for the cast once.
        connectFrom("127.0.0.5").use { sock -> assertTrue(ask(sock, path)?.startsWith("HTTP/1.1 200") == true) }
        // Another device opens 8 connections from each of two addresses (as its IPv4 and an IPv6 address) and holds them.
        val held = (1..16).map { connectFrom(if (it <= 8) "127.0.0.2" else "127.0.0.3") }
        try {
            // The TV's next requests are served, on several connections at once.
            val tv = (1..4).map { connectFrom("127.0.0.5") }
            try {
                for ((i, sock) in tv.withIndex()) assertTrue("TV request $i", ask(sock, path)?.startsWith("HTTP/1.1 200") == true)
            } finally { tv.forEach { it.close() } }
            assertTrue("${relay.strangerConnections}", relay.strangerConnections <= RelayServer.MAX_STRANGERS)
        } finally { held.forEach { it.close() } }
    }

    @Test fun requestForAnUnknownSessionEndsTheConnection() {
        relay.idleWaitMs = 20_000
        Socket("127.0.0.1", relay.port).use { sock ->
            sock.soTimeout = 5000
            sock.getOutputStream().write("GET /x/nope/http/a/ HTTP/1.1\r\nHost: $hp\r\n\r\n".toByteArray())
            val text = try { String(sock.getInputStream().readBytes(), Charsets.ISO_8859_1) } catch (e: SocketTimeoutException) {
                fail("the connection was kept open after a request for an unknown session"); ""
            }
            assertTrue(text, text.startsWith("HTTP/1.1 404"))
            assertTrue(text, text.contains("Connection: close"))
        }
    }

    @Test fun deviceGroups() {
        fun a(s: String) = InetAddress.getByName(s)
        fun g(s: String) = RelayServer.deviceGroup(a(s))
        assertEquals("192.0.2.7", g("192.0.2.7"))
        assertNotEquals(g("192.0.2.7"), g("192.0.2.8"))
        // One device may take any address in its /64 and any link-local address.
        assertEquals(g("2001:db8:1:2::5"), g("2001:db8:1:2:aaaa:bbbb:cccc:9"))
        assertNotEquals(g("2001:db8:1:2::5"), g("2001:db8:1:3::5"))
        assertEquals(g("fe80::1"), g("fe80::abcd:1234:5678:9"))
        assertNotEquals(g("fe80::1"), g("2001:db8:1:2::5"))
        val mapped = java.net.Inet6Address.getByAddress(null, ByteArray(16) { i ->
            when (i) { 10, 11 -> -1; 12 -> 192.toByte(); 13 -> 0; 14 -> 2; 15 -> 7; else -> 0 }
        }, null)
        assertEquals("192.0.2.7", RelayServer.deviceGroup(mapped))
    }

    @Test fun connectionWithoutARequestIsClosedSoon() {
        relay.idleWaitMs = 200
        Socket("127.0.0.1", relay.port).use { sock ->
            sock.soTimeout = 5000
            try {
                assertEquals(-1, sock.getInputStream().read())
            } catch (e: SocketTimeoutException) {
                fail("the relay kept a silent connection open")
            } catch (_: IOException) {
                // reset by the relay: closed as well
            }
        }
    }

    @Test fun unseededSessionFetchesNothing() {
        val s = relay.open(emptyMap())
        assertEquals(403, get(forged(s, "$castBase/seg0.ts")).first)
        assertNull(seen.firstOrNull())
    }
}
