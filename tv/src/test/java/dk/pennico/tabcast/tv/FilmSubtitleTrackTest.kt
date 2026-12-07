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
import dk.pennico.tabcast.tv.FilmTestKit.keepsPlaying
import dk.pennico.tabcast.tv.FilmTestKit.mkv
import dk.pennico.tabcast.tv.FilmTestKit.pairedTv
import dk.pennico.tabcast.tv.FilmTestKit.pump
import dk.pennico.tabcast.tv.FilmTestKit.srt
import dk.pennico.tabcast.tv.FilmTestKit.textFilm
import dk.pennico.tabcast.tv.FilmTestKit.unreadable
import dk.pennico.tabcast.tv.FilmTestKit.vobsubIdx
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 0.5.4: a subtitle track the TV can't show must not stop the film. Before (Media3 1.4.1, a film's own VobSub track),
 * choosing it forced the track on, the player failed, and every retry failed again with the same track. Media3 1.9
 * reads VobSub, so that one is now a normal track; a subtitle file in a format no player reads takes its place here.
 * 0.6.1: also the text-track selection itself (a chosen file is shown, Off turns text off). End to end through
 * TvActivity over the real link and FileServer, with a tiny generated Matroska file ([FilmTestKit]).
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FilmSubtitleTrackTest {
    private var autoCheck = true
    @Before fun noUpdateChecks() { autoCheck = TvUpdates.autoCheck; TvUpdates.autoCheck = false }
    @After fun restoreUpdateChecks() { TvUpdates.autoCheck = autoCheck }

    private fun unplayableIndex(tv: FilmTestKit.Tv) = (tv.last(Wire.Status.S_TRACKS) ?: "").split('|').indexOfFirst { "can't play here" in it }

    /** Media3 1.9 reads VobSub (DVD picture subtitles): the film's own VobSub track is listed as playable and can be chosen. */
    @Test fun aVobSubTrackCanBeChosen() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, mkv("S_VOBSUB", vobsubIdx, ByteArray(64) { 1 }), "Vobsub film.mkv")
        assertFalse("VobSub is not marked unplayable", tv.last(Wire.Status.S_TRACKS)!!.contains("can't play here"))
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.SUBS, "v" to "0")
        assertTrue("the VobSub track is selected", pump { tv.last(Wire.Status.S_TRACK) == "0" })
        assertTrue("the film plays on with it", keepsPlaying(tv, 6_000))
        done(tv, server)
    }

    @Test fun choosingAnUnplayableSubtitleTrackIsRefusedAndTheFilmPlaysOn() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Text film.mkv", unreadable.first.toByteArray(), unreadable.second, tracks = 2)
        val i = unplayableIndex(tv)
        assertTrue("the TV marks the unreadable file's track: ${tv.last(Wire.Status.S_TRACKS)}", i >= 0)
        val before = exo(tv)!!.trackSelectionParameters
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.SUBS, "v" to "$i")
        pump(1000) { false }
        // Refused up front: the selection is as it was (the fallback would have forced it, then turned all text off).
        assertEquals("the selection is unchanged", before, exo(tv)!!.trackSelectionParameters)
        assertTrue("the film keeps playing after the unplayable track was chosen", keepsPlaying(tv, 8_000))
        assertFalse("the unplayable track is not selected", tv.last(Wire.Status.S_TRACK) == "$i")
        done(tv, server)
    }

    /** The second line of defence: a subtitle track that fails while playing is turned off, and the film goes on. */
    @Test fun aSubtitleTrackThatFailsWhilePlayingIsTurnedOff() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Text film 2.mkv", unreadable.first.toByteArray(), unreadable.second, tracks = 2)
        // Force the track the way 0.5.3 did, past the new check (as an older tablet's command might).
        val exo = exo(tv)!!
        val g = exo.currentTracks.groups.first { it.type == C.TRACK_TYPE_TEXT && !it.isTrackSupported(0) }
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
        assertTrue("the film keeps playing after the subtitle track failed", keepsPlaying(tv, 10_000))
        assertTrue("subtitles are off", exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        done(tv, server)
    }

    @Test fun aPlayableSubtitleTrackCanStillBeChosen() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Text film.mkv")
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.SUBS, "v" to "off")
        assertTrue(pump { tv.last(Wire.Status.S_TRACK) == "-1" || tv.last(Wire.Status.S_TRACK) == null })
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.SUBS, "v" to "0")
        assertTrue("the playable track is selected", pump { tv.last(Wire.Status.S_TRACK) == "0" })
        done(tv, server)
    }

    /** 0.6.1 : a subtitle file from the tablet is shown with the film from the start, and Off turns text off. */
    @Test fun aSubtitleFileIsShownAndOffTurnsTextOff() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "File subs.mkv", srt("Hello"), "application/x-subrip", tracks = 2)
        val labels = tv.last(Wire.Status.S_TRACKS)!!.split('|')
        val file = labels.indexOfFirst { "from the tablet" in it }
        assertTrue("the file's track is listed: $labels", file >= 0)
        assertTrue("the file's track is the one shown", pump { tv.last(Wire.Status.S_TRACK) == "$file" })
        assertFalse("text is on", exo(tv)!!.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.SUBS, "v" to "off")
        assertTrue("no track shown", pump { tv.last(Wire.Status.S_TRACK) == "-1" })
        assertTrue("text is disabled in the player", exo(tv)!!.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        done(tv, server)
    }
}
