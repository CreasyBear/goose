package com.noop.core

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.withLock
import org.json.JSONObject

/**
 * Authoritative immutable native-reader scope identity for shared core read caching (W6.2 P1 #1).
 */
data class CoreReaderScope(
    val storeGeneration: Long,
    val activeDeviceId: String,
    val registeredSourcesHash: String,
) {
    fun cacheToken(): String = "$storeGeneration:$activeDeviceId:$registeredSourcesHash"
}

data class CoreReaderSnapshot(
    val scope: CoreReaderScope,
    val generation: Long,
    val revision: Long,
)

/**
 * Compile-time allowlist of pure CPU core operations safe for [CoreRuntime.callPure]: none of these
 * ops open a SQLite store, take a lock, or read an ambient clock (Swift `CorePk` + `battery.timeline`).
 */
enum class PureCoreOp(val wireName: String) {
    CATALOG("pk.catalog"),
    CAFFEINE_AT_BEDTIME("pk.caffeineAtBedtime"),
    CAFFEINE_ON_BOARD("pk.caffeineOnBoard"),
    CURVE("pk.curve"),
    LEVELS("pk.levels"),
    DOSE_PREVIEW("pk.dosePreview"),
    STEADY_STATE("pk.steadyState"),
    TRIAL_PROTOCOL_ADVICE("pk.trialProtocolAdvice"),
    BIOMETRIC_OVERLAY("pk.biometricOverlay"),
    MULTI_COMPOUND_24H("pk.multiCompound24h"),
    MULTI_COMPOUND_SERIES("pk.multiCompoundSeries"),
    RECOMMENDED_LOOKBACK("pk.recommendedLookback"),
    BATTERY_TIMELINE("battery.timeline"),
    ;

    companion object {
        private val byWireName: Map<String, PureCoreOp> = values().associateBy { it.wireName }

        fun fromWireName(op: String): PureCoreOp? = byWireName[op]
    }
}

/**
 * Public non-strap native core runtime surface exported by `:ble-native` (`RC-H4 Wave 2`).
 *
 * Consumed by `:app` core domain adapters and host orchestrators (`CoreShadowHost`,
 * `CoreReaderState`, `CoreAnalysis`, `CoreRead`, `StorePort`, `CoreBackup`, etc.). UI code must
 * never import or call `CoreRuntime` directly (enforced by `BLE_UI_INTERNAL`).
 */
object CoreRuntime {
    /**
     * Three-mode fail-closed admission descriptor for `biohack.*` native calls (`v03-core-unification-spec.md` §2.1).
     *
     * Every call crossing into Swift `CoreBiohack` carries `(dbPath, openMode, operationId, expectedGeneration)`.
     * - [OpenMode.ORDINARY_READ]: post-barrier, generation-checked, strictly [pureReadOps] only.
     * - [OpenMode.ORDINARY_WRITE]: post-barrier, exclusive writer admission + `expectedGeneration` recheck inside exclusion.
     * - [OpenMode.SCOPED_RESTORE_EXCLUSIVE]: authenticated by an active scoped restore token while the startup barrier /
     *   latch is held exclusively. Any unverified open is hard-denied.
     */
    object BiohackAdmission {
        enum class OpenMode {
            ORDINARY_READ,
            ORDINARY_WRITE,
            SCOPED_RESTORE_EXCLUSIVE,
        }

        data class Ticket(
            val dbPath: String,
            val openMode: OpenMode,
            val operationId: String,
            val expectedGeneration: Long,
            val scopedRestoreToken: String? = null,
        )

        /** Side-effect-free `biohack.*` ops mirroring Swift `CoreCall.pureReadOps` (`ORDINARY_READ`-eligible). */
        val pureReadOps: Set<String> = setOf(
            "biohack.adherenceCalendar",
            "biohack.archiveRead",
            "biohack.behaviourRead",
            "biohack.biomarkerRead",
            "biohack.bloodworkVault",
            "biohack.caffeineAtBedtime",
            "biohack.caffeineOnBoard",
            "biohack.catalogRead",
            "biohack.channelCurveForBiologicalDay",
            "biohack.compoundPlaces",
            "biohack.daySlots",
            "biohack.doorBundle",
            "biohack.doseDetail",
            "biohack.doseDetailPaged",
            "biohack.doseExportPayloads",
            "biohack.doseHabit",
            "biohack.dosePreview",
            "biohack.doseRead",
            "biohack.doseRead.window",
            "biohack.doseUnits",
            "biohack.doseVial",
            "biohack.dueGroups",
            "biohack.foodDoseSync.read",
            "biohack.hasPendingRecovery",
            "biohack.journalCopies",
            "biohack.journalFile",
            "biohack.journalHasEntries",
            "biohack.journalHold",
            "biohack.journalIsOlder",
            "biohack.journalRevision",
            "biohack.levelChoice",
            "biohack.listAllDoses",
            "biohack.mealTiming",
            "biohack.metabolicRead",
            "biohack.noteRead",
            "biohack.openReceipts",
            "biohack.overlay",
            "biohack.programHorizon",
            "biohack.programHorizonDraftPreview",
            "biohack.programOverview",
            "biohack.programRead",
            "biohack.programResponseRollup",
            "biohack.recipeDoses",
            "biohack.recoveryRead",
            "biohack.regimeShifts",
            "biohack.restoreHold",
            "biohack.scheduleRead",
            "biohack.siteRotation",
            "biohack.slotsFilledBy",
            "biohack.snapshot24h",
            "biohack.spo2Deviation",
            "biohack.stackRecipes",
            "biohack.stackShortfalls",
            "biohack.steadyState",
            "biohack.programEditor",
            "biohack.supplyRead",
            "biohack.trialProtocolAdvice",
            "biohack.trialRead",
            "biohack.twinRead",
            "biohack.undoList",
            "biohack.unfinishedMealWrite",
            "biohack.usableLots",
            "biohack.vaultExport",
            "biohack.vaultOffer",
            "biohack.vialBench",
            "biohack.vialLots",
        )

        /**
         * What may run while the start-up barrier is closed: a strictly read-only EXISTS probe, the words for a restore that stopped half
         * way, which opens no store and is asked for only then, and the look into the unpacked journal of a restore that goes on.
         */
        val behindClosedBarrier: Set<String> = setOf("biohack.hasPendingRecovery", "biohack.restoreHold", "biohack.journalHasEntries")

        /** Phase 4 `ORDINARY_WRITE` ops registered explicitly for admission tracking. */
        val writeOps: Set<String> = setOf(
            "biohack.ensureSchema",
            "biohack.commitDose",
        )

        /** Ops allowed ONLY under [OpenMode.SCOPED_RESTORE_EXCLUSIVE] with a valid active scoped restore token. */
        val scopedRestoreOps: Set<String> = setOf(
            "biohack.backupSnapshot",
            "biohack.hasPendingRecovery",
            "biohack.vaultExport",
            "biohack.vaultImport",
            "biohack.maintenance",
            "biohack.clearStore",
            "biohack.forgetMealDoses",
        )

        /** Current `Ticket` bound to the calling thread when executing through the admission gate. */
        private val activeTicket = ThreadLocal<Ticket?>()

        /** Verifies whether a scoped restore token is currently live and exclusive (wired once by app startup). */
        @Volatile
        var scopedRestoreVerifier: ((token: String, operationId: String) -> Boolean)? = null

        /** Verifies whether the startup barrier is currently open for ordinary reads/writes (wired once by app startup). */
        @Volatile
        var startupBarrierOpen: (() -> Boolean)? = null

        /** Verifies whether [expectedGeneration] matches the current process `storeGeneration` (wired once by app startup). */
        @Volatile
        var generationVerifier: ((expectedGeneration: Long) -> Boolean)? = null

        /** Current ticket on the calling thread, if any. */
        fun currentTicket(): Ticket? = activeTicket.get()

        /** Executes [block] with [ticket] validated and bound to the current thread. */
        fun <T> withTicket(ticket: Ticket, op: String, block: () -> T): T {
            validate(op, ticket)
            val prev = activeTicket.get()
            activeTicket.set(ticket)
            return try {
                block()
            } finally {
                if (prev == null) activeTicket.remove() else activeTicket.set(prev)
            }
        }

        /** Fails closed if [op] violates the ticket's mode, barrier, generation, or scoped-restore authentication. */
        fun validate(op: String, ticket: Ticket) {
            if (!op.startsWith("biohack.")) return
            require(ticket.operationId.isNotBlank()) { "$op refused: blank operationId." }
            when (ticket.openMode) {
                OpenMode.ORDINARY_READ -> {
                    if (op !in behindClosedBarrier) {
                        check(startupBarrierOpen?.invoke() != false) {
                            "$op refused: ORDINARY_READ blocked while startup barrier is closed."
                        }
                    }
                    check(op in pureReadOps) {
                        "$op refused: non-read op cannot execute under ORDINARY_READ admission."
                    }
                    if (ticket.expectedGeneration >= 0L) {
                        check(generationVerifier?.invoke(ticket.expectedGeneration) != false) {
                            "$op refused: stale storeGeneration=${ticket.expectedGeneration}."
                        }
                    }
                }
                OpenMode.ORDINARY_WRITE -> {
                    check(startupBarrierOpen?.invoke() != false) {
                        "$op refused: ORDINARY_WRITE blocked while startup barrier is closed."
                    }
                    check(op !in setOf("biohack.backupSnapshot", "biohack.vaultImport")) {
                        "$op refused: restore-only op requires SCOPED_RESTORE_EXCLUSIVE admission."
                    }
                    if (ticket.expectedGeneration >= 0L) {
                        check(generationVerifier?.invoke(ticket.expectedGeneration) != false) {
                            "$op refused: stale storeGeneration=${ticket.expectedGeneration} for write."
                        }
                    }
                }
                OpenMode.SCOPED_RESTORE_EXCLUSIVE -> {
                    val token = ticket.scopedRestoreToken
                    check(!token.isNullOrBlank()) {
                        "$op refused: SCOPED_RESTORE_EXCLUSIVE requires non-blank restore token."
                    }
                    check(scopedRestoreVerifier?.invoke(token, ticket.operationId) == true) {
                        "$op refused: unverified or expired SCOPED_RESTORE_EXCLUSIVE token for op=${ticket.operationId}."
                    }
                    check(op in scopedRestoreOps || op in pureReadOps) {
                        "$op refused: op not permitted under SCOPED_RESTORE_EXCLUSIVE."
                    }
                }
            }
        }
    }
    val available: Boolean
        get() = SwiftCore.available

    /**
     * Internal lifecycle release hook (`L5` / Turn 6 §1.1 E1): checkpoints and closes any cached Swift
     * `SqliteBiohackStore` before Kotlin SQLite opens the file.
     * - NEVER calls [available] or `System.loadLibrary("goose_core")`: returns `false` immediately if unloaded.
     * - Bypasses [admit] because `biohack.releaseStore` is an internal lifecycle hook, not an admitted op.
     * - Keeps `Java_com_noop_core_SwiftCore_*` exports unchanged at 33.
     */
    fun releaseBiohackStoreIfLoaded(dbPath: String? = null): Boolean {
        if (!SwiftCore.isLoaded) return false
        val args = if (dbPath.isNullOrBlank()) "{}" else JSONObject().put("dbPath", dbPath).toString()
        val raw = SwiftCore.call("biohack.releaseStore", args)
            ?: error("biohack.releaseStore returned null while libgoose_core.so is loaded")
        val obj = JSONObject(raw)
        if (!obj.optBoolean("ok", false)) {
            error("biohack.releaseStore failed: ${obj.optString("error", raw)}")
        }
        return obj.optBoolean("released", false)
    }

    val running: Boolean
        get() = CoreShadow.running

    val dataRevision: StateFlow<Long>
        get() = CoreShadow.dataRevision

    val readerScope: CoreReaderScope
        get() = CoreShadow.readerScope

    var passLogSink: ((String) -> Unit)?
        get() = CoreShadow.passLogSink
        set(value) { CoreShadow.passLogSink = value }

    fun start(context: Context) = SwiftCore.start(context)

    /**
     * Whether the calling thread may run a `biohack.*` op now. Each such op opens `goose_biohack.sqlite` with the core's
     * own SQLite, so it may run only while the app's Android connection to that file is closed: the app sets this once to
     * "the current thread holds the Swift side of its file gate" (`CoreBiohack`, `BiohackFileGate`). Unset, every
     * `biohack.*` op is refused.
     */
    @Volatile
    var biohackCallPermit: (() -> Boolean)? = null

    /**
     * Null when the core is not asked: a write while the store latch is set ([refusedByStoreLatch]). A `biohack.*` op throws then.
     * Enforces [CoreBiohackAdmission] whenever a ticket is active on the calling thread, plus [biohackCallPermit].
     */
    fun call(op: String, args: String): String? {
        if (op == PureCoreOp.BATTERY_TIMELINE.wireName) return callPure(PureCoreOp.BATTERY_TIMELINE, args)
        admit(op)
        if (op.startsWith("sql.")) return if (refusedByStoreLatch(op)) null else """{"error":"unknownOp"}"""
        val ticket = BiohackAdmission.currentTicket()
        if (ticket != null && ticket.openMode == BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE && op.startsWith("biohack.")) {
            // Authenticated exclusive restore/snapshot/vaultImport while the startup barrier/latch is held exclusively.
            return SwiftCore.call(op, args)
        }
        if (op == "storePort.workoutOccupied") {
            // The host owns the generation. Never reopen the store while checking the displayed suggestion.
            val malformed = """{"error":"decode"}"""
            val generation = try {
                when (val value = JSONObject(args).opt("generation")) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> return malformed
                }
            } catch (_: org.json.JSONException) {
                return malformed
            }
            val stale = """{"error":"stale"}"""
            if (generation < 0 || !running || readerScopeSnapshot().generation != generation) return stale
            val result = SwiftCore.call(op, args)
            return if (running && readerScopeSnapshot().generation == generation) result else stale
        }
        if (readsOnly(op)) return SwiftCore.call(op, args)
        return CoreStoreLatch.process.write({ refusal(op) }) { SwiftCore.call(op, args) }
    }

    /** Admitted entry point binding an explicit 3-mode [BiohackAdmission.Ticket] around [call]. */
    fun callAdmitted(op: String, args: String, ticket: BiohackAdmission.Ticket): String? =
        BiohackAdmission.withTicket(ticket, op) { call(op, args) }

    /** The one prefix [callPure] admits. Swift `CorePk.prefix`. */
    const val PURE_PREFIX: String = "pk."

    @Volatile
    private var hostPureJniEnabled: Boolean = true

    /** Exact first host-JVM `NoopCore` load or reflection diagnostic when pure JNI fails in unit tests; null otherwise. */
    val lastHostLoadFailure: String?
        get() = if (hostPureJniEnabled) HostPurePkJni.lastFailure() else null

    /** Whether pure `pk.*` arithmetic can be answered by the loaded native core (or host-JVM `NoopCore` dylib in unit tests). */
    val pureAvailable: Boolean
        get() = SwiftCore.isLoaded || (hostPureJniEnabled && HostPurePkJni.ensureLoaded())

    /** JVM tests only: disables host-JVM `NoopCore` loading so tests can exercise the `coreNotLoaded` refusal contract. */
    fun setHostPureJniEnabledForTest(enabled: Boolean) {
        hostPureJniEnabled = enabled
    }

    /** JVM tests only: returns the single defining `HostPurePkJni` class owning both `System.load` and JNI `call`. */
    fun hostPureJniDefiningClassForTest(): Class<*>? =
        if (hostPureJniEnabled) HostPurePkJni.definingOwnerClassForTest() else null

    /**
     * One **pure** call into the core's arithmetic (Swift `CorePk`, ADR-002): everything it needs is in [json], it opens no
     * store, takes no lock and reads no clock, and it answers on the thread that called it.
     *
     * This is deliberately not [call]: that one admits `biohack.*` ops, binds a ticket and runs every other op inside
     * [CoreStoreLatch.write], which takes a process-wide lock. None of that has anything to protect here, so none of it
     * runs. [biohackCallPermit] is not consulted either: no `goose_biohack.sqlite` handle is opened, so the file gate has
     * nothing to hold.
     *
     * Not suspend, and safe on main for that reason: a level is arithmetic, and a page that must have one while a finger
     * moves cannot await. Accepting [PureCoreOp] enforces at compile time that nothing reading a store can arrive here.
     *
     * Never loads `libgoose_core.so` on Android: with it unloaded on a device the answer is `{"error":"coreNotLoaded"}`,
     * and the caller shows the level as missing rather than working one out itself. On a macOS/Linux host JVM running unit
     * tests (where `SwiftCore` is never loaded), [HostPurePkJni] answers from the Swift `NoopCore` dynamic library so unit
     * tests run against the single Swift owner without a second Kotlin engine.
     */
    fun callPure(op: PureCoreOp, json: String): String {
        val wire = op.wireName
        if (SwiftCore.isLoaded) return SwiftCore.call(wire, json) ?: """{"error":"noAnswer"}"""
        if (hostPureJniEnabled) {
            if (HostPurePkJni.ensureLoaded()) {
                return HostPurePkJni.callOnHost(wire, json)
                    ?: HostPurePkJni.lastFailure()?.let(::hostNotLoadedJson)
                    ?: """{"error":"noAnswer"}"""
            }
            HostPurePkJni.lastFailure()?.let { return hostNotLoadedJson(it) }
        }
        return """{"error":"coreNotLoaded"}"""
    }

    /** String-op compatibility overload retained for reflective/contract tests; production callers pass [PureCoreOp]. */
    fun callPure(op: String, json: String): String {
        val pureOp = PureCoreOp.fromWireName(op)
            ?: throw IllegalArgumentException("$op is not a pure calculation.")
        return callPure(pureOp, json)
    }

    private fun hostNotLoadedJson(detail: String): String = JSONObject()
        .put("error", "coreNotLoaded: $detail")
        .put("said", detail)
        .put("detail", detail)
        .toString()

    private fun refusal(op: String): String? {
        android.util.Log.w("CoreRuntime", "$op refused: the core's store is being replaced or was replaced; restart required")
        // Null is "no answer", and of the dose journal that reads as one about its file. Nobody has looked at the file.
        if (op.startsWith("biohack.")) throw IllegalStateException("$op refused: a restore has the stores.")
        return null
    }

    /**
     * While the store latch refuses writes ([CoreStoreLatch]) only the ops in [readsWhileLatched] reach the core. Everything
     * else is refused, unknown ops included, so a new write op is refused by default.
     */
    fun refusedByStoreLatch(op: String): Boolean = !readsOnly(op) && CoreStoreLatch.process.refusesWrites

    /** Every other op is a write route: it runs inside [CoreStoreLatch.write]. */
    private fun readsOnly(op: String): Boolean = op in readsWhileLatched

    /**
     * The exact ops that reach the core while the store latch is set: each is in Swift's `CoreCall.pureReadOps` (a test holds
     * this list against it through the shared fixture `NoopCoreTests/Fixtures/reads-while-store-latched.txt`). A new op is
     * refused until it is added here and there. `analysis.background` is a pure read of the defaults but starts a pass that
     * writes, so it is not here, and neither is `biohack.reconstituteVial`: it creates a preset and an inventory lot.
     *
     * Every `biohack.*` op the app can send is on this list except that one. They read the dose journal, not the core's
     * own store, so a latch set over `noop-core.sqlite` has nothing to protect from them.
     */
    val readsWhileLatched: Set<String> = setOf(
        "analysis.passLog", "analysis.witness",
        "battery.timeline", "biohack.programEditor", "sleep.editor",
        "biohack.adherenceCalendar", "biohack.bloodworkVault", "biohack.caffeineAtBedtime", "biohack.caffeineOnBoard",
        "biohack.channelCurveForBiologicalDay", "biohack.compoundPlaces", "biohack.doorBundle",
        "biohack.doseDetail", "biohack.doseDetailPaged",
        "read.body", "read.heartRateZones", "read.nightOfDay", "read.usualRange", "read.historyRebuild", "read.scores", "read.nightsRecorded", "read.daysLeftOut", "read.workoutEnergy", "read.runningWorkoutEnergy", "biohack.doseHabit", "biohack.dosePreview", "biohack.doseUnits", "biohack.recipeDoses", "biohack.daySlots", "biohack.doseVial", "biohack.dueGroups", "biohack.journalCopies", "biohack.journalFile", "biohack.journalHasEntries", "biohack.journalHold", "biohack.journalIsOlder", "biohack.journalRevision", "biohack.levelChoice", "biohack.mealTiming", "biohack.openReceipts", "biohack.overlay",
        "biohack.programHorizon", "biohack.programOverview", "biohack.programResponseRollup", "biohack.regimeShifts", "biohack.restoreHold", "biohack.siteRotation", "biohack.slotsFilledBy", "biohack.snapshot24h",
        "biohack.spo2Deviation", "biohack.stackRecipes", "biohack.stackShortfalls", "biohack.steadyState", "biohack.trialProtocolAdvice",
        "biohack.undoList", "biohack.unfinishedMealWrite", "biohack.vialBench", "biohack.vialDraft", "biohack.vialLots",
        "goose.checkinSummary", "goose.doseCommitPreview", "goose.doseDetailCore", "goose.foodDay", "goose.foodTargets", "goose.hardwareConsole", "goose.newCompoundAssumes", "goose.phaseLock",
        "goose.phaseLockNightCurves", "goose.rrWindow", "goose.spacetime36h", "goose.spacetimeMicro",
        "goose.substancesCore", "goose.todayCore", "goose.trends", "goose.vitalBands",
        "read.chargeProvenance", "read.chargeProvenanceRange", "read.sleepAbCompare", "read.sleepEpochs",
        "read.sleepNapCandidates", "read.sleepProvenance", "read.sleepProvenanceRange", "read.sleepRegularity",
        "read.weekBaselines",
        "storePort.activeDeviceId",
        "storePort.claspAnchor",
        "storePort.claspBeats",
        "storePort.deviceForPeripheralId",
        "storePort.earlierIds",
        "storePort.pairedDevice",
        "storePort.pairedDevices",
        "storePort.storageFootprint",
        "storePort.analysisFingerprint",
        "storePort.appleDaily",
        "storePort.appleDailyCount",
        "storePort.batteryReadings",
        "storePort.batterySamples",
        "storePort.countBattery",
        "storePort.countEcgWaveform",
        "storePort.countEvents",
        "storePort.countGravity",
        "storePort.countHr",
        "storePort.countHrInWindow",
        "storePort.countPpgHr",
        "storePort.countPpgWaveform",
        "storePort.countResp",
        "storePort.countRr",
        "storePort.countSkinTemp",
        "storePort.countSleepState",
        "storePort.countSpo2",
        "storePort.countSteps",
        "storePort.countV18Aux",
        "storePort.dailyMetricDays",
        "storePort.dailyMetricDeviceIds",
        "storePort.dailyMetricsRange",
        "storePort.dailyMetricsRangeFlow",
        "storePort.dayOwner",
        "storePort.dayStreamFingerprint",
        "storePort.days",
        "storePort.daysCount",
        "storePort.daysFlow",
        "storePort.device",
        "storePort.dismissedSleeps",
        "storePort.dismissedWorkouts",
        "storePort.distinctQuestions",
        "storePort.editedSleepSessions",
        "storePort.editedSleepSessionsFlow",
        "storePort.events",
        "storePort.eventsByKind",
        "storePort.firstRecordedRrTs",
        "storePort.firstScorableWhoop5RrTs",
        "storePort.firstStepTimestamp",
        "storePort.gravitySamples",
        "storePort.gravityWitnessInWindow",
        "storePort.hasFoodLogs",
        "storePort.hasHrInWindow",
        "storePort.hasStepActivityClasses",
        "storePort.hasWhoop4HistoricalRrSource",
        "storePort.hasWhoop5RrSource",
        "storePort.hrBuckets",
        "storePort.hrDifferingSeconds",
        "storePort.hrSamples",
        "storePort.hrTimed",
        "storePort.hrWindowStats",
        "storePort.journal",
        "storePort.labMarkerById",
        "storePort.labMarkersByCategory",
        "storePort.labMarkersByKey",
        "storePort.lastStepTimestamp",
        "storePort.latestBattery",
        "storePort.latestHr",
        "storePort.latestHrSampleTs",
        "storePort.latestMetricSeriesRow",
        "storePort.latestNumericForCell",
        "storePort.legacyHydrationInputs",
        "storePort.legacyJournalInputs",
        "storePort.legacyWhoop5RrWithheld",
        "storePort.markerKeysPresent",
        "storePort.maxHrTs",
        "storePort.maxHrTsInWindow",
        "storePort.metricKeys",
        "storePort.metricSeries",
        "storePort.metricSeriesCount",
        "storePort.metricSeriesFlow",
        "storePort.metricSeriesKeyCount",
        "storePort.motionNightEpochs",
        "storePort.ppgHrSamples",
        "storePort.ppgWaveformSamples",
        "storePort.pushDevices",
        "storePort.pushPage",
        "storePort.pushRecord",
        "storePort.pushWindow",
        "storePort.rawHrSamples",
        "storePort.rawRrIntervals",
        "storePort.rawSampleCountsByDevice",
        "storePort.recentDaysFlow",
        "storePort.recentLiveSessions",
        "storePort.respSamples",
        "storePort.rrIntervals",
        "storePort.rrTimed",
        "storePort.scoreInputSource",
        "storePort.sessionMotionJson",
        "storePort.sessionSleepStateJson",
        "storePort.skinTempSamples",
        "storePort.sleepSession",
        "storePort.sleepSessions",
        "storePort.sleepStateSamples",
        "storePort.spo2Samples",
        "storePort.stepSampleBefore",
        "storePort.stepSamples",
        "storePort.stepSamplesPage",
        "storePort.streamPresence",
        "storePort.sumWorkoutSteps",
        "storePort.v18AuxSamples",
        "storePort.whoop4RrIntervals",
        "storePort.whoop5RrIntervals",
        "storePort.workoutOccupied",
        "storePort.workouts",
        "storePort.workoutsCount",
        "storePort.workoutsPage",
        "storeFile.foodRows", "storeFile.snapshot", "storeFile.verify",
    )

    /** Refuses a `biohack.*` op outside [biohackCallPermit] or failing [CoreBiohackAdmission], before it reaches the core. */
    private fun admit(op: String) {
        if (!op.startsWith("biohack.")) return
        if (biohackCallPermit?.invoke() != true) {
            throw IllegalStateException("$op reached the core outside the dose journal's gate.")
        }
        val ticket = BiohackAdmission.currentTicket()
        if (ticket != null) {
            BiohackAdmission.validate(op, ticket)
        } else if (op !in BiohackAdmission.behindClosedBarrier && BiohackAdmission.startupBarrierOpen?.invoke() == false) {
            // A page that calls with a path and no ticket asks no door. A restore has the file now, for a read as for a write.
            throw IllegalStateException("$op refused: blocked while startup barrier is closed.")
        }
    }

    fun readDay(day: String): String? = SwiftCore.readDay(day)
    fun readNights(from: Long, to: Long): String? = SwiftCore.readNights(from, to)
    fun readNaps(from: Long, to: Long): String? = SwiftCore.readNaps(from, to)
    fun readSeries(metric: String, from: String, to: String): String? = SwiftCore.readSeries(metric, from, to)
    fun readHeartRate(from: Long, to: Long): String? = SwiftCore.readHeartRate(from, to)

    fun exportBackup(dest: String, scratch: String, version: String, build: String, settings: String?): String? =
        CoreStoreLatch.process.write({ "failed:storeReplaced" }) { SwiftCore.exportBackup(dest, scratch, version, build, settings) }

    /**
     * The core's restore, which deletes and replaces the live store under the core's open session: the store latch refuses
     * writes from before the call and stays set unless the core refused before touching the file ([CoreStoreLatch]).
     */
    fun importBackup(source: String, scratch: String, allowOversize: Boolean): String? =
        CoreStoreLatch.process.aroundCoreRestore { SwiftCore.importBackup(source, scratch, allowOversize) }

    fun seedDemo(): Int = CoreStoreLatch.process.write({ -1 }) {
        try {
            SwiftCore.seedDemo()
        } catch (_: UnsatisfiedLinkError) {
            -1
        }
    }

    fun readerScopeToken(): String = CoreShadow.readerScopeToken()
    fun readerScopeSnapshot(): CoreReaderSnapshot = CoreShadow.readerScopeSnapshot()
    fun <T> withReaderScope(block: (CoreReaderSnapshot) -> T): T = CoreShadow.withReaderScope(block)
    fun noteDataChanged() = CoreShadow.noteDataChanged()
    fun noteDoseJournalChanged() = CoreShadow.noteDoseJournalChanged()
    val storeRevision: StateFlow<Long>
        get() = CoreShadow.storeRevision

    fun openStore(storePath: String, deviceId: String, installResources: () -> Boolean): Boolean =
        CoreShadow.openStore(storePath, deviceId, installResources)

    fun openStoreOnce(
        deviceId: String,
        start: (String) -> Boolean,
        setFamily: (Boolean) -> Unit = SwiftCore::shadowFamily,
        resetTally: () -> Unit = SwiftCore::shadowResetTally,
    ): Boolean = CoreShadow.openStoreOnce(deviceId, start, setFamily, resetTally)

    fun followDevices(activeId: String?, readRegistry: () -> List<String>?) =
        CoreShadow.followDevices(activeId, readRegistry)

    fun applyDevicesUpdate(
        activeId: String?,
        registered: List<String>?,
        publishSource: (() -> Unit)? = null,
        invoker: ((String) -> String?)? = null,
    ): Boolean = CoreShadow.applyDevicesUpdate(activeId, registered, publishSource, invoker)

    fun buildTimeZonePayload(zoneId: ZoneId, now: Instant): JSONObject =
        CoreShadow.buildTimeZonePayload(zoneId, now)

    fun syncTimeZone(zoneId: ZoneId, now: Instant): Boolean =
        CoreShadow.syncTimeZone(zoneId, now)

    fun applyLanguagePath(l10nPath: String?) = CoreShadow.applyLanguagePath(l10nPath)

    fun flushAndAwaitQueuedEvents(): Boolean = CoreShadow.flushAndAwaitQueuedEvents()

    fun scoringWaits(): Boolean = CoreShadow.scoringWaits()

    fun takeScoringPutOff(): Boolean = CoreShadow.takeScoringPutOff()

    fun analyzeAndWait(
        owner: String,
        age: Int,
        sex: String,
        weightKg: Double,
        heightCm: Double,
        hrMaxOverride: Int,
        effortBanister: Boolean,
        sleepStagerV2: Boolean,
        motionAwareWake: Boolean,
        deepHrvWindow: Boolean,
        dayCycleMode: String,
        healthspan: Boolean,
        rhythmAge: Boolean,
        extras: String,
    ): Boolean = CoreShadow.analyzeAndWait(
        owner, age, sex, weightKg, heightCm, hrMaxOverride,
        effortBanister, sleepStagerV2, motionAwareWake, deepHrvWindow,
        dayCycleMode, healthspan, rhythmAge, extras,
    )

    fun committedAnalysis(owner: String, waitForPass: (String) -> Boolean): Boolean =
        CoreShadow.committedAnalysis(owner, waitForPass)

    fun flushPassLog(sink: ((String) -> Unit)? = CoreShadow.passLogSink): Int =
        CoreShadow.flushPassLog(sink = sink)

    fun rescoreAfterEdit(day: String, days: Int = 21): Boolean =
        CoreShadow.rescoreAfterEdit(day, days)

    fun restModeCall(op: String, args: JSONObject): String? {
        admit(op)
        if (readsOnly(op)) return CoreShadow.restModeCall(op, args)
        return CoreStoreLatch.process.write({ refusal(op) }) { CoreShadow.restModeCall(op, args) }
    }

    fun analysisWitness(): String? = CoreShadow.analysisWitness()
    fun today(): String? = CoreShadow.today()
    fun tally(): String? = CoreShadow.tally()
    fun awaitBanked(endData: ByteArray, timeoutMs: Long): Boolean = CoreShadow.awaitBanked(endData, timeoutMs)
    fun mayAck(confirms: Boolean, coreRunning: Boolean, banked: () -> Boolean): Boolean =
        CoreShadow.mayAck(confirms, coreRunning, banked)

    fun hashRegisteredSources(ids: List<String>): String = CoreShadow.hashRegisteredSources(ids)
    fun devicesArgs(activeId: String, registered: List<String>?): String = CoreShadow.devicesArgs(activeId, registered)

    fun resetScopeForTest(
        started: Boolean = false,
        storeGen: Long = 0L,
        activeId: String = "",
        registered: List<String> = emptyList(),
        invoker: (String) -> String? = { args -> SwiftCore.call("shadow.devices", args) },
    ) = CoreShadow.resetScopeForTest(started, storeGen, activeId, registered, invoker)
}

/**
 * "The core's store was replaced: restart required." The core keeps `noop-core.sqlite` open for its whole session and has no
 * way to close and reopen it, so once the file (or its `-wal` or `-shm`) is replaced or deleted, every later core write
 * reaches only the old, unlinked file and is lost when the process ends. From before the restore takes its rollback image
 * until the process ends (or until the core refuses the archive before touching its file), the app writes nothing to the
 * core and shows nothing but the restart surface ([state]).
 *
 * States: [State.Open]; [State.Restoring], from before the rollback image is taken while the core's own restore may replace
 * the file at any moment; [State.Replaced], which nothing leaves. A restore that never reached a swap goes back from
 * [State.Restoring] to [State.Open]: nothing was replaced. Every other outcome of the core's call, a crash in it included,
 * ends in [State.Replaced] (fail closed).
 *
 * Writes and the latch exclude each other. Every write route runs its call through [write], which checks the state and counts
 * the call in flight under one lock. Closing the latch (Open to anything else) sets the state under that lock, so no write
 * passes after it, then waits for every write already in flight, then for the core to bank what it had already accepted
 * ([awaitAcceptedWrites]: the collector's buffered rows and queued events). Only then does the restore take its image or
 * replace a file. A thread that closes the latch from inside a write of its own does not wait for itself.
 */
class CoreStoreLatch(private val awaitAcceptedWrites: () -> Unit = {}) {
    /** What the restart surface says happened. Null while it is not known (the restore did not finish). */
    enum class Outcome { RESTORED, ROLLED_BACK, REPAIRED }

    sealed interface State {
        data object Open : State
        data object Restoring : State
        data class Replaced(val outcome: Outcome?) : State
    }

    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val drained = lock.newCondition()
    private var inFlight = 0
    private val ownWrites = ThreadLocal.withInitial { 0 }

    private val _state = MutableStateFlow<State>(State.Open)
    val state: StateFlow<State> get() = _state

    /** Nothing may write to the core store now. */
    val refusesWrites: Boolean get() = _state.value != State.Open

    /** The store was (or may have been) replaced in this process: only a restart helps. */
    val replaced: Boolean get() = _state.value is State.Replaced

    /** How many writes are running now, for tests. */
    val writesInFlight: Int get() = lock.withLock { inFlight }

    /**
     * Runs one write into the core: [call] while the latch is open, counted in flight until it returns; [refused] otherwise,
     * and [call] is not run. A latch that closes meanwhile waits for [call] to finish.
     */
    fun <T> write(refused: () -> T, call: () -> T): T {
        lock.withLock {
            if (_state.value != State.Open) return refused()
            inFlight++
        }
        ownWrites.set(ownWrites.get() + 1)
        try {
            return call()
        } finally {
            ownWrites.set(ownWrites.get() - 1)
            lock.withLock {
                inFlight--
                drained.signalAll()
            }
        }
    }

    /** What a [beginRestore] did. */
    enum class Begin {
        /** This call closed the latch: only it may reopen it ([endRestore]). */
        CLOSED,

        /** The latch was already closed (another restore, or a replaced store): this call must leave it as it is. */
        ALREADY_CLOSED,

        /**
         * A write already in flight did not finish within the bound: this call set the latch it had closed back to `Open`,
         * so writes resume, and the restore must stop before it touches anything.
         */
        BUSY,
    }

    /**
     * Moves to [next]. When that closes an open latch it waits until no write is in flight, at most [boundNanos] (null: no
     * bound), then lets the core bank what it already accepted. On a timeout it sets the latch back to `Open` under the lock
     * and does not bank.
     */
    private fun close(boundNanos: Long?, next: (State) -> State): Begin {
        var outcome = Begin.ALREADY_CLOSED
        var waitedFor = 0
        val started = System.nanoTime()
        lock.withLock {
            val before = _state.value
            _state.value = next(before)
            if (before == State.Open && _state.value != State.Open) {
                outcome = Begin.CLOSED
                val own = ownWrites.get()
                waitedFor = inFlight - own
                val deadline = boundNanos?.let { System.nanoTime() + it }
                var interrupted = false
                while (inFlight > own) {
                    if (deadline == null) {
                        drained.awaitUninterruptibly()
                        continue
                    }
                    val left = deadline - System.nanoTime()
                    if (left <= 0L) {
                        _state.value = State.Open
                        outcome = Begin.BUSY
                        break
                    }
                    try {
                        drained.awaitNanos(left)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        if (outcome == Begin.ALREADY_CLOSED) return outcome
        val waitMs = (System.nanoTime() - started) / 1_000_000
        val bankStart = System.nanoTime()
        if (outcome == Begin.CLOSED) awaitAcceptedWrites()
        val bankMs = (System.nanoTime() - bankStart) / 1_000_000
        // The gate reads its latch checks from this line: no path, no user data.
        val word = if (outcome == Begin.BUSY) "timeout" else "closed"
        runCatching { android.util.Log.i(LOG_TAG, "$word state=${stateName(_state.value)} waited=$waitedFor waitMs=$waitMs bankMs=$bankMs") }
        return outcome
    }

    private fun stateName(state: State): String = when (state) {
        State.Open -> "Open"
        State.Restoring -> "Restoring"
        is State.Replaced -> "Replaced"
    }

    /**
     * The restore is about to take its rollback image: writes stop here, and the ones already running finish first, for at
     * most [waitForWritesNanos] (60 s). Only a [Begin.CLOSED] caller may reopen ([endRestore]); [Begin.BUSY] has already
     * reopened, and the restore stops before it touches anything. The core's banking after the wait has no bound: a caller
     * that gave up on it would leave the core's call running while the next restore starts.
     */
    fun beginRestore(waitForWritesNanos: Long = WRITES_BOUND_NANOS): Begin =
        close(waitForWritesNanos) { if (it == State.Open) State.Restoring else it }

    /**
     * The restore ended without the core reaching its swap: writes resume. Call it only from the call whose [beginRestore]
     * returned [Begin.CLOSED]. A replaced store stays replaced.
     */
    fun endRestore() {
        lock.withLock { if (_state.value == State.Restoring) _state.value = State.Open }
    }

    /**
     * Runs the core's restore call [restore], which may replace the live file, with the latch closed. After it, a line naming
     * a refusal the core makes before it touches the file ([isRefusalBeforeSwap]) reopens it; anything else (a swap, a
     * failure after it, no answer, a throw) leaves it replaced.
     */
    fun aroundCoreRestore(restore: () -> String?): String? {
        val begin = beginRestore()
        // A write that will not finish: the core's restore is not called, and nothing was touched.
        if (begin == Begin.BUSY) return "failed:busy"
        val closedHere = begin == Begin.CLOSED
        val line = try {
            restore()
        } catch (failure: Throwable) {
            replacing()
            throw failure
        }
        val untouched = line != null &&
            (line.startsWith("tooLarge:") || (line.startsWith("failed:") && isRefusalBeforeSwap(line.removePrefix("failed:"))))
        // Untouched: reopen only a latch this call closed; a restore that closed it before calling reopens it itself.
        if (!untouched) replacing() else if (closedHere) endRestore()
        return line
    }

    /** Called immediately before the app itself replaces or deletes the core's files: the latch is set and never cleared. */
    fun replacing() {
        // No bound: the caller is about to replace a file, so every write in flight must finish first, however long.
        close(null) { if (it is State.Replaced) it else State.Replaced(null) }
    }

    /**
     * Records what the surface should say. Only on a set latch (an untouched store needs no restart). A rollback or a repair
     * says so even after a swap; "restored" never hides either.
     */
    fun settle(outcome: Outcome) {
        lock.withLock {
            val current = _state.value
            if (current !is State.Replaced) return
            if (outcome == Outcome.RESTORED && current.outcome != null) return
            _state.value = State.Replaced(outcome)
        }
    }

    /** JVM tests only: a test that set the process latch puts it back, so the next test in the same JVM starts open. */
    fun resetForTest() {
        lock.withLock { _state.value = State.Open }
    }

    companion object {
        /**
         * The process's latch for `files/core/noop-core.sqlite`. Closing it lets the core bank what it already accepted
         * before the restore goes on (`CoreShadow.awaitAcceptedWrites`).
         */
        val process = CoreStoreLatch { CoreShadow.awaitAcceptedWrites() }

        /**
         * The core's restore failures that come before it removes or replaces its live store (`BackupArchive.restore`
         * returns these before the swap; `noSession` and `import` come before it starts). Any other failure may follow a swap.
         */
        private val REFUSED_BEFORE_SWAP = setOf(
            "archiveUnreadable", "noDatabaseEntry", "notSQLite", "foreignBackup", "damaged", "importFailed",
            "noSession", "import", "busy",
        )

        /** The log tag of the one line each close writes (`close`). */
        const val LOG_TAG = "CoreStoreLatch"

        /** How long closing the latch for a restore waits for writes already in flight before it gives up (60 s). */
        val WRITES_BOUND_NANOS: Long = java.util.concurrent.TimeUnit.SECONDS.toNanos(60)

        fun isRefusalBeforeSwap(reason: String): Boolean = reason.substringBefore(':') in REFUSED_BEFORE_SWAP
    }
}

/**
 * Host-JVM pure `pk.*` JNI loader for macOS/Linux unit tests (`./gradlew :app:testDemoDebugUnitTest`).
 *
 * Strictly inert on Android devices (`Dalvik` / `Android Runtime`), and keeps `SwiftCore.isLoaded` /
 * `CoreRuntime.available` untouched so fallback tests against unloaded `CoreGoose` / `CoreRead` still run cleanly.
 *
 * Because the JVM permits a native library path to be loaded by at most one [ClassLoader] per process while mixed
 * unit-test suites run plain JUnit tests alongside multiple Robolectric `SandboxClassLoader` configurations in one
 * Gradle worker, both `System.load` and `external fun call` execute through the single highest ancestor [ClassLoader]
 * that defines `com.noop.core.HostPurePkJni` (using non-delegating `*Direct` methods so recursion is impossible).
 * Intentionally references zero `android.*` types so uninstrumented parent loaders never touch `android.jar` stubs.
 */
internal object HostPurePkJni {
    private const val BINARY_NAME = "com.noop.core.HostPurePkJni"

    private enum class State { UNINITIALIZED, LOADED, UNAVAILABLE }

    private class ParentBridge(
        val ownerClass: Class<*>,
        val ensureLoadedMethod: java.lang.reflect.Method,
        val callMethod: java.lang.reflect.Method,
        val lastFailureMethod: java.lang.reflect.Method,
    )

    private sealed interface BridgeLookup {
        data object Self : BridgeLookup
        class Delegated(val bridge: ParentBridge) : BridgeLookup
        class Failed(val diagnostic: String) : BridgeLookup
    }

    @Volatile
    private var state: State = State.UNINITIALIZED

    @Volatile
    private var firstFailure: String? = null

    @Volatile
    private var cachedLookup: BridgeLookup? = null

    @JvmStatic
    external fun call(op: String, json: String): String?

    fun ensureLoaded(): Boolean {
        if (isAndroidRuntime()) return false
        return when (val lookup = lookupBridge()) {
            BridgeLookup.Self -> ensureLoadedDirect()
            is BridgeLookup.Delegated -> try {
                (lookup.bridge.ensureLoadedMethod.invoke(null) as? Boolean) == true
            } catch (t: Throwable) {
                recordFirstFailure(formatThrowable(t))
                false
            }
            is BridgeLookup.Failed -> false
        }
    }

    fun callOnHost(op: String, json: String): String? {
        if (isAndroidRuntime()) return null
        return when (val lookup = lookupBridge()) {
            BridgeLookup.Self -> callDirect(op, json)
            is BridgeLookup.Delegated -> try {
                lookup.bridge.callMethod.invoke(null, op, json) as? String
            } catch (t: Throwable) {
                recordFirstFailure(formatThrowable(t))
                null
            }
            is BridgeLookup.Failed -> null
        }
    }

    fun lastFailure(): String? {
        if (isAndroidRuntime()) return null
        return when (val lookup = lookupBridge()) {
            BridgeLookup.Self -> lastFailureDirect()
            is BridgeLookup.Delegated -> {
                val remote = try {
                    lookup.bridge.lastFailureMethod.invoke(null) as? String
                } catch (t: Throwable) {
                    formatThrowable(t)
                }
                remote ?: firstFailure
            }
            is BridgeLookup.Failed -> lookup.diagnostic
        }
    }

    fun definingOwnerClassForTest(): Class<*>? {
        if (isAndroidRuntime()) return null
        return when (val lookup = lookupBridge()) {
            BridgeLookup.Self -> HostPurePkJni::class.java
            is BridgeLookup.Delegated -> lookup.bridge.ownerClass
            is BridgeLookup.Failed -> null
        }
    }

    @JvmStatic
    fun ensureLoadedDirect(): Boolean {
        if (isAndroidRuntime()) return false
        val cur = state
        if (cur == State.LOADED) return true
        if (cur == State.UNAVAILABLE) return false
        synchronized(this) {
            if (state == State.LOADED) return true
            if (state == State.UNAVAILABLE) return false
            val loaded = tryLoadDirectOnHostJvm()
            state = if (loaded) State.LOADED else State.UNAVAILABLE
            return loaded
        }
    }

    @JvmStatic
    fun callDirect(op: String, json: String): String? = try {
        call(op, json)
    } catch (t: Throwable) {
        recordFirstFailure(formatThrowable(t))
        null
    }

    @JvmStatic
    fun lastFailureDirect(): String? = firstFailure

    private fun isAndroidRuntime(): Boolean {
        val vmName = System.getProperty("java.vm.name").orEmpty()
        val runtimeName = System.getProperty("java.runtime.name").orEmpty()
        return vmName.contains("Dalvik", ignoreCase = true) || runtimeName.contains("Android", ignoreCase = true)
    }

    private fun lookupBridge(): BridgeLookup {
        cachedLookup?.let { return it }
        synchronized(this) {
            cachedLookup?.let { return it }
            val resolved = resolveHighestParentBridge()
            cachedLookup = resolved
            if (resolved is BridgeLookup.Failed) {
                recordFirstFailure(resolved.diagnostic)
            }
            return resolved
        }
    }

    private fun resolveHighestParentBridge(): BridgeLookup {
        val selfClass = HostPurePkJni::class.java
        val currentLoader = selfClass.classLoader ?: return BridgeLookup.Self
        val visited = HashSet<ClassLoader>()
        visited.add(currentLoader)
        var highestClass: Class<*>? = null
        var cursor: ClassLoader? = currentLoader.parent
        while (cursor != null && visited.add(cursor)) {
            try {
                val candidate = Class.forName(BINARY_NAME, false, cursor)
                if (
                    candidate !== selfClass &&
                    candidate.name == BINARY_NAME &&
                    candidate.classLoader !== currentLoader
                ) {
                    highestClass = candidate
                }
            } catch (_: ClassNotFoundException) {
                // Expected above the test classpath loader (for example PlatformClassLoader).
            } catch (t: Throwable) {
                return BridgeLookup.Failed(formatThrowable(t))
            }
            cursor = cursor.parent
        }
        val target = highestClass ?: return BridgeLookup.Self
        return try {
            val ensureMethod = target.getDeclaredMethod("ensureLoadedDirect").apply { isAccessible = true }
            val callMethod = target.getDeclaredMethod(
                "callDirect",
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val failureMethod = target.getDeclaredMethod("lastFailureDirect").apply { isAccessible = true }
            BridgeLookup.Delegated(ParentBridge(target, ensureMethod, callMethod, failureMethod))
        } catch (t: Throwable) {
            BridgeLookup.Failed(formatThrowable(t))
        }
    }

    private fun tryLoadDirectOnHostJvm(): Boolean {
        val userDir = System.getProperty("user.dir") ?: "."
        val pkgDir = locateNoopCoreJniDir(userDir)
        if (pkgDir == null) {
            recordFirstFailure("java.lang.IllegalStateException: GooseCore Package.swift not found from user.dir=$userDir")
            return false
        }
        val osName = System.getProperty("os.name").orEmpty()
        val libName = if (osName.contains("Mac", ignoreCase = true) || osName.contains("Darwin", ignoreCase = true)) {
            "libNoopCore.dylib"
        } else {
            "libNoopCore.so"
        }
        val sourceMtime = maxOf(
            java.io.File(pkgDir, "NoopCoreJNI/Sources/NoopCore/CorePk.swift").lastModified(),
            java.io.File(pkgDir, "NoopCoreJNI/Sources/NoopCore/Bridge.swift").lastModified(),
        )
        var dylib = findBuiltLibrary(pkgDir, libName)
        if (dylib == null || dylib.lastModified() < sourceMtime) {
            if (!buildHostLibrary(pkgDir)) return false
            dylib = findBuiltLibrary(pkgDir, libName)
        }
        val target = dylib
        if (target == null) {
            recordFirstFailure("java.lang.IllegalStateException: $libName not found under ${java.io.File(pkgDir, ".build").path}")
            return false
        }
        return try {
            System.load(target.canonicalPath)
            true
        } catch (t: Throwable) {
            recordFirstFailure("${formatThrowable(t)} (path=${target.path})")
            false
        }
    }

    private fun locateNoopCoreJniDir(startPath: String): java.io.File? {
        var dir: java.io.File? = try {
            java.io.File(startPath).canonicalFile
        } catch (t: Throwable) {
            recordFirstFailure(formatThrowable(t))
            return null
        }
        while (dir != null) {
            for (rel in listOf("core")) {
                val candidate = java.io.File(dir, rel)
                if (java.io.File(candidate, "Package.swift").isFile && java.io.File(candidate, "NoopCoreJNI/Sources/NoopCore").isDirectory) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun findBuiltLibrary(pkgDir: java.io.File, libName: String): java.io.File? {
        val buildDir = java.io.File(pkgDir, ".build")
        if (!buildDir.isDirectory) return null
        val directCandidates = listOf(
            java.io.File(buildDir, "out/Products/Debug/$libName"),
            java.io.File(buildDir, "out/Products/Release/$libName"),
            java.io.File(buildDir, "debug/$libName"),
            java.io.File(buildDir, "arm64-apple-macosx/debug/$libName"),
            java.io.File(buildDir, "x86_64-apple-macosx/debug/$libName"),
            java.io.File(buildDir, "release/$libName"),
            java.io.File(buildDir, "arm64-apple-macosx/release/$libName"),
            java.io.File(buildDir, "x86_64-apple-macosx/release/$libName"),
        )
        val childCandidates = buildDir.listFiles()?.flatMap { sub ->
            if (sub.isDirectory) {
                listOf(java.io.File(sub, "debug/$libName"), java.io.File(sub, "release/$libName"))
            } else {
                emptyList()
            }
        }.orEmpty()
        return (directCandidates + childCandidates)
            .filter { it.isFile }
            .maxByOrNull { it.lastModified() }
    }

    private fun buildHostLibrary(pkgDir: java.io.File): Boolean = try {
        val proc = ProcessBuilder("swift", "build", "--package-path", pkgDir.canonicalPath, "--product", "NoopCore")
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val exitCode = proc.waitFor()
        if (exitCode == 0) {
            true
        } else {
            val summary = output.trim().lines().takeLast(3).joinToString(" | ").take(320)
            recordFirstFailure("java.lang.IllegalStateException: swift build NoopCore exited with $exitCode ($summary)")
            false
        }
    } catch (t: Throwable) {
        recordFirstFailure(formatThrowable(t))
        false
    }

    private fun recordFirstFailure(diagnostic: String) {
        if (firstFailure != null) return
        synchronized(this) {
            if (firstFailure == null) {
                firstFailure = diagnostic
            }
        }
    }

    private fun formatThrowable(t: Throwable): String {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        val msg = cause.message?.trim()?.takeIf { it.isNotEmpty() } ?: "<no message>"
        return "${cause.javaClass.name}: $msg"
    }
}
