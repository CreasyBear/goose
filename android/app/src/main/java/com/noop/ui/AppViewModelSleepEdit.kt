package com.noop.ui

import androidx.lifecycle.viewModelScope
import com.noop.ble.PuffinExperiment
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreReaderSnapshot
import com.noop.core.CoreReaderState
import com.noop.core.CoreRecord
import com.noop.core.CoreStoreError
import com.noop.core.EditorPort
import com.noop.core.NightRef
import com.noop.core.SleepCommitReceipt
import com.noop.core.SleepCommitWireRequest
import com.noop.core.SleepEditorWireRequest
import com.noop.core.StoreFailure
import com.noop.core.StrictJsonObject
import com.noop.core.parseNightRef
import com.noop.core.requireStore
import com.noop.domain.GooseSessionClocks
import com.noop.readmodel.SleepEditIntent
import com.noop.readmodel.SleepEditorRead
import com.noop.readmodel.SleepStretch
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.prefs.NoopPrefs
import com.noop.core.runCatchingCancellable
import com.noop.prefs.UnitPrefs
import com.noop.prefs.HrvWindow

internal fun AppViewModel.epochToLocalDayKey(epochSec: Long): String =
    java.time.Instant.ofEpochSecond(epochSec)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
        .toString()

/** What an undo of a deletion left to do: nothing and no [refusal], or the sleeps that are still deleted and why. */
data class SleepUndo(val left: List<com.noop.data.SleepSession>, val refusal: String?)

/**
 * Brings back the sleeps the wearer deleted (#65), then scores their day once. The core refuses one when another sleep was
 * set in its hours since; it and those after it then stay deleted, and the page says why and keeps the way back.
 */
internal suspend fun AppViewModel.undoDeleteSleepSessionsImpl(sessions: List<com.noop.data.SleepSession>): SleepUndo {
    var refusal: String? = null
    val left = sessions.dropWhile { session ->
        refusal = runCatchingCancellable { repo.undoDeleteSleepSession(session) }.exceptionOrNull()
            ?.let { CoreRecord.sentence(CoreRecord.Kind.NIGHT, it) }
        refusal == null
    }
    if (left.size < sessions.size) rescoreAfterEdit(epochToLocalDayKey(sessions.maxOf { it.endTs }))
    return SleepUndo(left, refusal)
}

/** Re-open one deliberately deleted sleep window (#515): remove its durable tombstone first, then
 *  immediately run the normal detector/scorer over the stored raw data. Unlike optimistic edits, this
 *  returns false when the marker could not be removed — rescoring while it is still present would keep
 *  suppressing the night and make a successful-looking button a no-op. */
internal suspend fun AppViewModel.recomputeDeletedSleepImpl(marker: com.noop.data.DismissedSleep): Boolean {
    val cleared = runCatchingCancellable {
        repo.allowSleepReDetection(marker.deviceId, marker.startTs)
    }.isSuccess
    if (!cleared) return false
    rescoreAfterEdit(epochToLocalDayKey(marker.endTs))
    return true
}

/** Adds a nap the strap did not find (#508) and scores its day. Null once it is stored, else why it is not. */
internal suspend fun AppViewModel.addManualNapImpl(startTs: Long, endTs: Long): String? {
    runCatchingCancellable { repo.addManualNap(startTs, endTs) }
        .onFailure { return CoreRecord.sentence(CoreRecord.Kind.NAP, it) }
    rescoreAfterEdit(epochToLocalDayKey(endTs))
    return null
}

internal fun AppViewModel.setNapDetectionEnabledImpl(enabled: Boolean) {
    _napDetectionEnabled.value = enabled
    com.noop.analytics.NapPrefs.setEnabled(appContext, enabled)
}

internal fun AppViewModel.dismissedNapIdsImpl(): Set<String> = com.noop.data.NapStore.dismissedIds(appContext)

/** Stores a suggested nap as the wearer's own. Only then is it no longer suggested. */
internal suspend fun AppViewModel.commitDetectedNapImpl(candidate: com.noop.analytics.NapCandidate): String? {
    addManualNapImpl(candidate.start, candidate.end)?.let { return it }
    com.noop.data.NapStore.dismiss(appContext, com.noop.data.NapStore.idFor(candidate))
    return null
}

/**
 * Re-score recent days right after an edit that changes them (a sleep edit / delete / add-nap, or a
 * manually-added workout — #598), so daily recovery + the
 * persisted sleep_performance recompute and [recentDays] (daysMergedFlow) republishes to Today the
 * same instant the Sleep tab updates — closing the up-to-15-min staleness where Charge / Rest on Today
 * disagreed with the Sleep tab after an edit (audit #2/#3/#4). The args are kept byte-identical to the
 * launch + 15-min analyze loop above (so a manual re-score and the loop produce the same scores);
 * mirrors Swift SleepView, which calls intelligence.analyzeRecent() after each edit. Best-effort —
 * a failure here just leaves the loop to catch up; never throws into the edit caller. CancellationException
 * is rethrown so a ViewModel teardown mid-edit isn't swallowed (matches the loop's #125 handling).
 */
internal suspend fun AppViewModel.rescoreAfterEditImpl(day: String?) {
    if (!com.noop.core.CoreShadowHost.available) return
    val rescored = runCatchingCancellable {
        withContext(Dispatchers.IO) {
            com.noop.core.CoreShadowHost.ensureStarted(appContext, deviceId)
            !day.isNullOrBlank() && com.noop.core.CoreAnalysis.rescoreAfterEdit(day)
        }
    }.getOrDefault(false)
    if (rescored) return
    // A whole pass also works a slice of an owed history rebuild, so an edit of one day does not wait for it.
    if (day.isNullOrBlank()) analyzeAfterEdit() else viewModelScope.launch { analyzeAfterEdit() }
}

/** A whole analysis pass from stored data. A failure leaves it to the next periodic pass. */
private suspend fun AppViewModel.analyzeAfterEdit() {
    runCatchingCancellable {
        withContext(Dispatchers.IO) {
            val experiment = PuffinExperiment.from(appContext)
            val scored = com.noop.core.CoreAnalysis.analyzeAndWait(deviceId,
                profileStore,
                effortBanister = NoopPrefs.banisterEffort(appContext),
                sleepStagerV2 = experiment.experimentalSleepV2,
                motionAwareWake = experiment.motionAwareWake,
                deepHrvWindow = UnitPrefs.hrvWindow(appContext) == HrvWindow.DEEP_SLEEP,
                dayCycleMode = NoopPrefs.dayCycleMode(appContext).persistedValue,
                healthspan = com.noop.core.CoreFeatures.healthspan(appContext),
                rhythmAge = com.noop.core.CoreFeatures.rhythmAge(appContext),
                extras = com.noop.core.CoreAnalysis.extras(
                    appContext,
                    profileStore,
                    spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(appContext),
                ),
            )
            if (!scored) com.noop.NoopApplication.instanceOrNull()?.oweScoring("edit")
        }
    }
}

/** Recompute the selected sleep pipeline from stored data, including while offline. */
internal fun AppViewModel.setSleepStagerMethodImpl(method: String) {
    val experiment = PuffinExperiment.from(appContext)
    experiment.sleepStagerMethod = method
    viewModelScope.launch { rescoreAfterEdit() }
}

/** Pin the process admission and the displayed owner separately from Swift's session revision. */
internal class SleepEditorSession(
    val ref: NightRef,
    val zone: ZoneId,
    private val admission: ProcessWriterAdmission,
    private val generation: Long,
    private val scope: CoreReaderSnapshot,
    private val sample: Boolean,
) {
    private val zoneIdentifier = if (zone.id == "Z") "UTC" else zone.id

    enum class Block(val reason: CoreStoreError, val message: String) {
        SAMPLE(CoreStoreError.Refused, "Sleep is read-only in this sample."),
        STALE(CoreStoreError.Stale, "This sleep record is no longer available."),
    }

    // Setup can run a writable, isolated store on the phone clock. Only the pinned
    // Sample clock and the process writer's Sample mode prohibit edits here.
    fun blocked(): Block? {
        val current = CoreReaderState.readerScopeSnapshot()
        val clock = GooseSessionClocks.current().capture()
        return when {
            sample || admission.isSampleMode || clock.isSample -> Block.SAMPLE
            !ref.valid || !admission.isGenerationCurrent(generation) || scope.generation != current.generation ||
                scope.scope != current.scope || clock.zone != zone -> Block.STALE
            else -> null
        }
    }

    private fun checkSource() {
        blocked()?.let { throw StoreFailure(it.reason) }
    }

    suspend fun preview(intent: SleepEditIntent, previous: SleepEditorRead?): SleepEditorRead =
        withContext(Dispatchers.IO + GooseSessionClocks.element()) {
            checkSource()
            val request = SleepEditorWireRequest(ref, encode(intent, previous), GooseSessionClocks.current().nowSec(), zoneIdentifier)
            val next = EditorPort.sleepEditor(request) { decode(it, ref, zoneIdentifier) }.requireStore()
            checkSource()
            if (previous != null && (previous.generation != next.generation || previous.original != next.original)) {
                throw StoreFailure(CoreStoreError.Stale)
            }
            next
        }

    suspend fun <T> admit(write: suspend () -> T): T {
        val result = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration = generation) {
            currentCoroutineContext().ensureActive()
            checkSource()
            write()
        }
        return when (result) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> result.value
            is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration -> throw StoreFailure(CoreStoreError.Stale)
            else -> throw StoreFailure(CoreStoreError.Refused)
        }
    }

    suspend fun commit(
        read: SleepEditorRead, intent: SleepEditIntent, actionId: String, publish: (SleepCommitReceipt) -> Unit,
    ) = withContext(Dispatchers.IO + GooseSessionClocks.element()) {
        admit {
            val request = SleepCommitWireRequest(
                ref, encode(intent, read), read.generation, GooseSessionClocks.current().nowSec(), zoneIdentifier, actionId,
            )
            val receipt = EditorPort.commitSleepEdit(request).requireStore()
            // Only the notification of a known commit survives dismissal. Queued writes can be cancelled.
            withContext(NonCancellable + Dispatchers.Main.immediate) { publish(receipt) }
        }
    }

    companion object {
        private fun spans(rows: List<SleepStretch>) = JSONArray().apply {
            rows.forEach { put(JSONObject().put("start", it.start).put("end", it.end).put("stage", it.stage)) }
        }

        /** Matches Swift's single-case Codable representation. Never combine two edit kinds. */
        internal fun encode(intent: SleepEditIntent, read: SleepEditorRead?): String {
            val fields = JSONObject()
            if (intent != SleepEditIntent.None) fields.put("original", spans(requireNotNull(read).original))
            val key = when (intent) {
                SleepEditIntent.None -> "none"
                SleepEditIntent.Delete -> "delete"
                SleepEditIntent.Undo -> "undo"
                is SleepEditIntent.Times -> {
                    fields.put("start", intent.start).put("end", intent.end)
                    "times"
                }
                is SleepEditIntent.Stages -> {
                    fields.put("proposed", spans(intent.proposed))
                    "stages"
                }
            }
            return JSONObject().put(key, fields).toString()
        }

        internal fun decode(raw: String, ref: NightRef, zone: String): SleepEditorRead {
            val obj = requireNotNull(StrictJsonObject.parse(raw))
            require(parseNightRef(obj.getJSONObject("ref")) == ref && obj.get("zoneIdentifier") == zone)
            fun spans(key: String): List<SleepStretch> {
                val list = obj.getJSONArray(key)
                var next = ref.startTs
                return List(list.length()) { index ->
                    val row = list.getJSONObject(index)
                    val span = SleepStretch(row.get("start") as Long, row.get("end") as Long, row.get("stage") as String)
                    require(span.start == next && span.end > span.start)
                    next = span.end
                    span
                }.also { require(next == ref.endTs) }
            }
            val original = spans("original")
            val stages = spans("stages")
            val gaps = obj.getJSONArray("gaps")
            val locked = List(gaps.length()) { gaps.getInt(it) }.toSet()
            require(locked.all { it in original.indices })
            val read = SleepEditorRead(
                obj.get("generation") as Long, ref.startTs, ref.endTs, original, locked, zone,
                obj.get("start") as Long, obj.get("end") as Long, stages, obj.opt("conflict") as? String,
                obj.get("canUndo") as Boolean, obj.get("canDelete") as Boolean, obj.getInt("changedStretches"),
            )
            require(read.generation >= 0 && original.size == stages.size)
            require(original.indices.all { i ->
                original[i].start == stages[i].start && original[i].end == stages[i].end &&
                    (i !in locked || original[i] == stages[i])
            })
            require(read.changedStretches == original.indices.count { original[it] != stages[it] })
            require(!read.hasNewTimes || read.changedStretches == 0)
            require(!read.dirty || (!read.canUndo && !read.canDelete))
            return read
        }
    }
}
