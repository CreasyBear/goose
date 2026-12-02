package com.noop.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Looper
import com.noop.ble.control.StrapOperationalTruth
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.platformGattOps
import com.noop.ble.link.LinkInput
import com.noop.ble.link.LinkSnapshot
import com.noop.ble.link.LinkTransitionResult
import com.noop.ble.offload.Ack23Payload
import com.noop.ble.offload.AckDisposition
import com.noop.data.WhoopRepository
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Whoop5Variant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Thin public BLE facade for the WHOOP strap (`RC-H4 Wave 2`).
 *
 * Delegates execution, link/offload/control decisions, and app-specific effects to
 * [WhoopClientAssembly] and the 7 physical `:ble-*` Gradle modules. Holds no raw `BluetoothGatt`,
 * retry counters, timer tokens, pending queues, or locks.
 */
class WhoopBleClient(
    context: Context,
    repository: WhoopRepository = WhoopRepository.from(context),
    deviceId: String = DEFAULT_DEVICE_ID,
    cursorStore: TrimCursorStore = PrefsTrimCursorStore(context),
    puffinExperiment: PuffinExperiment = PuffinExperiment.from(context),
    gattOpsFactory: (BluetoothGatt) -> GattOps = ::platformGattOps,
    successfulOffloadSink: () -> Unit = {},
    bleLooper: Looper,
) {
    internal val assembly: WhoopClientAssembly = WhoopClientAssembly(
        context = context,
        repository = repository,
        deviceId = deviceId,
        cursorStore = cursorStore,
        puffinExperiment = puffinExperiment,
        gattOpsFactory = gattOpsFactory,
        successfulOffloadSink = successfulOffloadSink,
        bleLooper = bleLooper,
    )

    data class DiscoveredWhoop(val address: String, val name: String?, val rssi: Int)
    data class StrapQuestion(val model: WhoopModel, val straps: List<DiscoveredWhoop>)
    data class LinkIdentitySnapshot(
        val row: com.noop.ble.ledger.LinkLedgerRecord,
        val capability: com.noop.ble.ledger.FirmwareCapabilityRecord?,
        val firmwareChange: com.noop.ble.ledger.LinkLedgerRecord?,
    )
    data class SerialOrigin(
        val deviceId: String?,
        val peripheralAddress: String?,
    )
    enum class StrapSharingWriteSource(val label: String) {
        USER_SWITCH("switch"),
        STOP_BUTTON("stop button"),
        PENDING_WISH("remembered wish"),
        DEFERRED_WISH("held wish"),
    }

    companion object {
        internal fun standardHrNotifyLine(hr: Int, rrCount: Int): String = com.noop.ble.standardHrNotifyLine(hr, rrCount)
        internal fun shouldLogStandardHrNotify(lastEmitMs: Long, nowMs: Long, minGapMs: Long = 30_000L,): Boolean = com.noop.ble.shouldLogStandardHrNotify(lastEmitMs, nowMs, minGapMs)
        internal fun sessionEndedOutcome(reason: String, bankedRows: Boolean): String = com.noop.ble.sessionEndedOutcome(reason, bankedRows)
        internal fun shouldNotifySuccessfulOffload(reason: String, bankedRows: Boolean): Boolean = com.noop.ble.shouldNotifySuccessfulOffload(reason, bankedRows)
        const val DEFAULT_DEVICE_ID = com.noop.ble.DEFAULT_DEVICE_ID
        internal fun maverickHapticBody(payload: ByteArray): ByteArray = com.noop.ble.maverickHapticBody(payload)
        val WHOOP4_SERVICE get() = com.noop.ble.WHOOP4_SERVICE
        val WHOOP5_SERVICE get() = com.noop.ble.WHOOP5_SERVICE
        val WHOOP5_CMD_WRITE_CHAR get() = com.noop.ble.WHOOP5_CMD_WRITE_CHAR
        const val SCAN_POWER_BACKOFF_THRESHOLD = com.noop.ble.SCAN_POWER_BACKOFF_THRESHOLD
        fun scanModeForReconnectAttempts(attempts: Int): Int = com.noop.ble.scanModeForReconnectAttempts(attempts)
        fun passiveReconnectDecision(failedAttempts: Int, aclHeld: Boolean, threshold: Int = 3, status: Int? = null): Boolean = com.noop.ble.passiveReconnectDecision(failedAttempts, aclHeld, threshold, status)
        fun connectionPriorityFor(offloadActive: Boolean, liveHrActive: Boolean, idleThrottleEnabled: Boolean,): Int = com.noop.ble.connectionPriorityFor(offloadActive, liveHrActive, idleThrottleEnabled)
        fun rawCaptureHighPriority(captureActive: Boolean, backfilling: Boolean, needsRepair: Boolean): Boolean = com.noop.ble.rawCaptureHighPriority(captureActive, backfilling, needsRepair)
        fun offloadThroughputLine(frames: Int, elapsedMs: Long): String = com.noop.ble.offloadThroughputLine(frames, elapsedMs)
        fun connectionDownReason(status: Int, localTeardownOrigin: String?): String = com.noop.ble.connectionDownReason(status, localTeardownOrigin)
        fun rssiReadingIsUsable(rssi: Int): Boolean = com.noop.ble.rssiReadingIsUsable(rssi)
        fun batteryPollDue(tick: Int, charging: Boolean): Boolean = com.noop.ble.batteryPollDue(tick, charging)
        fun idleThrottleActive(batteryPct: Int, charging: Boolean, thresholdPct: Int): Boolean = com.noop.ble.idleThrottleActive(batteryPct, charging, thresholdPct)
        fun releasesOnDisable(wasEnabled: Boolean, nowEnabled: Boolean): Boolean = com.noop.ble.releasesOnDisable(wasEnabled, nowEnabled)
        fun preferredPhyMask(fastLinkEnabled: Boolean): Int = com.noop.ble.preferredPhyMask(fastLinkEnabled)
        fun phyLabel(phy: Int): String = com.noop.ble.phyLabel(phy)
        fun offloadIntervalMsFor(baseMs: Long, lowBatteryMs: Long, batteryPct: Int, charging: Boolean, thresholdPct: Int,): Long = com.noop.ble.offloadIntervalMsFor(baseMs, lowBatteryMs, batteryPct, charging, thresholdPct)
        fun whoop5EmptyHistoryBackfillIntervalMs(baseMs: Long, lowBatteryMs: Long, historyEmpty: Boolean): Long = com.noop.ble.whoop5EmptyHistoryBackfillIntervalMs(baseMs, lowBatteryMs, historyEmpty)
        fun shouldKeepLiveConnectionForPresentScan(connected: Boolean, selected: WhoopModel, requested: WhoopModel,): Boolean = com.noop.ble.shouldKeepLiveConnectionForPresentScan(connected, selected, requested)
        const val BOND_LOOP_SALVAGE_FLOOR_MS = com.noop.ble.BOND_LOOP_SALVAGE_FLOOR_MS
        fun shouldSalvageProbe(pausedForBondLoop: Boolean, connected: Boolean, intentionalDisconnect: Boolean, msSincePauseTripped: Long?,): Boolean = com.noop.ble.shouldSalvageProbe(pausedForBondLoop, connected, intentionalDisconnect, msSincePauseTripped)
        fun shouldStandingConnectWhilePaused(pausedForBondLoop: Boolean, connected: Boolean, intentionalDisconnect: Boolean, msSincePauseTripped: Long?,): Boolean = com.noop.ble.shouldStandingConnectWhilePaused(pausedForBondLoop, connected, intentionalDisconnect, msSincePauseTripped)
        internal const val LOW_REFRESH_BACKFILL_INTERVAL_MS = com.noop.ble.LOW_REFRESH_BACKFILL_INTERVAL_MS
        internal fun baseBackfillIntervalMs(lowRefresh: Boolean): Long = com.noop.ble.baseBackfillIntervalMs(lowRefresh)
        internal fun shouldCountNeverBondedSelfDrop(wasConnected: Boolean, didBond: Boolean, intentionalDisconnect: Boolean, staleDirectBond: Boolean, status: Int, alreadyPausedForBondLoop: Boolean, helloSuppressed: Boolean,): Boolean = com.noop.ble.shouldCountNeverBondedSelfDrop(wasConnected, didBond, intentionalDisconnect, staleDirectBond, status, alreadyPausedForBondLoop, helloSuppressed)
        internal fun heldLinkWithoutTraffic(aclHeld: Boolean, inboundFrames: Int): Boolean = com.noop.ble.heldLinkWithoutTraffic(aclHeld, inboundFrames)
        internal fun serviceDiscoveryAttemptAllowed(expectedGeneration: Int, currentGeneration: Int, isCurrentGatt: Boolean, connected: Boolean, hasGattOps: Boolean,): Boolean = com.noop.ble.serviceDiscoveryAttemptAllowed(expectedGeneration, currentGeneration, isCurrentGatt, connected, hasGattOps)
        const val WHOOP5_CAPTURE_FILE = com.noop.ble.WHOOP5_CAPTURE_FILE
        const val WHOOP5_EVENT_LOG_FILE = com.noop.ble.WHOOP5_EVENT_LOG_FILE
        const val CAPTURE_LOG_FILE = com.noop.ble.CAPTURE_LOG_FILE
        const val WHOOP5_DEEPBUFFER_FILE = com.noop.ble.WHOOP5_DEEPBUFFER_FILE
        const val WHOOP5_EVENT_TYPE = com.noop.ble.WHOOP5_EVENT_TYPE
        fun isWhoop5EventFrame(frame: ByteArray): Boolean = com.noop.ble.isWhoop5EventFrame(frame)
        const val WRITE_RESPONSE_WATCHDOG_MS = com.noop.ble.WRITE_RESPONSE_WATCHDOG_MS
        fun isOffloadFrame(frame: ByteArray, family: DeviceFamily): Boolean = com.noop.ble.isOffloadFrame(frame, family)
        internal fun isAcceptedR22EnableResponse(frame: ByteArray, enableInFlight: Boolean, disableActive: Boolean, expectedSeq: Int? = null,): Boolean = com.noop.ble.isAcceptedR22EnableResponse(frame, enableInFlight, disableActive, expectedSeq)
        internal fun historyLinkUp(s: LiveState): Boolean = com.noop.ble.historyLinkUp(s)
        fun canRequestSync(connected: Boolean, bonded: Boolean, backfilling: Boolean): Boolean = com.noop.ble.canRequestSync(connected, bonded, backfilling)
        fun canAbortSync(backfilling: Boolean): Boolean = com.noop.ble.canAbortSync(backfilling)
        fun shouldTeardownOnGattThrow(t: Throwable): Boolean = com.noop.ble.shouldTeardownOnGattThrow(t)
        fun shouldCancelBusyRetryOnCompletion(writtenChar: UUID?, hasFrameHeldForRetry: Boolean, isBondWriteCompletion: Boolean,): Boolean = com.noop.ble.shouldCancelBusyRetryOnCompletion(writtenChar, hasFrameHeldForRetry, isBondWriteCompletion)
        fun writeStatusLabel(status: Int?): String = com.noop.ble.writeStatusLabel(status)
        fun shouldReArmLapsedRealtime(wantsRealtime: Boolean, realtimeArmed: Boolean, reArmedSinceHr: Boolean, hrSilentMs: Long, stallMs: Long = com.noop.ble.REALTIME_HR_STALL_MS,): Boolean = com.noop.ble.shouldReArmLapsedRealtime(wantsRealtime, realtimeArmed, reArmedSinceHr, hrSilentMs, stallMs)
        fun shouldReArmRealtimeAfterDrop(droppedCmd: CommandNumber?): Boolean = com.noop.ble.shouldReArmRealtimeAfterDrop(droppedCmd)
        fun disconnectedLiveState(previous: LiveState): LiveState = com.noop.ble.disconnectedLiveState(previous)
        fun shouldApplyChargingFromBatteryEvent(replayedOffload: Boolean): Boolean = com.noop.ble.shouldApplyChargingFromBatteryEvent(replayedOffload)
        fun isGestureEvent(event: String): Boolean = com.noop.ble.isGestureEvent(event)
        fun smartAlarmFiredForEvent(event: String, replayedOffload: Boolean): Boolean = com.noop.ble.smartAlarmFiredForEvent(event, replayedOffload)
        fun releasedLiveState(previous: LiveState): LiveState = com.noop.ble.releasedLiveState(previous)
        fun offloadBankedAnything(chunks: Int, rows: Int, deepPackets: Int): Boolean = com.noop.ble.offloadBankedAnything(chunks, rows, deepPackets)
        fun timeoutSyncError(futureClockBanner: String?, bankedThisOffload: Boolean): String? = com.noop.ble.timeoutSyncError(futureClockBanner, bankedThisOffload)
        fun classifyCompletedOffload(decodedChunks: Int, consoleChunks: Int, rowsPersisted: Int,): Pair<Boolean, Boolean> = com.noop.ble.classifyCompletedOffload(decodedChunks, consoleChunks, rowsPersisted)
        fun dataRangeNewestUnix(frame: ByteArray, wallNowUnix: Long = System.currentTimeMillis() / 1000L,): Long? = com.noop.ble.dataRangeNewestUnix(frame, wallNowUnix)
        fun dataRangeOldestUnix(frame: ByteArray): Long? = com.noop.ble.dataRangeOldestUnix(frame)
        const val WAITING_EXTENDED_BATTERY_PROBE = com.noop.ble.WAITING_EXTENDED_BATTERY_PROBE
        const val EXTENDED_BATTERY_PROBE_TIMEOUT_MS = com.noop.ble.EXTENDED_BATTERY_PROBE_TIMEOUT_MS
        internal fun formatExtendedBatteryProbe(frame: ByteArray, cmdOff: Int, isWhoop5: Boolean, prevPayloadHex: String?,): Pair<String, String?> = com.noop.ble.formatExtendedBatteryProbe(frame, cmdOff, isWhoop5, prevPayloadHex)
        const val WAITING_BODY_LOCATION_PROBE = com.noop.ble.WAITING_BODY_LOCATION_PROBE
        const val BODY_LOCATION_PROBE_TIMEOUT_MS = com.noop.ble.BODY_LOCATION_PROBE_TIMEOUT_MS
        const val WAITING_BATTERY_PACK_PROBE = com.noop.ble.WAITING_BATTERY_PACK_PROBE
        const val BATTERY_PACK_PROBE_TIMEOUT_MS = com.noop.ble.BATTERY_PACK_PROBE_TIMEOUT_MS
        const val ADVERTISING_NAME_PROBE_TIMEOUT_MS = com.noop.ble.ADVERTISING_NAME_PROBE_TIMEOUT_MS
        const val ADVERTISING_NAME_WRITE_WINDOW_MS = com.noop.ble.ADVERTISING_NAME_WRITE_WINDOW_MS
        internal const val ADVERTISING_NAME_SNAPSHOT_KEY = com.noop.ble.ADVERTISING_NAME_SNAPSHOT_KEY
        const val WAITING_ADVERTISING_NAME_PROBE = com.noop.ble.WAITING_ADVERTISING_NAME_PROBE
        internal fun maskPackAddrInDump(rawHex: String, cmdOff: Int, decoded: Boolean): String = com.noop.ble.maskPackAddrInDump(rawHex, cmdOff, decoded)
        internal fun maskPackAddrInEventPayload(payloadHex: String, frame: ByteArray): String = com.noop.ble.maskPackAddrInEventPayload(payloadHex, frame)
        internal fun maskPackBtAddr(btAddr: String?): String = com.noop.ble.maskPackBtAddr(btAddr)
        internal fun formatBatteryPackProbe(frame: ByteArray, cmdOff: Int): String = com.noop.ble.formatBatteryPackProbe(frame, cmdOff)
        const val WAITING_FEATURE_FLAG_PROBE = com.noop.ble.WAITING_FEATURE_FLAG_PROBE
        const val FEATURE_FLAG_PROBE_TIMEOUT_MS = com.noop.ble.FEATURE_FLAG_PROBE_TIMEOUT_MS
        const val WAITING_DEVICE_CONFIG_PROBE = com.noop.ble.WAITING_DEVICE_CONFIG_PROBE
        const val DEVICE_CONFIG_PROBE_TIMEOUT_MS = com.noop.ble.DEVICE_CONFIG_PROBE_TIMEOUT_MS
        internal fun formatBodyLocationProbe(frame: ByteArray, cmdOff: Int, isWhoop5: Boolean, prevPayloadHex: String?,): Pair<String, String?> = com.noop.ble.formatBodyLocationProbe(frame, cmdOff, isWhoop5, prevPayloadHex)
        const val MAX_AUTO_CONTINUES = com.noop.ble.MAX_AUTO_CONTINUES
        const val AUTO_CONTINUE_BEHIND_GAP_SECONDS = com.noop.ble.AUTO_CONTINUE_BEHIND_GAP_SECONDS
        const val FRAME_TIMING_SUMMARY_WINDOW_MS = com.noop.ble.FRAME_TIMING_SUMMARY_WINDOW_MS
        fun formatFrameTimingSummary(counts: Map<String, Int>, windowSec: Long): String = com.noop.ble.formatFrameTimingSummary(counts, windowSec)
        const val AUTO_CONTINUE_FUTURE_SKEW_SECONDS = com.noop.ble.AUTO_CONTINUE_FUTURE_SKEW_SECONDS
        fun isFutureDatedNewest(strapNewestTs: Long?, wallNowUnix: Long, futureSkewSeconds: Long = AUTO_CONTINUE_FUTURE_SKEW_SECONDS,): Boolean = com.noop.ble.isFutureDatedNewest(strapNewestTs, wallNowUnix, futureSkewSeconds)
        fun derivesClockCorrelation(family: DeviceFamily): Boolean = com.noop.ble.derivesClockCorrelation(family)
        fun futureDatedStrapBanner(strapNewestTs: Long?, wallNowUnix: Long, ackMode: Boolean = true): String? = com.noop.ble.futureDatedStrapBanner(strapNewestTs, wallNowUnix, ackMode)
        fun shouldAutoContinue(stillConnected: Boolean, strapNewestTs: Long?, ourFrontierTs: Long?, wallNowUnix: Long, lastTrimAdvanced: Boolean, consecutiveCount: Int, persistedSensorRows: Boolean = false, maxAutoContinues: Int = MAX_AUTO_CONTINUES, behindGapSeconds: Long = AUTO_CONTINUE_BEHIND_GAP_SECONDS, futureSkewSeconds: Long = AUTO_CONTINUE_FUTURE_SKEW_SECONDS, historyComplete: Boolean = false,): Boolean = com.noop.ble.shouldAutoContinue(stillConnected, strapNewestTs, ourFrontierTs, wallNowUnix, lastTrimAdvanced, consecutiveCount, persistedSensorRows, maxAutoContinues, behindGapSeconds, futureSkewSeconds, historyComplete)
        fun overnightWindowContains(minuteOfDay: Int, startMin: Int, endMin: Int): Boolean = com.noop.ble.overnightWindowContains(minuteOfDay, startMin, endMin)
        fun continuousHrvStreamWanted(continuousHrv: Boolean, overnightOnly: Boolean, minuteOfDay: Int, startMin: Int, endMin: Int,): Boolean = com.noop.ble.continuousHrvStreamWanted(continuousHrv, overnightOnly, minuteOfDay, startMin, endMin)
    }

    val state get() = assembly.projection.state
    val groundTruthImuStatus get() = assembly.projection.groundTruthImuStatus
    val logRevision get() = assembly.projection.logRevision
    var preferredAddress: String?
        get() = assembly.target.preferredAddress
        set(value) { assembly.target.preferredAddress = value }
    val discoveredWhoops get() = assembly.target.discoveredWhoops
    val strapChoice get() = assembly.target.strapChoice
    val extendedBatteryProbe get() = assembly.probes.extendedBatteryProbe
    val bodyLocationProbe get() = assembly.probes.bodyLocationProbe
    val batteryPackProbe get() = assembly.probes.batteryPackProbe
    val advertisingNameProbe get() = assembly.probes.advertisingNameProbe
    val featureFlagProbe get() = assembly.probes.featureFlagProbe
    val deviceConfigProbe get() = assembly.probes.deviceConfigProbe
    val r22DisableReport get() = assembly.probes.r22DisableReport
    val connectedPeripheralAddress get() = assembly.probes.connectedPeripheralAddress
    val lastDeviceAddress get() = assembly.link.lastDeviceAddress
    internal val establishedModel get() = assembly.link.establishedModel
    val msSinceClientHello get() = assembly.link.msSinceClientHello
    internal var linkTransitionObserver: ((LinkTransitionResult) -> Unit)?
        get() = assembly.link.linkTransitionObserver
        set(value) { assembly.link.linkTransitionObserver = value }
    var debugLogcat: Boolean
        get() = assembly.strapLog.debugLogcat
        set(value) { assembly.strapLog.debugLogcat = value }
    var onSmartAlarmFired: (() -> Unit)?
        get() = assembly.strapLog.onSmartAlarmFired
        set(value) { assembly.strapLog.onSmartAlarmFired = value }
    internal var rawOutbox: com.noop.data.raw.RawOutboxStore
        get() = assembly.history.rawOutbox
        set(value) { assembly.history.rawOutbox = value }
    internal var historyOffloadLedger: com.noop.ble.offload.HistoryOffloadLedger
        get() = assembly.history.historyOffloadLedger
        set(value) { assembly.history.historyOffloadLedger = value }
    val historyOffloadRevision get() = assembly.history.historyOffloadRevision
    internal var diagnosticLinkLedger: com.noop.ble.ledger.LinkLedgerStore
        get() = assembly.diagnostics.diagnosticLinkLedger
        set(value) { assembly.diagnostics.diagnosticLinkLedger = value }
    internal var firmwareCapabilityStore: com.noop.ble.ledger.FirmwareCapabilityStore
        get() = assembly.diagnostics.firmwareCapabilityStore
        set(value) { assembly.diagnostics.firmwareCapabilityStore = value }
    internal var diagnosticWallClock: () -> Long
        get() = assembly.diagnostics.diagnosticWallClock
        set(value) { assembly.diagnostics.diagnosticWallClock = value }
    internal var diagnosticElapsedClock: () -> Long
        get() = assembly.diagnostics.diagnosticElapsedClock
        set(value) { assembly.diagnostics.diagnosticElapsedClock = value }
    internal var linkClock: com.noop.ble.ledger.LinkClock
        get() = assembly.diagnostics.linkClock
        set(value) { assembly.diagnostics.linkClock = value }
    internal var diagnosticInventoryCheckpointMs: Long
        get() = assembly.diagnostics.diagnosticInventoryCheckpointMs
        set(value) { assembly.diagnostics.diagnosticInventoryCheckpointMs = value }
    internal val linkIdentityRevision get() = assembly.diagnostics.linkIdentityRevision
    internal val backgroundHistoryReconnect get() = assembly.history.backgroundHistoryReconnect
    internal val capturePriority get() = assembly.history.capturePriority
    var onSerial: ((String) -> Unit)?
        get() = assembly.diagnostics.onSerial
        set(value) { assembly.diagnostics.onSerial = value }
    var onSerialWithOrigin: ((String, SerialOrigin) -> Unit)?
        get() = assembly.diagnostics.onSerialWithOrigin
        set(value) { assembly.diagnostics.onSerialWithOrigin = value }
    internal var lastStructuredRange: com.noop.protocol.DataRangeReply.Result.Structured?
        get() = assembly.diagnostics.lastStructuredRange
        set(value) { assembly.diagnostics.lastStructuredRange = value }
    internal var afterHistoryCompletePosted: (suspend () -> Unit)?
        get() = assembly.livePersistence.afterHistoryCompletePosted
        set(value) { assembly.livePersistence.afterHistoryCompletePosted = value }
    internal var mgConfigSnapshotStore: MgConfigSnapshotStore
        get() = assembly.commands.mgConfigSnapshotStore
        set(value) { assembly.commands.mgConfigSnapshotStore = value }
    internal var lastMgRestoreVerification: MgConfigSnapshotStore.RestoreVerification?
        get() = assembly.commands.lastMgRestoreVerification
        set(value) { assembly.commands.lastMgRestoreVerification = value }
    internal var r22EnableInFlight: Boolean
        get() = assembly.commands.r22EnableInFlight
        set(value) { assembly.commands.r22EnableInFlight = value }
    internal var r22EnablePendingCount: Int
        get() = assembly.commands.r22EnablePendingCount
        set(value) { assembly.commands.r22EnablePendingCount = value }
    val activeDeviceIsWhoop get() = assembly.capture.activeDeviceIsWhoop
    internal var ecgCaptureStopLatch: EcgCaptureStopLatch
        get() = assembly.probes.ecgCaptureStopLatch
        set(value) { assembly.probes.ecgCaptureStopLatch = value }
    val ecgCaptureLifecycleState get() = assembly.projection.ecgCaptureLifecycleState
    internal val strapOperationalTruth get() = assembly.projection.strapOperationalTruth
    internal val imuSession get() = assembly.capture.imuSession
    internal val claspEcg get() = assembly.capture.claspEcg
    internal val mgRecon get() = assembly.capture.mgRecon
    val ecgMayBeRunning get() = assembly.capture.ecgMayBeRunning
    internal var platformGatt: (BluetoothDevice, Boolean) -> BluetoothGatt?
        get() = assembly.link.platformGatt
        set(value) { assembly.link.platformGatt = value }
    val strapSharingOn get() = assembly.sharing.strapSharingOn
    val whoop5VariantFlow get() = assembly.probes.whoop5VariantFlow
    val ecgRawDataGate get() = assembly.probes.ecgRawDataGate
    internal var coreBankedForAck: ((ByteArray) -> Boolean)?
        get() = assembly.historyAck.coreBankedForAck
        set(value) { assembly.historyAck.coreBankedForAck = value }

    internal fun selectWhoopTarget(id: String, address: String?, repointSamples: Boolean) = assembly.selectWhoopTarget(id, address, repointSamples)
    fun clearStrapChoice() = assembly.clearStrapChoice()
    internal fun currentActiveProbe(): ActiveBleProbe = assembly.currentActiveProbe()
    internal fun currentWriteArmingGate(): WriteArmingGate = assembly.currentWriteArmingGate()
    fun publishExternalLiveHr(hr: Int, rr: List<Int>) = assembly.publishExternalLiveHr(hr, rr)
    fun publishExternalBattery(pct: Int) = assembly.publishExternalBattery(pct)
    fun setConnectionPriorityManagement(enabled: Boolean, idleThrottleBatteryPct: Int, escalateForLiveHr: Boolean = false,) = assembly.setConnectionPriorityManagement(enabled, idleThrottleBatteryPct, escalateForLiveHr)
    fun setFastLinkPhy(enabled: Boolean) = assembly.setFastLinkPhy(enabled)
    fun setLowBatteryOffloadThrottle(thresholdPct: Int) = assembly.setLowBatteryOffloadThrottle(thresholdPct)
    fun setLowRefreshMode(enabled: Boolean) = assembly.setLowRefreshMode(enabled)
    fun setPauseCaptureOnPowerSave(enabled: Boolean, thresholdPct: Int) = assembly.setPauseCaptureOnPowerSave(enabled, thresholdPct)
    fun startGroundTruthImuCapture(sessionId: String, wanted: () -> Boolean = { true }): Boolean = assembly.startGroundTruthImuCapture(sessionId, wanted)
    fun stopGroundTruthImuCapture(sessionId: String) = assembly.stopGroundTruthImuCapture(sessionId)
    fun finishGroundTruthImuCapture(sessionId: String) = assembly.finishGroundTruthImuCapture(sessionId)
    internal fun linkEvent(event: LinkInput): Boolean = assembly.linkEvent(event)
    internal fun currentLinkState(): LinkSnapshot = assembly.currentLinkState()
    internal fun linkLedger(): List<LinkTransitionResult> = assembly.linkLedger()
    fun onBondStateChanged(previous: Int, current: Int, address: String?, reason: Int? = null) = assembly.onBondStateChanged(previous, current, address, reason)
    fun historyOffloadLedgerReader(): com.noop.ble.offload.HistoryOffloadLedgerReader = assembly.historyOffloadLedgerReader()
    fun exportHistoryOffloadLedgerJson(): String = assembly.exportHistoryOffloadLedgerJson()
    internal fun awaitDiagnosticWrites() = assembly.awaitDiagnosticWrites()
    internal fun activeLinkLedgerSnapshot(): com.noop.ble.ledger.LinkLedgerRecord? = assembly.activeLinkLedgerSnapshot()
    internal fun selectedStrapLastLink(address: String?): com.noop.ble.ledger.LinkLedgerRecord? = assembly.selectedStrapLastLink(address)
    fun exportLinkLedgerJson(): String = assembly.exportLinkLedgerJson()
    fun linkIdentitySnapshot(): LinkIdentitySnapshot? = assembly.linkIdentitySnapshot()
    internal fun recentLinkLedgerRecords(limit: Int = 500): List<com.noop.ble.ledger.LinkLedgerRecord> = assembly.recentLinkLedgerRecords(limit)
    internal fun lastClockOffsetMeasurement(): com.noop.ble.ledger.ClockOffsetMeasurement? = assembly.lastClockOffsetMeasurement()
    internal fun lastLiveBiometricObservation(): com.noop.ble.ledger.LiveBiometricObservation? = assembly.lastLiveBiometricObservation()
    internal fun liveProvenanceHistory(): List<com.noop.ble.ledger.LiveBiometricObservation> = assembly.liveProvenanceHistory()
    internal fun verifyMgConfigRestoration(requiredBaselineKeys: Set<String>, evidenceKeys: Set<String> = requiredBaselineKeys,): MgConfigSnapshotStore.RestoreVerification = assembly.verifyMgConfigRestoration(requiredBaselineKeys, evidenceKeys)
    internal fun cancelR22EnableBurst() = assembly.cancelR22EnableBurst()
    fun connect(model: WhoopModel = WhoopModel.WHOOP4) = assembly.connect(model)
    fun connectFromSystem(model: WhoopModel = WhoopModel.WHOOP4) = assembly.connectFromSystem(model)
    fun disconnect() = assembly.disconnect()
    internal fun disconnectSelectedLink() = assembly.disconnectSelectedLink()
    fun onBluetoothRadioOff() = assembly.onBluetoothRadioOff()
    internal fun onCompanionAppeared(address: String, model: WhoopModel, stillAllowed: () -> Boolean, onAttemptStarted: () -> Unit = {},) = assembly.onCompanionAppeared(address, model, stillAllowed, onAttemptStarted)
    fun salvageProbeIfBondLoopPaused() = assembly.salvageProbeIfBondLoopPaused()
    fun standingConnectWhilePausedIfDue() = assembly.standingConnectWhilePausedIfDue()
    fun prepareForModelSwitch() = assembly.prepareForModelSwitch()
    fun prepareForPresentScan(model: WhoopModel) = assembly.prepareForPresentScan(model)
    fun releaseStrap() = assembly.releaseStrap()
    fun setActiveDeviceId(id: String) = assembly.setActiveDeviceId(id)
    internal fun commitActiveSelection(id: String, isWhoop: Boolean?) = assembly.commitActiveSelection(id, isWhoop)
    internal fun publishCommittedSampleIds(id: String) = assembly.publishCommittedSampleIds(id)
    internal fun hasCaptureAliasFor(owner: String) = assembly.hasCaptureAliasFor(owner)
    internal fun interruptedAlias(new: String, address: String): String? = assembly.interruptedAlias(new, address)
    internal suspend fun prepareCaptureSelection(aliasFrom: String?, new: String, pin: String?): Boolean = assembly.prepareCaptureSelection(aliasFrom, new, pin)
    internal fun liveAliasAddress(old: String, new: String): String? = assembly.liveAliasAddress(old, new)
    internal suspend fun migrateVerifiedIdentity(old: String, new: String, address: String): Boolean = assembly.migrateVerifiedIdentity(old, new, address)
    internal suspend fun rollbackCaptureSelection(new: String) = assembly.rollbackCaptureSelection(new)
    internal fun finishVerifiedAlias(new: String) = assembly.finishVerifiedAlias(new)
    fun setWhoopIsActiveDevice(active: Boolean) = assembly.setWhoopIsActiveDevice(active)
    internal fun adoptSourceIdentity(g: BluetoothGatt, readRows: suspend () -> List<com.noop.data.PairedDeviceRow>,): Job = assembly.adoptSourceIdentity(g, readRows)
    fun scanForWhoops(model: WhoopModel) = assembly.scanForWhoops(model)
    fun stopWhoopScan() = assembly.stopWhoopScan()
    fun reconnectToAddress(address: String, model: WhoopModel) = assembly.reconnectToAddress(address, model)
    fun send(cmd: CommandNumber, payload: ByteArray = byteArrayOf(0), withResponse: Boolean = false): Boolean = assembly.send(cmd, payload, withResponse)
    fun buzz(loops: Int = 2) = assembly.buzz(loops)
    fun buzzStrapOnce() = assembly.buzzStrapOnce()
    fun stopHaptics() = assembly.stopHaptics()
    fun buzzTimeNow(is24h: Boolean = false, nowMs: Long = System.currentTimeMillis()) = assembly.buzzTimeNow(is24h, nowMs)
    fun renameStrap(rawName: String) = assembly.renameStrap(rawName)
    fun probeExtendedBatteryInfo() = assembly.probeExtendedBatteryInfo()
    fun clearExtendedBatteryProbe() = assembly.clearExtendedBatteryProbe()
    fun probeBodyLocationAndStatus() = assembly.probeBodyLocationAndStatus()
    fun clearBodyLocationProbe() = assembly.clearBodyLocationProbe()
    fun probeBatteryPackInfo() = assembly.probeBatteryPackInfo()
    fun probeAdvertisingName() = assembly.probeAdvertisingName()
    fun clearBatteryPackProbe() = assembly.clearBatteryPackProbe()
    internal fun noteScore(owner: String, status: com.noop.ble.control.StrapOperationalTruth.Scoring) = assembly.noteScore(owner, status)
    internal fun refreshOperationalEnvironment() = assembly.refreshOperationalEnvironment()
    internal fun reconnectSelectedStrap() = assembly.reconnectSelectedStrap()
    internal fun reconnectForCapture(screen: CaptureScreen) = assembly.reconnectForCapture(screen)
    internal fun cancelCaptureReplacement(screen: CaptureScreen? = null) = assembly.cancelCaptureReplacement(screen)
    fun ecgStartCapture() = assembly.ecgStartCapture()
    fun ecgStopCapture(reportsResult: Boolean = true) = assembly.ecgStopCapture(reportsResult)
    fun probeFeatureFlags() = assembly.probeFeatureFlags()
    fun clearFeatureFlagProbe() = assembly.clearFeatureFlagProbe()
    fun probeDeviceConfigValues() = assembly.probeDeviceConfigValues()
    fun clearDeviceConfigProbe() = assembly.clearDeviceConfigProbe()
    fun readDisIdentity(): Boolean = assembly.readDisIdentity()
    fun refreshBattery() = assembly.refreshBattery()
    fun getStrapAlarm() = assembly.getStrapAlarm()
    fun armStrapAlarm(epochSec: Long) = assembly.armStrapAlarm(epochSec)
    fun disableStrapAlarm() = assembly.disableStrapAlarm()
    fun resetReconnectBackoff() = assembly.resetReconnectBackoff()
    fun clearPairingHintForUserConnect() = assembly.clearPairingHintForUserConnect()
    internal fun onStrapEventBond(ev: String, replayedOffload: Boolean = false) = assembly.onStrapEventBond(ev, replayedOffload)
    fun startRealtime() = assembly.startRealtime()
    fun stopRealtime() = assembly.stopRealtime()
    fun setKeepStreamForData(keep: Boolean) = assembly.setKeepStreamForData(keep)
    fun setBroadcastHr(on: Boolean) = assembly.setBroadcastHr(on)
    fun stopStrapSharingOnStrap() = assembly.stopStrapSharingOnStrap()
    fun applyPendingSharingWishIfAny() = assembly.applyPendingSharingWishIfAny()
    fun readStrapSharingState() = assembly.readStrapSharingState()
    fun setStandardHrService(on: Boolean) = assembly.setStandardHrService(on)
    fun whoop5Variant(): Whoop5Variant = assembly.whoop5Variant()
    fun setEcgRawDataGate(on: Boolean) = assembly.setEcgRawDataGate(on)
    fun clearEcgRawDataGate() = assembly.clearEcgRawDataGate()
    fun enableWhoop5DeepData() = assembly.enableWhoop5DeepData()
    fun disableWhoop5DeepData() = assembly.disableWhoop5DeepData()
    fun clearR22DisableReport() = assembly.clearR22DisableReport()
    fun syncNow() = assembly.syncNow()
    fun onForeground() = assembly.onForeground()
    fun abortBackfill() = assembly.abortBackfill()
    internal suspend fun sendHistoryAck(payload: com.noop.ble.offload.Ack23Payload,): com.noop.ble.offload.AckDisposition = assembly.sendHistoryAck(payload)
    fun shutdown() = assembly.shutdown()
    fun logIdentity(line: String) = assembly.logIdentity(line)
    fun setDetailedCapture(enabled: Boolean) = assembly.setDetailedCapture(enabled)
    fun externalLog(s: String, domain: com.noop.testcentre.TestDomain? = null) = assembly.externalLog(s, domain)
    fun exportLogLines(): List<String> = assembly.exportLogLines()
    fun exportLogText(): String = assembly.exportLogText()
}
