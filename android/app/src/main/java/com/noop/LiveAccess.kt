package com.noop

import android.content.Context
import com.noop.biohack.JournalStart
import com.noop.core.CoreStoreAvailability
import com.noop.core.CoreStoreLatch
import com.noop.core.RestoreWayOut
import com.noop.data.GooseStoreGateway
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.Terms

/** Snapshot only. Callers can recheck inside an existing writer lease without waiting
 * for a store, a selection transition, an adoption attempt or another writer. */
internal fun allowsExternalLiveAccess(context: Context): Boolean {
    val app = context as? NoopApplication ?: context.applicationContext as? NoopApplication ?: return false
    return app.liveAccess()?.allows(app.writerAdmission) == true
}

private fun NoopApplication.liveAccess(): LiveAccess? {
    if (isSampleProcess || isGoldenFixtureProcess || !crashCleared || !adoptionReady) return null
    return LiveAccess(
        consent = NoopPrefs.consentAccepted(NoopPrefs.of(this), Terms.CURRENT_VERSION),
        safeMode = CrashCapture.isSafeMode(this),
        startupReady = startupScoringBarrier.isReady && startupIdentityReady.value,
        adoptionReady = adoptionReady,
        store = CoreStoreAvailability.process.state,
        journal = GooseStoreGateway.journalStartFlow().value,
        held = CoreStoreLatch.process.refusesWrites || RestoreWayOut.hold.value != null ||
            GooseStoreGateway.journalHoldFlow().value != null,
    )
}

/** A boot receiver may need to meet Android's foreground deadline while stores
 * are opening. This permits only a neutral promotion, never a read or reconnect. */
internal fun NoopApplication.canAwaitLiveStartup(): Boolean =
    liveAccess()?.mayWait(writerAdmission) == true

internal data class LiveAccess(
    val consent: Boolean,
    val safeMode: Boolean,
    val startupReady: Boolean,
    val adoptionReady: Boolean,
    val store: CoreStoreAvailability.State,
    val journal: JournalStart,
    val held: Boolean,
) {
    fun allows(writer: ProcessWriterAdmission) =
        startupReady && store == CoreStoreAvailability.State.Open && journal == JournalStart.Known && mayWait(writer)

    fun mayWait(writer: ProcessWriterAdmission) =
        consent && !safeMode && adoptionReady && !held &&
            store != CoreStoreAvailability.State.Unavailable && journal != JournalStart.NoAnswer &&
            writer.isStartupBarrierOpen && !writer.isQuarantined && !writer.isSampleMode &&
            writer.currentScopedRestoreToken() == null
}

/** A cold service may need to promote before the native open finishes. Only
 * release its readers after an admitted launch, and recheck on resumption. */
internal class LiveStartup(private val allowed: () -> Boolean) {
    private val entered = kotlinx.coroutines.CompletableDeferred<Unit>()

    val active: Boolean get() = entered.isCompleted && allowed()

    fun begin(): Boolean = allowed() && entered.complete(Unit)

    suspend fun awaitAdmission(): Boolean {
        entered.await()
        return allowed()
    }
}
