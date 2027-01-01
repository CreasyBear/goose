package com.noop.corebridge

/** One decision for the displayed controls and for revalidation at dispatch.
 * The native lease remains the authority on whether a command actually ran. */
object DiagnosticsAdapter {
    data class Query(
        val sample: Boolean,
        val current: Boolean,
        val permission: Boolean,
        val connected: Boolean,
        val encrypted: Boolean,
        val mg: Boolean,
        val consent: Boolean,
        val historyBlocked: Boolean,
        val ecgBusy: Boolean,
        val active: Boolean,
        val pending: Boolean,
        val ownsSession: Boolean,
        val rateHz: Int?,
    )

    data class Read(
        val archive: Boolean,
        val link: Boolean,
        val secure: Boolean,
        val refusal: String?,
        val stop: Boolean,
        val rateHz: Int?,
    ) {
        val start get() = refusal == null
    }

    fun diagnostics(q: Query): Read {
        val local = !q.sample && q.current
        val link = local && q.permission && q.connected
        val secure = link && q.encrypted
        val stop = local && q.ownsSession && (q.active || q.pending)
        val refusal = when {
            q.sample -> "Unavailable in Sample"
            !q.current -> "Select the strap again"
            q.pending -> "Stop pending"
            q.active -> "Recording in progress"
            !q.permission -> "Bluetooth permission required"
            !q.connected -> "Connect the strap"
            !q.encrypted -> "Pair the strap"
            !q.mg -> "Requires an MG strap"
            q.ecgBusy -> "ECG capture in progress"
            q.historyBlocked -> "History transfer holds the strap link"
            !q.consent -> "Allow recording first"
            else -> null
        }
        return Read(local, link, secure, refusal, stop,
            q.rateHz?.takeIf { it >= 0 && link && q.ownsSession && q.active && !q.pending })
    }

    /** Dismissing an inspector cannot stop a background recording or a later lease. */
    fun cancelOnDismiss(submitted: Long?, owner: Long?, sameDevice: Boolean, current: Boolean,
                        active: Boolean, pending: Boolean, started: Boolean): Boolean =
        submitted != null && submitted == owner && sameDevice && active && !pending && (!started || !current)
}
