// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.core.adblock

import java.io.BufferedReader
import java.io.FileNotFoundException
import java.io.Reader

/**
 * The shipped filter lists (assets/filters/lists.txt) and one way to load them, used by the apps (assets or the weekly
 * downloads), the source-tree tests and the packaged-APK test. 0.2.2–0.3.0 shipped `<name>.txt.gz`, which the APK build
 * silently turned into `<name>.txt`; the lists never loaded on the devices. They ship as plain
 * `<name>.txt` since 0.3.1 and PackagedListsTest loads them from the built APK.
 *
 * A list marked `download` in the manifest's 4th field is not shipped (its terms don't clearly allow bundling it): the
 * apps fetch it with the weekly update, the first time about a minute after the first start on Wi-Fi, and compile
 * without it until then.
 */
object FilterLists {
    class Entry(val name: String, val url: String, val licence: String, val shipped: Boolean = true)

    const val MANIFEST = "filters/lists.txt"

    /** Where a shipped list is inside the assets (and inside the APK under "assets/"). */
    fun assetPath(name: String) = "filters/$name.txt"

    fun parseManifest(text: String): List<Entry> = text.lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { l ->
            l.split('|').let {
                Entry(it[0].trim(), it.getOrElse(1) { "" }.trim(), it.getOrElse(2) { "" }.trim(), it.getOrElse(3) { "" }.trim() != "download")
            }
        }

    /**
     * Compiles the [lists]; [open] gives a list's text by name, null when it is missing: then this fails, naming it,
     * unless the list isn't shipped (not downloaded yet), which is skipped.
     */
    fun build(lists: List<Entry>, open: (String) -> Reader?): Pair<FilterEngine, FilterBuilder> {
        require(lists.isNotEmpty()) { "no filter lists in $MANIFEST" }
        val b = FilterBuilder()
        for (l in lists) {
            val r = open(l.name) ?: if (l.shipped) throw FileNotFoundException("filter list ${l.name} (${assetPath(l.name)}) is missing") else continue
            (r as? BufferedReader ?: r.buffered()).use { b.addList(l.name, it) }
        }
        return b.build() to b
    }

    /**
     * Is a list update done until next week? Yes when every list came ([fetched]: the names that downloaded and
     * looked like a list), or when some came and every one that failed is still there (shipped, or [have] an earlier
     * download). A list the apps would lack (download-only, never fetched) or a run where nothing came (no internet
     * behind the Wi-Fi, a sign-in page) means: try again soon.
     */
    fun updateComplete(lists: List<Entry>, fetched: Set<String>, have: (String) -> Boolean): Boolean {
        if (lists.all { it.name in fetched }) return true
        return fetched.isNotEmpty() && lists.all { it.name in fetched || it.shipped || have(it.name) }
    }

    /**
     * A list update that isn't done yet (see [updateComplete]): the lists that came in its tries so far, how many tries
     * came back incomplete, and when the next one is due. The apps keep it in a file, so a restart doesn't start over.
     */
    class Retry(val tries: Int, val fetched: Set<String>, val nextAt: Long) {
        /** Is the next try due at [now]? Also when [nextAt] lies further ahead than any wait (the clock was set back). */
        fun due(now: Long) = now >= nextAt || nextAt - now > RETRY_DELAYS_MS.last()

        fun encode() = "$tries $nextAt ${fetched.joinToString(",")}"

        companion object {
            fun decode(s: String?): Retry? {
                val p = s?.trim()?.split(' ', limit = 3) ?: return null
                val tries = p[0].toIntOrNull() ?: return null
                val at = p.getOrNull(1)?.toLongOrNull() ?: return null
                return Retry(tries, p.getOrElse(2) { "" }.split(',').filter { it.isNotBlank() }.toSet(), at)
            }
        }
    }

    /** The waits after the first, second and third incomplete try; after a fourth the update waits for next week. */
    val RETRY_DELAYS_MS = longArrayOf(6L * 3600_000, 12L * 3600_000, 24L * 3600_000)

    /** The lists a try downloads: all of them, or on a retry only those that didn't come in the earlier tries. */
    fun toFetch(lists: List<Entry>, retry: Retry?): List<Entry> =
        if (retry == null) lists else lists.filter { it.name !in retry.fetched }

    /**
     * After a try that downloaded [fetched] at [now]: null when the update is done until next week (nothing is missing,
     * or the retries are used up, so a list that never comes waits for next week's update), else the retry to keep.
     */
    fun afterTry(lists: List<Entry>, retry: Retry?, fetched: Set<String>, now: Long, have: (String) -> Boolean): Retry? {
        val all = (retry?.fetched ?: emptySet()) + fetched
        if (updateComplete(lists, all, have)) return null
        val tries = (retry?.tries ?: 0) + 1
        if (tries > RETRY_DELAYS_MS.size) return null
        return Retry(tries, all, now + RETRY_DELAYS_MS[tries - 1])
    }

    /** "112,912 network rules, 25,137 hiding rules" for the log and the settings. */
    fun counts(e: FilterEngine): String =
        "%,d network rules, %,d hiding rules".format(e.info["count.network"]?.toIntOrNull() ?: 0, e.info["count.hiding"]?.toIntOrNull() ?: 0)
}
