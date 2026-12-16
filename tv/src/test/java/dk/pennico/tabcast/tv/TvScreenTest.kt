// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.tv

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.TextView
import dk.pennico.tabcast.link.Release
import dk.pennico.tabcast.link.Wire
import dk.pennico.tabcast.tv.FilmTestKit.pairedTv
import dk.pennico.tabcast.tv.FilmTestKit.pump
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 0.6.1: the TV's screen: kept on only while something is shown, notes on the start screen leave its buttons free,
 * "Check for updates" checks, "Forget logins" forgets, and the web remote says whose screen is mirrored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class TvScreenTest {
    @Before fun setUp() {
        TvUpdates.autoCheck = false
        TvActivity.port = 0
        WebRemote.PORT_SETTING = 0
    }
    @After fun noRepo() { TvUpdates.repoForTests = null }

    private fun keepsScreenOn(a: TvActivity) = a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    /** The start screen lets the TV sleep; a page keeps it on. */
    @Test fun screenStaysOnOnlyWhileSomethingIsShown() {
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        assertEquals("idle", a.mode)
        assertFalse("start screen: the TV may sleep", keepsScreenOn(a))
        a.home.show(TvHome.Section.TESTS, focusList = true)
        a.window.decorView.findFocus()!!.performClick()
        assertEquals("page", a.mode)
        assertTrue("a page: screen on", keepsScreenOn(a))
        a.onKeyDown(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
        shadowOf(Looper.getMainLooper()).idle()
        if (a.mode == "page") a.onKeyDown(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("idle", a.mode)
        assertFalse("back on the start screen: the TV may sleep again", keepsScreenOn(a))
        c.pause().stop().destroy()
    }

    private fun View.all(): List<View> = if (this is ViewGroup) listOf(this) + (0 until childCount).flatMap { getChildAt(it).all() } else listOf(this)

    /** The part of the view that is on the screen (rows scrolled out of the list don't count). */
    private fun View.rect() = Rect().also { if (!getGlobalVisibleRect(it)) it.setEmpty() }

    /**
     * A note on the start screen covers no button the D-pad can reach, even with a long note and a list that
     * fills the screen (0.5.x and 0.6.0 put it over the list and the sidebar for up to 12 s).
     */
    @Test fun notesOnTheStartScreenLeaveTheButtonsFree() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        TvStart(ctx).tabletSites = (1..16).map { TvStart.Site("Site number $it", "https://site$it.example.org/") }
        val tv = pairedTv()
        // A long note, as when the tablet stops mirroring with a reason.
        tv.p.sendKv(Wire.STATE, "mirror" to "off", "why" to "The tablet's video encoder keeps stopping, so mirroring ended here")
        tv.c.visible()
        shadowOf(Looper.getMainLooper()).idle()
        val d = tv.a.window.decorView
        pump(2000) { d.all().filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("Mirroring stopped.") } }
        shadowOf(Looper.getMainLooper()).idle()
        val note = d.all().filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.startsWith("Mirroring stopped.") }
        assertNotNull("the note is shown", note)
        val n = note!!.rect()
        assertTrue("the note has a size: $n", n.width() > 0 && n.height() > 0)
        val focusable = d.all().filter { it.isFocusable && it.isShown && it !== note }
        assertTrue("the list fills the screen: ${focusable.size} focusable views", focusable.size > 16)
        val covered = focusable.filter { Rect.intersects(it.rect(), n) }
        assertTrue("buttons under the note: ${covered.map { (it as? TextView)?.text ?: it.javaClass.simpleName }}", covered.isEmpty())
        tv.p.close(); tv.c.pause().stop().destroy()
    }

    /** The start screen's "Check for updates" looks at the repo now (it did nothing in 0.6.0) and says when there's none. */
    @Test fun checkForUpdatesChecks() {
        val gate = CountDownLatch(1)
        TvUpdates.repoForTests = { gate.await(5, TimeUnit.SECONDS); null as Release? }
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        assertEquals("Check for updates", a.home.updateButton.text.toString())
        assertTrue("reachable with the D-pad", a.home.updateButton.isFocusable && a.home.updateButton.isEnabled)
        a.home.updateButton.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Looking for an update…", a.home.updateLine.text.toString())
        assertFalse("disabled while it looks", a.home.updateButton.isEnabled)
        gate.countDown()
        assertTrue("up to date", pump { a.home.updateLine.text.toString() == "Tab Cast TV ${BuildConfig.VERSION_NAME} is up to date" })
        assertTrue(a.home.updateButton.isEnabled)
        c.pause().stop().destroy()
    }

    /** Pressed while the daily check runs: the button is greyed out, and that check then answers the press. */
    @Test fun checkForUpdatesDuringTheDailyCheck() {
        val gate = CountDownLatch(1)
        TvUpdates.repoForTests = { gate.await(5, TimeUnit.SECONDS); null as Release? }
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        TvUpdates.autoCheck = true
        a.updates.check()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("greyed out during the daily check", a.home.updateButton.isEnabled)
        a.askUpdate()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Looking for an update…", a.home.updateLine.text.toString())
        gate.countDown()
        assertTrue("answered", pump { a.home.updateLine.text.toString() == "Tab Cast TV ${BuildConfig.VERSION_NAME} is up to date" })
        assertTrue(a.home.updateButton.isEnabled)
        c.pause().stop().destroy()
    }

    /**
     * The start screen lets the screensaver start, which stops the activity: the tablet can still reach the TV, and a
     * page it sends wakes the screen and brings Tab Cast TV to the front. If it doesn't come (another app is in front),
     * nothing plays out of sight, and the tablet reads why.
     */
    @Test fun aCastWhileTheScreensaverShowsWakesTheTv() {
        val tv = pairedTv()
        tv.c.pause().stop()
        tv.status.clear()
        tv.p.sendKv(Wire.CMD, "c" to Wire.Cmd.PLAY)
        assertTrue("still reachable while stopped", pump { tv.status.isNotEmpty() })
        tv.p.sendKv(Wire.OPEN, "url" to "https://example.org/")
        assertTrue("page", pump { tv.a.mode == "page" })
        val front = shadowOf(tv.a).nextStartedActivity
        assertNotNull("asked for the front", front)
        assertEquals(TvActivity::class.java.name, front.component?.className)
        assertTrue("woke the screen", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
        assertTrue("not in front: back to the start screen", pump(5000) { tv.a.mode == "idle" })
        assertTrue("the tablet reads why", pump { tv.status.lastOrNull()?.get(Wire.Status.ERROR)?.contains("isn't open on the TV") == true })
        tv.p.close(); tv.c.destroy()
    }

    /**
     * The reason of an earlier stop goes when a mirrored screen starts: the tablet takes the line it already had for an
     * old one, so the same reason a second time wouldn't be shown there.
     */
    @Test fun mirroringStartsWithoutAnOldError() {
        val tv = pairedTv()
        tv.c.pause().stop()
        fun mirror() = tv.p.sendKv(Wire.VIDEO_CONFIG, "codec" to "vp8", "w" to 960, "h" to 720)
        fun error() = tv.status.lastOrNull()?.get(Wire.Status.ERROR).orEmpty()
        mirror()
        assertTrue("not in front: the reason", pump { tv.a.mode == "idle" && "isn't open on the TV" in error() })
        tv.status.clear()
        mirror()
        assertTrue("mirroring again", pump { tv.status.any { it[Wire.Status.MODE] == "mirror" } })
        assertEquals("", tv.status.first { it[Wire.Status.MODE] == "mirror" }[Wire.Status.ERROR].orEmpty())
        assertTrue("and the reason again", pump { tv.a.mode == "idle" && "isn't open on the TV" in error() })
        tv.p.close(); tv.c.destroy()
    }

    /** Coming to the front in time: the page stays. */
    @Test fun aCastWhileHiddenPlaysOnceInFront() {
        val tv = pairedTv()
        tv.c.pause().stop()
        tv.p.sendKv(Wire.OPEN, "url" to "https://example.org/")
        assertTrue("page", pump { tv.a.mode == "page" })
        tv.c.start().resume()
        pump(4000) { false }
        assertEquals("page", tv.a.mode)
        tv.p.close(); tv.c.pause().stop().destroy()
    }

    private fun http(port: Int, path: String, body: String? = null, token: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.setRequestProperty("X-TabCast-Token", token)
        if (body != null) {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.write(body.toByteArray())
        }
        val code = c.responseCode
        return code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "")
    }

    /** Logins the tablet sent go again with "Forget logins on this TV" (web remote). */
    @Test fun forgetLoginsFromTheWebRemote() {
        val tv = pairedTv()
        val url = "https://example.org/account"
        tv.p.sendKv(Wire.OPEN, "url" to url, "cookies" to "session=abc; theme=dark")
        assertTrue("the tablet's cookies are on the TV", pump { CookieManager.getInstance().getCookie(url)?.contains("session=abc") == true })
        val token = TvApp.pairing.issue("test remote", "shortcut").token
        val (code, state) = http(tv.a.webPort!!, "/api/state", token = token)
        assertEquals(200, code)
        assertEquals("no mirroring", "", JSONObject(state).getString("mirror"))
        val (fc, _) = http(tv.a.webPort!!, "/api/forget-logins", "{}", token)
        assertEquals(200, fc)
        assertTrue("forgotten", pump { CookieManager.getInstance().getCookie(url).isNullOrEmpty() })
        tv.p.close(); tv.c.pause().stop().destroy()
    }

    @Test fun forgetLoginsNeedsAPairedDevice() {
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        val conn = URL("http://127.0.0.1:${a.webPort}/api/forget-logins").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("X-Requested-With", "tabcast")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.write("{}".toByteArray())
        assertEquals(401, conn.responseCode)
        c.pause().stop().destroy()
    }

    /** The start screen also has "Forget logins…" for the D-pad. */
    @Test fun forgetLoginsOnTheStartScreen() {
        val c = Robolectric.buildActivity(TvActivity::class.java).setup()
        val a = c.get()
        val item = a.window.decorView.all().filterIsInstance<TextView>().firstOrNull { it.text.toString() == "Forget logins…" }
        assertNotNull(item)
        assertTrue(item!!.isFocusable)
        CookieManager.getInstance().setCookie("https://example.org/", "x=1")
        a.forgetLogins("test")
        assertNull(CookieManager.getInstance().getCookie("https://example.org/")?.takeIf { it.isNotEmpty() })
        c.pause().stop().destroy()
    }
}
