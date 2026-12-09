// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

class PairingTest {
    private class Mem : Pairing.Store {
        var saved: List<Pairing.Device> = emptyList()
        override fun load() = saved
        override fun save(devices: List<Pairing.Device>) { saved = devices }
    }

    private var now = 1_000_000L
    private val store = Mem()
    private val shown = CopyOnWriteArrayList<String?>()
    private val p = Pairing(store, { now }).also { it.onPin = { pin, _ -> shown += pin } }

    @Test fun pinGivesATokenThatIsChecked() {
        val pin = p.showPin("Pair a device")!!
        assertEquals(6, pin.length)
        assertEquals(pin, shown.last())
        val r = p.pair(pin.substring(0, 3) + " " + pin.substring(3), "iPhone", "web") as Pairing.Result.Ok
        assertNull(shown.last())                       // PIN hidden after success
        assertTrue(r.token.length >= 40)
        assertEquals("iPhone", p.check(r.token)?.name)
        assertNull(p.check(r.token + "x"))
        assertNull(p.check(null))
        assertFalse(store.saved.any { it.tokenHash == r.token })  // only the hash is stored
        assertEquals(Pairing.hash(r.token), store.saved.single().tokenHash)
        // PIN used up
        assertTrue(p.pair(pin, "again", "web") is Pairing.Result.NoPin)
        // revoke
        assertTrue(p.revoke(r.device.id))
        assertNull(p.check(r.token))
    }

    @Test fun wrongPinsLockPairing() {
        val pin = p.showPin("test")!!
        val wrong = if (pin == "123456") "654321" else "123456"
        for (left in 4 downTo 1) assertEquals(left, (p.pair(wrong, "x", "web") as Pairing.Result.Wrong).triesLeft)
        assertTrue(p.pair(wrong, "x", "web") is Pairing.Result.Locked)
        assertTrue(p.pair(pin, "x", "web") is Pairing.Result.Locked)   // the right one is too late now
        assertNull(p.showPin("again", fromDevice = true))               // no new PIN for a device while locked
        now += Pairing.LOCK_MS + 1
        val pin2 = p.showPin("again", fromDevice = true)!!
        assertTrue(p.pair(pin2, "x", "web") is Pairing.Result.Ok)
    }

    @Test fun pinExpiresAndDevicesCantFloodTheScreen() {
        val pin = p.showPin("a device at 1.2.3.4 wants to pair", fromDevice = true)!!
        assertEquals(pin, p.showPin("again", fromDevice = true))       // the same PIN while valid
        now += Pairing.PIN_MS + 1
        assertTrue(p.pair(pin, "x", "web") is Pairing.Result.NoPin)
        assertNotNull(p.showPin("knock", fromDevice = true))
        now += Pairing.PIN_MS + 1
        val n = shown.size
        assertNotNull(p.showPin("knock", fromDevice = true))           // > KNOCK_MS later: fine
        assertEquals(n + 1, shown.size)
    }

    private fun lockOut(): Pairing.Result.Locked {
        val pin = p.currentPin!!
        val wrong = if (pin == "123456") "654321" else "123456"
        var r: Pairing.Result
        do r = p.pair(wrong, "x", "web") while (r is Pairing.Result.Wrong)
        return r as Pairing.Result.Locked
    }

    /** Each lockout lasts twice as long; after three, a device can't make the TV show a PIN any more. */
    @Test fun lockoutsEscalate() {
        val waits = ArrayList<Int>()
        for (i in 0 until Pairing.DEVICE_LOCKOUTS) {
            assertFalse(p.onlyTvShowsPin)
            assertNotNull("PIN $i", p.showPin("a device wants to pair", fromDevice = true))
            val r = lockOut()
            waits += r.seconds
            now += r.seconds * 1000L - 1
            assertNull(p.showPin("too early", fromDevice = true))
            assertTrue(p.pair("000000", "x", "web") is Pairing.Result.Locked)
            now += 1
        }
        assertEquals(listOf(60, 120, 240), waits)
        // Three lockouts: devices get no PIN any more, however long they wait.
        now += 24 * 3600_000L
        assertNull(p.showPin("a device wants to pair", fromDevice = true))
        assertTrue(p.onlyTvShowsPin)
        assertTrue(p.pair("000000", "x", "web") is Pairing.Result.NoPin)
        // "Pair a device" on the TV shows one and starts the count again.
        assertNotNull(p.showPin("Pair a device"))
        assertFalse(p.onlyTvShowsPin)
        assertEquals(60, lockOut().seconds)
        now += 60_000
        assertNotNull(p.showPin("a device wants to pair", fromDevice = true))
        assertEquals(3600_000L, Pairing.lockMs(6))
        assertEquals(3600_000L, Pairing.lockMs(40))
        assertEquals(1920_000L, Pairing.lockMs(5))
    }

    /** The TV's own "Pair a device" ends a lock at once; a success also resets the count. */
    @Test fun theTvsOwnPairButtonEndsALock() {
        p.showPin("a device", fromDevice = true)
        lockOut()
        val pin = p.showPin("Pair a device")!!
        assertTrue(p.pair(pin, "x", "web") is Pairing.Result.Ok)
        now += Pairing.KNOCK_MS
        p.showPin("a device", fromDevice = true)
        assertEquals(60, lockOut().seconds)                // counting from the start again after the success
        now += 60_000
        p.showPin("a device", fromDevice = true)
        assertEquals(120, lockOut().seconds)
        // a device that pairs after a lockout also starts the count again
        now += 120_000
        assertTrue(p.pair(p.showPin("a device", fromDevice = true)!!, "y", "web") is Pairing.Result.Ok)
        now += Pairing.KNOCK_MS
        p.showPin("a device", fromDevice = true)
        assertEquals(60, lockOut().seconds)
    }

    /** Someone on the Wi-Fi who keeps asking for PINs and guessing gets a handful of tries a day, not thousands. */
    @Test fun guessesPerDayAreFew() {
        var guesses = 0
        var pins = 0
        val end = now + 24 * 3600_000L
        while (now < end) {
            if (p.showPin("a device", fromDevice = true) != null) pins++
            if (p.currentPin != null) {
                var r: Pairing.Result
                do { r = p.pair("000000", "x", "web"); guesses++ } while (r is Pairing.Result.Wrong)
            }
            now += 1000
        }
        assertTrue("$guesses guesses", guesses <= Pairing.DEVICE_LOCKOUTS * Pairing.TRIES)
        assertTrue("$pins PINs", pins <= Pairing.DEVICE_LOCKOUTS)
    }

    /** The TV tells an unpaired device whether the code it shows was made for it just now, was already showing, or none. */
    @Test fun showPinForSaysWhetherTheCodeIsNew() {
        val first = p.showPinFor("a device", fromDevice = true)
        assertTrue(first.isNew)
        assertEquals(Wire.PinCode.NEW, first.wireValue)
        val again = p.showPinFor("again", fromDevice = true)
        assertEquals(first.pin, again.pin)
        assertEquals(Wire.PinCode.SAME, again.wireValue)
        now += Pairing.PIN_MS + 1
        val tv = p.showPinFor("Pair a device")                 // the TV's own button: a new code
        assertEquals(Wire.PinCode.NEW, tv.wireValue)
        assertEquals(Wire.PinCode.SAME, p.showPinFor("a device", fromDevice = true).wireValue)
        lockOut()
        val locked = p.showPinFor("a device", fromDevice = true)
        assertNull(locked.pin)
        assertEquals(Wire.PinCode.NONE, locked.wireValue)
        now += Pairing.LOCK_MS + 1
        assertEquals(Wire.PinCode.NEW, p.showPinFor("a device", fromDevice = true).wireValue)
    }

    @Test fun tokensSurviveARestart() {
        val r = p.pair(p.showPin("x")!!, "Tab S2", "tablet") as Pairing.Result.Ok
        val again = Pairing(store, { now })
        assertEquals("Tab S2", again.check(r.token)?.name)
        assertNotEquals(r.token, Pairing.hash(r.token))
    }
}

/** The link with pairing: an unpaired tablet can't control the TV or push the paired one out; a PIN promotes it. */
class LinkPairingTest {
    private val servers = ArrayList<LinkServer>()
    @After fun stop() = servers.forEach { it.stop() }

    @Test fun unpairedThenPaired() {
        val store = object : Pairing.Store { var s = emptyList<Pairing.Device>(); override fun load() = s; override fun save(devices: List<Pairing.Device>) { s = devices } }
        val pairing = Pairing(store)
        val cmds = CopyOnWriteArrayList<String>()
        lateinit var server: LinkServer
        server = LinkServer(0, "tv", helloAck = { mapOf("name" to "TV") }, isAuthorized = { pairing.check(it["token"]) != null }) { p ->
            if (!p.authorized) pairing.showPin("link", fromDevice = true)
            p.onMessage = { m ->
                when {
                    m.type == Wire.PAIR && !p.authorized -> when (val r = pairing.pair(m.kv()["pin"] ?: "", m.kv()["name"] ?: "", "tablet")) {
                        is Pairing.Result.Ok -> { server.promote(p); p.sendKv(Wire.PAIR_RESULT, "ok" to true, "token" to r.token) }
                        else -> p.sendKv(Wire.PAIR_RESULT, "ok" to false)
                    }
                    p.authorized && m.type == Wire.CMD -> cmds += m.kv()["c"] ?: ""
                }
            }
        }
        server.start(); servers += server
        val paired = Pairing.Result.Ok::class
        // A paired tablet is active
        val okToken = (pairing.pair(pairing.showPin("setup")!!, "old tablet", "tablet") as Pairing.Result.Ok).token
        val a = LinkClient.connect("127.0.0.1", server.localPort, mapOf("name" to "A", "token" to okToken))
        assertEquals("true", a.hello["paired"])
        a.start()
        // An unpaired one connects: told so, can't command, doesn't replace A
        val b = LinkClient.connect("127.0.0.1", server.localPort, mapOf("name" to "B"))
        assertEquals("false", b.hello["paired"])
        val results = CopyOnWriteArrayList<Map<String, String>>()
        b.onMessage = { m -> if (m.type == Wire.PAIR_RESULT) results += m.kv() }
        b.start()
        b.sendKv(Wire.CMD, "c" to "close")
        Thread.sleep(200)
        assertTrue(cmds.isEmpty())
        assertEquals("A", server.active?.hello?.get("name"))
        assertFalse(a.closed)
        // B's knock came < 10 s after the last PIN, so the TV showed none (rate limit); the user uses "Pair a device".
        assertNull(pairing.currentPin)
        pairing.showPin("Pair a device")
        b.sendKv(Wire.PAIR, "pin" to pairing.currentPin, "name" to "B")
        val end = System.currentTimeMillis() + 3000
        while (results.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals("true", results.single()["ok"])
        assertNotNull(pairing.check(results.single()["token"]))
        assertEquals("B", server.active?.hello?.get("name"))
        b.sendKv(Wire.CMD, "c" to "pause")
        while (cmds.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(listOf("pause"), cmds)
        assertNotNull(paired)
    }

    /** Only an unpaired device gets the extra HELLO_ACK keys, and they can't add what only a paired one may see. */
    @Test fun unpairedAckKeysGoOnlyToUnpairedDevices() {
        val store = object : Pairing.Store { override fun load() = emptyList<Pairing.Device>(); override fun save(devices: List<Pairing.Device>) {} }
        val pairing = Pairing(store)
        val token = (pairing.pair(pairing.showPin("setup")!!, "tablet", "tablet") as Pairing.Result.Ok).token
        val server = LinkServer(0, "tv", helloAck = { mapOf("name" to "TV") }, isAuthorized = { pairing.check(it["token"]) != null },
            unpairedAck = { mapOf(Wire.PinCode.KEY to Wire.PinCode.SAME, "name" to "leak", "paired" to true) }) { }
        server.start(); servers += server
        val unpaired = LinkClient.connect("127.0.0.1", server.localPort, mapOf("name" to "B"))
        assertEquals(Wire.PinCode.SAME, unpaired.hello[Wire.PinCode.KEY])
        assertNull(unpaired.hello["name"])
        assertEquals("false", unpaired.hello["paired"])
        unpaired.close()
        val paired = LinkClient.connect("127.0.0.1", server.localPort, mapOf("name" to "A", "token" to token))
        assertNull(paired.hello[Wire.PinCode.KEY])
        assertEquals("TV", paired.hello["name"])
        paired.close()
    }
}

class MiniHttpTest {
    private var http: MiniHttp? = null
    @After fun stop() { http?.stop() }

    @Test fun getPostKeepAliveAndLimits() {
        val h = MiniHttp(0, { r ->
            when (r.path) {
                "/hello" -> MiniHttp.Resp.text(200, "hi ${r.query["name"]} ${r.cookie("tc")}")
                "/echo" -> if (r.method == "POST") MiniHttp.Resp.json(200, r.text()) else MiniHttp.Resp.text(405, "no")
                else -> MiniHttp.Resp.text(404, "not found")
            }
        })
        h.start(); http = h
        val base = "http://127.0.0.1:${h.localPort}"
        val c1 = URL("$base/hello?name=a%20b").openConnection() as HttpURLConnection
        c1.setRequestProperty("Cookie", "x=1; tc=tok")
        assertEquals("hi a b tok", c1.inputStream.bufferedReader().readText())
        val c2 = URL("$base/echo").openConnection() as HttpURLConnection
        c2.requestMethod = "POST"; c2.doOutput = true
        c2.setRequestProperty("Content-Type", "application/json")
        c2.outputStream.write("""{"url":"https://x"}""".toByteArray())
        assertEquals(200, c2.responseCode)
        assertEquals("""{"url":"https://x"}""", c2.inputStream.bufferedReader().readText())
        assertEquals(404, (URL("$base/nope").openConnection() as HttpURLConnection).responseCode)
        // two requests on one connection
        Socket("127.0.0.1", h.localPort).use { s ->
            val o = s.getOutputStream()
            o.write("GET /hello?name=1 HTTP/1.1\r\nHost: x\r\n\r\nGET /hello?name=2 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
            val all = DataInputStream(s.getInputStream()).readBytes().toString(Charsets.UTF_8)
            assertTrue(all, all.contains("hi 1 null") && all.contains("hi 2 null"))
        }
        // too big a body: the connection is dropped, the server keeps serving
        Socket("127.0.0.1", h.localPort).use { s ->
            s.getOutputStream().write("POST /echo HTTP/1.1\r\nContent-Length: 999999999\r\n\r\n".toByteArray())
            assertEquals(-1, s.getInputStream().read())
        }
        assertEquals(200, (URL("$base/hello").openConnection() as HttpURLConnection).responseCode)
    }
}
