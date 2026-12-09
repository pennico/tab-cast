// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.os.Handler
import android.os.SystemClock
import dk.pennico.tabcast.AppLog
import dk.pennico.tabcast.link.FilmCache
import dk.pennico.tabcast.link.Wire.Status
import kotlin.math.roundToInt

/**
 * 0.6.1: a film from the tablet on the TV's screen (Wire.FILE): its rolling cache, the player, subtitles, sound and
 * subtitle tracks, errors and the play position. Was part of TvActivity; the activity keeps the screen (modes, notes,
 * STATUS) and reaches it through [Host]. Runs on the main thread; disk work goes to [bg].
 */
class TvFilmPlayer(
    private val films: TvFilms,
    private val player: TvPlayer,
    private val main: Handler,
    private val bg: Handler,
    private val host: Host,
) {
    /** What the film needs from the activity. */
    interface Host {
        /** The film takes the screen: mirroring, the page's player and the page stop; the mode becomes "player". */
        fun takeScreen()
        /** The film is over (ended, or it can't start): the start screen. */
        fun showIdle()
        /** Whether the screen still shows the film (mode "player"). */
        val showing: Boolean
        fun note(s: String, ms: Long = 4000)
        /** The one-line problem STATUS shows ("error"), or null. */
        var error: String?
        /** Something changed: send STATUS now. */
        fun changed()
    }

    /** The film on the screen, once its cache is open (see [starting]). */
    var film: TvFilms.Film? = null
        private set
    /** 0.6.1: a film whose cache is being opened on [bg] (the previous film's cache may take seconds to delete). */
    private var starting: String? = null
    private var startingName: String? = null
    /** Where the film was at its last error: the error count starts over once it has played [ERRORS_FORGOTTEN_S] past it. */
    private var errorAt = 0.0
    /** Bumped by every start and close: a start that finishes after a newer one (or a close) is dropped. */
    @Volatile private var gen = 0
    private var lastPosSave = 0L
    private var waitingShown = false
    /** The "disk too full" problem shown now (STATUS error and note), or null. */
    private var noRoomShown: String? = null

    /** A film is on the screen or on its way there. */
    val active: Boolean get() = film != null || starting != null

    /** The film's name for STATUS, also while it starts. */
    val title: String? get() = film?.name ?: startingName

    init {
        player.onEnded = { main.post { ended() } }
        player.onTracks = { main.post { tracks() } }
    }

    // ---------------------------------------------------------------------------------------------- start

    /** Wire.FILE: play a film the tablet serves, through the TV's rolling cache. */
    fun play(kv: Map<String, String>) {
        val rate = kv["rate"]?.toDoubleOrNull()
        val same = film?.takeIf { it.ref == films.refOf(kv) && host.showing }
        if (same != null) { again(same, kv, rate); return }
        if (starting != null && starting == films.refOf(kv) && host.showing) { AppLog.i("film: already starting it"); return }
        close(save = true)
        host.takeScreen()
        val ref = films.refOf(kv) ?: run {
            AppLog.i("film: bad FILE message (${kv.keys})")
            host.note("The tablet sent a file the TV can't open"); host.showIdle(); return
        }
        val g = ++gen
        starting = ref
        startingName = kv["name"]?.takeIf { it.isNotBlank() } ?: "Film"
        host.error = null
        host.note("$startingName · starting…")
        host.changed()
        // 0.6.1: on the worker thread: removing the previous film's cache (GBs, hundreds of files), opening this one's
        // (a stat per chunk) and fetching its subtitle file (0.5.1: before the player starts, so it has them from the
        // start and while the tablet sleeps). 0.5.x did the first two on the main thread: the TV froze for seconds.
        bg.post {
            if (g != gen) return@post
            val f = films.start(kv, rate)
            if (f != null && g != gen) { f.cache.close(); return@post }
            if (f?.subsUrl != null) films.fetchSubtitles(f)
            val startMs = f?.let { films.resumeAt(it.id) } ?: 0L
            // Closed or replaced while the subtitles came: the cache goes here (the worker may stop after this).
            if (f != null && g != gen) { f.cache.close(); return@post }
            main.post { started(g, f, startMs) }
        }
    }

    private fun started(g: Int, f: TvFilms.Film?, startMs: Long) {
        // FilmCache.close only signals its thread: fine here, and the worker may already have stopped (onDestroy).
        if (g != gen) { f?.cache?.close(); return }
        starting = null
        startingName = null
        if (f == null) {
            AppLog.i("film: bad FILE message")
            host.note("The tablet sent a file the TV can't open")
            if (host.showing) host.showIdle()
            host.changed()
            return
        }
        if (!host.showing) { f.cache.close(); return } // the screen went elsewhere meanwhile
        film = f
        player.playFilm(f.uri, films.mime(f), films.subtitles(f), FilmRouting(f.cache, FilmRouting.http()), startMs, f.name)
        host.note(if (startMs > 0) "${f.name} · from ${fmt(startMs / 1000.0)}" else f.name)
        host.changed()
    }

    /** The same film again: the tablet app restarted and serves it at a new address, or subtitles were chosen. */
    private fun again(same: TvFilms.Film, kv: Map<String, String>, rate: Double?) {
        kv["url"]?.takeIf { it.startsWith("http") && it != same.cache.url }?.let { u ->
            same.cache.url = u
            AppLog.i("film \"${same.name}\": the tablet serves it again at a new address; playing on")
        }
        rate?.let { same.cache.rateBitsPerSec = (it * 1_000_000).toLong() }
        // 0.5.1: subtitles chosen on the tablet while the film plays: fetch them, go on from the same place with them.
        val subs = kv["subs"]?.takeIf { it.startsWith("http") }
        if (subs != null && subs != same.subsUrl) {
            val before = Triple(same.subsUrl, same.subsMime, same.subsFile)
            same.subsUrl = subs; same.subsMime = kv["subsmime"]
            bg.post {
                val got = films.fetchSubtitles(same)
                main.post {
                    if (film !== same || !host.showing) return@post
                    when {
                        // Not fetched: the film keeps what it shows, and the same FILE later tries again.
                        !got.fetched || got.file == null -> {
                            if (same.subsUrl == subs) { same.subsUrl = before.first; same.subsMime = before.second; same.subsFile = before.third }
                            host.note("The TV couldn't get the subtitles from the tablet")
                        }
                        // 0.6.1: the same file at a new address (the tablet app restarted): nothing changes for the viewer.
                        !got.changed -> AppLog.i("film \"${same.name}\": same subtitles; playing on")
                        else -> {
                            player.changeFilmSubtitles(same.uri, films.mime(same), films.subtitles(same))
                            host.note("Subtitles on")
                        }
                    }
                    host.changed()
                }
            }
            return
        }
        host.note(same.name)
        host.changed()
    }

    // ---------------------------------------------------------------------------------------------- end

    /** Ends the film on the screen (Back, Close, another page or film); its cache and position stay. */
    fun close(save: Boolean) {
        gen++
        starting = null
        startingName = null
        clearNoRoom()
        val f = film ?: return
        if (save) savePosition()
        film = null
        player.release()
        bg.post { f.cache.close() }
        AppLog.i("film \"${f.name}\" closed (position kept)")
    }

    fun savePosition() {
        val f = film ?: return
        if (!player.active) return
        films.savePosition(f.id, player.position, player.duration)
    }

    private fun ended() {
        val f = film ?: return
        film = null
        clearNoRoom()
        player.release()
        bg.post { films.finished(f) }
        host.showIdle()
        host.note("Finished: ${f.name}")
        host.changed()
    }

    // ------------------------------------------------------------------------------------------- tracks

    private fun tracks() {
        val f = film ?: return
        player.duration?.let { f.duration = it }
        player.noSound()?.let { why ->
            if (host.error != why) { host.error = why; AppLog.i("film: $why"); host.note(why) }
        }
    }

    /** Cmd.AUDIO: 0.5.4: a track this TV can't play is refused (the film keeps its sound). */
    fun audio(i: Int) {
        if (player.selectAudio(i)) AppLog.i("film: audio track $i")
        else { AppLog.i("film: audio track $i refused (can't play here)"); host.note(CANT_PLAY_SOUND) }
    }

    /** Cmd.SUBS: [i] < 0 = off. 0.5.4: a track this TV can't show is refused (the film keeps its subtitles). */
    fun subtitles(i: Int) {
        if (player.selectText(i)) AppLog.i("film: subtitles ${if (i < 0) "off" else "track $i"}")
        else { AppLog.i("film: subtitle track $i refused (can't be shown here)"); host.note(CANT_SHOW_SUBS) }
    }

    // ------------------------------------------------------------------------------------------- errors

    /**
     * The player failed while a film plays: true when handled here. A film never ends in an error that needs a human:
     * prepare again where it was, with growing pauses (3, 6, 12, then 24 s), except when the file itself can't be
     * read or decoded here (not a network matter): say so and stop. Errors that come from the subtitles never get
     * here: [TvPlayer] turns the subtitles off and plays on (0.5.4).
     */
    fun failed(e: String): Boolean {
        val f = film ?: return starting != null
        f.errors++
        errorAt = player.position
        if (("PARSING" in e || "DECOD" in e || "UNSUPPORTED" in e) && f.errors >= 2) {
            host.error = "The TV can't play this file ($e)"
            AppLog.i("film: giving up, the TV can't play \"${f.name}\" ($e)")
            host.note(host.error!!)
            host.changed()
            return true
        }
        val wait = retryWait(f.errors)
        host.error = "Trying again in ${wait / 1000} s ($e)"
        AppLog.i("film: player error #${f.errors} ($e); preparing again in ${wait / 1000} s")
        main.postDelayed({ if (film === f) { player.retry(); host.error = null; host.changed() } }, wait)
        host.changed()
        return true
    }

    // ------------------------------------------------------------------------------------------- status

    /**
     * Once a second while a film plays: position saved every 10 s; "Waiting for the tablet" while it waits; the TV's
     * free space when its disk is too full for the film (a note here, the STATUS error on the tablet).
     */
    fun tick() {
        val f = film ?: return
        if (!host.showing) return
        player.duration?.let { f.duration = it }
        val now = SystemClock.elapsedRealtime()
        if (now - lastPosSave > 10_000 && player.playing) { lastPosSave = now; savePosition() }
        // 0.6.1: played well past the last error: the next error is a new problem (0.5.x kept counting, so one late
        // decode error ended a long film, and every retry waited the longest). Not at the first frame after a retry:
        // a broken spot that fails again right away must still end in "The TV can't play this file".
        if (f.errors > 0 && errorsForgotten(f.errors, player.playing, player.position, errorAt)) {
            AppLog.i("film: playing again for ${ERRORS_FORGOTTEN_S.toInt()} s after ${f.errors} error(s)")
            f.errors = 0
        }
        val st = f.cache.stats()
        val free = films.free()
        val noRoom = player.buffering && FilmCache.lacksRoom(st, FilmCache.budgetFor(st.cached, free))
        if (noRoom) {
            val why = noRoomText(free)
            if (noRoomShown == null) AppLog.i("film: $why (it may use ${FilmCache.budgetFor(st.cached, free) shr 20} MB)")
            if (host.error != why) { host.error = why; host.changed() }
            noRoomShown = why
            host.note(why)
            return
        }
        if (clearNoRoom()) host.changed()
        val waiting = st.waiting && player.buffering
        if (waiting) {
            if (!waitingShown) AppLog.i("film: waiting for the tablet at ${fmt(player.position)} (${f.cache.stats().lastError})")
            waitingShown = true
            host.note("Waiting for the tablet… (wake it up; the film goes on by itself)")
        } else if (waitingShown) {
            waitingShown = false
            AppLog.i("film: the tablet answers again; playing on")
            host.note("Playing on")
        }
    }

    /**
     * The film's "only N MB free" text goes with the film (or once there is room): it asks for something that no
     * longer applies. Another error shown since stays. True when the STATUS error changed (the caller sends it).
     */
    private fun clearNoRoom(): Boolean {
        val shown = noRoomShown ?: return false
        noRoomShown = null
        if (host.error != shown) return false
        host.error = null
        return true
    }

    /** STATUS of the film: how much of it the TV holds, whether it waits for the tablet, tracks. */
    fun status(pos: Double): Map<String, String> {
        // Still starting (its cache opens on the worker): a film already, so the remotes show the film's controls.
        val f = film ?: return starting?.let { mapOf(Status.KIND to "file", Status.FILE_ID to it) } ?: emptyMap()
        val st = f.cache.stats()
        val a = player.audioTracks()
        val t = player.textTracks()
        return listOf(
            Status.KIND to "file",
            Status.FILE_ID to f.ref,
            Status.HELD_TO to f.heldTo(pos)?.let { (it * 10).roundToInt() / 10.0 },
            Status.HELD to (st.cached * 1000 / st.size.coerceAtLeast(1)) / 1000.0,
            Status.COMPLETE to st.complete,
            Status.WAITING to (st.waiting && player.buffering),
            Status.FREE to films.free(),
            Status.CACHE to FilmCache.budgetFor(st.cached, films.free()),
            Status.A_TRACKS to a.joinToString("|") { it.label.replace('|', '/') },
            Status.A_TRACK to a.indexOfFirst { it.selected },
            Status.S_TRACKS to t.joinToString("|") { it.label.replace('|', '/') },
            Status.S_TRACK to t.indexOfFirst { it.selected },
            Status.NO_SOUND to player.noSound(),
        ).filter { it.second != null }.associate { it.first to it.second.toString() }
    }

    companion object {
        /** 0.5.4: notes when a chosen track can't be used here (the film keeps its current track). */
        const val CANT_SHOW_SUBS = "This subtitle track can't be shown on this TV · choose a subtitle file on the tablet instead"
        const val CANT_PLAY_SOUND = "This sound track can't play on this TV"

        /** Seconds of play past the last error after which the error count starts over. */
        const val ERRORS_FORGOTTEN_S = 10.0

        fun errorsForgotten(errors: Int, playing: Boolean, pos: Double, errorAt: Double) =
            errors > 0 && playing && pos - errorAt >= ERRORS_FORGOTTEN_S

        /** The pause before the [errors]-th retry: 3, 6, 12, then 24 s. */
        fun retryWait(errors: Int): Long = 3000L shl (errors - 1).coerceIn(0, 3)

        /** The TV's disk is too full for the film. */
        fun noRoomText(free: Long) = "The TV has only ${free.coerceAtLeast(0) shr 20} MB free: free some space on the TV"

        fun fmt(sec: Double): String {
            val s = sec.toLong()
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
    }
}
