// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/** Where the tablet's screen goes in the encoder's picture box. Pure, so it is unit-tested. */
object CaptureGeometry {
    /**
     * The screen ([sw] x [sh]) scaled into the box ([boxW] x [boxH]) keeping its shape: landscape fills the 4:3 box,
     * portrait gets bars left and right. Even sizes and offsets (4:2:0 pictures). The capture (VirtualDisplay and
     * ImageReader) is made at w x h; the picture goes into the box at x, y. Returns w, h, x, y.
     */
    fun fit(sw: Int, sh: Int, boxW: Int, boxH: Int): IntArray {
        val scale = minOf(boxW.toDouble() / sw, boxH.toDouble() / sh)
        val aw = (sw * scale).toInt() and 1.inv()
        val ah = (sh * scale).toInt() and 1.inv()
        return intArrayOf(aw, ah, ((boxW - aw) / 2) and 1.inv(), ((boxH - ah) / 2) and 1.inv())
    }
}
