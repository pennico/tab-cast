// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Html
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ScrollView
import android.widget.TextView

/**
 * "Licences and source code": Tab Cast's own licence and source address, every library in the APKs with its licence,
 * the notices and the full licence texts. The page is assets/licences.html (made by tools/make-licences.py from
 * THIRD_PARTY.md). Opened from the tablet's Settings › Help and from the TV's start screen; on the TV the D-pad
 * scrolls it and Back closes it. Offline: no scripts, no network; a link opens in a browser app when there is one.
 */
class LicencesActivity : Activity() {
    companion object {
        const val ASSET = "licences.html"
        const val TITLE = "Licences and source code"

        fun open(c: Context) {
            c.startActivity(Intent(c, LicencesActivity::class.java).apply {
                if (c !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        fun page(c: Context): String = c.assets.open(ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = TITLE
        val html = page(this)
        val view = runCatching { web(html) }.getOrElse { e ->
            AppLog.e("Licences page: no WebView", e)
            plain(html)
        }
        setContentView(view)
        view.requestFocus()
        view.post { view.requestFocus() } // again once attached: the window gives the focus out on its first layout
    }

    private fun web(html: String) = WebView(this).apply {
        setBackgroundColor(Color.WHITE)
        settings.javaScriptEnabled = false
        settings.blockNetworkLoads = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        isFocusable = true
        isFocusableInTouchMode = true // takes the D-pad at once, so up and down scroll the page
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "about" && u.fragment != null) return false // the contents' links within the page
                if (u.scheme == "http" || u.scheme == "https")
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)) }
                return true // never navigates away from the page itself
            }
        }
        loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /** Without a WebView (a broken or missing WebView update): the same text, plainer. */
    private fun plain(html: String) = ScrollView(this).apply {
        setBackgroundColor(Color.WHITE)
        isFocusable = true
        isFocusableInTouchMode = true // takes the D-pad at once, so up and down scroll the page
        val pad = (16 * resources.displayMetrics.density).toInt()
        addView(TextView(this@LicencesActivity).apply {
            setTextColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
            text = Html.fromHtml(html.substringAfter("<body>"), Html.FROM_HTML_MODE_COMPACT)
            setTextIsSelectable(false)
        })
    }
}
