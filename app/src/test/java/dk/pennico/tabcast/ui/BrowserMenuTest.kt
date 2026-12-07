// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.content.Intent
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.BuildConfig
import dk.pennico.tabcast.TabCastApp
import dk.pennico.tabcast.cast.Device
import dk.pennico.tabcast.cast.Protocol
import dk.pennico.tabcast.update.TabletUpdates
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPopupMenu

/**
 * The browser's ⋮ menu: one "Remote" that opens the remote for what plays, items about the page greyed out on the
 * start page, and "Check for updates" opening Settings › Updates with a check started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class BrowserMenuTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<TabCastApp>()
    private val realLatest = TabletUpdates.latest

    @Before fun tv() {
        TabCastApp.devices.add(Device("TV", Protocol.FCAST, "192.0.2.10"))
    }

    @After fun restore() {
        TabletUpdates.latest = realLatest
        TabletUpdates.resetForTests()
    }

    private fun all(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)

    private fun menuOf(a: BrowserActivity): PopupMenu {
        all(a.window.decorView).first { it.contentDescription == "Menu" }.performClick()
        return ShadowPopupMenu.getLatestPopupMenu()
    }

    private fun item(p: PopupMenu, title: String): MenuItem =
        (0 until p.menu.size()).map { p.menu.getItem(it) }.first { it.title.toString() == title }

    private fun click(p: PopupMenu, title: String) = shadowOf(p).onMenuItemClickListener.onMenuItemClick(item(p, title))

    private val pageItems = listOf("Add this page to the start page", "Find the video with yt-dlp", "Ad blocking on this site…",
        "Open this page on the TV", "Open on the TV with my login", "Share page link")

    @Test fun oneRemoteInTheMenu() {
        val a = Robolectric.buildActivity(BrowserActivity::class.java).setup().get()
        val p = menuOf(a)
        val titles = (0 until p.menu.size()).map { p.menu.getItem(it).title.toString() }
        assertEquals(1, titles.count { it.contains("remote", ignoreCase = true) })
        assertTrue(titles.contains("Remote"))
        // Nothing on and no Tab Cast TV paired: the remote for a cast.
        click(p, "Remote")
        assertEquals(RemoteActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
    }

    /** A Tab Cast TV was paired once, but the default TV now is a Chromecast: nothing on, Remote is the cast remote. */
    @Test fun aPairingTokenDoesntSendAChromecastToTheTvRemote() {
        val cc = Device("Chromecast", Protocol.CHROMECAST, "192.0.2.50")
        TabCastApp.devices.add(cc)
        TabCastApp.prefs.defaultDevice = cc.key
        TabCastApp.prefs.tvToken = "token"
        try {
            val a = Robolectric.buildActivity(BrowserActivity::class.java).setup().get()
            click(menuOf(a), "Remote")
            assertEquals(RemoteActivity::class.java.name, shadowOf(a).nextStartedActivity?.component?.className)
        } finally { TabCastApp.prefs.tvToken = null }
    }

    @Test fun theRemoteFitsWhatPlays() {
        // A cast wins, then a page, film or mirroring on Tab Cast TV; with nothing on, the TV remote once a TV is paired.
        assertFalse(Remotes.tvRemote(casting = true, mirroring = false, tvSession = true, tvPaired = true))
        assertTrue(Remotes.tvRemote(casting = false, mirroring = false, tvSession = true, tvPaired = true))
        assertTrue(Remotes.tvRemote(casting = false, mirroring = true, tvSession = false, tvPaired = true))
        assertTrue(Remotes.tvRemote(casting = false, mirroring = false, tvSession = false, tvPaired = true))
        assertFalse(Remotes.tvRemote(casting = false, mirroring = false, tvSession = false, tvPaired = false))
    }

    @Test fun pageItemsAreGreyedOutOnTheStartPage() {
        val start = Robolectric.buildActivity(BrowserActivity::class.java).setup().get()
        val p = menuOf(start)
        for (t in pageItems) assertFalse("$t on the start page", item(p, t).isEnabled)
        assertTrue(item(p, "Start page").isEnabled)
        assertTrue(item(p, "Remote").isEnabled)

        val page = Robolectric.buildActivity(BrowserActivity::class.java,
            Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, "https://example.com/v")).setup().get()
        val q = menuOf(page)
        for (t in pageItems) assertTrue("$t on a page", item(q, t).isEnabled)
    }

    @Test fun findTheVideoWithYtDlpStartsItAtOnce() {
        val a = Robolectric.buildActivity(BrowserActivity::class.java,
            Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, "https://example.com/v")).setup().get()
        val catcher = BrowserActivity::class.java.getDeclaredField("catcher").apply { isAccessible = true }.get(a)
            as dk.pennico.tabcast.web.WebCatcher
        catcher.newPage("https://example.com/v")
        click(menuOf(a), "Find the video with yt-dlp")
        val job = catcher.yt
        job?.job?.cancel() // no yt-dlp run from the tests
        assertNotNull("the Cast list is open", a.sheet)
        assertEquals("yt-dlp started on the page, no second tap", "https://example.com/v", job?.url)
    }

    @Test fun checkForUpdatesOpensSettingsUpdatesAndLooksNow() {
        val a = Robolectric.buildActivity(BrowserActivity::class.java).setup().get()
        click(menuOf(a), "Check for updates")
        val i = shadowOf(a).nextStartedActivity
        assertNotNull(i)
        assertEquals(SettingsActivity::class.java.name, i!!.component?.className)
        assertTrue(i.getBooleanExtra(SettingsActivity.EXTRA_UPDATES, false))
        assertTrue(i.getBooleanExtra(SettingsActivity.EXTRA_CHECK, false))

        // Settings opened that way looks at the update list at once (a fake one: no network from the tests).
        var looked = 0
        TabletUpdates.latest = { _, _ -> looked++; null }
        Robolectric.buildActivity(SettingsActivity::class.java, i).setup()
        val deadline = System.currentTimeMillis() + 5000
        while (TabletUpdates.state.value.line != "Tab Cast ${BuildConfig.VERSION_NAME} is up to date" && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, looked)
        assertEquals("Tab Cast ${BuildConfig.VERSION_NAME} is up to date", TabletUpdates.state.value.line)
    }

    @Test fun tooOldTvWordingNamesNoParticularApp() {
        assertFalse(TvFlow.UPDATE_TV.contains("Droid-ify"))
        assertTrue(TvFlow.UPDATE_TV.startsWith("Update Tab Cast TV on the TV"))
    }
}
