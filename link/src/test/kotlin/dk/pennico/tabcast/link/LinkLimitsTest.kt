// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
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

    private fun server(token: String = "good", store: LinkServer.KnownStore? = null, setup: LinkServer.() -> Unit = {},
                       onPeer: (Peer) -> Unit = {}): LinkServer =
        LinkServer(0, "tv", helloAck = { tvAck }, isAuthorized = { it["token"] == token }) { p -> onPeer(p) }
            .also { it.knownStore = store; it.setup(); it.start(); servers += it }

    private fun socket(port: Int): Socket = Socket("127.0.0.1", port).also { sockets += it }

    /** A connection from the local address [from] (127.0.0.x); the test is skipped where only 127.0.0.1 works. */
    private fun socketFrom(from: String, port: Int): Socket = try {
        Socket(InetAddress.getByName("127.0.0.1"), port, InetAddress.getByName(from), 0).also { sockets += it }
    } catch (e: IOException) {
        Assume.assumeNoException("this system has no loopback address $from", e)
        throw e
    }

    /** What [LinkClient.connect] does, from the local address [from]. */
    private fun linkFrom(from: String, port: Int, hello: Map<String, Any?>): Peer {
        val c = socketFrom(from, port)
        c.soTimeout = 3000
        val out = DataOutputStream(c.getOutputStream())
        Wire.writeMagic(out)
        Wire.write(out, Wire.HELLO, payload = Wire.kv(*hello.toList().toTypedArray()))
        out.flush()
        if (!Wire.readMagic(c.getInputStream())) throw IOException("closed")
        val ack = Wire.read(DataInputStream(c.getInputStream()), Wire.MAX_HELLO)
        return Peer(c, "test").also { it.hello = ack.kv() }
    }

    /** [n] connections that send nothing, at most [per] from each address from 127.0.0.[first] on. */
    private fun stalled(port: Int, n: Int, per: Int, first: Int = 2): List<Socket> =
        (0 until n).map { socketFrom("127.0.0.${first + it / per}", port) }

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
        val per = LinkServer.MAX_HANDSHAKES_PER_ADDRESS
        val held = stalled(s.localPort, LinkServer.MAX_HANDSHAKES, per)
        assertTrue(waitFor { s.handshaking == LinkServer.MAX_HANDSHAKES })
        assertTrue("one more is closed at once", closedWithin(socketFrom("127.0.0.${3 + LinkServer.MAX_HANDSHAKES / per}", s.localPort), 2000))
        held.forEach { it.close() }
        assertTrue(waitFor { s.handshaking == 0 })

        val up = LinkServer.MAX_UNPAIRED_PER_ADDRESS
        val waiting = (0 until LinkServer.MAX_UNPAIRED).map { i ->
            linkFrom("127.0.0.${2 + i / up}", s.localPort, mapOf("name" to "u$i")).also { assertEquals("false", it.hello["paired"]); it.start() }
        }
        assertTrue(waitFor { s.unpairedCount == LinkServer.MAX_UNPAIRED })
        try {
            linkFrom("127.0.0.${3 + LinkServer.MAX_UNPAIRED / up}", s.localPort, mapOf("name" to "one more")).close(); fail("refused")
        } catch (e: IOException) {}
        val tablet = linkFrom("127.0.0.${3 + LinkServer.MAX_UNPAIRED / up}", s.localPort, mapOf("name" to "paired", "token" to "good"))
        assertEquals("true", tablet.hello["paired"])
        tablet.close()
        waiting.forEach { it.close() }
        assertTrue(waitFor { s.unpairedCount == 0 })
    }

    /** One device can't take every handshake: past its share it is closed at once, another device still gets in. */
    @Test fun oneDeviceGetsItsShareOfHandshakes() {
        val s = server(setup = { handshakeMs = 60_000 })
        stalled(s.localPort, LinkServer.MAX_HANDSHAKES_PER_ADDRESS, LinkServer.MAX_HANDSHAKES_PER_ADDRESS)
        assertTrue(waitFor { s.handshaking == LinkServer.MAX_HANDSHAKES_PER_ADDRESS })
        assertTrue("one more from the same device is closed at once", closedWithin(socketFrom("127.0.0.2", s.localPort), 2000))
        val tablet = linkFrom("127.0.0.3", s.localPort, mapOf("name" to "tablet", "token" to "good"))
        assertEquals("true", tablet.hello["paired"])
        tablet.close()
    }

    /** A paired tablet gets in while other devices hold every handshake and every unpaired place. */
    @Test fun aPairedTabletGetsInWhileOthersHoldEveryPlace() {
        val s = server(setup = { handshakeMs = 60_000 })
        linkFrom("127.0.0.9", s.localPort, mapOf("name" to "tablet", "token" to "good")).close()
        val held = stalled(s.localPort, LinkServer.MAX_HANDSHAKES, LinkServer.MAX_HANDSHAKES_PER_ADDRESS)
        assertTrue(waitFor { s.handshaking == LinkServer.MAX_HANDSHAKES })
        val again = try { linkFrom("127.0.0.9", s.localPort, mapOf("name" to "tablet", "token" to "good")) } catch (e: IOException) {
            fail("the paired tablet was turned away ($e)"); return
        }
        assertEquals("true", again.hello["paired"])
        again.close()
        held.forEach { it.close() }
        assertTrue(waitFor { s.handshaking == 0 })
        // its address may also pair anew while strangers wait to pair everywhere else
        val up = LinkServer.MAX_UNPAIRED_PER_ADDRESS
        (0 until LinkServer.MAX_UNPAIRED).map { i -> linkFrom("127.0.0.${2 + i / up}", s.localPort, mapOf("name" to "u$i")).also { it.start() } }
        assertTrue(waitFor { s.unpairedCount == LinkServer.MAX_UNPAIRED })
        val fresh = try { linkFrom("127.0.0.9", s.localPort, mapOf("name" to "tablet, token lost")) } catch (e: IOException) {
            fail("the paired tablet's address couldn't pair anew ($e)"); return
        }
        assertEquals("false", fresh.hello["paired"])
        fresh.close()
    }

    /** Keeps the addresses in memory, as the TV keeps them in its settings. */
    private class MemoryStore(initial: List<String> = emptyList()) : LinkServer.KnownStore {
        @Volatile var kept: List<String> = initial
        override fun load() = kept
        override fun save(addresses: List<String>) { kept = addresses }
    }

    /**
     * After the TV app started again (a new server), a tablet paired before still gets in while other devices hold every
     * handshake: its address was kept.
     */
    @Test fun aPairedTabletGetsInAfterARestartWhileOthersHoldEveryPlace() {
        val store = MemoryStore()
        val before = server(store = store)
        linkFrom("127.0.0.9", before.localPort, mapOf("name" to "tablet", "token" to "good")).close()
        assertEquals(listOf("127.0.0.9"), store.kept)
        before.stop()

        val s = server(store = store, setup = { handshakeMs = 60_000 })
        val held = stalled(s.localPort, LinkServer.MAX_HANDSHAKES, LinkServer.MAX_HANDSHAKES_PER_ADDRESS)
        assertTrue(waitFor { s.handshaking == LinkServer.MAX_HANDSHAKES })
        assertTrue("a stranger is closed at once", closedWithin(socketFrom("127.0.0.8", s.localPort), 2000))
        val again = try { linkFrom("127.0.0.9", s.localPort, mapOf("name" to "tablet", "token" to "good")) } catch (e: IOException) {
            fail("the paired tablet was turned away after a restart ($e)"); return
        }
        assertEquals("true", again.hello["paired"])
        again.close()
        held.forEach { it.close() }
    }

    /** Only the most recent addresses are kept, newest first; what isn't an address in the store is passed over. */
    @Test fun keptAddressesAreFewAndNewestFirst() {
        val store = MemoryStore(listOf("", "not an address", "127.0.0.40"))
        val s = server(store = store)
        val n = LinkServer.MAX_KNOWN + 2
        for (i in 0 until n) linkFrom("127.0.0.${20 + i}", s.localPort, mapOf("name" to "t$i", "token" to "good")).close()
        assertEquals((n - 1 downTo n - LinkServer.MAX_KNOWN).map { "127.0.0.${20 + it}" }, store.kept)
        linkFrom("127.0.0.${20 + n - 1}", s.localPort, mapOf("name" to "again", "token" to "good")).close()
        assertEquals(LinkServer.MAX_KNOWN, store.kept.size)
    }

    /** A device that connects again to pair replaces its own oldest unpaired link instead of being refused. */
    @Test fun aDeviceThatConnectsAgainReplacesItsOldestUnpairedLink() {
        val s = server()
        val links = (1..LinkServer.MAX_UNPAIRED_PER_ADDRESS).map { linkFrom("127.0.0.2", s.localPort, mapOf("name" to "t$it")).also { p -> p.start() } }
        assertTrue(waitFor { s.unpairedCount == LinkServer.MAX_UNPAIRED_PER_ADDRESS })
        val newest = linkFrom("127.0.0.2", s.localPort, mapOf("name" to "t again")).also { it.start() }
        assertTrue("the oldest link was closed", waitFor { links.first().closed })
        assertFalse(newest.closed)
        assertTrue(links.drop(1).none { it.closed })
        assertEquals(LinkServer.MAX_UNPAIRED_PER_ADDRESS, s.unpairedCount)
    }

    /** A handshake whose thread can't be started (out of threads or memory) gives its place back. */
    @Test fun aHandshakeThatCantStartGivesItsPlaceBack() {
        var fail = true
        val s = server()
        val start = s.startThread
        s.startThread = { r -> if (fail) throw OutOfMemoryError("test") else start(r) }
        repeat(LinkServer.MAX_HANDSHAKES + 1) { assertTrue(closedWithin(socket(s.localPort), 2000)) }
        fail = false
        assertTrue("${s.handshaking} places still taken", waitFor { s.handshaking == 0 })
        val tablet = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "tablet", "token" to "good"))
        assertEquals("true", tablet.hello["paired"])
        tablet.close()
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

    /** Each PIN the device sends gives it the full time again: a new code shown after an old one ran out can be typed. */
    @Test fun aPinGivesAnUnpairedLinkMoreTime() {
        var now = 0L
        val pins = CopyOnWriteArrayList<String>()
        val s = server(setup = { clockMs = { now } }) { p ->
            p.onMessage = { m -> if (m.type == Wire.PAIR) { pins += m.kv()["pin"] ?: ""; p.sendKv(Wire.PAIR_RESULT, "ok" to false, "error" to "no code on the TV") } }
        }
        val results = CopyOnWriteArrayList<Map<String, String>>()
        val u = LinkClient.connect("127.0.0.1", s.localPort, mapOf("name" to "u"))
        u.onMessage = { m -> if (m.type == Wire.PAIR_RESULT) results += m.kv() }
        u.start()
        assertTrue(waitFor { s.unpairedCount == 1 })
        now = LinkServer.UNPAIRED_MS - 30_000
        u.sendKv(Wire.PAIR, "pin" to "111111")
        assertTrue(waitFor { results.isNotEmpty() })
        s.reap(LinkServer.UNPAIRED_MS)
        s.reap(now + LinkServer.UNPAIRED_MS - 1)
        assertFalse("closed although it sent a PIN 30 s ago", u.closed)
        s.reap(now + LinkServer.UNPAIRED_MS)
        assertTrue(waitFor { u.closed })
        assertEquals(listOf("111111"), pins)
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
