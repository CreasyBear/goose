package com.noop.core

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.File
import java.util.concurrent.FutureTask

/** The Android looper that owns Swift's serial main queue for the process lifetime. */
internal class SwiftCoreActor : HandlerThread("SwiftCoreActor", Process.THREAD_PRIORITY_FOREGROUND)

/**
 * Fork (DX23876), Android plan D-5: the shared Swift core (`Packages/NoopCoreJNI`, built into libgoose_core.so by
 * android/swift-core/build-swift-core.sh). Every call goes to Swift through JNI; the JNI side only converts
 * arguments.
 *
 * Module-internal in `:ble-native` (`RC-H4 Wave 2`): Kotlin callers outside `:ble-native` cannot import or name
 * `SwiftCore` directly. All `external` methods remain `public` on the class so JVM descriptors and ARM64 JNI
 * export symbols are preserved without Kotlin `internal` name mangling.
 */
internal object SwiftCore {
    private const val TAG = "SwiftCore"

    /** True ONLY after `libgoose_core.so` has already loaded and installed its main actor; reading this NEVER loads the library. */
    @Volatile
    var isLoaded: Boolean = false
        private set

    /** Whether libgoose_core.so (and the Swift runtime it needs) loaded in this process. */
    val available: Boolean by lazy {
        val actor = SwiftCoreActor().apply { start() }
        val initialize = FutureTask {
            try {
                // Load libdispatch on the same thread that will drain its main queue.
                System.loadLibrary("goose_core")
                val installed = installMainActor()
                if (installed != 0) {
                    Log.e(TAG, "Could not install Swift main actor: $installed")
                    false
                } else {
                    scheduleMainActorProbe()
                    isLoaded = true
                    true
                }
            } catch (e: UnsatisfiedLinkError) {
                Log.i(TAG, "not in this build: ${e.message}")
                false
            }
        }
        Handler(actor.looper).post(initialize)
        initialize.get().also { if (!it) actor.quitSafely() }
    }

    /** When this build was installed. The core reads the archives of what it could not read once for each value. */
    @Volatile
    var installedAt: String = "unknown"
        private set

    /** The analysis recipe the core scores with (`AnalysisRecipe.currentVersion`). */
    external fun recipeVersion(): Int

    /** Opens, creating and migrating as needed, the store at [path]; the migrations applied, or negative. */
    external fun openStore(path: String): Long

    /**
     * Hooks Swift's main queue, and with it every `@MainActor` job in the core, into the calling thread's looper.
     * Must run on the SwiftCoreActor handler thread. Returns 0 on success.
     */
    external fun installMainActor(): Int

    /** Queues one job on Swift's main actor; [mainActorProbeRuns] counts the ones that ran. */
    external fun scheduleMainActorProbe()

    external fun mainActorProbeRuns(): Int

    // The shadow session (CoreShadow): frames in, nothing out to the strap.
    external fun shadowStart(path: String, deviceId: String): Int
    external fun shadowFamily(whoop5: Boolean)
    external fun shadowClock(device: Long, wall: Long)
    external fun shadowLiveFrame(frame: ByteArray, receivedAtSec: Long): Boolean
    external fun shadowOffloadBegin(continuedAfterRows: Boolean): Boolean
    external fun shadowOffloadFrame(frame: ByteArray)

    // The history calls (`ShadowSession.open` to `syncEnd`). Only the replay on a device uses `shadowStart` and
    // `shadowOffload…` above. JNI checks neither the number nor the order of the values.

    /** The shape of the calls below. Raise it together with `ShadowSession.strapCalls` when one changes or is new. */
    const val STRAP_CALLS = 3

    /** 0 when open. [archiveRoot] is the app's files folder, [calls] is [STRAP_CALLS]. */
    external fun strapOpen(path: String, deviceId: String, archiveRoot: String, appVersion: String, calls: Int): Int
    external fun strapSyncBegin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean

    /**
     * Supplies verified attempt-scoped `GET_DATA_RANGE` ring state (`readPointer`, `writePointer`,
     * `capacity`) to native `ShadowSession` / `Backfiller` for wrap-safe external-trim hold
     * clearance. Pass `readPointer < 0` to clear. Descriptor: `(JJJJ)Z`.
     */
    external fun strapSetExternalRange(
        sync: Long,
        readPointer: Long,
        writePointer: Long,
        capacity: Long,
    ): Boolean

    /**
     * Hands over any history frame. Returns what it was: 0 refused (the sync is over), 1 record, 2 broken, 3 START,
     * 4 END of [block], 5 COMPLETE. The last six values are what an END is judged by. [clockDevice] is below 0 when
     * the strap has not said its clock, [oldestUnix] and [newestUnix] when it has not said its range, and
     * [keptElsewhere] when nobody counted the frames that the core did not get.
     */
    external fun strapSyncFrame(
        sync: Long,
        block: Long,
        frame: ByteArray,
        clockDevice: Long,
        clockWall: Long,
        oldestUnix: Long,
        newestUnix: Long,
        nowUnix: Long,
        keptElsewhere: Long,
    ): Int

    /**
     * Hands over any history frame with BLE notification channel provenance ([StrapFrameOrigin]).
     * Matches [strapSyncFrame] parameter and return types verbatim, appending [originCode] last.
     */
    external fun strapSyncFrameWithOrigin(
        sync: Long,
        block: Long,
        frame: ByteArray,
        clockDevice: Long,
        clockWall: Long,
        oldestUnix: Long,
        newestUnix: Long,
        nowUnix: Long,
        keptElsewhere: Long,
        originCode: Int,
    ): Int

    /**
     * `HistoryBlockAnswer` as JSON. `verdict` is `{"tell":{"endData":hex}}`, the bytes to send back to the strap, or
     * `{"held":{"because":reason}}`. Without `tell` nothing may be sent.
     */
    external fun strapSyncAnswer(sync: Long, block: Long, timeoutMs: Long): String?

    /**
     * Records ordered host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND
     * BLE ACK submission (`SENT`) succeeded for `(sync, block, endData, digest)`.
     * Descriptor: `(JJ[BLjava/lang/String;ZJ)Z`.
     */
    external fun strapRecordHostAckSubmitted(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        rawDurable: Boolean,
        timeoutMs: Long,
    ): Boolean

    /**
     * Synchronously propagates an inbound Kotlin/ATT/handoff loss event on active sync [sync] in
     * strict arrival order BEFORE any subsequent `strapSyncFrameWithOrigin` / `strapSyncAnswer`.
     * Descriptor: `(JJJ)Z`.
     */
    external fun strapSyncNoteLoss(
        sync: Long,
        block: Long,
        timeoutMs: Long,
    ): Boolean

    /**
     * Phase 2 of two-phase covered-candidate hold clearance: confirms provisional host raw-archive
     * durability and returns the committed `HistoryBlockAnswer` JSON (or null on timeout/error).
     * Descriptor: `(JJ[BLjava/lang/String;IJLjava/lang/String;J)Ljava/lang/String;`.
     */
    external fun strapConfirmCandidateRawDurable(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long,
    ): String?

    /** `HistorySyncAnswer` as JSON, or null when it did not come in time. */
    external fun strapSyncEnd(sync: Long, timeoutMs: Long): String?

    /**
     * Returns `true` iff the store currently holds a persisted `strap_asked_*` sync hold for
     * [deviceId]. Descriptor: `(Ljava/lang/String;)Z`.
     */
    external fun strapHasPersistedHold(deviceId: String): Boolean

    /**
     * Explicitly clears a persisted `strap_asked_*` sync hold (and any covered-candidate marker)
     * for [deviceId] after user confirmation. Refuses fail-closed (`false`) while any sync is
     * active or when no hold exists. Descriptor: `(Ljava/lang/String;)Z`.
     */
    external fun strapClearPersistedHold(deviceId: String): Boolean

    /** True while scoring waits, because the strap hands over its history (`OffloadWatch`). */
    external fun strapScoringWaits(): Boolean
    external fun shadowFlush()
    external fun shadowResetTally()
    external fun shadowTally(): String?
    external fun shadowAnalyzeAndWait(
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
        dayCycleMode: String?,
        healthspan: Boolean,
        rhythmAge: Boolean,
        extras: String?,
    ): Boolean

    /**
     * Waits for the events already queued, including stored analysis; call off the main thread. [closing] is for a store
     * that is about to be replaced. Anybody else does not wait for a pass that the strap's history holds back.
     */
    external fun shadowAwaitQueuedEvents(closing: Boolean): Boolean
    external fun shadowToday(): String?

    /** `CoreCall`: one shared-code operation by name with JSON arguments, a JSON answer (Android parity plan 1.2). */
    external fun call(op: String, args: String): String?

    /** Waits up to [timeoutMs] for the core to have banked the history chunk ending in [endData]. */
    external fun shadowAwaitBanked(endData: ByteArray, timeoutMs: Long): Boolean

    // Reads for the screens (CoreRead): JSON, or null; they block until the store answers.
    external fun readDay(day: String): String?
    external fun readNights(from: Long, to: Long): String?
    external fun readNaps(from: Long, to: Long): String?
    external fun readSeries(metric: String, from: String, to: String): String?
    external fun readHeartRate(from: Long, to: Long): String?

    // Backups (CoreBackup): one result line, "done", "imported", "tooLarge:<entry>" or "failed:<why>".
    // `settings` is the app's whitelisted `settings.json` (`BackupSettingsBridge.snapshotJson`), or null.
    external fun exportBackup(dest: String, scratch: String, version: String, build: String, settings: String?): String?
    external fun importBackup(source: String, scratch: String, allowOversize: Boolean): String?

    /** Demo builds only: writes the demo history into an empty store; the days written. */
    external fun seedDemo(): Int

    /** Whether the last probe ran on the process main thread. */
    external fun mainActorProbeOnMainThread(): Boolean

    /** Initializes the dedicated Swift actor and starts the store probe. */
    fun start(context: Context) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "SwiftCore.start must run on the main thread" }
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }
            .onSuccess { installedAt = it.toString() }
        if (!available) return
        Handler(Looper.getMainLooper()).postDelayed({
            Log.i(TAG, "probe jobs run=${mainActorProbeRuns()}, on process main thread=${mainActorProbeOnMainThread()}")
        }, 1_000)
        Thread({
            val store = File(context.filesDir, "core/noop-core.sqlite").apply { parentFile?.mkdirs() }
            Log.i(TAG, "recipe AI-${recipeVersion()}, store migrations ${openStore(store.path)}")
        }, "swift-core-probe").start()
    }
}
