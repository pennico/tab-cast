// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.net.Uri
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.files.FileCast
import dk.pennico.tabcast.link.LinkServer
import dk.pennico.tabcast.link.Peer
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.link.Wire.Cmd
import dk.pennico.tabcast.link.Wire.Status
import dk.pennico.tabcast.look.Look
import dk.pennico.tabcast.tvlink.TvLink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The TV remote follows what the TV says: tracks the TV can't play are greyed out and explained (never sent),
 * mirroring shows no seek or play/pause, a paused film says paused, and "Check the TV for updates" asks the TV to look
 * (without installing) and shows its answer. A fake Tab Cast TV over a socket.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1024dp-h768dp-land-xhdpi")
class TvRemoteStatesTest {
    private lateinit var tv: LinkServer
    private val cmds = CopyOnWriteArrayList<Map<String, String>>()
    private val files = CopyOnWriteArrayList<Map<String, String>>()
    @Volatile private var tablet: Peer? = null
    private var c: ActivityController<TvRemoteActivity>? = null

    @Before fun fakeTv() {
        TvLink.disconnect() // whatever an earlier test left (a connect still on its way) can't touch this link's state
        tv = LinkServer(0, "fake-tv", helloAck = { mapOf("name" to "Test TV", "screen" to "1920x1080", "files" to "1") }) { p ->
            tablet = p
            p.onMessage = { m -> if (m.type == Wire.CMD) cmds += m.kv() else if (m.type == Wire.FILE) files += m.kv() }
        }
        tv.start()
        TvLink.port = tv.localPort
        assertNull(runBlocking { TvLink.connect("127.0.0.1", "Test TV") })
    }

    @After fun stop() {
        c?.pause()?.stop()?.destroy()
        TvLink.disconnect()
        tv.stop()
        TabCastApp.prefs.lastFile = null
    }

    private fun pump(cond: () -> Boolean = { false }): Boolean {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return true
            Thread.sleep(15)
        }
        return cond()
    }

    private fun all(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)

    private fun open(): TvRemoteActivity {
        val ctl = Robolectric.buildActivity(TvRemoteActivity::class.java).setup()
        c = ctl
        assertTrue(pump { tablet != null })
        return ctl.get()
    }

    /** Sends a whole STATUS (the TV always sends all of it) and waits until the tablet has it. */
    private fun status(vararg kv: Pair<String, Any?>) {
        val want = kv.filter { it.second != null }.associate { it.first to it.second.toString() }
        tablet!!.sendKv(Wire.STATUS, *kv)
        assertTrue(pump { TvLink.state.value.status == want })
        pump()
    }

    private fun shown(a: TvRemoteActivity) = all(a.window.decorView).filter { it.isShown }
    private fun textShown(a: TvRemoteActivity, t: String) = shown(a).firstOrNull { (it as? TextView)?.text?.toString() == t }
    private fun head(a: TvRemoteActivity) = shown(a).mapNotNull { (it as? TextView)?.text?.toString() }.first { it.startsWith("Test TV") }

    private fun film(vararg extra: Pair<String, Any?>) = status(Status.MODE to "player", Status.KIND to "file", Status.TITLE to "Big film.mkv",
        Status.PLAYING to true, Status.POS to 600.0, Status.DUR to 7200.0, Status.COMPLETE to true, Status.VOLUME to 1.0,
        Status.FILE_ID to "Big film.mkv|1000", *extra)

    private fun latestDialog(): AlertDialog = (ShadowDialog.getLatestDialog() as AlertDialog).also { assertTrue(it.isShowing) }

    @Test fun tracksTheTvCantPlayAreGreyedOutAndExplainedNotSent() {
        // The film the tablet sent last, held completely by the TV after the app restarted: a subtitle file can still be added.
        TabCastApp.prefs.lastFile = "content://example.invalid/film\nBig film.mkv|1000"
        val a = open()
        film(Status.A_TRACKS to "English · 5.1|Italiano (dts: can't play here)", Status.A_TRACK to 0,
            Status.S_TRACKS to "English|Italian (vobsub: can't play here)", Status.S_TRACK to -1)
        textShown(a, "Subtitles…")!!.performClick()
        pump()
        val d = latestDialog()
        val items = (0 until d.listView.adapter.count).map { d.listView.adapter.getItem(it) as CharSequence }
        assertEquals(listOf("English", "Italian (vobsub: can't play here)", "Off  ✓", "Choose a subtitle file…"), items.map { it.toString() })
        fun grey(t: CharSequence) = (t as? Spanned)?.getSpans(0, t.length, ForegroundColorSpan::class.java)?.any { it.foregroundColor == Look.IDLE } == true
        assertTrue("the unplayable track is greyed out", grey(items[1]))
        assertFalse("a playable track is not", grey(items[0]))
        val n = cmds.size
        d.listView.performItemClick(d.listView.adapter.getView(1, null, d.listView), 1, 1)
        pump()
        assertEquals("nothing sent for an unplayable track", n, cmds.size)
        val why = latestDialog()
        assertTrue((why.findViewById<TextView>(android.R.id.message)?.text ?: "").contains("can't show this subtitle track"))
        assertEquals("Choose a subtitle file…", why.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        why.dismiss()

        // Sound: the same for an audio track the TV can't decode.
        textShown(a, "Sound…")!!.performClick()
        pump()
        val s = latestDialog()
        val sounds = (0 until s.listView.adapter.count).map { s.listView.adapter.getItem(it) as CharSequence }
        assertTrue(grey(sounds[1]))
        s.listView.performItemClick(s.listView.adapter.getView(1, null, s.listView), 1, 1)
        pump()
        assertEquals(n, cmds.size)
        latestDialog().dismiss()
        // A playable track is sent.
        textShown(a, "Subtitles…")!!.performClick()
        pump()
        val again = latestDialog()
        again.listView.performItemClick(again.listView.adapter.getView(0, null, again.listView), 0, 0)
        assertTrue(pump { cmds.size > n })
        assertEquals(Cmd.SUBS, cmds.last()["c"])
        assertEquals("0", cmds.last()["v"])
    }

    @Test fun aSubtitleFileForAFilmTheRestartedAppNoLongerServesOpensTheFilmAgain() {
        val ctx = ApplicationProvider.getApplicationContext<TabCastApp>()
        val srt = File(ctx.cacheDir, "film.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n") }
        open()
        film(Status.S_TRACKS to "", Status.S_TRACK to -1)
        // Not the film this tablet sent: nothing to add a file to, and the remote doesn't offer it.
        TabCastApp.prefs.lastFile = "content://example.invalid/other\nOther.mkv|5"
        assertFalse(FileCast.canAddSubtitles)
        assertTrue(FileCast.addSubtitles(ctx, Uri.fromFile(srt))!!.contains("Start the film again from the tablet"))
        // The film this tablet sent: offered, and choosing a file opens the film again first (here it is gone).
        TabCastApp.prefs.lastFile = "content://example.invalid/film\nBig film.mkv|1000"
        assertTrue(FileCast.canAddSubtitles)
        val why = FileCast.addSubtitles(ctx, Uri.fromFile(srt))
        assertNotNull(why)
        assertTrue(why, why!!.startsWith("The tablet can't open the film again"))
    }

    /** The film is still on the tablet: it is served again, and the TV gets it with the chosen subtitle file. */
    @Test fun aSubtitleFileForTheFilmTheTvPlaysServesTheFilmAgainWithIt() {
        val ctx = ApplicationProvider.getApplicationContext<TabCastApp>()
        val movie = File(File(ctx.cacheDir, "films").apply { mkdirs() }, "Big film.mkv").apply { writeBytes(ByteArray(1000)) }
        val srt = File(ctx.cacheDir, "film.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n") }
        // The tablet's Wi-Fi address (the film is served from it).
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val lp = android.net.LinkProperties()
        val la = android.net.LinkAddress::class.java.getConstructor(String::class.java).newInstance("192.0.2.5/24")
        android.net.LinkProperties::class.java.getMethod("addLinkAddress", android.net.LinkAddress::class.java).invoke(lp, la)
        shadowOf(cm).setLinkProperties(cm.activeNetwork, lp)
        try {
            TabCastApp.prefs.lastFile = "${Uri.fromFile(movie)}\nBig film.mkv|1000"
            open()
            film(Status.S_TRACKS to "", Status.S_TRACK to -1)
            assertTrue(FileCast.canAddSubtitles)
            assertNull(FileCast.addSubtitles(ctx, Uri.fromFile(srt)))
            assertEquals("Big film.mkv", FileCast.serving)
            assertTrue(pump { files.isNotEmpty() })
            val kv = files.last()
            assertEquals("Big film.mkv|1000", kv["id"])
            assertTrue("the film from the tablet's address: $kv", kv["url"].orEmpty().startsWith("http://192.0.2.5:"))
            assertTrue("with the subtitle file: $kv", kv["subs"].orEmpty().startsWith("http://192.0.2.5:"))
        } finally {
            shadowOf(cm).setLinkProperties(cm.activeNetwork, null)
            FileCast.stop("test")
        }
    }

    @Test fun mirroringShowsNoSeekOrPlayPauseAndSaysWhatIsShown() {
        val a = open()
        status(Status.MODE to "mirror", Status.TITLE to "The tablet's screen", Status.VOLUME to 1.0)
        assertEquals("Test TV · volume 100% · showing the tablet's screen", head(a))
        for (d in listOf("Play/pause", "Back 10 seconds", "Forward 30 seconds")) {
            assertNull("$d hidden", shown(a).firstOrNull { it.contentDescription == d })
        }
        assertNull("no seek bar", shown(a).firstOrNull { it is android.widget.SeekBar })
        assertNotNull(textShown(a, "Volume +"))
        assertNotNull(textShown(a, "Stop"))
        // Back to a film: the controls are back.
        film()
        assertNotNull(shown(a).firstOrNull { it.contentDescription == "Play/pause" })
        assertNotNull(shown(a).firstOrNull { it is android.widget.SeekBar })
    }

    @Test fun aPausedFilmSaysPaused() {
        val a = open()
        film()
        assertEquals("Test TV · volume 100% · playing", head(a))
        film(Status.PLAYING to false)
        assertEquals("Test TV · volume 100% · paused", head(a))
    }

    @Test fun checkTheTvForUpdatesAsksWithoutInstallingAndShowsTheAnswer() {
        val a = open()
        status(Status.MODE to "idle", Status.TITLE to "", Status.UPDATE to "", Status.UPDATE_STATE to "")
        val b = textShown(a, "Check the TV for updates")
        assertNotNull("always there while connected", b)
        var n = cmds.size
        b!!.performClick()
        assertTrue(pump { cmds.size > n })
        assertEquals(Cmd.UPDATE, cmds.last()["c"])
        assertNull("a check, not an install", cmds.last()["v"])
        status(Status.MODE to "idle", Status.TITLE to "", Status.UPDATE_STATE to "Looking for an update…")
        assertFalse(textShown(a, "Looking for an update…")!!.isEnabled)
        status(Status.MODE to "idle", Status.TITLE to "", Status.UPDATE_STATE to "Tab Cast TV 0.6.0 is up to date")
        val up = textShown(a, "Tab Cast TV 0.6.0 is up to date")!!
        assertTrue(up.isEnabled)
        n = cmds.size
        up.performClick()
        assertTrue(pump { cmds.size > n })
        assertEquals(Cmd.UPDATE, cmds.last()["c"])
        assertNull(cmds.last()["v"])
        // Once the TV knows a newer version, the same button installs it.
        status(Status.MODE to "idle", Status.TITLE to "", Status.UPDATE to "9.9.9", Status.UPDATE_STATE to "")
        n = cmds.size
        textShown(a, "Update TV app to 9.9.9")!!.performClick()
        assertTrue(pump { cmds.size > n })
        assertEquals(Cmd.UPDATE, cmds.last()["c"])
        assertEquals("install", cmds.last()["v"])
    }
}
