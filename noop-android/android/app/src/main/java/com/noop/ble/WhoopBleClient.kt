package com.noop.ble

import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.platformGattOps
import com.noop.ble.link.LinkTransitionResult
import com.noop.data.WhoopRepository
import com.noop.protocol.CommandNumber
import com.noop.protocol.Whoop5Variant

/** Live screens also read this facade in Sample mode. Admission is checked on each radio request. */
class WhoopBleClient(
    context: Context,
    repository: WhoopRepository = WhoopRepository.from(context),
    deviceId: String = com.noop.ble.DEFAULT_DEVICE_ID,
    puffinExperiment: PuffinExperiment = PuffinExperiment.from(context),
    gattOpsFactory: (BluetoothGatt) -> GattOps = ::platformGattOps,
    successfulOffloadSink: () -> Unit = {},
    bleLooper: Looper,
    writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
) {
    internal val assembly: WhoopClientAssembly = WhoopClientAssembly(
        context = context, repository = repository, deviceId = deviceId,
        puffinExperiment = puffinExperiment, gattOpsFactory = gattOpsFactory,
        successfulOffloadSink = successfulOffloadSink, bleLooper = bleLooper, writerAdmission = writerAdmission,
    )

    private fun radio(work: () -> Unit) {
        if (assembly.writerAdmission?.isSampleMode != true && !com.noop.sample.inSample()) work()
    }

    data class DiscoveredWhoop(val address: String, val name: String?, val rssi: Int)
    data class StrapQuestion(val model: WhoopModel, val straps: List<DiscoveredWhoop>)
    data class ClockQuestion(
        /** The phone's clock less the strap's. Both run on while the question stands, so a page works out the strap's time from this. */
        val differenceSec: Long,
        val words: com.noop.core.CoreBle.ClockWords,
        val leftSo: Boolean = false,
    )
    data class LinkIdentitySnapshot(
        val row: com.noop.ble.ledger.LinkLedgerRecord,
        val capability: com.noop.ble.ledger.FirmwareCapabilityRecord?,
        val firmwareChange: com.noop.ble.ledger.LinkLedgerRecord?,
    )
    data class SerialOrigin(val deviceId: String?, val peripheralAddress: String?)
    companion object : WhoopProtocolDefaults()

    val state get() = assembly.projection.state
    /** Every live packet with the time it came. Whether its number is still live is asked of the core. */
    val heartArrivals get() = assembly.projection.heartArrivals

    /** The live heart rate at this moment, or null when nothing is live. Blocking: off the main thread only. */
    internal fun liveBpm(): Int? = assembly.projection.liveBpm()
    internal val heartTicks get() = assembly.projection.heartTicks
    val groundTruthImuStatus get() = assembly.projection.groundTruthImuStatus
    val logRevision get() = assembly.projection.logRevision
    var preferredAddress: String?
        get() = assembly.target.preferredAddress
        set(value) {
            assembly.target.preferredAddress = value
            assembly.showStrapSettings()
        }
    val discoveredWhoops get() = assembly.target.discoveredWhoops
    val strapChoice get() = assembly.target.strapChoice

    /** Null while the strap's clock is within an hour or not known. [answerClockQuestion] answers it; nothing is set until then. */
    val clockQuestion: kotlinx.coroutines.flow.StateFlow<ClockQuestion?> get() = assembly.commands.strapClock.question
    val extendedBatteryProbe get() = assembly.probes.extendedBatteryProbe
    val bodyLocationProbe get() = assembly.probes.bodyLocationProbe
    val batteryPackProbe get() = assembly.probes.batteryPackProbe
    val advertisingNameProbe get() = assembly.probes.advertisingNameProbe
    val featureFlagProbe get() = assembly.probes.featureFlagProbe
    val deviceConfigProbe get() = assembly.probes.deviceConfigProbe
    val r22DisableReport get() = assembly.probes.r22DisableReport
    val connectedPeripheralAddress get() = assembly.probes.connectedPeripheralAddress
    val lastDeviceAddress get() = assembly.link.lastDeviceAddress

    /** The signal of the link that is up, in dBm, and how many seconds ago it was read. Null before a link's first reading. */
    fun linkSignal(): Pair<Int, Long>? = assembly.history.lastRssiDbm?.let {
        it to ((assembly.diagnostics.diagnosticElapsedClock() - assembly.history.lastRssiAtMs) / 1000L).coerceAtLeast(0L)
    }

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
    internal val linkIdentityRevision get() = assembly.diagnostics.linkIdentityRevision
    internal val backgroundHistoryReconnect get() = assembly.history.backgroundHistoryReconnect
    internal val capturePriority get() = assembly.history.capturePriority
    var onSerial: ((String) -> Unit)?
        get() = assembly.diagnostics.onSerial
        set(value) { assembly.diagnostics.onSerial = value }
    var onSerialWithOrigin: ((String, SerialOrigin) -> Unit)?
        get() = assembly.diagnostics.onSerialWithOrigin
        set(value) { assembly.diagnostics.onSerialWithOrigin = value }
    val activeDeviceIsWhoop get() = assembly.capture.activeDeviceIsWhoop
    val ecgCaptureLifecycleState get() = assembly.projection.ecgCaptureLifecycleState
    internal val strapOperationalTruth get() = assembly.projection.strapOperationalTruth
    internal val imuSession get() = assembly.capture.imuSession
    internal val claspEcg get() = assembly.capture.claspEcg
    internal val mgRecon get() = assembly.capture.mgRecon
    val ecgMayBeRunning get() = assembly.capture.ecgMayBeRunning
    val broadcastSwitch: kotlinx.coroutines.flow.StateFlow<StrapSwitch> get() = assembly.sharing.broadcastSwitch
    val hrServiceSwitch: kotlinx.coroutines.flow.StateFlow<StrapSwitch> get() = assembly.sharing.serviceSwitch
    val whoop5VariantFlow get() = assembly.probes.whoop5VariantFlow
    val ecgRawDataGate get() = assembly.probes.ecgRawDataGate
    internal var historyCore: HistoryCore
        get() = assembly.history.core
        set(value) { assembly.history.core = value }

    internal fun selectWhoopTarget(id: String, address: String?, repointSamples: Boolean) = assembly.selectWhoopTarget(id, address, repointSamples)
    fun clearStrapChoice() = assembly.clearStrapChoice()
    fun answerClockQuestion(set: Boolean) = assembly.answerClockQuestion(set)
    fun publishExternalLiveHr(hr: Int, rr: List<Int>, contact: com.noop.protocol.StandardHrContact? = null) =
        assembly.publishExternalLiveHr(hr, rr, contact)
    fun publishExternalBattery(pct: Int?) = assembly.publishExternalBattery(pct)
    fun publishExternalLinkEnded() = assembly.publishExternalLinkEnded()
    fun setConnectionPriorityManagement(enabled: Boolean, idleThrottleBatteryPct: Int, escalateForLiveHr: Boolean = false) =
        assembly.setConnectionPriorityManagement(enabled, idleThrottleBatteryPct, escalateForLiveHr)
    fun setFastLinkPhy(enabled: Boolean) = assembly.setFastLinkPhy(enabled)
    fun setLowBatteryOffloadThrottle(thresholdPct: Int) = assembly.setLowBatteryOffloadThrottle(thresholdPct)
    fun setLowRefreshMode(enabled: Boolean) = assembly.setLowRefreshMode(enabled)
    fun setPauseCaptureOnPowerSave(enabled: Boolean, thresholdPct: Int) = assembly.setPauseCaptureOnPowerSave(enabled, thresholdPct)
    fun startGroundTruthImuCapture(sessionId: String, wanted: () -> Boolean = { true }): Boolean =
        assembly.startGroundTruthImuCapture(sessionId, wanted)
    fun stopGroundTruthImuCapture(sessionId: String) = assembly.stopGroundTruthImuCapture(sessionId)
    fun finishGroundTruthImuCapture(sessionId: String) = assembly.finishGroundTruthImuCapture(sessionId)
    internal fun linkLedger(): List<LinkTransitionResult> = assembly.linkLedger()
    fun onBondStateChanged(previous: Int, current: Int, address: String?, reason: Int? = null) =
        assembly.onBondStateChanged(previous, current, address, reason)
    fun historyOffloadLedgerReader(): com.noop.ble.offload.HistoryOffloadLedgerReader = assembly.historyOffloadLedgerReader()
    fun exportHistoryOffloadLedgerJson(): String = assembly.exportHistoryOffloadLedgerJson()
    internal fun awaitDiagnosticWrites() = assembly.awaitDiagnosticWrites()
    internal fun activeLinkLedgerSnapshot(): com.noop.ble.ledger.LinkLedgerRecord? = assembly.activeLinkLedgerSnapshot()
    internal fun selectedStrapLastLink(address: String?): com.noop.ble.ledger.LinkLedgerRecord? = assembly.selectedStrapLastLink(address)
    fun exportLinkLedgerJson(): String = assembly.exportLinkLedgerJson()
    fun linkIdentitySnapshot(): LinkIdentitySnapshot? = assembly.linkIdentitySnapshot()
    internal fun recentLinkLedgerRecords(limit: Int = 500): List<com.noop.ble.ledger.LinkLedgerRecord> = assembly.recentLinkLedgerRecords(limit)
    internal fun cancelR22EnableBurst() = assembly.cancelR22EnableBurst()
    fun connect(model: WhoopModel = WhoopModel.WHOOP4) = radio { assembly.connect(model) }
    fun connectFromSystem(model: WhoopModel = WhoopModel.WHOOP4) = radio { assembly.connectFromSystem(model) }
    fun disconnect() = assembly.disconnect()
    internal fun disconnectSelectedLink() = assembly.disconnectSelectedLink()
    fun onBluetoothRadioOff() = assembly.onBluetoothRadioOff()
    internal fun onCompanionAppeared(address: String, model: WhoopModel, stillAllowed: () -> Boolean, onAttemptStarted: () -> Unit = {}) =
        radio { assembly.onCompanionAppeared(address, model, stillAllowed, onAttemptStarted) }
    fun salvageProbeIfBondLoopPaused() = radio { assembly.salvageProbeIfBondLoopPaused() }
    fun standingConnectWhilePausedIfDue() = radio { assembly.standingConnectWhilePausedIfDue() }
    fun prepareForModelSwitch() = assembly.prepareForModelSwitch()
    fun prepareForPresentScan(model: WhoopModel) = radio { assembly.prepareForPresentScan(model) }
    fun releaseStrap() = assembly.releaseStrap()
    fun setActiveDeviceId(id: String) = assembly.setActiveDeviceId(id)
    internal fun commitActiveSelection(id: String, isWhoop: Boolean?) = assembly.commitActiveSelection(id, isWhoop)
    internal fun publishCommittedSampleIds(id: String) = assembly.publishCommittedSampleIds(id)
    internal fun hasCaptureAliasFor(owner: String) = assembly.hasCaptureAliasFor(owner)
    internal fun interruptedAlias(new: String, address: String): String? = assembly.interruptedAlias(new, address)
    internal suspend fun prepareCaptureSelection(aliasFrom: String?, new: String, pin: String?): Boolean =
        assembly.prepareCaptureSelection(aliasFrom, new, pin)
    internal fun liveAliasAddress(old: String, new: String): String? = assembly.liveAliasAddress(old, new)
    internal suspend fun migrateVerifiedIdentity(old: String, new: String, address: String): Boolean =
        assembly.migrateVerifiedIdentity(old, new, address)
    internal suspend fun rollbackCaptureSelection(new: String) = assembly.rollbackCaptureSelection(new)
    internal fun finishVerifiedAlias(new: String) = assembly.finishVerifiedAlias(new)
    fun setWhoopIsActiveDevice(active: Boolean) = assembly.setWhoopIsActiveDevice(active)
    fun scanForWhoops(model: WhoopModel) = radio { assembly.scanForWhoops(model) }
    fun stopWhoopScan() = assembly.stopWhoopScan()
    fun reconnectToAddress(address: String, model: WhoopModel) = radio { assembly.reconnectToAddress(address, model) }
    fun send(cmd: CommandNumber, payload: ByteArray = byteArrayOf(0), withResponse: Boolean = false): Boolean =
        assembly.send(cmd, payload, withResponse)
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
    internal fun refreshOperationalEnvironment() = assembly.refreshOperationalEnvironment()
    internal fun reconnectSelectedStrap() = radio { assembly.reconnectSelectedStrap() }
    internal fun reconnectForCapture(screen: CaptureScreen) = radio {
        if (assembly.writerAdmission != null) assembly.reconnectForCapture(screen)
    }
    internal fun cancelCaptureReplacement(screen: CaptureScreen? = null) = assembly.cancelCaptureReplacement(screen)
    fun ecgStartCapture() = assembly.ecgStartCapture()
    fun ecgStopCapture(reportsResult: Boolean = true) = assembly.ecgStopCapture(reportsResult)
    fun probeFeatureFlags() = assembly.probeFeatureFlags()
    fun clearFeatureFlagProbe() = assembly.clearFeatureFlagProbe()
    fun probeDeviceConfigValues() = assembly.probeDeviceConfigValues()
    fun clearDeviceConfigProbe() = assembly.clearDeviceConfigProbe()
    fun readDisIdentity(): Boolean = assembly.readDisIdentity()
    fun refreshBattery() = assembly.refreshBattery()
    fun askStrapAlarm() = assembly.askStrapAlarm()
    internal fun strapAlarmTapped(wake: StrapWake) = assembly.strapAlarmTapped(wake)
    fun phoneAlarmTapped() = assembly.phoneAlarmTapped()
    fun answerStrapAlarm(strap: String?, isYes: Boolean) = assembly.answerStrapAlarm(strap, isYes)
    fun strapAlarmIsFor(strap: String?) = assembly.strapAlarmIsFor(strap)
    fun lookAtStrapAlarm() = assembly.lookAtStrapAlarm()
    internal val strapAlarmSaid: kotlinx.coroutines.flow.StateFlow<StrapAlarmSaid?> get() = assembly.commands.strapAlarm.said
    fun resetReconnectBackoff() = assembly.resetReconnectBackoff()
    fun clearPairingHintForUserConnect() = assembly.clearPairingHintForUserConnect()
    fun startRealtime() = assembly.startRealtime()
    fun stopRealtime() = assembly.stopRealtime()
    fun setKeepStreamForData(keep: Boolean) = assembly.setKeepStreamForData(keep)
    fun setBroadcastHr(on: Boolean) = assembly.setBroadcastHr(on)
    fun readStrapSharingState() = assembly.readStrapSharingState()
    fun setStandardHrService(on: Boolean) = assembly.setStandardHrService(on)
    fun whoop5Variant(): Whoop5Variant = assembly.whoop5Variant()
    fun setEcgRawDataGate(on: Boolean) = assembly.setEcgRawDataGate(on)
    fun clearEcgRawDataGate() = assembly.clearEcgRawDataGate()
    fun enableWhoop5DeepData() = assembly.enableWhoop5DeepData()
    fun disableWhoop5DeepData() = assembly.disableWhoop5DeepData()
    fun clearR22DisableReport() = assembly.clearR22DisableReport()
    fun syncNow() = assembly.syncNow()
    fun refreshPersistedSyncHold() = assembly.refreshPersistedSyncHold()
    suspend fun clearStuckSyncHold(): Boolean = assembly.clearStuckSyncHold()
    fun onForeground() = assembly.onForeground()
    fun abortBackfill() = assembly.abortBackfill()
    internal suspend fun sendHistoryAck(payload: com.noop.ble.offload.Ack23Payload): com.noop.ble.offload.AckDisposition =
        assembly.sendHistoryAck(payload)
    internal fun noteScore(deviceId: String, scoring: com.noop.ble.control.StrapOperationalTruth.Scoring) =
        assembly.noteScore(deviceId, scoring)
    fun shutdown() = assembly.shutdown()
    fun logIdentity(line: String) = assembly.logIdentity(line)
    fun setDetailedCapture(enabled: Boolean) = assembly.setDetailedCapture(enabled)
    fun externalLog(s: String, domain: com.noop.testcentre.TestDomain? = null) = assembly.externalLog(s, domain)
    fun exportLogLines(): List<String> = assembly.exportLogLines()
    fun exportLogText(): String = assembly.exportLogText()
}
