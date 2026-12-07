// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import dk.pennico.tabcast.core.Urls

/**
 * What the browser does with a page's link that is not a web address: intent: links and other apps' schemes
 * (market:, tel:, an app's own scheme). A page, or an ad frame inside it, must not start apps by itself, and it must
 * never reach Tab Cast's own screens with things it chose: a "url" extra of javascript: would run in the page shown,
 * and a video link would be cast to the TV at once.
 */
internal object PageLinks {
    sealed interface Decision
    /** Open nothing; [why] goes to the log. [quiet]: not an app link at all (nothing to tell the user). */
    data class Refuse(val why: String, val quiet: Boolean = false) : Decision
    /** Open this web address in the browser instead (an intent: link's own fallback address). */
    data class LoadHere(val url: String) : Decision
    /** Ask the user first, then start [intent]: another app's screen, without the extras the page put in. */
    data class Ask(val intent: Intent) : Decision

    /** A page can't hand another app access to Tab Cast's files through the flags of its link. */
    private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    /**
     * The browser's own kinds of address (a download made in the page, an empty page, a file): no other app's link, so
     * never "Open in another app?".
     */
    private val WEB_INTERNAL = setOf("about", "blob", "data", "file", "content", "filesystem", "javascript", "chrome")

    /** [url] is not http(s); [mainFrame] and [gesture] come from the WebView's request. */
    fun decide(ctx: Context, url: String, mainFrame: Boolean, gesture: Boolean): Decision {
        if (!mainFrame) return Refuse("a link to another app from a frame inside the page")
        if (url.substringBefore(':').lowercase() in WEB_INTERNAL) return Refuse("a browser-internal address, not another app", quiet = true)
        val i = if (url.startsWith("intent:", ignoreCase = true)) {
            val parsed = try { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) } catch (e: Exception) {
                return Refuse("an intent link that can't be read (${e.message})")
            }
            // The fallback is an ordinary web page, which the page could open anyway: no tap needed for it.
            val fb = parsed.getStringExtra("browser_fallback_url")
            if (fb != null && Urls.isHttp(fb)) return LoadHere(fb)
            parsed.replaceExtras(null as Bundle?)
            // An "open in a browser" link to a web address: an ordinary navigation (into Tab Cast's own screens it
            // would be refused, so the tap did nothing).
            val data = parsed.dataString
            if (data != null && Urls.isHttp(data) && (parsed.`package` == null || parsed.`package` == ctx.packageName)) return LoadHere(data)
            parsed.data?.scheme?.lowercase()?.let { if (it in WEB_INTERNAL) return Refuse("an intent link to a browser-internal address", quiet = true) }
            parsed
        } else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (!gesture) return Refuse("a link to another app without a tap")
        i.addCategory(Intent.CATEGORY_BROWSABLE)
        i.component = null
        i.selector = null
        i.clipData = null
        i.flags = i.flags and GRANTS.inv()
        if (i.`package` == ctx.packageName || matches(ctx, i).any { it.activityInfo.packageName == ctx.packageName })
            return Refuse("a link into Tab Cast itself")
        return Ask(i)
    }

    /** The app that opens [i], for the question; "another app" when Android would ask, or hides the app from Tab Cast. */
    fun appName(ctx: Context, i: Intent): String {
        val pm = ctx.packageManager
        val ri = if (Build.VERSION.SDK_INT >= 33) pm.resolveActivity(i, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            else @Suppress("DEPRECATION") pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)
        // "android" = Android's own "Open with" list (several apps can open it).
        return ri?.takeIf { it.activityInfo.packageName != "android" }?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
            ?: "another app"
    }

    /** Only used to find Tab Cast's own screens, which Android always shows to Tab Cast: no <queries> needed. */
    @SuppressLint("QueryPermissionsNeeded")
    private fun matches(ctx: Context, i: Intent): List<ResolveInfo> {
        val pm = ctx.packageManager
        return if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(i, PackageManager.ResolveInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.queryIntentActivities(i, 0)
    }
}
