package com.noop.corebridge

import java.security.MessageDigest

/** Stable wire identities for installed Android surfaces. Never place a raw receipt or dose in a link. */
object WidgetsAdapter {
    /** Previous installs wrote untagged snapshots. Only the initial live source can inherit them. */
    fun acceptsSnapshot(stored: Long, generation: Long): Boolean =
        generation >= 0 && (stored == generation || (stored == -1L && generation <= 1L))

    fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
