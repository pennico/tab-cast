// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import dk.pennico.tabcast.cast.Device
import dk.pennico.tabcast.cast.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The first scan saves a TV without asking only when one TV answered: a neighbour's receiver is never taken silently. */
class FirstScanTest {
    private val fcast = Device("TV", Protocol.FCAST, "192.0.2.20")
    private val sameTvCast = Device("TV", Protocol.CHROMECAST, "192.0.2.20")
    private val neighbour = Device("TV 192.0.2.30", Protocol.FCAST, "192.0.2.30")

    @Test fun theOnlyTvIsSavedWithItsFcastEntry() {
        assertEquals(listOf(fcast), autoSave(listOf(sameTvCast, fcast)))
        assertEquals(listOf(sameTvCast), autoSave(listOf(sameTvCast)))
    }

    @Test fun severalTvsAreLeftToTheUser() {
        assertNull(autoSave(listOf(fcast, neighbour)))
        assertNull(autoSave(emptyList()))
    }
}
