// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.web

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import dk.pennico.tabcast.core.SiteRule
import dk.pennico.tabcast.core.adblock.FilterEngine
import kotlinx.coroutines.MainScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference

/** The WebView set-up and the end of a catcher's life (screen closed, WebView replaced). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebCatcherLifecycleTest {
    private val host = object : CatcherHost {
        override val pageAutoplay = true
        override fun adLevel(pageUrl: String) = FilterEngine.Level.OFF
        override val desktopMode = false
        override fun rules() = emptyList<SiteRule>()
    }

    private fun req(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = mapOf("Referer" to "https://site.example/watch")
    }

    private fun catcher(): WebCatcher =
        WebCatcher(ApplicationProvider.getApplicationContext(), WebView(ApplicationProvider.getApplicationContext()), MainScope(), host)
            .also { it.setup(); it.newPage("https://site.example/watch") }

    @Test fun pagesCantReadFilesOrContentUris() {
        val web = WebView(ApplicationProvider.getApplicationContext())
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        WebCatcher(ApplicationProvider.getApplicationContext(), web, MainScope(), host).setup()
        assertFalse(web.settings.allowFileAccess)
        assertFalse(web.settings.allowContentAccess)
    }

    @Test fun aDisposedCatcherStopsCatching() {
        val c = catcher()
        var changes = 0
        c.onChange = { changes++ }
        assertNull(c.serviceWorkerHook.shouldInterceptRequest(req("https://cdn.example/a/master.m3u8")))
        assertEquals(1, c.session.ranked().size)
        c.dispose()
        assertTrue(c.disposed)
        assertNull(c.onChange)
        assertNull(c.serviceWorkerHook.shouldInterceptRequest(req("https://cdn.example/b/master.m3u8")))
        assertNull(c.intercept(req("https://cdn.example/c/master.m3u8")))
        assertEquals(1, c.session.ranked().size)
        c.dispose() // twice is fine
    }

    /** The process-wide service-worker hook doesn't keep a closed screen's catcher (and its WebView, Activity) alive. */
    @Test fun theServiceWorkerHookDoesNotKeepItsCatcher() {
        fun make(): Pair<WebCatcher.ServiceWorkerHook, WeakReference<WebCatcher>> {
            val c = WebCatcher(ApplicationProvider.getApplicationContext(), WebView(ApplicationProvider.getApplicationContext()), MainScope(), host)
            return c.serviceWorkerHook to WeakReference(c)
        }
        val (hook, ref) = make()
        var tries = 0
        while (ref.get() != null && tries++ < 50) { System.gc(); System.runFinalization() }
        assertNull("the hook still holds its catcher", ref.get())
        assertNull(hook.shouldInterceptRequest(req("https://cdn.example/a/master.m3u8")))
    }
}
