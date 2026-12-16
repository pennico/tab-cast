// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.link

import java.net.ServerSocket
import java.net.Socket

/**
 * The next connection, or null once the server socket is closed. Any other error of accept() (too many open files, a
 * connection gone before it was taken) passes: it is logged once and accept() is tried again after [pauseMs], so one
 * bad moment doesn't end the server for good.
 */
fun ServerSocket.acceptNext(log: (String) -> Unit = {}, pauseMs: Long = 200): Socket? {
    var said = false
    while (!isClosed) {
        try { return accept() } catch (e: Throwable) {
            if (isClosed) return null
            if (!said) { said = true; try { log("can't take a connection now ($e); trying again") } catch (_: Throwable) {} }
            try { Thread.sleep(pauseMs) } catch (_: InterruptedException) { return null }
        }
    }
    return null
}
