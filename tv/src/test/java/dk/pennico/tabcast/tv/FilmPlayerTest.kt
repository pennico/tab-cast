// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.webkit.RenderProcessGoneDetail
import dk.pennico.tabcast.link.FileServer
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.tv.FilmTestKit.castFilm
import dk.pennico.tabcast.tv.FilmTestKit.done
import dk.pennico.tabcast.tv.FilmTestKit.exo
import dk.pennico.tabcast.tv.FilmTestKit.fileKv
import dk.pennico.tabcast.tv.FilmTestKit.pairedTv
import dk.pennico.tabcast.tv.FilmTestKit.pump
import dk.pennico.tabcast.tv.FilmTestKit.srt
import dk.pennico.tabcast.tv.FilmTestKit.textFilm
import dk.pennico.tabcast.tv.FilmTestKit.tvPlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 0.6.1: a film from the tablet on the TV ([TvFilmPlayer]): new subtitles keep the player (and a pause), the same
 * subtitles at a new address change nothing, the error count starts over once it plays, a newer FILE wins over one
 * still starting, and a page renderer loss doesn't end the film. End to end as [FilmSubtitleTrackTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FilmPlayerTest {
    private var autoCheck = true
    @Before fun noUpdateChecks() { autoCheck = TvUpdates.autoCheck; TvUpdates.autoCheck = false }
    @After fun restoreUpdateChecks() { TvUpdates.autoCheck = autoCheck }

    private fun pause(tv: FilmTestKit.Tv) {
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.PAUSE)
        assertTrue("paused", pump { !tvPlayer(tv).playWhenReady && tv.last(Wire.Status.PLAYING) == "false" })
    }

    /** Subtitles chosen during a film: the same player goes on, paused if it was paused. */
    @Test fun newSubtitlesKeepThePlayerAndAPause() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Paused film.mkv")
        pause(tv)
        val before = exo(tv)
        tv.p.sendKv(Wire.FILE, *fileKv(server, textFilm(), "Paused film.mkv", srt("Hello"), "application/x-subrip"))
        assertTrue("the subtitles came", pump { tvPlayer(tv).subtitleChanges == 1 })
        assertTrue("the file's track is listed", pump { (tv.last(Wire.Status.S_TRACKS) ?: "").contains("from the tablet") })
        assertSame("the same player", before, exo(tv))
        assertFalse("still paused", tvPlayer(tv).playWhenReady)
        done(tv, server)
    }

    /** The tablet app restarted and serves the same film and subtitles at new addresses: nothing is prepared again. */
    @Test fun theSameSubtitlesAtANewAddressChangeNothing() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Resumed film.mkv", srt("Hello"), "application/x-subrip", tracks = 2)
        pause(tv)
        val before = exo(tv)
        val subsUrl = { tv.a.film?.subsUrl }
        val first = subsUrl()
        tv.p.sendKv(Wire.FILE, *fileKv(server, textFilm(), "Resumed film.mkv", srt("Hello"), "application/x-subrip"))
        assertTrue("the TV takes the new address", pump { subsUrl() != first })
        pump(1500) { false }
        assertEquals("not prepared again", 0, tvPlayer(tv).subtitleChanges)
        assertSame(before, exo(tv))
        // Other subtitles do change it.
        tv.p.sendKv(Wire.FILE, *fileKv(server, textFilm(), "Resumed film.mkv", srt("Goodbye"), "application/x-subrip"))
        assertTrue("new subtitles", pump { tvPlayer(tv).subtitleChanges == 1 })
        done(tv, server)
    }

    /**
     * Earlier errors stop counting once the film has played 10 s past the last one, not as soon as it plays: a broken
     * spot that fails again right after each retry must still end in "can't play this file".
     */
    @Test fun theErrorCountStartsOverOnlyAfterTheFilmPlaysOn() {
        assertFalse("just retried", TvFilmPlayer.errorsForgotten(1, playing = true, pos = 61.0, errorAt = 60.0))
        assertFalse("paused", TvFilmPlayer.errorsForgotten(1, playing = false, pos = 90.0, errorAt = 60.0))
        assertFalse("no errors", TvFilmPlayer.errorsForgotten(0, playing = true, pos = 90.0, errorAt = 60.0))
        assertTrue("played on", TvFilmPlayer.errorsForgotten(2, playing = true, pos = 70.0, errorAt = 60.0))

        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Errors film.mkv")
        pause(tv)
        tv.a.film!!.errors = 1
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.PLAY)
        assertTrue("plays", pump { tvPlayer(tv).playing })
        pump(1000) { false }
        assertEquals("a moment of play keeps the count", 1, tv.a.film?.errors)
        done(tv, server)
    }

    @Test fun retryWaitsGrowToTwentyFourSeconds() {
        assertEquals(listOf(3000L, 6000L, 12_000L, 24_000L, 24_000L), (1..5).map { TvFilmPlayer.retryWait(it) })
    }

    /** The cache opens on the worker thread; a FILE that comes while another film starts wins. */
    @Test fun aNewerFilmWinsOverOneStillStarting() {
        val tv = pairedTv()
        val server = FileServer()
        tv.p.sendKv(Wire.FILE, *fileKv(server, textFilm(), "First.mkv"))
        tv.p.sendKv(Wire.FILE, *fileKv(server, textFilm() + ByteArray(16), "Second.mkv"))
        assertTrue("the second film plays", pump { tv.a.film?.name == "Second.mkv" })
        pump(1500) { false }
        assertEquals("Second.mkv", tv.a.film?.name)
        assertEquals("player", tv.a.mode)
        val dirs = File(tv.a.filesDir, "films").listFiles()?.map { it.name } ?: emptyList()
        assertEquals("one film's cache on the TV: $dirs", 1, dirs.size)
        val films = TvActivity::class.java.getDeclaredField("films").apply { isAccessible = true }.get(tv.a) as TvFilms
        assertEquals("the cache opens on the worker thread", "tv-worker", films.startedOn)
        done(tv, server)
    }

    /**
     * A TV whose disk is too full for the film says so on its screen and to the tablet (STATUS error) instead of
     * loading for ever, and stops once there is room.
     */
    @Test fun aTooFullDiskIsShownOnTheTvAndTheTablet() {
        TvFilms.freeForTests = 100L shl 20
        try {
            val tv = pairedTv()
            val server = FileServer()
            castFilm(tv, server, textFilm(), "Full disk.mkv", tracks = 0)
            val why = TvFilmPlayer.noRoomText(100L shl 20)
            assertEquals("The TV has only 100 MB free: free some space on the TV", why)
            assertTrue("the tablet is told: ${tv.last(Wire.Status.ERROR)}", pump { tv.last(Wire.Status.ERROR) == why })
            assertTrue("the TV shows it", why in tv.a.findViewById<android.view.View>(android.R.id.content).texts())
            TvFilms.freeForTests = 10L shl 30
            assertTrue("gone once there is room: ${tv.last(Wire.Status.ERROR)}", pump(15_000) { tv.last(Wire.Status.ERROR) == null })
            done(tv, server)
        } finally {
            TvFilms.freeForTests = null
        }
    }

    /** Closing the film while the TV says its disk is too full takes the text away (the tablet no longer shows it). */
    @Test fun theTooFullDiskTextGoesWithTheFilm() {
        TvFilms.freeForTests = 100L shl 20
        try {
            val tv = pairedTv()
            val server = FileServer()
            castFilm(tv, server, textFilm(), "Closed full disk.mkv", tracks = 0)
            val why = TvFilmPlayer.noRoomText(100L shl 20)
            assertTrue("the tablet is told: ${tv.last(Wire.Status.ERROR)}", pump { tv.last(Wire.Status.ERROR) == why })
            tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.CLOSE)
            assertTrue("idle", pump { tv.last(Wire.Status.MODE) == "idle" })
            assertTrue("gone once the film is closed: ${tv.last(Wire.Status.ERROR)}", pump { tv.last(Wire.Status.ERROR) == null })
            done(tv, server)
        } finally {
            TvFilms.freeForTests = null
        }
    }

    private fun android.view.View.texts(): List<String> = when {
        visibility != android.view.View.VISIBLE -> emptyList()
        this is android.widget.TextView -> listOf(text.toString())
        this is android.view.ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
        else -> emptyList()
    }

    /** The page renderer dies while a film plays: a new WebView, and the film goes on. */
    @Test fun aRendererLossDuringAFilmKeepsTheFilm() {
        val tv = pairedTv()
        val server = FileServer()
        castFilm(tv, server, textFilm(), "Renderer film.mkv")
        pause(tv)
        val old = tv.a.web
        val film = tv.a.film
        val gone = object : RenderProcessGoneDetail() {
            override fun didCrash() = false
            override fun rendererPriorityAtExit() = 0
        }
        assertTrue(old.webViewClient.onRenderProcessGone(old, gone))
        pump(500) { false }
        assertNotSame("a new WebView", old, tv.a.web)
        assertTrue("in the activity's views", tv.a.web.parent != null && old.parent == null)
        assertSame("the same film", film, tv.a.film)
        assertEquals("player", tv.a.mode)
        assertTrue("still a player", exo(tv) != null)
        done(tv, server)
    }
}
