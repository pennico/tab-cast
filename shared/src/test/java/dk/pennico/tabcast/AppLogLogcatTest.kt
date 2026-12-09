// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException

/** What the app log hands to logcat: an error's exception without full web addresses unless the log is detailed. */
@RunWith(RobolectricTestRunner::class)
class AppLogLogcatTest {
    @After fun reset() { AppLog.detailed = false; AppLog.clear() }

    private fun logcat() = ShadowLog.getLogsForTag("TabCast").joinToString("\n") {
        it.msg + (it.throwable?.let { t -> "\n" + t.stackTraceToString() } ?: "")
    }

    @Test fun anErrorsExceptionLosesItsQueryInLogcat() {
        ShadowLog.reset()
        val cause = IOException("GET https://x.example/a?k=secret6")
        AppLog.e("probe https://cdn.example.com/v.mp4?sig=secret7 failed",
            RuntimeException("open https://cdn.example.com/v.m3u8?token=secret8", cause))
        val out = logcat()
        assertFalse(out, out.contains("secret"))
        assertTrue(out, out.contains("probe https://cdn.example.com/v.mp4?… failed"))
        assertTrue(out, out.contains("RuntimeException: open https://cdn.example.com/v.m3u8?…"))
        assertTrue(out, out.contains("Caused by: java.io.IOException: GET https://x.example/a?…"))
    }

    @Test fun theDetailedLogKeepsTheExceptionAsItIs() {
        ShadowLog.reset()
        AppLog.detailed = true
        AppLog.e("probe failed", RuntimeException("open https://cdn.example.com/v.m3u8?token=kept"))
        assertTrue(logcat(), logcat().contains("?token=kept"))
    }
}
