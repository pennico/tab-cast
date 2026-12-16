// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/**
 * The encoder's own evenly spaced timeline: every input buffer it gets, an empty one included, has a timestamp one
 * frame time after the one before, whatever the time between the pictures was. The capture makes a picture only when the
 * screen changes, and a hardware encoder was lost right after its timestamps jumped. Two buffers never share one. Pure,
 * so it is unit-tested.
 */
class PtsClock(startUs: Long, fps: Int) {
    private val frameUs = 1_000_000L / fps
    /** The timestamp the next buffer gets; a new encoder after a loss starts here. */
    @Volatile var nextUs = startUs; private set

    /** The timestamp for the buffer that is queued now. */
    fun take(): Long = nextUs.also { nextUs = it + frameUs }
}
