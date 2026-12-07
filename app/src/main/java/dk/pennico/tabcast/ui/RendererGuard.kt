// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

/**
 * After the page's renderer is gone the browser reopens the last page, but not into a loop: a page that crashes the
 * renderer, or memory that stays short, would close it again and again with a message each time.
 */
internal object RendererGuard {
    /** Two losses within this time: the page is not reopened by itself. */
    const val WINDOW_MS = 60_000L

    /** [earlier]: times (elapsedRealtime) of earlier losses; returns those still within [WINDOW_MS] of [now], plus [now]. */
    fun record(earlier: LongArray, now: Long): LongArray =
        (earlier.filter { now - it in 0 until WINDOW_MS } + now).toLongArray()

    /** Reopen the page by itself only after Android stopped the renderer for memory, and not twice within a minute. */
    fun reopen(recent: LongArray, crashed: Boolean): Boolean = !crashed && recent.size < 2
}
