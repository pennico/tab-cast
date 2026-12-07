// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** Where the tablet's 2048x1536 screen goes in the encoder's picture box. */
class CaptureGeometryTest {
    @Test fun landscapeFillsTheHardwareBox() {
        assertArrayEquals(intArrayOf(960, 720, 0, 0), CaptureGeometry.fit(2048, 1536, 960, 720))
    }

    /** Portrait: the capture is made at 540x720 and goes in the middle of the 960x720 box, bars left and right. */
    @Test fun portraitGetsBarsInTheHardwareBox() {
        assertArrayEquals(intArrayOf(540, 720, 210, 0), CaptureGeometry.fit(1536, 2048, 960, 720))
    }

    @Test fun theSoftwareBox() {
        assertArrayEquals(intArrayOf(640, 480, 0, 0), CaptureGeometry.fit(2048, 1536, 640, 480))
        assertArrayEquals(intArrayOf(360, 480, 140, 0), CaptureGeometry.fit(1536, 2048, 640, 480))
    }

    /** Sizes and offsets stay even (4:2:0 pictures), also for a screen whose shape doesn't divide evenly. */
    @Test fun oddShapesGiveEvenNumbers() {
        val f = CaptureGeometry.fit(1080, 2340, 960, 720)
        f.forEach { assert(it % 2 == 0) { f.joinToString() } }
        assert(f[0] + 2 * f[2] <= 960 && f[1] + 2 * f[3] <= 720)
    }
}
