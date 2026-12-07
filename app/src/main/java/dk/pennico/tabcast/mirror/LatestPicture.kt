// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.mirror

/**
 * The newest picture from the screen until the encoder has taken it. Pure ([P] is the service's open Image; [drop]
 * closes one that is done with), so it is unit-tested.
 *
 * 0.5.4: the capture makes a picture only when the screen changes. Before, a picture that came too soon after the last
 * one (the encoder's frame rate: every second picture of a 60 Hz screen) or while the encoder had no free input buffer
 * was thrown away, and when it was the last change before a still screen (the last letter typed, the end of a scroll,
 * a dialog closed) the TV kept showing the old state. Now it waits here, a newer one replaces it, and it is offered
 * again at the next frame slot ([arrived] / [retry] say when), when the encoder frees an input buffer, or when a new
 * encoder is ready.
 *
 * The last picture the encoder took is kept too, until a newer one is taken. The encoder can be lost on the very
 * picture that was the last change (it fails on its first input after a still screen): [resend] gives that picture to
 * the next encoder, else the TV would keep the state before the change until the screen changes again.
 * [keepLast] (a mirroring test option): [refeed] also gives it to the encoder again on a still screen (a few times a
 * second), for a steady stream of input.
 */
class LatestPicture<P : Any>(gapNs: Long, private val keepLast: Boolean = false, private val drop: (P) -> Unit) {
    /** What the encoder did with a picture offered to it. */
    enum class Offer {
        /** Taken. */
        QUEUED,
        /** Not now (no free input buffer, no encoder at the moment): keep it and offer it again. */
        BUSY,
        /** Never (it can't be converted): drop it. */
        BAD,
    }

    /** The shortest time between two pictures for the encoder (from its frame rate). */
    var gapNs = gapNs
    private var pending: P? = null
    private var last: P? = null
    private var lastQueuedNs: Long? = null

    /** A picture waits for the encoder. */
    val waiting: Boolean get() = pending != null

    /**
     * A new picture from the screen at [nowNs]: offered to the encoder at once when its slot has come, else kept
     * (replacing an older waiting one). Returns when to call [retry]: in that many ns (> 0), when the encoder is ready
     * (0), or never (-1: nothing waits).
     */
    fun arrived(p: P, nowNs: Long, offer: (P) -> Offer): Long {
        pending?.let(drop)
        pending = p
        return retry(nowNs, offer)
    }

    /** Offers the waiting picture again (see [arrived] for the result). */
    fun retry(nowNs: Long, offer: (P) -> Offer): Long {
        val p = pending ?: return -1
        val since = lastQueuedNs?.let { nowNs - it }
        if (since != null && since < gapNs) return gapNs - since
        return when (offer(p)) {
            Offer.QUEUED -> { pending = null; taken(p, nowNs); -1 }
            Offer.BAD -> { pending = null; drop(p); -1 }
            Offer.BUSY -> 0
        }
    }

    /**
     * With [keepLast]: when nothing has gone to the encoder for [afterNs], the last picture goes again. True when it
     * did.
     */
    fun refeed(nowNs: Long, afterNs: Long, offer: (P) -> Offer): Boolean {
        if (!keepLast) return false
        val p = last ?: return false
        if (pending != null) return false
        val since = lastQueuedNs?.let { nowNs - it } ?: return false
        if (since < afterNs) return false
        if (offer(p) != Offer.QUEUED) return false
        lastQueuedNs = nowNs
        return true
    }

    /**
     * A new encoder is ready: the last picture taken goes to it again unless a newer one waits (the lost encoder may not
     * have encoded it). True when a picture waits for [retry] now.
     */
    fun resend(): Boolean {
        if (pending != null) return true
        val l = last ?: return false
        last = null
        pending = l
        lastQueuedNs = null // a new encoder: no frame slot to wait for
        return true
    }

    /** Drops every picture held (the capture changes shape, or mirroring ends). */
    fun clear() {
        pending?.let(drop); pending = null
        last?.let(drop); last = null
    }

    private fun taken(p: P, nowNs: Long) {
        lastQueuedNs = nowNs
        last?.takeIf { it !== p }?.let(drop)
        last = p
    }
}
