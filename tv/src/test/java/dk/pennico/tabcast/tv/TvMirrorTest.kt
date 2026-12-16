// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.os.Looper
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 0.6.1: the mirrored screen's decoder side with Robolectric's stand-in decoder. While it waits for a frame that can
 * start the picture, the TV asks for a key frame again (once a second), also when nothing comes. A decoder that keeps
 * failing, or can't be made again, is tried again after growing pauses, and after five failures in 10 s mirroring stops.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvMirrorTest {
    private var mirror: TvMirror? = null
    @After fun tearDown() { mirror?.release(); ShadowMediaCodec.clearCodecs() }

    private fun surface() = Surface(SurfaceTexture(0))

    private fun decoder(process: (java.nio.ByteBuffer, java.nio.ByteBuffer) -> Unit) =
        ShadowMediaCodec.addDecoder(MediaFormat.MIMETYPE_VIDEO_VP8, ShadowMediaCodec.CodecConfig(64 shl 10, 64 shl 10) { i, o -> process(i, o) })

    /** Feeds a frame every 50 ms of the (Robolectric) clock for [ms], waiting a little real time too. */
    private fun feed(m: TvMirror, ms: Long, key: Boolean) {
        var t = 0L
        while (t < ms) {
            m.video(ByteArray(100) { 1 }, key, t * 1000)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(15)
            t += 50
        }
    }

    @Test fun asksForAKeyFrameAgainWhileWaitingForOne() {
        decoder { i, o -> o.put(i) }
        val asks = AtomicInteger()
        val m = TvMirror(onNeedKey = { asks.incrementAndGet() }, log = {})
        mirror = m
        m.configureVideo(640, 360, "vp8")
        m.setSurface(surface())
        feed(m, 3200, key = false) // the key frame never comes
        assertTrue("asked again while dropping: ${asks.get()}", asks.get() >= 3)
        assertTrue("not more than about once a second: ${asks.get()}", asks.get() <= 6)
    }

    /** A still screen: the answer to the first ask got lost, and then nothing more comes. The TV asks again anyway. */
    @Test fun asksAgainWhenAStillScreenSendsNothing() {
        decoder { i, o -> o.put(i) }
        val asks = AtomicInteger()
        val m = TvMirror(onNeedKey = { asks.incrementAndGet() }, log = {})
        mirror = m
        m.configureVideo(640, 360, "vp8")
        m.setSurface(surface())
        feed(m, 300, key = false)
        val before = asks.get()
        var t = 0L
        while (t < 2600) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); Thread.sleep(15); t += 50 }
        assertTrue("asked again with nothing coming: $before then ${asks.get()}", asks.get() - before >= 2)
    }

    /**
     * The decoder falls behind and the waiting pictures are dropped: what follows builds on dropped ones, so nothing is
     * decoded until a key frame comes, and the TV asks for it again (the first ask may get lost).
     */
    @Test fun afterAnOverflowItWaitsForAKeyFrameAndAsksAgain() {
        val decoded = CopyOnWriteArrayList<Byte>()
        val hold = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        decoder { i, o -> decoded += i.get(i.position()); entered.countDown(); hold.await(10, java.util.concurrent.TimeUnit.SECONDS); o.put(i) }
        val asks = AtomicInteger()
        val m = TvMirror(onNeedKey = { asks.incrementAndGet() }, log = {})
        mirror = m
        m.configureVideo(640, 360, "vp8")
        m.setSurface(surface())
        fun frame(mark: Int, key: Boolean) = m.video(ByteArray(100) { mark.toByte() }, key, 0)
        frame(1, true)
        assertTrue("the first picture is being decoded", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        repeat(11) { frame(2, false) } // one too many: dropped
        val before = asks.get()
        hold.countDown()
        var t = 0L
        while (t < 2600) { frame(3, false); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); Thread.sleep(15); t += 50 }
        assertTrue("asked again: $before then ${asks.get()}", asks.get() - before >= 2)
        assertEquals("nothing decoded without its key frame", listOf<Byte>(1), decoded.toList())
        frame(4, true)
        val end = System.currentTimeMillis() + 5000
        while (4.toByte() !in decoded && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("the key frame starts the picture again: $decoded", 4.toByte() in decoded)
    }

    /** The decoder fails, and then it can't even be made again: that counts too, and mirroring stops. */
    @Test fun aDecoderThatCantBeMadeAgainStopsMirroring() {
        val logs = CopyOnWriteArrayList<String>()
        decoder { _, _ -> throw IllegalStateException("broken decoder") }
        val failed = CopyOnWriteArrayList<String>()
        val m = TvMirror(onNeedKey = {}, log = { logs += it }, onFailed = { failed += it })
        m.decoderFailsForTests = { logs.any { it.startsWith("mirror: decoder error") } }
        mirror = m
        m.configureVideo(640, 360, "vp8")
        m.setSurface(surface())
        val end = System.currentTimeMillis() + 10_000
        while (failed.isEmpty() && System.currentTimeMillis() < end) feed(m, 200, key = true)
        assertTrue("tried to make it again: $logs", logs.any { it.startsWith("mirror: no ") })
        assertEquals("mirroring stopped once: $logs", 1, failed.size)
    }

    @Test fun aDecoderThatKeepsFailingStopsMirroring() {
        val made = AtomicInteger()
        decoder { _, _ -> made.incrementAndGet(); throw IllegalStateException("broken decoder") }
        val failed = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val m = TvMirror(onNeedKey = {}, log = { logs += it }, onFailed = { failed += it })
        mirror = m
        m.configureVideo(640, 360, "vp8")
        m.setSurface(surface())
        val end = System.currentTimeMillis() + 10_000
        while (failed.isEmpty() && System.currentTimeMillis() < end) feed(m, 200, key = true)
        assertEquals("mirroring stopped once: $logs", 1, failed.size)
        val errors = logs.count { it.startsWith("mirror: decoder error") }
        assertEquals("five failures, no more: $logs", 5, errors)
    }
}
