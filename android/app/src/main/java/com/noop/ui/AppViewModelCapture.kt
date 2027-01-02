package com.noop.ui

import com.noop.domain.WhoopBridgeImportState

import androidx.lifecycle.viewModelScope
import com.noop.ble.HrBroadcaster
import com.noop.data.WhoopRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.prefs.NoopPrefs
import com.noop.core.runCatchingCancellable

// --- Broadcast heart rate (NOOP acts as a standard BLE HR peripheral; gym kit reads the strap HR) ---
//
// OPT-IN, OFF BY DEFAULT, OFFLINE. When on, [HrBroadcaster] advertises the standard Heart Rate Service
// (0x180D) and notifies 0x2A37 with each live strap HR, so a treadmill / Zwift / Peloton can read the
// WHOOP HR NOOP receives. LOCAL Bluetooth only — nothing leaves the device. The broadcaster is a pure
// CONSUMER of [ble]'s live heart rate (asked with every reading that comes); it never writes back into
// the WHOOP path, so the strap connection and scoring can't regress.

internal fun AppViewModel.startHrBroadcast() {
    // One value for each reading, but only while the toggle is on. The reading itself starts this and no timer does: a
    // timer stands still while the phone sleeps in a pocket at the gym. Without a reading nothing goes out.
    viewModelScope.launch {
        ble.heartArrivals.collect { arrival ->
            if (arrival.bpm != null && _hrBroadcast.value) broadcaster.update(withContext(Dispatchers.IO) { ble.liveBpm() })
        }
    }
    // Resume broadcasting on launch if the user had it on (and the OS permission survives). If the
    // permission was revoked, [HrBroadcaster.start] degrades to a status note rather than crashing.
    if (_hrBroadcast.value) broadcaster.start()
}

/**
 * Shares the full strap log, header included, as the Test Centre does. On the view model's scope, not a
 * screen's: writing the header reads the store, which can take seconds during a sync, and a screen that
 * recomposed away meanwhile cancelled the share (testers saw "The coroutine scope left the composition").
 */
internal fun AppViewModel.shareStrapLogImpl(context: android.content.Context) {
    if (!_strapLogSharing.compareAndSet(false, true)) return
    viewModelScope.launch {
        try {
            LogExport.shareStrapLog(context, ble.exportLogText())
        } finally {
            _strapLogSharing.value = false
        }
    }
}

/** #1410: record an `APP_VERSION_CHANGED` event on the first launch after an update. `"noop-app"` is a
 *  synthetic, non-strap deviceId sentinel (strap ids are BLE UUIDs, so it can't collide). */
internal suspend fun AppViewModel.recordAppVersionChange() {
    val prefs = appContext.getSharedPreferences("noop_provenance", android.content.Context.MODE_PRIVATE)
    val current = com.noop.BuildConfig.VERSION_NAME
    val last = prefs.getString("lastSeenVersion", null)
    if (com.noop.data.AppVersionEvent.shouldRecord(last, current)) {
        // A real transition: advance the pointer only once the event is durably recorded, so a failed
        // insert (or a not-yet-ready store) retries next launch instead of silently dropping the change.
        val recorded = runCatchingCancellable {
            repo.recordEvent(
                deviceId = "noop-app",
                ts = System.currentTimeMillis() / 1000,
                kind = com.noop.data.AppVersionEvent.KIND,
                payloadJSON = com.noop.data.AppVersionEvent.payloadJson(
                    from = last!!, to = current, schemaVersion = com.noop.data.ToolsAndMoreStore.WHOOP_DB_SCHEMA_VERSION,
                ),
            )
        }.isSuccess
        if (recorded) prefs.edit().putString("lastSeenVersion", current).apply()
    } else {
        // First launch (last == null) or unchanged: nothing to record, just anchor the pointer.
        prefs.edit().putString("lastSeenVersion", current).apply()
    }
}

/** Refreshes stored WHOOP CSV import vs merged day counts without touching the network. */
internal fun AppViewModel.refreshWhoopBridgeStatsImpl() {
    viewModelScope.launch(Dispatchers.IO) {
        val nowS = System.currentTimeMillis() / 1000L
        val imported = runCatching {
            repo.dailyMetrics(WhoopRepository.WHOOP_SOURCE, "0000-01-01", "9999-12-31")
        }.getOrDefault(emptyList())
        val merged = runCatching { mergedDays(activeStrapId) }.getOrDefault(emptyList())
        val workoutsCount = runCatching {
            repo.workoutsUnion(activeStrapId, 0L, nowS).size
        }.getOrDefault(0)
        val earliest = imported.minOfOrNull { it.day } ?: merged.minOfOrNull { it.day }
        val latest = imported.maxOfOrNull { it.day } ?: merged.maxOfOrNull { it.day }
        _whoopBridgeState.value = _whoopBridgeState.value.copy(
            storedWhoopDays = merged.size,
            importedWhoopCsvDays = imported.size,
            storedWhoopWorkouts = workoutsCount,
            earliestDay = earliest,
            latestDay = latest,
        )
    }
}

/** Imports a WHOOP .zip or .csv export locally on [viewModelScope] so it survives screen changes. */
internal fun AppViewModel.importWhoopHistoryImpl(uri: android.net.Uri) {
    if (_whoopBridgeState.value.importing) return
    _whoopBridgeState.value = _whoopBridgeState.value.copy(importing = true)
    viewModelScope.launch {
        val summary = withContext(Dispatchers.IO) {
            try {
                runCatching {
                    com.noop.ingest.WhoopCsvImporter.importZip(appContext, uri, repo)
                }.getOrElse {
                    com.noop.data.ImportSummary.failure("WHOOP", it.message ?: "Import failed")
                }
            } finally {
                com.noop.ingest.ImportProgress.end(appContext)
            }
        }
        if (summary.totalRows > 0) {
            val countsText = summary.counts.entries.joinToString(", ") { "${it.key}=${it.value}" }
            ble.externalLog("Import ${summary.source}: $countsText")
            com.noop.core.CoreReaderState.noteDataChanged()
            loadWorkouts()
        } else {
            ble.externalLog("Import ${summary.source} failed: ${summary.message}")
        }
        val nowS = System.currentTimeMillis() / 1000L
        val stats = withContext(Dispatchers.IO) {
            val imported = runCatching {
                repo.dailyMetrics(WhoopRepository.WHOOP_SOURCE, "0000-01-01", "9999-12-31")
            }.getOrDefault(emptyList())
            val merged = runCatching { mergedDays(activeStrapId) }.getOrDefault(emptyList())
            val workoutsCount = runCatching {
                repo.workoutsUnion(activeStrapId, 0L, nowS).size
            }.getOrDefault(0)
            val earliest = imported.minOfOrNull { it.day } ?: merged.minOfOrNull { it.day } ?: summary.firstDay
            val latest = imported.maxOfOrNull { it.day } ?: merged.maxOfOrNull { it.day } ?: summary.lastDay
            com.noop.domain.WhoopBridgeImportState(
                importing = false,
                lastSummary = summary,
                storedWhoopDays = merged.size,
                importedWhoopCsvDays = imported.size,
                storedWhoopWorkouts = workoutsCount,
                earliestDay = earliest,
                latestDay = latest,
            )
        }
        _whoopBridgeState.value = stats
    }
}

internal fun AppViewModel.setDebugLoggingImpl(enabled: Boolean) {
    NoopPrefs.setDebugLogging(appContext, enabled)
    ble.debugLogcat = enabled
}

/** #1121: toggle the opt-in rolling "detailed capture" strap-log file. Persisted so it survives a
 *  process kill (re-armed in [init] below). */
internal fun AppViewModel.setDetailedCaptureImpl(enabled: Boolean) {
    NoopPrefs.setDetailedCapture(appContext, enabled)
    ble.setDetailedCapture(enabled)
}

/**
 * Flip "Broadcast heart rate" (driven by Data Sources). Persists the preference and starts/stops the
 * HR peripheral immediately. The Compose layer requests BLUETOOTH_ADVERTISE + BLUETOOTH_CONNECT before
 * calling this with `enabled = true` (Android 12+); if those aren't held, [HrBroadcaster.start]
 * surfaces a status note instead of broadcasting. Default OFF.
 */
internal fun AppViewModel.setHrBroadcastImpl(enabled: Boolean) {
    _hrBroadcast.value = enabled
    NoopPrefs.setHrBroadcast(appContext, enabled)
    if (enabled) broadcaster.start() else broadcaster.stop()
}
