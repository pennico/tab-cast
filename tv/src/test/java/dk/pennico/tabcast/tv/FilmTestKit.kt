// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import dk.pennico.tabcast.link.FileServer
import dk.pennico.tabcast.link.LinkClient
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Films end to end in Robolectric: a paired tablet over the real link, a [FileServer] serving tiny generated Matroska
 * files, and TvActivity playing them (the TV's player reads them through its rolling cache).
 */
object FilmTestKit {
    class Tv(val c: ActivityController<TvActivity>, val a: TvActivity, val p: Peer, val status: CopyOnWriteArrayList<Map<String, String>>) {
        fun last(k: String) = status.lastOrNull()?.get(k)
    }

    fun pump(maxMs: Long = 8000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    fun pairedTv(): Tv {
        TvActivity.port = 0
        WebRemote.PORT_SETTING = 0
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        TvApp.pairing.hidePin()
        val pin = TvApp.pairing.showPin("test")!!
        val p = LinkClient.connect("127.0.0.1", a.linkPort!!, mapOf("name" to "test tablet"))
        val status = CopyOnWriteArrayList<Map<String, String>>()
        val pairRes = CopyOnWriteArrayList<Map<String, String>>()
        p.onMessage = { m -> if (m.type == Wire.STATUS) status += m.kv(); if (m.type == Wire.PAIR_RESULT) pairRes += m.kv() }
        p.start()
        p.sendKv(Wire.PAIR, "pin" to pin, "name" to "test tablet")
        assertTrue(pump { pairRes.isNotEmpty() })
        return Tv(c, a, p, status)
    }

    /** Close the film (the TV saves its position, keeps the cache) before the activity goes. */
    fun done(tv: Tv, server: FileServer) {
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.CLOSE)
        pump { tv.a.mode == "idle" && tv.a.film == null }
        server.stop(); tv.p.close(); tv.c.pause().stop().destroy()
    }

    // ------------------------------------------------------------------ a minimal Matroska writer (EBML)
    private fun id(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun size8(n: Long) = ByteArray(8).also { it[0] = 0x01; for (i in 1..7) it[i] = (n shr (8 * (7 - i))).toByte() }
    private fun el(idb: ByteArray, payload: ByteArray) = idb + size8(payload.size.toLong()) + payload
    private fun uint(idb: ByteArray, v: Long): ByteArray {
        var n = 1; while (n < 8 && (v ushr (8 * n)) != 0L) n++
        return el(idb, ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() })
    }
    private fun str(idb: ByteArray, s: String) = el(idb, s.toByteArray(Charsets.UTF_8))
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()

    /** A 10 s Matroska file with one subtitle track [codec] (and [codecPrivate]), one cue at 1-3 s. */
    fun mkv(codec: String, codecPrivate: ByteArray?, sample: ByteArray): ByteArray {
        val ebml = el(id(0x1A, 0x45, 0xDF, 0xA3), cat(uint(id(0x42, 0x86), 1), uint(id(0x42, 0xF7), 1), uint(id(0x42, 0xF2), 4),
            uint(id(0x42, 0xF3), 8), str(id(0x42, 0x82), "matroska"), uint(id(0x42, 0x87), 4), uint(id(0x42, 0x85), 2)))
        val dur = java.nio.ByteBuffer.allocate(8).putDouble(10_000.0).array()
        val info = el(id(0x15, 0x49, 0xA9, 0x66), cat(uint(id(0x2A, 0xD7, 0xB1), 1_000_000), el(id(0x44, 0x89), dur)))
        val entry = el(id(0xAE), cat(uint(id(0xD7), 1), uint(id(0x73, 0xC5), 1), uint(id(0x83), 0x11), uint(id(0x88), 1),
            str(id(0x22, 0xB5, 0x9C), "ita"), str(id(0x86), codec), codecPrivate?.let { el(id(0x63, 0xA2), it) } ?: ByteArray(0)))
        val tracks = el(id(0x16, 0x54, 0xAE, 0x6B), entry)
        val block = el(id(0xA1), cat(byteArrayOf(0x81.toByte(), 0x03, 0xE8.toByte(), 0x00), sample)) // track 1, +1000 ms
        val group = el(id(0xA0), cat(block, uint(id(0x9B), 2000)))
        val cluster = el(id(0x1F, 0x43, 0xB6, 0x75), cat(uint(id(0xE7), 0), group))
        return cat(ebml, el(id(0x18, 0x53, 0x80, 0x67), cat(info, tracks, cluster)))
    }

    /** A film with one playable text subtitle track. */
    fun textFilm() = mkv("S_TEXT/UTF8", null, "A line".toByteArray())

    val vobsubIdx = ("# VobSub index file, v7\nsize: 720x576\npalette: 000000, 828282, 828282, 828282, 828282, 828282, " +
        "828282, ffffff, 828282, bababa, 828282, 828282, 828282, 828282, 828282, 828282\n").toByteArray()

    /** A subtitle file in a format no Media3 version reads: listed, but the TV can't show it. */
    val unreadable = "UNREADABLE SUBTITLES 1\n" to "text/x-tabcast-unreadable"

    fun srt(line: String) = "1\n00:00:01,000 --> 00:00:03,000\n$line\n".toByteArray()

    fun source(b: ByteArray) = object : FileServer.Source {
        override val size = b.size.toLong()
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            val n = minOf(len.toLong(), size - pos).toInt(); if (n <= 0) return -1
            System.arraycopy(b, pos.toInt(), buf, off, n); return n
        }
    }

    /**
     * Sends [film] as a cast file (its port: [server] started once), with [subs] as a subtitle file from the tablet of
     * type [subsMime], and waits until the TV lists [tracks] subtitle tracks (0: until the film is on).
     */
    fun castFilm(tv: Tv, server: FileServer, film: ByteArray, name: String, subs: ByteArray? = null, subsMime: String? = null,
                 tracks: Int = 1) {
        tv.p.sendKv(Wire.FILE, *fileKv(server, film, name, subs, subsMime))
        if (tracks > 0) assertTrue("the TV lists the film's subtitle tracks: ${tv.last(Wire.Status.S_TRACKS)}",
            pump { (tv.last(Wire.Status.S_TRACKS) ?: "").split('|').count { it.isNotBlank() } >= tracks })
        else assertTrue("the film is on", pump { tv.a.film?.name == name })
    }

    /** A FILE message's kv for [film] served by [server] (a new address each time, as after a tablet app restart). */
    fun fileKv(server: FileServer, film: ByteArray, name: String, subs: ByteArray? = null, subsMime: String? = null): Array<Pair<String, Any?>> {
        val port = server.start()
        val e = server.add(name, "video/x-matroska", source(film))
        val extra = if (subs == null) emptyArray() else arrayOf<Pair<String, Any?>>(
            "subs" to server.url("127.0.0.1:$port", server.add("$name.subs", subsMime!!, source(subs))), "subsmime" to subsMime)
        return arrayOf("url" to server.url("127.0.0.1:$port", e), "name" to name, "size" to film.size,
            "id" to "$name|${film.size}", "mime" to "video/x-matroska", "rate" to 200, *extra)
    }

    /** The TV's Media3 player while a film plays (white box: the tests look at its track selection). */
    fun exo(tv: Tv): ExoPlayer? {
        val tp = TvActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(tv.a) as TvPlayer
        return TvPlayer::class.java.getDeclaredField("player").apply { isAccessible = true }.get(tp) as ExoPlayer?
    }

    fun tvPlayer(tv: Tv): TvPlayer = TvActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(tv.a) as TvPlayer

    /**
     * No player error during [ms] (0.5.3 showed "Trying again" within 3 s and never got further). The 10 s test film
     * may play to its end in Robolectric's clock, so the TV may be back on its start screen by then.
     */
    fun keepsPlaying(tv: Tv, ms: Long): Boolean {
        val errors = HashSet<String>()
        pump(ms) { tv.last(Wire.Status.ERROR)?.let { errors += it }; false }
        return errors.none { it.startsWith("Trying again") || it.startsWith("The TV can't play") || it.startsWith("TV player") }
    }
}
