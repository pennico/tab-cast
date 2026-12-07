// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.cast

import dk.pennico.tabcast.core.HlsFilter

/**
 * The saved TV didn't answer at its address and a scan found receivers on its port: which one may take its place.
 * Only a receiver with the same name is taken without asking. Any other device answering on that port could be a
 * neighbour's receiver: it would get the casts and the page's cookies, so the user decides.
 */
object MovedTv {
    sealed class Choice {
        /** Same name at a new address: the saved TV, moved. */
        data class Adopt(val device: Device) : Choice()
        /** Another receiver (another name): only with the user's yes. */
        data class Ask(val device: Device) : Choice()
    }

    /** Null when nothing can take the saved TV's place (or the TV still answers at its own address). */
    fun choose(saved: Device, found: List<Device>): Choice? {
        val same = found.filter { it.protocol == saved.protocol && it.port == saved.port }
        if (same.any { it.host == saved.host }) return null
        same.firstOrNull { it.name == saved.name }?.let { return Choice.Adopt(saved.copy(host = it.host)) }
        return same.firstOrNull()?.let { Choice.Ask(it) }
    }

    /** The question for [Choice.Ask], in plain words. */
    fun question(saved: Device, found: Device): String =
        "Your TV wasn't found at its address (${saved.name}, ${saved.host}). Found ${found.name} at ${found.host}: use it?"
}

/**
 * What the remote says about the quality limits. The filtered master only reaches the TV when the tablet serves it
 * ([filtered]: relay on, or the playlist sent through the tablet); otherwise the TV gets every variant.
 */
fun qualityNote(check: HlsFilter.Result?, filtered: Boolean): String? = when {
    check == null || check.kept + check.dropped == 0 -> null
    check.changed && !filtered -> "all qualities sent (no relay)"
    else -> check.note
}
