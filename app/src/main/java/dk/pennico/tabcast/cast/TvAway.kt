// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

/**
 * How long a cast may go on while the TV can't be reached (the TV app closed, the TV in standby, the TV off).
 * Before, the cast service kept its wake and Wi-Fi locks and retried for as long as it took: two days once.
 *
 * After [LOCKS_OFF_MS] unreachable the locks go (the tablet may sleep; they come back when the TV answers again).
 * After [END_REFUSED_MS] when the TV refuses the connection (it is on, but Tab Cast TV isn't running), or
 * [END_OTHER_MS] otherwise (no answer at all, maybe only off for the night), the cast ends.
 * Fed with the state on every change and on a timer; [clock] is injectable for tests.
 */
class TvAway(private val clock: () -> Long = System::currentTimeMillis) {
    enum class Step { NONE, LOCKS_OFF, LOCKS_ON, END }

    private var since = 0L
    /** The locks were let go because the TV is unreachable. */
    var locksOff = false
        private set

    /** How long the TV has been unreachable (0 when it answers). */
    fun awayMs(): Long = if (since == 0L) 0 else clock() - since

    /** [away]: the cast is on and the TV can't be reached now; [refused]: its last connect was refused. */
    fun check(away: Boolean, refused: Boolean): Step {
        if (!away) {
            since = 0
            if (!locksOff) return Step.NONE
            locksOff = false
            return Step.LOCKS_ON
        }
        if (since == 0L) since = clock()
        val d = clock() - since
        if (d >= if (refused) END_REFUSED_MS else END_OTHER_MS) return Step.END
        if (d >= LOCKS_OFF_MS && !locksOff) { locksOff = true; return Step.LOCKS_OFF }
        return Step.NONE
    }

    /** Back to the start (the cast ended, or a new one began). */
    fun reset() { since = 0; locksOff = false }

    companion object {
        const val LOCKS_OFF_MS = 10 * 60_000L
        const val END_REFUSED_MS = 2 * 3600_000L
        const val END_OTHER_MS = 6 * 3600_000L

        /** "2 h", "6 h", "45 min": for the notification line. */
        fun span(ms: Long): String = if (ms >= 3600_000L) "${ms / 3600_000L} h" else "${ms / 60_000L} min"
    }
}
