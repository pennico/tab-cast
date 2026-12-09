// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import dk.pennico.tabcast.LicencesActivity
import dk.pennico.tabcast.TabCastApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Settings › Help › "Licences and source code" opens the page with Tab Cast's licence, the libraries and the texts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TabCastApp::class)
class LicencesPageTest {
    private fun View.all(): List<View> = listOf(this) + ((this as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } } ?: emptyList())

    @Test fun settingsHelpOpensTheLicencesPage() {
        val s = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val texts = s.window.decorView.all().filterIsInstance<TextView>()
        assertTrue("Settings names Tab Cast's licence and source",
            texts.any { it.text.contains("GPL-3.0-or-later. Source code: https://github.com/pennico/tab-cast") })
        texts.first { it.text.toString() == "Licences and source code" }.performClick()
        val next = shadowOf(s).nextStartedActivity
        assertEquals(LicencesActivity::class.java.name, next?.component?.className)

        val c = Robolectric.buildActivity(LicencesActivity::class.java, next).setup()
        val a = c.get()
        val web = a.window.decorView.all().filterIsInstance<WebView>().firstOrNull()
        assertNotNull("the page is a WebView", web)
        assertFalse("no scripts", web!!.settings.javaScriptEnabled)
        assertTrue("no network", web.settings.blockNetworkLoads)
        val html = shadowOf(web).lastLoadDataWithBaseURL.data
        for (t in listOf("Tab Cast is free software, GPL-3.0-or-later. Source code: <a href=\"https://github.com/pennico/tab-cast\">",
            "youtubedl-android", "FCast sender SDK", "Jackson", "Commons Compress", "Material Components", "GNU GENERAL PUBLIC LICENSE",
            "Apache License"))
            assertTrue("$t on the page", html.contains(t))
        c.pause().stop().destroy()
    }
}
