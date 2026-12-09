// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One end of an open link (after the handshake): a reader thread hands each message to [onMessage]; a writer thread
 * sends what [send] and [sendLatest] queue. [sendLatest] is for pictures (preview, mirroring frames): a newer one
 * replaces one not yet sent, so a slow Wi-Fi drops pictures instead of building up delay.
 * The other side must send something at least every [READ_TIMEOUT_MS] (PING every 2 s does), else the link closes.
 * A side that stops reading while [send] queues more than [MAX_QUEUED] messages or [MAX_QUEUED_BYTES] is cut off.
 */
class Peer(private val socket: Socket, val name: String) {
    private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 shl 10))
    private val inp = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 shl 10))
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val control = ArrayDeque<Wire.Msg>()
    private var controlBytes = 0L
    private val latest = LinkedHashMap<Int, ArrayDeque<Wire.Msg>>()
    private val closedFlag = AtomicBoolean(false)
    val bytesOut = AtomicLong()
    val bytesIn = AtomicLong()
    val dropped = AtomicLong()
    @Volatile var rttMs: Double = -1.0
        private set
    var hello: Map<String, String> = emptyMap()
        internal set
    /** Paired (a valid token in HELLO, or a PIN accepted since): only then may it control the TV. */
    @Volatile var authorized: Boolean = false
        internal set

    /**
     * The TV's side of a device that isn't paired yet: it may send only short messages, and only PAIR, PING and BYE
     * count (anything else is dropped); PINGs get at most one PONG per [UNPAIRED_PONG_MS]. Ends when the TV accepts
     * its PIN (a PAIR_RESULT with ok=true is queued) or [LinkServer.promote]s it.
     */
    @Volatile internal var pairingOnly = false
    /** Monotonic milliseconds (replaceable in tests). */
    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
    /** Set when the link's last word was sent (a locked pairing answer): since when, else -1. */
    @Volatile internal var endingSince = -1L
        private set
    /** The message after which this unpaired link is ended. */
    private var lastWord: Wire.Msg? = null
    private var lastPong = Long.MIN_VALUE / 2
    /** For [LinkServer]: told once when the peer closes. */
    internal var onClosedInternal: ((Peer) -> Unit)? = null
    /** For [LinkServer]: told when the unpaired device sends a PIN (it is still pairing). */
    internal var onPairInternal: ((Peer) -> Unit)? = null

    var onMessage: (Wire.Msg) -> Unit = {}
    var onClosed: (Throwable?) -> Unit = {}

    val closed: Boolean get() = closedFlag.get()
    val remote: String get() = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
    internal val remoteAddress: InetAddress? get() = socket.inetAddress

    fun start() {
        socket.soTimeout = READ_TIMEOUT_MS
        socket.tcpNoDelay = true
        Thread({ readLoop() }, "link-read-$name").apply { isDaemon = true }.start()
        Thread({ writeLoop() }, "link-write-$name").apply { isDaemon = true }.start()
    }

    /**
     * Queues a message that must arrive (commands, status). False when the link is closed, or when the other side has
     * stopped reading and too much waits already: the link is closed then.
     */
    fun send(type: Int, payload: ByteArray = ByteArray(0), flags: Int = 0, pts: Long = 0): Boolean {
        if (closed) return false
        val m = Wire.Msg(type, flags, pts, payload)
        if (pairingOnly && type == Wire.PAIR_RESULT) {
            val kv = m.kv()
            if (kv["ok"] == "true") pairingOnly = false      // paired: what it sends next is a paired tablet's
            else if (kv["wait"] != null) lastWord = m        // locked: the link ends once this answer is out
        }
        var full = 0
        lock.withLock {
            if (control.size >= MAX_QUEUED || controlBytes + payload.size > MAX_QUEUED_BYTES) full = control.size
            else { control.addLast(m); controlBytes += payload.size; ready.signalAll() }
        }
        if (full > 0) {
            close(IOException("the other side stopped reading ($full messages waiting)"))
            return false
        }
        return true
    }

    fun sendKv(type: Int, vararg kv: Pair<String, Any?>) = send(type, Wire.kv(*kv))

    /** Queues a picture; keeps at most [keep] unsent of this type (the oldest goes). False when one was dropped. */
    fun sendLatest(type: Int, payload: ByteArray, flags: Int = 0, pts: Long = 0, keep: Int = 1): Boolean {
        if (closed) return false
        var fine = true
        lock.withLock {
            val q = latest.getOrPut(type) { ArrayDeque() }
            while (q.size >= keep) { q.removeFirst(); dropped.incrementAndGet(); fine = false }
            q.addLast(Wire.Msg(type, flags, pts, payload))
            ready.signalAll()
        }
        return fine
    }

    /** Pictures of [type] queued and not yet sent. */
    fun pending(type: Int): Int = lock.withLock { latest[type]?.size ?: 0 }

    /** Messages queued by [send] and not yet sent. */
    internal fun queued(): Int = lock.withLock { control.size }

    fun ping() = send(Wire.PING, Wire.long(System.nanoTime()))

    fun close(reason: Throwable? = null) {
        if (!closedFlag.compareAndSet(false, true)) return
        lock.withLock { control.clear(); controlBytes = 0; latest.clear(); ready.signalAll() }
        try { socket.close() } catch (_: Exception) {}
        try { onClosedInternal?.invoke(this) } catch (_: Exception) {}
        onClosed(reason)
    }

    private fun next(): Wire.Msg? = lock.withLock {
        while (!closed) {
            control.pollFirst()?.let { controlBytes -= it.payload.size; return it }
            for (q in latest.values) q.pollFirst()?.let { return it }
            ready.await(1, TimeUnit.SECONDS)
        }
        null
    }

    private fun writeLoop() {
        try {
            while (true) {
                val m = next() ?: break
                Wire.write(out, m.type, m.flags, m.pts, m.payload)
                bytesOut.addAndGet(Wire.HEADER + m.payload.size.toLong())
                if (m === lastWord) {
                    // Its last word: sent before the end of the stream (a plain close could lose it to a reset).
                    out.flush()
                    endingSince = clockMs()
                    socket.shutdownOutput()
                    break
                }
                // Flush unless more control messages are waiting (pictures are flushed one by one: low delay).
                if (lock.withLock { control.isEmpty() }) out.flush()
            }
        } catch (e: Throwable) {
            // Also errors (out of memory): one link ends, the app goes on.
            close(e)
        }
    }

    private fun readLoop() {
        var error: Throwable? = null
        try {
            while (!closed) {
                // Wait for the message to start before looking at the state: a PIN accepted meanwhile counts for it.
                inp.mark(1)
                if (inp.read() < 0) break
                inp.reset()
                val limited = pairingOnly
                val m = Wire.read(inp, if (limited) Wire.MAX_UNPAIRED else Wire.MAX_PAYLOAD)
                bytesIn.addAndGet(Wire.HEADER + m.payload.size.toLong())
                if (limited) {
                    if (!unpaired(m)) break
                    continue
                }
                when (m.type) {
                    Wire.PING -> send(Wire.PONG, m.payload)
                    Wire.PONG -> rttMs = (System.nanoTime() - Wire.long(m.payload)) / 1e6
                    Wire.BYE -> break
                    else -> onMessage(m)
                }
            }
        } catch (e: EOFException) {
        } catch (e: SocketException) {
            if (!closed && endingSince < 0) error = e
        } catch (e: Throwable) {
            // Also errors (out of memory): one link ends, the app goes on.
            error = e
        }
        close(error)
    }

    /** A message from a device that isn't paired; false ends the link. */
    private fun unpaired(m: Wire.Msg): Boolean {
        if (endingSince >= 0) return m.type != Wire.BYE   // its last word is out: only waiting for it to leave
        when (m.type) {
            Wire.PING -> {
                val now = clockMs()
                if (now - lastPong >= UNPAIRED_PONG_MS) { lastPong = now; send(Wire.PONG, m.payload) }
            }
            Wire.PONG -> rttMs = (System.nanoTime() - Wire.long(m.payload)) / 1e6
            Wire.BYE -> return false
            Wire.PAIR -> { onPairInternal?.invoke(this); onMessage(m) }
            else -> {}   // nothing else counts before pairing
        }
        return true
    }

    companion object {
        const val READ_TIMEOUT_MS = 10_000
        /** Messages [send] may hold for a side that doesn't read (pictures are kept apart and never pile up). */
        const val MAX_QUEUED = 2000
        /** Bytes [send] may hold: room for the largest message and a mirroring replay, not for an endless backlog. */
        const val MAX_QUEUED_BYTES = 24L shl 20
        const val UNPAIRED_PONG_MS = 500L
    }
}

/**
 * The TV side: listens on [port], takes a connection only after the magic bytes and a HELLO (within
 * [HANDSHAKE_MS] for the whole handshake). Port scans and stray connections never touch the open link. A paired tablet
 * ([isAuthorized] on its HELLO) replaces the previous one; an unpaired one is only handed to [onConnected] to pair
 * ([promote] after a valid PIN) and never pushes the paired tablet out. Its HELLO_ACK also carries [unpairedAck]'s keys
 * (called before the answer goes out: the TV shows its pairing code there and says whether it is new, [Wire.PinCode]).
 *
 * Before pairing a device gets little: at most [MAX_HANDSHAKES] handshakes and [MAX_UNPAIRED] unpaired links at a
 * time (more are refused), [MAX_HANDSHAKES_PER_ADDRESS] and [MAX_UNPAIRED_PER_ADDRESS] of them from one device (its
 * oldest unpaired link makes room for a new one), a short HELLO, short messages (see [Peer]), no TV name, version, screen
 * or free space in the HELLO_ACK ([PAIRED_ONLY_ACK_KEYS]), and [UNPAIRED_MS] after connecting or after its last PIN to
 * pair before its link is closed. A device at an address a paired device used is not held back by what others hold;
 * with a [knownStore] those addresses (the last [MAX_KNOWN]) are kept across restarts of the TV app.
 */
class LinkServer(private val port: Int = Wire.PORT, private val name: String = "tv",
                 private val helloAck: (Map<String, String>) -> Map<String, Any?>,
                 private val isAuthorized: (Map<String, String>) -> Boolean = { true },
                 private val unpairedAck: (Peer) -> Map<String, Any?> = { emptyMap() },
                 private val onConnected: (Peer) -> Unit) {
    /** Where the addresses paired devices connected from are kept (TV: SharedPreferences), newest first. */
    interface KnownStore {
        fun load(): List<String>
        fun save(addresses: List<String>)
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile var active: Peer? = null
        private set
    @Volatile var log: (String) -> Unit = {}
    /** Keeps the paired devices' addresses across restarts; set before [start]. */
    @Volatile var knownStore: KnownStore? = null

    /** Monotonic milliseconds (replaceable in tests). */
    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000 }
    internal var handshakeMs: Long = HANDSHAKE_MS.toLong()
    /** Starts a handshake's thread (tests make it fail). */
    internal var startThread: (Runnable) -> Unit = { r -> Thread(r, "link-handshake").apply { isDaemon = true }.start() }
    private val handshakes = AtomicInteger()
    private val handshakesFrom = ConcurrentHashMap<InetAddress, Int>()
    /** Unpaired links and when each started (or last sent a PIN). */
    private val unpaired = ConcurrentHashMap<Peer, Long>()
    /** Addresses a paired device connected from, each with when it last did (a counter: higher is newer). */
    private val known = ConcurrentHashMap<InetAddress, Long>()
    private var knownSeq = 0L

    val localPort: Int get() = server?.localPort ?: port

    /** Unpaired links open now. */
    internal val unpairedCount: Int get() = unpaired.size
    /** Handshakes going on now. */
    internal val handshaking: Int get() = handshakes.get()

    fun start() {
        loadKnown()
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        Thread({ acceptLoop(s) }, "link-accept").apply { isDaemon = true }.start()
        Thread({
            while (!s.isClosed) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                try { reap(clockMs()) } catch (_: Throwable) {}
            }
        }, "link-unpaired").apply { isDaemon = true }.start()
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        active?.close()
        active = null
        unpaired.keys.toList().forEach { it.close() }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (e: Throwable) { break }
            val from = c.inetAddress
            var counted = false
            try {
                val all = handshakes.incrementAndGet()
                val mine = handshakesFrom.merge(from, 1, Int::plus)!!
                counted = true
                if (mine > MAX_HANDSHAKES_PER_ADDRESS || (all > MAX_HANDSHAKES && !isKnown(from))) {
                    counted = false
                    endHandshake(from)
                    try { c.close() } catch (_: Exception) {}
                    continue
                }
                startThread(Runnable { try { handshake(c) } finally { endHandshake(from) } })
            } catch (e: Throwable) {
                // No thread for it (out of threads or memory): refuse this one, give its place back, keep listening.
                if (counted) endHandshake(from)
                try { c.close() } catch (_: Exception) {}
            }
        }
    }

    private fun isKnown(a: InetAddress) = known.containsKey(a)

    /** A paired device connected from [a]: it stays known (also for the next start with a [knownStore]). */
    private fun remember(a: InetAddress) {
        synchronized(known) {
            val newest = known.maxByOrNull { it.value }?.key
            known[a] = ++knownSeq
            if (newest == a) return   // nothing new to keep
            while (known.size > MAX_KNOWN) known.minByOrNull { it.value }?.let { known.remove(it.key) }
            val list = known.entries.sortedByDescending { it.value }.mapNotNull { it.key.hostAddress }
            try { knownStore?.save(list) } catch (e: Throwable) { log("link: can't keep the paired devices' addresses: $e") }
        }
    }

    private fun loadKnown() {
        val list = try { knownStore?.load() ?: return } catch (e: Throwable) { log("link: can't read the paired devices' addresses: $e"); return }
        synchronized(known) {
            // Newest first in the store: the oldest gets the lowest counter. Only address literals (never a name lookup).
            for (text in list.take(MAX_KNOWN).asReversed()) {
                if (!isAddressLiteral(text)) continue
                val a = try { InetAddress.getByName(text) } catch (_: Exception) { continue }
                if (!known.containsKey(a)) known[a] = ++knownSeq
            }
        }
    }

    /** "192.0.2.7", "2001:db8::7", "fe80::7%wlan0": parsed without a name lookup. */
    private fun isAddressLiteral(text: String): Boolean {
        val a = text.substringBefore('%')
        return a.isNotEmpty() && if (a.contains(':')) a.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            else a.all { it.isDigit() || it == '.' }
    }

    private fun endHandshake(from: InetAddress) {
        handshakes.decrementAndGet()
        handshakesFrom.compute(from) { _, n -> if (n == null || n <= 1) null else n - 1 }
    }

    private fun handshake(c: Socket) {
        var peer: Peer? = null
        try {
            val deadline = clockMs() + handshakeMs
            val inp = DeadlineInput(c, deadline)
            if (!Wire.readMagic(inp)) { c.close(); return }
            val m = Wire.read(DataInputStream(inp), Wire.MAX_HELLO)
            if (m.type != Wire.HELLO) { c.close(); return }
            val hello = m.kv()
            val ok = isAuthorized(hello)
            val p = Peer(c, name)
            peer = p
            p.clockMs = clockMs
            p.hello = hello
            p.authorized = ok
            val from = c.inetAddress
            if (ok) remember(from)
            if (!ok) {
                synchronized(unpaired) {
                    // A device that connects again replaces its oldest unpaired link (it no longer reads that one).
                    val mine = unpaired.entries.filter { it.key.remoteAddress == from }.sortedBy { it.value }
                    for (i in 0..mine.size - MAX_UNPAIRED_PER_ADDRESS) mine[i].key.close(IOException("the device connected again"))
                    if (unpaired.size >= MAX_UNPAIRED && !isKnown(from)) {
                        log("link: ${hello["name"] ?: "a device"} (${p.remote}) refused: $MAX_UNPAIRED devices already wait to pair")
                        c.close()
                        return
                    }
                    p.pairingOnly = true
                    p.onClosedInternal = { unpaired.remove(it) }
                    p.onPairInternal = { unpaired.replace(it, clockMs()) }
                    unpaired[p] = clockMs()
                }
            }
            // An unpaired device also gets [unpairedAck]'s keys (the TV shows its code there, before answering).
            val extra = if (ok) emptyMap() else unpairedAck(p).filterKeys { it !in PAIRED_ONLY_ACK_KEYS }
            val ack = helloAck(hello).filterKeys { ok || it !in PAIRED_ONLY_ACK_KEYS } + extra + ("paired" to ok)
            val out = c.getOutputStream()
            Wire.writeMagic(out)
            val dout = DataOutputStream(out)
            Wire.write(dout, Wire.HELLO_ACK, payload = Wire.kv(*ack.toList().toTypedArray()))
            dout.flush()
            if (ok) makeActive(p)
            onConnected(p)
            p.start()
        } catch (e: Throwable) {
            // Also errors (out of memory): this connection ends, the server goes on.
            try { c.close() } catch (_: Exception) {}
            try { peer?.close(e) } catch (_: Exception) {}
        }
    }

    private fun makeActive(p: Peer) {
        active?.takeIf { it !== p }?.let { old -> log("link: ${p.hello["name"] ?: p.remote} replaces ${old.hello["name"] ?: old.remote}"); old.close() }
        active = p
    }

    /** An unpaired peer entered the right PIN: it becomes the active tablet. */
    fun promote(p: Peer) {
        p.authorized = true
        p.pairingOnly = false
        unpaired.remove(p)
        p.remoteAddress?.let { remember(it) }
        makeActive(p)
    }

    /**
     * Closes unpaired links that connected or sent their last PIN [UNPAIRED_MS] ago, and those whose last word went out
     * [ENDING_MS] ago.
     */
    internal fun reap(now: Long) {
        for ((p, since) in unpaired) {
            val end = p.endingSince
            when {
                now - since >= UNPAIRED_MS -> p.close(IOException("not paired within ${UNPAIRED_MS / 60_000} minutes"))
                end >= 0 && now - end >= ENDING_MS -> p.close()
            }
        }
    }

    /** Reads with one deadline for the whole handshake, not one per read (a device dripping bytes can't stay). */
    private inner class DeadlineInput(private val socket: Socket, private val deadline: Long) : InputStream() {
        private val inp = socket.getInputStream()
        private fun arm() {
            val left = deadline - clockMs()
            if (left <= 0) throw SocketTimeoutException("handshake took too long")
            socket.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        override fun read(): Int { arm(); return inp.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { arm(); return inp.read(b, off, len) }
    }

    companion object {
        const val HANDSHAKE_MS = 5000
        /** Handshakes at a time; more connections are closed at once. */
        const val MAX_HANDSHAKES = 8
        /** Handshakes at a time from one device. */
        const val MAX_HANDSHAKES_PER_ADDRESS = 2
        /** Unpaired links at a time; more are refused. */
        const val MAX_UNPAIRED = 8
        /** Unpaired links at a time from one device; a new one closes its oldest. */
        const val MAX_UNPAIRED_PER_ADDRESS = 2
        /** Addresses of paired devices kept (the most recent ones). */
        const val MAX_KNOWN = 16
        /** An unpaired link is closed this long after it connected or sent its last PIN (a PIN is valid for 2 minutes). */
        const val UNPAIRED_MS = 3 * 60_000L
        /** After a locked pairing answer, the device gets this long to read it before its link is closed. */
        const val ENDING_MS = 2000L
        /** HELLO_ACK keys sent only to a paired device. */
        val PAIRED_ONLY_ACK_KEYS = setOf("name", "app", "screen", "free")
    }
}

/** The tablet side: connects, sends HELLO, waits for HELLO_ACK. Throws on any failure (TV app not open, wrong app). */
object LinkClient {
    fun connect(host: String, port: Int = Wire.PORT, hello: Map<String, Any?>, timeoutMs: Int = 3000, name: String = "tablet"): Peer {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            val out = s.getOutputStream()
            Wire.writeMagic(out)
            val dout = DataOutputStream(out)
            Wire.write(dout, Wire.HELLO, payload = Wire.kv(*hello.toList().toTypedArray()))
            dout.flush()
            val inp = s.getInputStream()
            if (!Wire.readMagic(inp)) throw java.io.IOException("not Tab Cast TV at $host:$port")
            val ack = Wire.read(DataInputStream(inp), Wire.MAX_HELLO)
            if (ack.type != Wire.HELLO_ACK) throw java.io.IOException("unexpected answer ${ack.type}")
            return Peer(s, name).also { it.hello = ack.kv() }
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }
}
