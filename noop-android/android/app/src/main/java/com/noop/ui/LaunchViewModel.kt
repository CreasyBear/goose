package com.noop.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.noop.NoopApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/** No live source, service, daily observers or reconnect during launch. A source
 * operation explicitly started by Setup survives rotation in this scope. */
internal class LaunchViewModel(app: Application) : AndroidViewModel(app) {
    val noopApp = app as NoopApplication
    val archive = com.noop.ui.device.GooseArchiveOperation()
    val authoritativeDeviceIdFlow get() = noopApp.activeDeviceIdFlow
    val appContext get() = noopApp.applicationContext
    val repo get() = noopApp.repository
    val hasAnyLocalData by lazy { observeLocalDataPresence() }

    // A hold can replace the shell without destroying its Activity. Drop the
    // shell's viewModelScope and listeners then, but retain them over rotation.
    private val liveStore = androidx.lifecycle.ViewModelStore()
    fun liveViewModel(): AppViewModel? {
        if (!com.noop.allowsExternalLiveAccess(noopApp)) return null
        return androidx.lifecycle.ViewModelProvider(
            liveStore, androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(noopApp),
        )[AppViewModel::class.java]
    }

    fun closeLive() = liveStore.clear()
    override fun onCleared() = closeLive()
}

private fun LaunchViewModel.observeLocalDataPresence(): StateFlow<LocalDataPresence> =
    combine(
        com.noop.core.CoreReaderState.dataRevision,
        com.noop.biohack.BiohackMutationSignal.generation,
        authoritativeDeviceIdFlow,
    ) { _, _, activeId -> activeId }
        .map { activeId ->
            val owner = noopApp.writerAdmission
            val generation = owner.currentGeneration()
            if (!presenceAllowed(generation) || !com.noop.allowsExternalLiveAccess(noopApp)) LocalDataPresence.Loading
            else readPresence(activeId).takeIf { presenceAllowed(generation) } ?: LocalDataPresence.Loading
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), LocalDataPresence.Loading)

private fun LaunchViewModel.presenceAllowed(generation: Long): Boolean {
    val owner = noopApp.writerAdmission
    return noopApp.adoptionReady && noopApp.crashCleared && noopApp.startupScoringBarrier.isReady &&
        owner.isGenerationCurrent(generation) && owner.isStartupBarrierOpen && !owner.isQuarantined &&
        !owner.isSampleMode && com.noop.core.RestoreWayOut.hold.value == null &&
        com.noop.data.GooseStoreGateway.journalHoldFlow().value == null
}

private suspend fun LaunchViewModel.readPresence(activeId: String): LocalDataPresence =
    probeLocalDataPresence(
        checkDailyHistory = {
            repo.hasAnyDay(activeId) ||
                repo.dailyMetrics("health-connect", "0000-01-01", "9999-12-31").isNotEmpty() ||
                repo.dailyMetrics("apple-health", "0000-01-01", "9999-12-31").isNotEmpty()
        },
        checkBiohackData = {
            val store = com.noop.data.ToolsAndMoreStore.hasAnyBiohackData(appContext)
            store
        },
        checkFoodLogs = {
            com.noop.data.ToolsAndMoreStore.hasAnyFoodLogs()
        },
        checkRawOrWorkoutData = {
            repo.latestHrSampleTsUnion(activeId) != null ||
                repo.workouts(activeId, 0L, Long.MAX_VALUE / 2, limit = 1).isNotEmpty()
        },
    )

/** A retry can ask the native opener to run now. Only its flows can lift the gate. */
internal suspend fun LaunchViewModel.retryLocalDataPresence(generation: Long): Boolean = withContext(Dispatchers.IO) {
    val activeId = authoritativeDeviceIdFlow.value
    fun current() = presenceAllowed(generation) && activeId == authoritativeDeviceIdFlow.value
    if (!current()) return@withContext false
    com.noop.core.CoreStoreAvailability.process.allowAttemptNow()
    if (!com.noop.core.CoreShadowHost.openStore(appContext) || !current()) return@withContext false
    com.noop.data.GooseStoreGateway.decideJournal(appContext)
    if (!current() || com.noop.data.GooseStoreGateway.journalStartFlow().value != com.noop.biohack.JournalStart.Known)
        return@withContext false
    // The native open is sufficient to return to consent or Safe Mode. Do not
    // read history while the launch gate still owns the screen.
    if (!com.noop.allowsExternalLiveAccess(noopApp)) return@withContext current()
    val result = readPresence(activeId)
    if (!current() || result is LocalDataPresence.Unavailable) return@withContext false
    com.noop.core.CoreReaderState.noteDataChanged()
    true
}
