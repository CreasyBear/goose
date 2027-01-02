package com.noop.core

import android.os.Looper
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * Module-internal shadow session owner in `:ble-native` (`RC-H4 Wave 2`).
 *
 * Owns writer selection, reader generation/scope synchronization, and ordered shadow transport
 * without importing Android app preferences, `NoopApplication`, `ProfileStore`, or UI state.
 * App adapters access non-strap operations through [CoreRuntime] and scoped BLE operations
 * through [StrapNativeSession].
 */
internal object CoreShadow {
    private const val TAG = "CoreShadow"

    private var scopeGeneration = 0L

    internal fun readerScopeSnapshot(): CoreReaderSnapshot = withReaderScope { it }

    internal fun <T> withReaderScope(block: (CoreReaderSnapshot) -> T): T = synchronized(scopeLock) {
        block(CoreReaderSnapshot(currentReaderScope, scopeGeneration, revision.value))
    }

    @Volatile private var started = false
    private var linkFamily: Boolean? = null
    private val scopeLock = Any()
    private val startupLock = Any()
    private var pendingResetTally = false
    private var registryRequest = 0L
    private var activeRequest = 0L

    @Volatile internal var activeSelection = StrapActiveSelection(null)
        private set

    private var storeGeneration = 0L

    private var frameWriter = StrapFrameWriter("")
    private var pendingSampleIds: (() -> Unit)? = null

    internal fun <T> withFrameWriter(block: (StrapFrameWriter?) -> T): T = synchronized(scopeLock) {
        block(frameWriter.takeIf { started })
    }

    private var scopeRegisteredWhoopIds: List<String> = emptyList()
    @Volatile private var currentReaderScope = CoreReaderScope(0L, "", hashRegisteredSources(emptyList()))
    val readerScope: CoreReaderScope get() = currentReaderScope
    fun readerScopeToken(): String = currentReaderScope.cacheToken()

    @Volatile internal var shadowDevicesInvoker: (String) -> String? = { args ->
        SwiftCore.call("shadow.devices", args)
    }

    private val revision = MutableStateFlow(0L)
    val dataRevision = revision.asStateFlow()
    private val storeRevisionFlow = MutableStateFlow(0L)
    /** F3: moves with [dataRevision] except on a dose-journal write, which changes nothing the core stores. */
    val storeRevision = storeRevisionFlow.asStateFlow()
    fun noteDataChanged() {
        revision.update { it + 1 }
        storeRevisionFlow.update { it + 1 }
    }
    fun noteDoseJournalChanged() { revision.update { it + 1 } }

    internal fun hashRegisteredSources(ids: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val payload = ids.joinToString("\u0000").toByteArray(Charsets.UTF_8)
        return digest.digest(payload).take(16).joinToString("") { "%02x".format(it) }
    }

    @Volatile internal var passLogSink: ((String) -> Unit)? = null

    internal fun resetScopeForTest(
        started: Boolean = false,
        storeGen: Long = 0L,
        activeId: String = "",
        registered: List<String> = emptyList(),
        invoker: (String) -> String? = { args -> SwiftCore.call("shadow.devices", args) },
    ) {
        synchronized(scopeLock) {
            scopeGeneration++
            activeSelection = StrapActiveSelection(null)
            registryRequest++
            activeRequest++
            this.started = started
            this.storeGeneration = storeGen
            pendingSampleIds = null
            pendingResetTally = false
            linkFamily = null
            nativeSeed = null
            passLogSink = null
            frameWriter = StrapFrameWriter(activeId)
            this.scopeRegisteredWhoopIds = registered.toList()
            this.currentReaderScope = CoreReaderScope(
                storeGeneration = storeGen,
                activeDeviceId = activeId,
                registeredSourcesHash = hashRegisteredSources(registered),
            )
            this.shadowDevicesInvoker = invoker
        }
    }

    private var nativeSeed: Pair<StrapActiveSelection, String>? = null

    /**
     * The store latch ([CoreStoreLatch]): after the core's store was replaced nothing may write to it, so every route below
     * that hands the core something to store returns its refusal instead (false, nothing, or a frame not offered).
     */
    private val refused: Boolean get() = CoreStoreLatch.process.refusesWrites

    /** One write into the core: run only while the store latch is open, and counted until it returns ([CoreStoreLatch.write]). */
    private fun <T> written(refusal: T, call: () -> T): T = CoreStoreLatch.process.write({ refusal }, call)

    /**
     * The store latch is closing: lets the core bank what it already accepted (the collector's buffered rows and every
     * queued event) before the restore takes its image or replaces a file. Never on the main thread; nothing without a session.
     */
    internal fun awaitAcceptedWrites() {
        if (!started || !SwiftCore.available || Looper.myLooper() == Looper.getMainLooper()) return
        SwiftCore.shadowFlush()
        SwiftCore.shadowAwaitQueuedEvents(closing = true)
    }

    internal fun openStore(
        storePath: String,
        deviceId: String,
        installResources: () -> Boolean,
    ): Boolean {
        if (!SwiftCore.available || refused) return false
        return openStoreOnce(deviceId, start = { seedId ->
            if (!installResources()) false else {
                // The store stands in `core/` under the app's files folder, and the archives of what the strap sent
                // stand beside that folder.
                val files = checkNotNull(File(storePath).absoluteFile.parentFile?.parentFile) { "no files folder" }
                val status = written(-2) {
                    SwiftCore.strapOpen(storePath, seedId, files.path, SwiftCore.installedAt, SwiftCore.STRAP_CALLS)
                }
                Log.i(TAG, "strap session open=$status")
                status == 0
            }
        })
    }

    internal fun openStoreOnce(
        deviceId: String,
        start: (String) -> Boolean,
        setFamily: (Boolean) -> Unit = SwiftCore::shadowFamily,
        resetTally: () -> Unit = SwiftCore::shadowResetTally,
    ): Boolean {
        if (started) return true
        if (refused) return false
        check(Looper.myLooper() != Looper.getMainLooper())
        synchronized(startupLock) {
            if (started) return true
            val (initialSelection, seedId, initialFamily) = synchronized(scopeLock) {
                Triple(activeSelection, activeSelection.id ?: deviceId, linkFamily)
            }
            val native = nativeSeed ?: (initialSelection to seedId).also {
                if (!start(seedId)) return false
                nativeSeed = it
            }
            var appliedSelection = native.first
            var appliedFamily = initialFamily
            appliedFamily?.let(setFamily)
            val emptyHash = hashRegisteredSources(emptyList())
            while (true) {
                val (selection, family, reset) = synchronized(scopeLock) {
                    if (activeSelection === appliedSelection && linkFamily == appliedFamily && !pendingResetTally) {
                        scopeGeneration++
                        storeGeneration++
                        frameWriter = StrapFrameWriter(appliedSelection.id ?: native.second)
                        scopeRegisteredWhoopIds = emptyList()
                        currentReaderScope = CoreReaderScope(storeGeneration, frameWriter.id, emptyHash)
                        started = true
                        noteDataChanged()
                        return true
                    }
                    Triple(activeSelection, linkFamily, pendingResetTally.also { pendingResetTally = false })
                }
                if (selection !== appliedSelection) {
                    // A store write like every `shadow.devices` (the core flushes its collector): counted, refused once the
                    // store latch closed, and a refusal fails the open as a core error does.
                    val result = written(null) { shadowDevicesInvoker(devicesArgs(selection.id ?: seedId, null)) }
                    if (result == null || !JSONObject(result).optBoolean("ok")) {
                        if (reset) synchronized(scopeLock) { pendingResetTally = true }
                        return false
                    }
                    appliedSelection = selection
                    nativeSeed = selection to (selection.id ?: seedId)
                }
                if (family != appliedFamily) {
                    family?.let(setFamily)
                    appliedFamily = family
                }
                if (reset) resetTally()
            }
        }
    }

    internal fun applyDevicesUpdate(
        activeId: String?,
        registered: List<String>?,
        publishSource: (() -> Unit)? = null,
        invoker: ((String) -> String?)? = null,
    ): Boolean = synchronized(scopeLock) {
        // `shadow.devices` retires the core's frame writer, and its run loop then flushes the collector's buffered rows
        // into the store: a store write, refused while the store latch is set.
        if (refused) return@synchronized false
        val normalizedActive = activeId?.trim().orEmpty()
        val normalizedRegistered = registered?.distinct()
        val call = invoker ?: shadowDevicesInvoker
        val raw = written(null) { call(devicesArgs(normalizedActive, normalizedRegistered)) } ?: return@synchronized false
        val ok = runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)
        if (!ok) return@synchronized false
        if (normalizedActive.isNotEmpty()) {
            if (frameWriter.id != normalizedActive) frameWriter = StrapFrameWriter(normalizedActive)
            if (activeSelection.id == normalizedActive) {
                pendingSampleIds?.invoke()
                pendingSampleIds = null
            }
        }
        publishSource?.invoke()
        if (normalizedRegistered != null) {
            scopeRegisteredWhoopIds = normalizedRegistered
        }
        val nextScope = CoreReaderScope(
            storeGeneration = storeGeneration,
            activeDeviceId = frameWriter.id,
            registeredSourcesHash = hashRegisteredSources(scopeRegisteredWhoopIds),
        )
        if (nextScope != currentReaderScope) scopeGeneration++
        currentReaderScope = nextScope
        noteDataChanged()
        true
    }

    internal fun followDevices(activeId: String?, readRegistry: () -> List<String>?) {
        val (registryTicket, activeTicket) = synchronized(scopeLock) {
            val bootstrapTicket = if (activeId != null && activeSelection.id == null) ++activeRequest else null
            ++registryRequest to bootstrapTicket
        }
        val registered = readRegistry()
        synchronized(scopeLock) {
            val active = activeSelection.id?.takeIf { it != frameWriter.id || pendingSampleIds != null }
                ?: activeId.takeIf { activeTicket == activeRequest }
            val ids = registered.takeIf { registryTicket == registryRequest }
            if (active != null || ids != null) applyDevicesUpdate(active, ids)
        }
    }

    internal fun followActive(activeId: String, publishSampleIds: () -> Unit = {}) {
        synchronized(scopeLock) {
            activeRequest++
            activeSelection = StrapActiveSelection(activeId)
            if (started) {
                pendingSampleIds = publishSampleIds
                applyDevicesUpdate(activeId, null)
            } else {
                publishSampleIds()
            }
        }
    }

    internal fun attributeSource(
        id: String,
        selection: StrapActiveSelection,
        updateBle: () -> Unit,
    ): Boolean = synchronized(scopeLock) {
        if (activeSelection !== selection || (selection.id != null && selection.id != id)) return@synchronized false
        activeRequest++
        if (started && (frameWriter.id != id || pendingSampleIds != null)) {
            return@synchronized applyDevicesUpdate(id, null, publishSource = updateBle)
        }
        updateBle()
        true
    }

    internal fun devicesArgs(activeId: String, registered: List<String>?): String =
        JSONObject().put("active", activeId)
            .apply { if (registered != null) put("registered", JSONArray(registered)) }.toString()

    internal fun buildTimeZonePayload(zoneId: ZoneId, now: Instant): JSONObject {
        val rules = zoneId.rules
        val offsetSec = rules.getOffset(now).totalSeconds
        val windowStart = now.minusSeconds(10L * 366L * 86_400L)
        val windowEnd = now.plusSeconds(366L * 86_400L)
        val transitions = JSONArray()
        transitions.put(
            JSONArray()
                .put(windowStart.epochSecond)
                .put(rules.getOffset(windowStart).totalSeconds),
        )
        var cursor = windowStart
        var guard = 0
        while (guard++ < 128) {
            val next = rules.nextTransition(cursor) ?: break
            val instant = next.instant
            if (instant.isAfter(windowEnd)) break
            transitions.put(
                JSONArray()
                    .put(instant.epochSecond)
                    .put(next.offsetAfter.totalSeconds),
            )
            cursor = instant
        }
        return JSONObject()
            .put("tzId", zoneId.id)
            .put("tzOffsetSec", offsetSec)
            .put("transitions", transitions)
    }

    internal fun syncTimeZone(zoneId: ZoneId, now: Instant): Boolean {
        if (!SwiftCore.available || refused) return false
        val payload = buildTimeZonePayload(zoneId, now)
        val raw = written(null) { SwiftCore.call("core.setTimeZone", payload.toString()) } ?: return false
        val ok = runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)
        if (ok) noteDataChanged()
        return ok
    }

    internal fun applyLanguagePath(l10nPath: String?) {
        if (!SwiftCore.available) return
        val args = JSONObject()
        l10nPath?.let { args.put("l10n", it) }
        SwiftCore.call("core.setLanguage", args.toString())
        noteDataChanged()
    }

    internal fun family(whoop5: Boolean) = synchronized(scopeLock) {
        linkFamily = whoop5
        if (started) SwiftCore.shadowFamily(whoop5)
    }

    internal fun clock(device: Long, wall: Long) {
        if (started) SwiftCore.shadowClock(device, wall)
    }

    internal fun captureReceiptOwner(readOwner: () -> String): StrapReceiptOwner =
        withFrameWriter { writer -> StrapReceiptOwner(readOwner(), writer) }

    internal fun offerLive(
        frame: ByteArray,
        receivedAtSec: Long,
        eligible: Boolean,
        receipt: StrapReceiptOwner,
        send: (ByteArray, Long) -> Boolean = { bytes, at -> SwiftCore.shadowLiveFrame(bytes, at) },
    ): StrapLiveFrameOwner = withFrameWriter { writer ->
        val canOffer = eligible && writer != null && writer === receipt.writer && writer.id == receipt.id && !refused
        StrapLiveFrameOwner(receipt.id, canOffer && written(false) { send(frame, receivedAtSec) })
    }

    internal fun liveFrame(frame: ByteArray, receivedAtSec: Long): Boolean =
        withFrameWriter { it != null && written(false) { SwiftCore.shadowLiveFrame(frame, receivedAtSec) } }

    internal fun offloadBegin(continuedAfterRows: Boolean): Boolean =
        withFrameWriter { it != null && written(false) { SwiftCore.shadowOffloadBegin(continuedAfterRows) } }

    internal fun offloadFrame(frame: ByteArray) =
        withFrameWriter { if (it != null) written(Unit) { SwiftCore.shadowOffloadFrame(frame) } }

    /** Refused while the store latch is set: the core gets no sync, and nothing of it is told. */
    internal fun syncBegin(sync: Long, whoop5: Boolean, continued: Boolean, offWrist: Boolean): Boolean =
        written(false) { SwiftCore.strapSyncBegin(sync, whoop5, continued, offWrist) }

    @Volatile private var setExternalRangeUnavailableLogged = false

    /**
     * Passes verified attempt-scoped `GET_DATA_RANGE` ring state into native `ShadowSession` /
     * `Backfiller`. Fails closed (`false`) if the packaged `.so` predates `strapSetExternalRange`.
     */
    internal fun setExternalRange(
        sync: Long,
        readPointer: Long,
        writePointer: Long,
        capacity: Long,
    ): Boolean = written(false) {
        try {
            SwiftCore.strapSetExternalRange(sync, readPointer, writePointer, capacity)
        } catch (_: UnsatisfiedLinkError) {
            if (!setExternalRangeUnavailableLogged) {
                setExternalRangeUnavailableLogged = true
                Log.w(TAG, "strapSetExternalRange unavailable; external range trim clearance disabled")
            }
            false
        }
    }

    @Volatile private var originSyncFrameUnavailableLogged = false

    internal fun syncFrame(
        sync: Long,
        block: Long,
        frame: ByteArray,
        basis: StrapHistoryBasis,
        originCode: Int = StrapFrameOrigin.UNKNOWN,
    ): StrapFrameKind =
        written(StrapFrameKind.REFUSED) {
            val clockDevice = basis.clockDevice ?: -1L
            val clockWall = basis.clockWall ?: -1L
            val oldestUnix = basis.oldestUnix ?: -1L
            val newestUnix = basis.newestUnix ?: -1L
            val keptElsewhere = basis.keptElsewhere?.toLong() ?: -1L
            val wire = try {
                SwiftCore.strapSyncFrameWithOrigin(
                    sync, block, frame,
                    clockDevice = clockDevice,
                    clockWall = clockWall,
                    oldestUnix = oldestUnix,
                    newestUnix = newestUnix,
                    nowUnix = basis.nowUnix,
                    keptElsewhere = keptElsewhere,
                    originCode = originCode,
                )
            } catch (_: UnsatisfiedLinkError) {
                if (!originSyncFrameUnavailableLogged) {
                    originSyncFrameUnavailableLogged = true
                    Log.w(TAG, "strapSyncFrameWithOrigin unavailable; falling back fail-closed to strapSyncFrame (origin=UNKNOWN)")
                }
                SwiftCore.strapSyncFrame(
                    sync, block, frame,
                    clockDevice = clockDevice,
                    clockWall = clockWall,
                    oldestUnix = oldestUnix,
                    newestUnix = newestUnix,
                    nowUnix = basis.nowUnix,
                    keptElsewhere = keptElsewhere,
                )
            }
            StrapFrameKind.of(wire)
        }

    /** Held while refused: a block that was given before the latch was set is not told after it. */
    internal fun syncAnswer(sync: Long, block: Long, timeoutMs: Long): StrapBlockAnswer {
        check(Looper.myLooper() != Looper.getMainLooper())
        val answer = if (refused) null else StrapBlockAnswer.parse(SwiftCore.strapSyncAnswer(sync, block, timeoutMs))
        return answer?.takeUnless { refused } ?: StrapBlockAnswer.held(StrapBlockAnswer.STORE_LATCHED)
    }

    @Volatile private var recordHostAckSubmittedUnavailableLogged = false

    private fun isOnMainLooper(): Boolean = runCatching {
        val current = Looper.myLooper()
        current != null && current == Looper.getMainLooper()
    }.getOrDefault(false)

    /**
     * Reports ordered host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND
     * BLE ACK submission (`SENT`) succeeded for `(sync, block, endData, digest)`.
     * Fails closed (`false`) if refused, on main thread, invalid arguments, or if the packaged `.so`
     * predates `strapRecordHostAckSubmitted`.
     */
    internal fun recordHostAckSubmitted(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        rawDurable: Boolean,
        timeoutMs: Long = 5_000L,
        invoker: (Long, Long, ByteArray, String, Boolean, Long) -> Boolean = SwiftCore::strapRecordHostAckSubmitted,
    ): Boolean {
        if (refused) return false
        if (sync <= 0L || block <= 0L || endData.size != 8 || digest.length != 64 || !rawDurable) return false
        if (!digest.all { it in '0'..'9' || it in 'a'..'f' }) return false
        if (isOnMainLooper()) return false
        return written(false) {
            try {
                invoker(sync, block, endData, digest, rawDurable, timeoutMs)
            } catch (_: UnsatisfiedLinkError) {
                if (!recordHostAckSubmittedUnavailableLogged) {
                    recordHostAckSubmittedUnavailableLogged = true
                    runCatching { Log.w(TAG, "strapRecordHostAckSubmitted unavailable; covered-candidate submission proof disabled") }
                }
                false
            }
        }
    }

    @Volatile private var syncNoteLossUnavailableLogged = false

    /**
     * Synchronously propagates a Kotlin-detected stream/handoff/ATT loss event into native
     * `ShadowSession` / `Backfiller` in arrival order BEFORE any subsequent frame or END.
     * Fails closed (`false`) if refused, on main looper, invalid arguments, or if the packaged
     * `.so` predates `strapSyncNoteLoss`.
     */
    internal fun syncNoteLoss(
        sync: Long,
        block: Long,
        timeoutMs: Long = 5_000L,
        invoker: (Long, Long, Long) -> Boolean = SwiftCore::strapSyncNoteLoss,
    ): Boolean {
        if (refused) return false
        if (sync <= 0L || block < 0L || isOnMainLooper()) return false
        return written(false) {
            try {
                invoker(sync, block, timeoutMs)
            } catch (_: UnsatisfiedLinkError) {
                if (!syncNoteLossUnavailableLogged) {
                    syncNoteLossUnavailableLogged = true
                    runCatching { Log.w(TAG, "strapSyncNoteLoss unavailable; synchronous native loss propagation disabled") }
                }
                false
            }
        }
    }

    @Volatile private var confirmCandidateRawDurableUnavailableLogged = false

    /**
     * Phase 2 of two-phase covered-candidate hold clearance: reports verified host raw-archive
     * durability and receives the committed `StrapBlockAnswer`.
     * Fails closed with a held answer if refused, on invalid arguments, or if the packaged `.so`
     * predates `strapConfirmCandidateRawDurable`.
     */
    internal fun confirmCandidateRawDurable(
        sync: Long,
        block: Long,
        endData: ByteArray,
        digest: String,
        frameCount: Int,
        byteSize: Long,
        rawSha256: String,
        timeoutMs: Long = 10_000L,
        invoker: (Long, Long, ByteArray, String, Int, Long, String, Long) -> String? = SwiftCore::strapConfirmCandidateRawDurable,
    ): StrapBlockAnswer {
        check(!isOnMainLooper())
        if (refused) return StrapBlockAnswer.held(StrapBlockAnswer.STORE_LATCHED)
        if (sync <= 0L || block <= 0L || endData.size != 8 || digest.length != 64 || frameCount < 0 || byteSize < 0L) {
            return StrapBlockAnswer.held("rawNotStored")
        }
        val answer = written<StrapBlockAnswer?>(null) {
            try {
                StrapBlockAnswer.parse(
                    invoker(sync, block, endData, digest, frameCount, byteSize, rawSha256, timeoutMs),
                )
            } catch (_: UnsatisfiedLinkError) {
                if (!confirmCandidateRawDurableUnavailableLogged) {
                    confirmCandidateRawDurableUnavailableLogged = true
                    runCatching { Log.w(TAG, "strapConfirmCandidateRawDurable unavailable; two-phase candidate clearance disabled") }
                }
                StrapBlockAnswer.held("rawNotStored")
            }
        }
        return answer?.takeUnless { refused } ?: StrapBlockAnswer.held(StrapBlockAnswer.STORE_LATCHED)
    }

    /** With no time to wait the call only ends the sync, so any thread may make it. */
    internal fun syncEnd(sync: Long) {
        SwiftCore.strapSyncEnd(sync, 0L)
    }

    internal fun syncEnd(sync: Long, timeoutMs: Long): StrapSyncAnswer {
        check(Looper.myLooper() != Looper.getMainLooper())
        return StrapSyncAnswer.parse(SwiftCore.strapSyncEnd(sync, timeoutMs))
    }

    @Volatile private var persistedHoldUnavailableLogged = false

    /**
     * Returns `true` iff the native store currently holds a persisted `strap_asked_*` sync hold
     * for [deviceId]. Fails closed (`false`) on blank [deviceId], latched store, main looper,
     * or if the packaged `.so` predates `strapHasPersistedHold`.
     */
    internal fun hasPersistedHold(
        deviceId: String,
        invoker: (String) -> Boolean = SwiftCore::strapHasPersistedHold,
    ): Boolean {
        if (refused || deviceId.isBlank() || isOnMainLooper()) return false
        return try {
            invoker(deviceId)
        } catch (_: UnsatisfiedLinkError) {
            if (!persistedHoldUnavailableLogged) {
                persistedHoldUnavailableLogged = true
                runCatching { Log.w(TAG, "strapHasPersistedHold unavailable; persisted hold check disabled") }
            }
            false
        }
    }

    @Volatile private var clearPersistedHoldUnavailableLogged = false

    /**
     * Explicitly clears a persisted `strap_asked_*` sync hold for [deviceId] after user
     * confirmation. Fails closed (`false`) on blank [deviceId], latched store, main looper,
     * active sync, or if the packaged `.so` predates `strapClearPersistedHold`.
     */
    internal fun clearPersistedHold(
        deviceId: String,
        invoker: (String) -> Boolean = SwiftCore::strapClearPersistedHold,
    ): Boolean {
        if (refused || deviceId.isBlank() || isOnMainLooper()) return false
        return written(false) {
            try {
                invoker(deviceId)
            } catch (_: UnsatisfiedLinkError) {
                if (!clearPersistedHoldUnavailableLogged) {
                    clearPersistedHoldUnavailableLogged = true
                    runCatching { Log.w(TAG, "strapClearPersistedHold unavailable; manual hold clear disabled") }
                }
                false
            }
        }
    }

    internal fun flush() {
        if (started) written(Unit) { SwiftCore.shadowFlush() }
    }

    internal fun resetTally() = synchronized(scopeLock) {
        if (started) SwiftCore.shadowResetTally() else pendingResetTally = true
    }

    internal fun flushAndAwaitQueuedEvents(): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!started) return false
        return written(false) {
            SwiftCore.shadowFlush()
            SwiftCore.shadowAwaitQueuedEvents(closing = false)
        }
    }

    /** True while scoring waits for the strap's history. The core decides it, and nothing here does a second time. */
    internal fun scoringWaits(): Boolean = started && SwiftCore.available && SwiftCore.strapScoringWaits()

    private val scoringPutOff = AtomicBoolean(false)

    /** Whether a score that somebody asked for has to wait for the strap. Remembered for [takeScoringPutOff]. */
    private fun putOff(): Boolean = scoringWaits().also { if (it) scoringPutOff.set(true) }

    /**
     * True once after a score had to wait for the strap. Whoever ends the sync then asks for a pass: it joins the one that
     * the core has kept, and the pages hear of the result.
     */
    internal fun takeScoringPutOff(): Boolean = scoringPutOff.getAndSet(false)

    internal fun analyzeAndWait(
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
    ): Boolean = committedAnalysis(owner) { device ->
        SwiftCore.shadowAnalyzeAndWait(
            device, age, sex, weightKg, heightCm, hrMaxOverride,
            effortBanister, sleepStagerV2, motionAwareWake, deepHrvWindow,
            dayCycleMode, healthspan, rhythmAge, extras,
        )
    }

    internal fun committedAnalysis(owner: String, waitForPass: (String) -> Boolean): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        val completed = started && written(false) { waitForPass(owner) }
        if (completed) noteDataChanged() else putOff()
        flushPassLog()
        return completed
    }

    /** Hands the lines the daily pass wrote since the last call to [sink]. Blocking IO call. */
    internal fun flushPassLog(
        sink: ((String) -> Unit)? = passLogSink,
        invoker: (String, String) -> String? = { op, args -> if (SwiftCore.available) SwiftCore.call(op, args) else null },
    ): Int {
        val target = sink ?: return 0
        if (!started) return 0
        val answer = invoker("analysis.passLog", "{}") ?: return 0
        val lines = runCatching { JSONObject(answer).optJSONArray("lines") }.getOrNull() ?: return 0
        for (i in 0 until lines.length()) target(lines.optString(i))
        return lines.length()
    }

    /** True also when the score has to wait for the strap: the edit is stored, and the core has kept the request. */
    internal fun rescoreAfterEdit(day: String, days: Int = 21): Boolean {
        if (!SwiftCore.available || !started || refused) return false
        val args = JSONObject().put("day", day).put("days", days)
        val raw = written(null) { SwiftCore.call("analysis.rescoreAfterEdit", args.toString()) } ?: return false
        val answer = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val ok = answer.optBoolean("ok") || (!answer.has("error") && putOff())
        if (ok) noteDataChanged()
        flushPassLog()
        return ok
    }

    internal fun restModeCall(op: String, args: JSONObject): String? {
        check(Looper.myLooper() != Looper.getMainLooper())
        return SwiftCore.call(op, args.toString())
    }

    internal fun analysisWitness(): String? = if (started) SwiftCore.call("analysis.witness", "{}") else null

    internal fun today(): String? = if (started) SwiftCore.shadowToday() else null

    internal fun awaitBanked(endData: ByteArray, timeoutMs: Long): Boolean =
        started && !refused && SwiftCore.shadowAwaitBanked(endData, timeoutMs) && !refused

    internal fun mayAck(confirms: Boolean, coreRunning: Boolean, banked: () -> Boolean): Boolean =
        !confirms || (coreRunning && banked())

    val running: Boolean get() = started

    internal fun tally(): String? = if (started) SwiftCore.shadowTally() else null
}
