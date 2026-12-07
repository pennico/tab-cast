// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import android.webkit.CookieManager
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.TabCastApp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** yt-dlp's copy of a page's cookies: one file per run, and "Clear cookies and site data" removes every copy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class YtDlpCookiesTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<TabCastApp>()

    @Test fun eachRunHasItsOwnCopyAndClearRemovesThemAll() {
        CookieManager.getInstance().setCookie("https://video.example/", "sid=abc")
        val a = YtDlp.cookieFile(ctx, "https://video.example/watch")!!
        val b = YtDlp.cookieFile(ctx, "https://video.example/watch")!!
        assertNotEquals("two runs at once don't share one file", a, b)
        assertTrue(a.readText().contains("\tsid\tabc"))
        val old = File(ctx.cacheDir, "ytdlp-cookies.txt").apply { writeText("from an older version") }
        val other = File(ctx.cacheDir, "something-else.txt").apply { writeText("x") }
        YtDlp.clearCookieFiles(ctx)
        assertFalse(a.exists()); assertFalse(b.exists()); assertFalse(old.exists())
        assertTrue(other.exists())
    }
}
