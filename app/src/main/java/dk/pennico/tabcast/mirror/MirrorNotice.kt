// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/**
 * 0.5.4: what the tablet tells the user when Mirror screen can't start or ends without the user stopping it: what
 * happened and the next step, in plain words. Before, a start that failed (after the "open what you want to show" toast)
 * and stops such as a dropped TV link were only in the log, so the user thought the tablet was still mirroring.
 * Pure, so it is unit-tested.
 */
object MirrorNotice {
    /** Android's "start casting?" question was cancelled (or answered without a capture token). */
    const val CONSENT_REFUSED = "Mirroring needs Android's permission to capture the screen. Tap Mirror screen again " +
        "and choose Start when Android asks."
    const val LINK_LOST = "The connection to Tab Cast TV was lost"
    const val CAPTURE_ENDED = "Android ended the screen capture"
    const val TV_LEFT = "The TV left the mirrored picture"
    const val PIPELINE = "Something went wrong while mirroring"
    const val SERVICE_ENDED = "Android closed the mirroring"
    const val NO_ENCODER = "This tablet has no VP8 video encoder Tab Cast can use"
    /** The start of a stop the TV explained itself (its STATUS error). */
    const val TV_SAYS = "The TV says: "

    /**
     * Why the TV left the mirrored picture: its own words ([errNow], STATUS error) when it gave a new reason since
     * mirroring started ([errAtStart]: an older error a TV may still show from a page or film), else [TV_LEFT].
     */
    fun tvStopText(errNow: String?, errAtStart: String?): String {
        val e = errNow?.trim()?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: return TV_LEFT
        return if (errNow == errAtStart) TV_LEFT else TV_SAYS + e
    }

    /**
     * Which TV error line is an old one, for [tvStopText]. It starts as the line the TV showed when mirroring was asked
     * for, and is taken again from the TV's first status in the mirror view: a TV that clears its error line when the
     * mirrored picture starts then gives the same reason again as a new one (Tab Cast TV still behind another app on
     * the second try), and a TV that keeps an older line (from a page or film) still has it treated as old.
     */
    class TvErrorBaseline(atStart: String?) {
        var old: String? = atStart; private set
        private var mirrorSeen = false

        /** The TV's status now: its [mode] and its [error] line. */
        fun seen(mode: String?, error: String?) {
            if (mirrorSeen || mode != "mirror") return
            mirrorSeen = true
            old = error
        }

        /** What to tell the user when the TV left the mirrored picture with [errNow] as its error line. */
        fun stopText(errNow: String?) = tvStopText(errNow, old)
    }

    /** The first line: [started] = the picture was already going to the TV. */
    fun title(started: Boolean) = if (started) "Mirroring stopped" else "Mirror screen couldn't start"

    /** Why the start failed, from Android's exception (its message can be long and technical: cut short). */
    fun startFailed(e: Throwable): String =
        "Android didn't let Tab Cast capture the screen (" + (e.message?.take(120) ?: e.javaClass.simpleName) + ")"

    /** What to do next, for the text of a stop or a failed start. */
    fun nextStep(text: String, started: Boolean): String = when {
        text == MirrorService.BUSY -> "Close the app that plays video, then try Mirror screen again."
        text == LINK_LOST -> "Check that the TV is on and shows Tab Cast TV, then try Mirror screen again."
        text == TV_LEFT -> "Tap Mirror screen again to show the tablet on the TV."
        text.startsWith(TV_SAYS) -> "Open Tab Cast TV on the TV, then tap Mirror screen again."
        !started -> "Tap Mirror screen again and choose Start when Android asks; Tab Cast's log has the details."
        else -> "Try Mirror screen again; Tab Cast's log has the details."
    }

    /** The toast: the title, what happened and the next step. */
    fun toast(text: String, started: Boolean) = "${title(started)}. $text. ${nextStep(text, started)}"
}
