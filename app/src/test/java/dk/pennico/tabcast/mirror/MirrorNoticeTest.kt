// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words the tablet shows when Mirror screen can't start or ends by itself: what happened and what to do next. */
class MirrorNoticeTest {
    @Test fun aStartThatFailedSaysSoAndHowToTryAgain() {
        val text = MirrorNotice.startFailed(SecurityException("Don't re-use the resultData to retrieve the same projection instance"))
        assertTrue(text, text.startsWith("Android didn't let Tab Cast capture the screen (Don't re-use"))
        val toast = MirrorNotice.toast(text, started = false)
        assertTrue(toast, toast.startsWith("Mirror screen couldn't start. "))
        assertTrue(toast, toast.endsWith("Tap Mirror screen again and choose Start when Android asks; Tab Cast's log has the details."))
    }

    @Test fun anExceptionWithoutMessageNamesItsKindAndALongMessageIsCut() {
        assertEquals("Android didn't let Tab Cast capture the screen (IllegalStateException)", MirrorNotice.startFailed(IllegalStateException()))
        assertEquals(120 + "Android didn't let Tab Cast capture the screen ()".length,
            MirrorNotice.startFailed(RuntimeException("x".repeat(500))).length)
    }

    @Test fun eachStopHasItsOwnNextStep() {
        assertEquals("Mirroring stopped. The connection to Tab Cast TV was lost. Check that the TV is on and shows Tab Cast TV, " +
            "then try Mirror screen again.", MirrorNotice.toast(MirrorNotice.LINK_LOST, started = true))
        assertTrue(MirrorNotice.nextStep(MirrorService.BUSY, true).startsWith("Close the app that plays video"))
        assertTrue(MirrorNotice.nextStep(MirrorNotice.TV_LEFT, true).startsWith("Tap Mirror screen again"))
        for (t in listOf(MirrorNotice.PIPELINE, MirrorNotice.CAPTURE_ENDED, MirrorNotice.SERVICE_ENDED))
            assertEquals("Try Mirror screen again; Tab Cast's log has the details.", MirrorNotice.nextStep(t, true))
        assertEquals("Mirroring stopped", MirrorNotice.title(true))
    }

    /** The TV stopped mirroring and said why (Tab Cast TV behind another app): its words, and the step that helps. */
    @Test fun aStopTheTvExplainedShowsTheTvsWords() {
        val why = "Tab Cast TV isn't open on the TV: open it there, then cast again"
        val t = MirrorNotice.tvStopText(why, errAtStart = null)
        assertEquals("The TV says: $why", t)
        assertEquals("Mirroring stopped. The TV says: $why. Open Tab Cast TV on the TV, then tap Mirror screen again.",
            MirrorNotice.toast(t, started = true))
        assertEquals("no doubled full stop", "The TV says: Mirroring stopped: no decoder", MirrorNotice.tvStopText("Mirroring stopped: no decoder.", null))
    }

    /** No reason, or only an older one the TV still shows from a page or film: the TV left the picture. */
    @Test fun anOldOrMissingTvErrorIsNotTheReason() {
        assertEquals(MirrorNotice.TV_LEFT, MirrorNotice.tvStopText(null, null))
        assertEquals(MirrorNotice.TV_LEFT, MirrorNotice.tvStopText("  ", null))
        assertEquals(MirrorNotice.TV_LEFT, MirrorNotice.tvStopText("TV player: error 4", "TV player: error 4"))
    }

    /**
     * The same reason a second time (Tab Cast TV still behind another app on the next try): a TV that cleared its
     * error line when the mirrored picture started gives it as new, so it is shown. A TV that kept the old line through
     * the mirror view still has it treated as old.
     */
    @Test fun theSameReasonAgainIsShownWhenTheTvClearedItMeanwhile() {
        val why = "Tab Cast TV isn't open on the TV: open it there, then cast again"
        val again = MirrorNotice.TvErrorBaseline(why)
        again.seen("idle", why) // not yet in the mirror view: the line at the start stays the old one
        again.seen("mirror", null)
        again.seen("idle", why)
        assertEquals("The TV says: $why", again.stopText(why))
        val kept = MirrorNotice.TvErrorBaseline("TV player: error 4")
        kept.seen("mirror", "TV player: error 4")
        assertEquals(MirrorNotice.TV_LEFT, kept.stopText("TV player: error 4"))
        assertEquals("a new reason after an old one", "The TV says: Mirroring stopped: no decoder", kept.stopText("Mirroring stopped: no decoder"))
        // The mirror view never seen (the TV left at once): the line at the start is the old one.
        assertEquals(MirrorNotice.TV_LEFT, MirrorNotice.TvErrorBaseline(why).stopText(why))
    }
}
