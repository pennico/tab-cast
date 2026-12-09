// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import dk.pennico.tabcast.link.FileServer
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.tv.FilmTestKit.castFilm
import dk.pennico.tabcast.tv.FilmTestKit.done
import dk.pennico.tabcast.tv.FilmTestKit.exo
import dk.pennico.tabcast.tv.FilmTestKit.pairedTv
import dk.pennico.tabcast.tv.FilmTestKit.pump
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * A sound track the viewer chose that the TV can't play any more (the sound system that passed it through was switched
 * off) does not end the film: the choice is dropped and the film plays on with a track the TV can play.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FilmSoundTrackTest {
    private var autoCheck = true
    @Before fun noUpdateChecks() { autoCheck = TvUpdates.autoCheck; TvUpdates.autoCheck = false }
    @After fun restoreUpdateChecks() { TvUpdates.autoCheck = autoCheck }

    private fun id(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun size8(n: Long) = ByteArray(8).also { it[0] = 0x01; for (i in 1..7) it[i] = (n shr (8 * (7 - i))).toByte() }
    private fun el(idb: ByteArray, payload: ByteArray) = idb + size8(payload.size.toLong()) + payload
    private fun uint(idb: ByteArray, v: Long): ByteArray {
        var n = 1; while (n < 8 && (v ushr (8 * n)) != 0L) n++
        return el(idb, ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() })
    }
    private fun str(idb: ByteArray, s: String) = el(idb, s.toByteArray(Charsets.UTF_8))
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
    private fun dbl(v: Double) = java.nio.ByteBuffer.allocate(8).putDouble(v).array()

    /** A 10 s Matroska file with a text track (1) and an audio track (2) of [audioCodec]. */
    private fun textAndAudioFilm(audioCodec: String): ByteArray {
        val ebml = el(id(0x1A, 0x45, 0xDF, 0xA3), cat(uint(id(0x42, 0x86), 1), uint(id(0x42, 0xF7), 1), uint(id(0x42, 0xF2), 4),
            uint(id(0x42, 0xF3), 8), str(id(0x42, 0x82), "matroska"), uint(id(0x42, 0x87), 4), uint(id(0x42, 0x85), 2)))
        val info = el(id(0x15, 0x49, 0xA9, 0x66), cat(uint(id(0x2A, 0xD7, 0xB1), 1_000_000), el(id(0x44, 0x89), dbl(10_000.0))))
        val t1 = el(id(0xAE), cat(uint(id(0xD7), 1), uint(id(0x73, 0xC5), 1), uint(id(0x83), 0x11), uint(id(0x88), 1),
            str(id(0x22, 0xB5, 0x9C), "ita"), str(id(0x86), "S_TEXT/UTF8")))
        val audio = el(id(0xE1), cat(el(id(0xB5), dbl(48_000.0)), uint(id(0x9F), 6)))
        val t2 = el(id(0xAE), cat(uint(id(0xD7), 2), uint(id(0x73, 0xC5), 2), uint(id(0x83), 2), uint(id(0x88), 1),
            str(id(0x22, 0xB5, 0x9C), "eng"), str(id(0x86), audioCodec), audio))
        val tracks = el(id(0x16, 0x54, 0xAE, 0x6B), cat(t1, t2))
        val b1 = el(id(0xA1), cat(byteArrayOf(0x81.toByte(), 0x03, 0xE8.toByte(), 0x00), "A line".toByteArray()))
        val g1 = el(id(0xA0), cat(b1, uint(id(0x9B), 2000)))
        val b2 = el(id(0xA3), cat(byteArrayOf(0x82.toByte(), 0x00, 0x00, 0x80.toByte()), ByteArray(512) { 7 }))
        val cluster = el(id(0x1F, 0x43, 0xB6, 0x75), cat(uint(id(0xE7), 0), b2, g1))
        return cat(ebml, el(id(0x18, 0x53, 0x80, 0x67), cat(info, tracks, cluster)))
    }

    @Test fun aChosenSoundTrackThatFailsIsDroppedAndTheFilmPlaysOn() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textAndAudioFilm("A_DTS"), "Dts film.mkv")
        assertTrue(pump { (tv.last(Wire.Status.A_TRACKS) ?: "").isNotBlank() })
        val exo = exo(tv)!!
        // Forced as if it had been playable when it was chosen.
        val g = exo.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO }
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
        val errors = mutableListOf<String>()
        pump(12_000) { tv.last(Wire.Status.ERROR)?.let { if (errors.lastOrNull() != it) errors += it }; false }
        assertTrue("the film ended: $errors", errors.none { it.startsWith("The TV can't play") })
        assertTrue("the choice is dropped", exo.trackSelectionParameters.overrides.keys.none { it.type == C.TRACK_TYPE_AUDIO })
        done(tv, server)
    }
}
