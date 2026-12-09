package com.noop.core

import android.os.Looper
import android.util.Log
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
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

    internal fun openStore(
        storePath: String,
        deviceId: String,
        installResources: () -> Boolean,
    ): Boolean {
        if (!SwiftCore.available) return false
        return openStoreOnce(deviceId, start = { seedId ->
            if (!installResources()) false else {
                val status = SwiftCore.shadowStart(storePath, seedId)
                Log.i(TAG, "shadow session start=$status")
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
                    val result = shadowDevicesInvoker(devicesArgs(selection.id ?: seedId, null))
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
        val normalizedActive = activeId?.trim().orEmpty()
        val normalizedRegistered = registered?.distinct()
        val call = invoker ?: shadowDevicesInvoker
        val raw = call(devicesArgs(normalizedActive, normalizedRegistered)) ?: return@synchronized false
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
        if (!SwiftCore.available) return false
        val payload = buildTimeZonePayload(zoneId, now)
        val raw = SwiftCore.call("core.setTimeZone", payload.toString()) ?: return false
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
        val canOffer = eligible && writer != null && writer === receipt.writer && writer.id == receipt.id
        StrapLiveFrameOwner(receipt.id, canOffer && send(frame, receivedAtSec))
    }

    internal fun liveFrame(frame: ByteArray, receivedAtSec: Long): Boolean =
        withFrameWriter { it != null && SwiftCore.shadowLiveFrame(frame, receivedAtSec) }

    internal fun offloadBegin(continuedAfterRows: Boolean): Boolean =
        withFrameWriter { it != null && SwiftCore.shadowOffloadBegin(continuedAfterRows) }

    internal fun offloadFrame(frame: ByteArray) =
        withFrameWriter { if (it != null) SwiftCore.shadowOffloadFrame(frame) }

    internal fun beginAttempt(attempt: Long, continued: Boolean): Boolean =
        SwiftCore.shadowBeginAttempt(attempt, continued)

    internal fun offerAttemptFrame(attempt: Long, frame: ByteArray): Boolean =
        SwiftCore.shadowOfferAttemptFrame(attempt, frame)

    internal fun offerAttemptEnd(attempt: Long, receipt: Long, frame: ByteArray): Boolean =
        SwiftCore.shadowOfferAttemptEnd(attempt, receipt, frame)

    internal fun awaitReceipt(attempt: Long, receipt: Long, timeoutMs: Long): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        return SwiftCore.shadowAwaitReceipt(attempt, receipt, timeoutMs)
    }

    internal fun offloadEnded(attempt: Long) = SwiftCore.shadowOffloadEnded(attempt)

    internal fun flush() {
        if (started) SwiftCore.shadowFlush()
    }

    internal fun resetTally() = synchronized(scopeLock) {
        if (started) SwiftCore.shadowResetTally() else pendingResetTally = true
    }

    internal fun flushAndAwaitQueuedEvents(): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!started) return false
        SwiftCore.shadowFlush()
        return SwiftCore.shadowAwaitQueuedEvents()
    }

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
        val completed = started && waitForPass(owner)
        if (completed) noteDataChanged()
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

    internal fun rescoreAfterEdit(day: String, days: Int = 21): Boolean {
        if (!SwiftCore.available || !started) return false
        val args = JSONObject().put("day", day).put("days", days)
        val raw = SwiftCore.call("analysis.rescoreAfterEdit", args.toString()) ?: return false
        val ok = runCatching { JSONObject(raw).optBoolean("ok") }.getOrDefault(false)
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
        started && SwiftCore.shadowAwaitBanked(endData, timeoutMs)

    internal fun mayAck(confirms: Boolean, coreRunning: Boolean, banked: () -> Boolean): Boolean =
        !confirms || (coreRunning && banked())

    val running: Boolean get() = started

    internal fun tally(): String? = if (started) SwiftCore.shadowTally() else null
}
