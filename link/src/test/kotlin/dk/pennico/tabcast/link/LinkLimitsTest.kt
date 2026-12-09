// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** What a device that isn't paired can do to the TV's link server: little, and nothing that grows without bound. */
class LinkLimitsTest {
    private val servers = ArrayList<LinkServer>()
    private val sockets = ArrayList<Socket>()
    @After fun stop() { sockets.forEach { runCatching { it.close() } }; servers.forEach { it.stop() } }

    private fun waitFor(ms: Long = 3000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private val tvAck = mapOf("name" to "Test TV", "app" to "Tab Cast TV 9.9", "screen" to "1920x1080", "acks" to 1,
        "files" to 1, "free" to 123456789L, "mirror" to 1)

    private fun server(token: String = "good", setup: LinkServer.() -> Unit = {}, onPeer: (Peer) -> Unit = {}): LinkServer =
        LinkServer(0, "tv", helloAck = { tvAck }, isAuthorized = { it["token"] == token }) { p -> onPeer(p) }
            .also { it.setup(); it.start(); servers += it }

    private fun socket(port: Int): Socket = Socket("127.0.0.1", port).also { sockets += it }

    private fun closedWithin(s: Socket, ms: Int): Boolean {
        s.soTimeout = ms
        return try {
            while (true) { if (s.getInputStream().read() < 0) return true }
            @Suppress("UNREACHABLE_CODE") false
        } catch (e: SocketTimeoutException) { false } catch (e: IOException) { true }
    }

    private fun helloHeader(out: DataOutputStream, len: Int) {
        out.write(Wire.MAGIC)
        out.writeByte(Wire.HELLO); out.writeByte(0); out.writeShort(0); out.writeInt(len); out.writeLong(0)
        out.flush()
    }

    /** A length beyond the limit is refused from the header alone: nothing is read or allocated for it. */
    @Test fun wireReadChecksTheLengthFirst() {
        var consumed = 0L
        val endless = object : InputStream() {
            val head = ByteArrayOutputStream().also { DataOutputStream(it).apply { writeByte(Wire.HELLO); writeByte(0); writeShort(0); writeInt(Wire.MAX_PAYLOAD); writeLong(0) } }.toByteArray()
            override fun read(): Int { val i = consumed++; return if (i < head.size) head[i.toInt()].toInt() and 0xff else 0 }
        }
        try { Wire.read(DataInputStream(endless), Wire.MAX_HELLO); fail() } catch (e: IOException) {}
        assertTrue("read $consumed bytes", consumed <= Wire.HEADER)
    }

    /** A HELLO that announces megabytes is turned away at once instead of waiting for (and holding room for) them. */
    @Test fun aHugeHelloIsRefusedAtOnce() {
        val s = server(setup = { handshakeMs = 60_000 })
        val c = socket(s.localPort)
        helloHeader(DataOutputStream(c.getOutputStream()), Wire.MAX_PAYLOAD)
        assertTrue(closedWithin(c, 3000))
    }

    /** One deadline for the whole handshake: a device that sends a byte now and then can't stay. */
    @Test fun theHandshakeHasOneDeadline() {
        val s = server(setup = { handshakeMs = 300 })
        val c = socket(s.localPort)
        val out = DataOutputStream(c.getOutputStream())
        helloHeader(out, 200)
        var closed = false
        for (i in 0 until 200) {
            try { out.write(1); out.flush() } catch (e: IOException) { closed = true; break }
            if (closedWithin(c, 50)) { closed = true; break }
        }
        assertTrue(closed)
        assertTrue(waitFor { s.handshaking == 0 })
    }

    /** Handshakes and unpaired links are limited in number; a paired tablet still gets in. */
    @Test fun handshakesAndUnpairedLinksAreLimited() {
        val s = server(setup = { handshakeMs = 60_000 })
        val stalled = (1..LinkServer.MAX_HANDSHAKES).map { socket(s.localPort) }
        assertTrue(waitFor { s.handshaking == LinkServer.MAX_HANDSHAKES })
        assertTrue("one more is closed at once", closedWithin(socket(s.localPort), 2000))
        stalled.forEach { it.close() }
        assertTrue(waitFor { s.handshaking == 0 })

        val waiting = (1..LinkServer.MAX_UNPAIRED).map { i ->
            LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "u$i")).also { assertEquals("false", it.hello["paired"]); it.start() }
        }
        assertTrue(waitFor { s.unpairedCount == LinkServer.MAX_UNPAIRED })
        try { LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "one more"), timeoutMs = 2000).close(); fail("refused") } catch (e: IOException) {}
        val tablet = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "paired", "token" to "good"))
        assertEquals("true", tablet.hello["paired"])
        tablet.close()
        waiting.forEach { it.close() }
        assertTrue(waitFor { s.unpairedCount == 0 })
    }

    /** The TV's name, version, screen and free space go only to a paired device; what pairing needs goes to all. */
    @Test fun helloAckTellsStrangersLittle() {
        val s = server()
        val stranger = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "x"))
        assertEquals("false", stranger.hello["paired"])
        for (k in listOf("name", "app", "screen", "free")) assertNull(k, stranger.hello[k])
        assertEquals("1", stranger.hello["files"]); assertEquals("1", stranger.hello["mirror"]); assertEquals("1", stranger.hello["acks"])
        stranger.close()
        val tablet = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "t", "token" to "good"))
        assertEquals("Test TV", tablet.hello["name"]); assertEquals("1920x1080", tablet.hello["screen"]); assertEquals("123456789", tablet.hello["free"])
        tablet.close()
    }

    /** An unpaired device that floods PINGs and never reads gets few PONGs: nothing piles up on the TV. */
    @Test fun unpairedPingFloodQueuesNothing() {
        val peer = AtomicReference<Peer>()
        val s = server(setup = { clockMs = { 0L } }) { p -> peer.set(p) }
        val c = Socket().also { sockets += it }
        c.receiveBufferSize = 4096
        c.connect(java.net.InetSocketAddress("127.0.0.1", s.localPort))
        val out = DataOutputStream(BufferedOutputStream(c.getOutputStream(), 1 shl 16))
        out.write(Wire.MAGIC); Wire.write(out, Wire.HELLO, payload = Wire.kv("name" to "x")); out.flush()
        val inp = DataInputStream(c.getInputStream())
        inp.readFully(ByteArray(4)); assertEquals(Wire.HELLO_ACK, Wire.read(inp).type)
        val ping = Wire.long(0)
        val n = 300_000
        try {
            repeat(n) { Wire.write(out, Wire.PING, payload = ping) }
            out.flush()
        } catch (e: IOException) {}   // the TV closed the link
        assertTrue(waitFor(8000) { peer.get()?.let { it.bytesIn.get() >= n.toLong() * (Wire.HEADER + 8) || it.closed } == true })
        val p = peer.get()
        assertFalse("closed", p.closed)
        assertTrue("queued ${p.queued()}", p.queued() <= 1)
    }

    /** A side that never reads can't make the other queue without end: past the limit the link closes. */
    @Test fun aSideThatDoesntReadIsCutOff() {
        ServerSocket(0).use { ss ->
            val c = socket(ss.localPort)
            val a = ss.accept().also { sockets += it }
            val p = Peer(a, "test")   // not started: nothing is written, everything queues
            var why: Throwable? = null
            p.onClosed = { why = it }
            for (i in 1..Peer.MAX_QUEUED) assertTrue("message $i", p.send(Wire.PONG, Wire.long(i.toLong())))
            assertFalse(p.send(Wire.PONG, Wire.long(0)))
            assertTrue(p.closed)
            assertNotNull(why)
            assertEquals(0, p.queued())
            c.close()
        }
        ServerSocket(0).use { ss ->
            socket(ss.localPort)
            val p = Peer(ss.accept().also { sockets += it }, "test")
            val big = ByteArray(Wire.MAX_PAYLOAD)
            var sent = 0
            while (p.send(Wire.VIDEO, big)) sent++
            assertEquals((Peer.MAX_QUEUED_BYTES / Wire.MAX_PAYLOAD).toInt(), sent)
            assertTrue(p.closed)
        }
    }

    /** Before pairing only short messages are taken; after the TV's yes the tablet's longer ones count. */
    @Test fun unpairedMessagesAreShortUntilPaired() {
        val got = CopyOnWriteArrayList<Wire.Msg>()
        val s = server { p ->
            // like Tab Cast TV: answer the PIN on another thread (its main thread), promote afterwards
            p.onMessage = { m ->
                got += m
                if (m.type == Wire.PAIR) Thread { Thread.sleep(100); p.sendKv(Wire.PAIR_RESULT, "ok" to true, "token" to "good") }.start()
            }
        }
        val results = CopyOnWriteArrayList<Map<String, String>>()
        val t = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "t"))
        t.onMessage = { m -> if (m.type == Wire.PAIR_RESULT) results += m.kv() }
        t.start()
        t.sendKv(Wire.CMD, "c" to "close")                      // dropped: not paired
        t.sendKv(Wire.PAIR, "pin" to "123456", "name" to "t")
        assertTrue(waitFor { results.isNotEmpty() })
        t.send(Wire.SITES, ByteArray(10_000) { 'a'.code.toByte() })
        assertTrue(waitFor { got.any { it.type == Wire.SITES } })
        assertEquals(listOf(Wire.PAIR, Wire.SITES), got.map { it.type })
        assertFalse(t.closed)
        t.close()

        // a stranger's long message ends its link
        val x = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "x")).also { it.start() }
        x.send(Wire.SITES, ByteArray(Wire.MAX_UNPAIRED + 1))
        assertTrue(waitFor { x.closed })
    }

    /** After a locked answer the TV ends the unpaired link (the answer arrives first); unpaired links end after a while. */
    @Test fun unpairedLinksEnd() {
        var now = 0L
        val s = server(setup = { clockMs = { now } }) { p ->
            p.onMessage = { m -> if (m.type == Wire.PAIR) p.sendKv(Wire.PAIR_RESULT, "ok" to false, "wait" to 60, "error" to "too many wrong codes") }
        }
        val results = CopyOnWriteArrayList<Map<String, String>>()
        val t = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "t"))
        t.onMessage = { m -> if (m.type == Wire.PAIR_RESULT) results += m.kv() }
        t.start()
        t.sendKv(Wire.PAIR, "pin" to "000000")
        assertTrue(waitFor { t.closed })
        assertEquals("60", results.single()["wait"])
        assertTrue(waitFor { s.unpairedCount == 0 })

        val u = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "u")).also { it.start() }
        assertTrue(waitFor { s.unpairedCount == 1 })
        s.reap(now + LinkServer.UNPAIRED_MS - 1)
        assertFalse(u.closed)
        s.reap(now + LinkServer.UNPAIRED_MS)
        assertTrue(waitFor { u.closed })
        assertEquals(0, s.unpairedCount)
    }

    /** An error thrown while handling a message (even out of memory) ends that link only, never the app. */
    @Test fun errorsInALinkStayInIt() {
        val uncaught = CopyOnWriteArrayList<String>()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught += "${t.name}: $e" }
        try {
            val peer = AtomicReference<Peer>()
            val s = server { p -> peer.set(p); p.onMessage = { throw OutOfMemoryError("test") } }
            val t = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "t", "token" to "good")).also { it.start() }
            t.sendKv(Wire.CMD, "c" to "play")
            assertTrue(waitFor { peer.get()?.closed == true })
            assertTrue(waitFor { t.closed })
            val again = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "t", "token" to "good"))
            assertEquals("true", again.hello["paired"])
            again.close()
            Thread.sleep(100)
        } finally { Thread.setDefaultUncaughtExceptionHandler(old) }
        assertEquals(emptyList<String>(), uncaught)
    }
}
