import Foundation
@preconcurrency import CoreBluetooth
import StrandAnalytics
import WhoopProtocol
import WhoopStore
import StrandCore

/// Thin `@MainActor` facade over `BleCentralSession`, `BleGattTransport`, and `WhoopOffloadCoordinator`.
/// Owns the single `BLEDelegateRelay` event funnel and enforces the `GooseBleSendPolicy` / fixed-frame write gate.
@MainActor
public final class BLEManager: NSObject, ObservableObject, BLERelayTarget {
    static let restoreID = BleCentralSession.restoreID
    static let lastConnectedPeripheralKey = BleCentralSession.lastConnectedPeripheralKey

    public let state: LiveState
    let centralSession: BleCentralSession
    let gatt: BleGattTransport
    let offload: WhoopOffloadCoordinator

    // No new scan, delegate, notification subscription or command path.
    private(set) lazy var ecgRecording = MGECGRecordingOwner(
        link: { [weak self] in self?.ecgLink },
        lease: { [weak self] in
            guard let self, centralSession.whoopIsActiveDevice, r22DisableRun == nil else { return nil }
            return offload.ecgLease
        },
        linkedDeviceMatches: { [weak self] in self?.offload.isOfLinkedStrap == true },
        write: { [weak self] step in
            guard let self, ecgLink != nil, let command = WhoopCommand(rawValue: step.opcode),
                  EcgControlPlan.cleanup.contains(step) || offload.isOfLinkedStrap else { return nil }
            return transmit(command, payload: step.payload, writeType: .withResponse, ecg: step)
        },
        save: { [weak self] lease, row, packets in
            guard let self else { throw GooseWriterAdmission.Refusal.stale }
            try await offload.saveECG(lease, row: row, packets: packets)
        }
    )

    private var ecgLink: MGECGRecordingOwner.Link? {
        guard !sampleIntakePaused, state.connected,
              let peripheral = centralSession.peripheral, peripheral.state == .connected,
              gatt.connectHandshakeDone,
              let command = gatt.cmdCharacteristic, command.uuid == BleGattTransport.whoop5CmdWriteChar,
              command.properties.contains(.write),
              BleGattTransport.whoop5NotifyChars.prefix(3).allSatisfy({ uuid in
                  gatt.whoop5NotifyCharacteristics.contains { $0.uuid == uuid && $0.isNotifying }
              }) else { return nil }
        return .init(peripheral: peripheral.identifier, generation: centralSession.connectGeneration,
                     variant: gatt.whoop5Variant, encrypted: state.encryptedBond, proven: state.bondIsProven)
    }

    private lazy var bleRelay = BLEDelegateRelay(target: self)
    private var historicalAckLogCounter = 0

    @Published public private(set) var connectedPeripheralUUID: String?
    @Published private(set) var offloadFreshness: GooseOffloadLedger.Freshness = .unknown

    var onSerialIdentityAdopted: ((String) -> Void)? {
        get { offload.onSerialIdentityAdopted }
        set { offload.onSerialIdentityAdopted = newValue }
    }

    var sampleIntakePaused: Bool {
        get { centralSession.sampleIntakePaused }
        set {
            if newValue { ecgRecording.sourceEnding() }
            centralSession.sampleIntakePaused = newValue
            offload.sampleIntakePaused = newValue
            if !newValue { gatt.sampleEnded() }
            ecgRecording.reconcile()
        }
    }

    var ackSettleTimeout: Duration {
        get { gatt.ackSettleTimeout }
        set { gatt.ackSettleTimeout = newValue }
    }

    private var selectedModel: WhoopModel { centralSession.selectedModel }
    private var r22DisableRun: R22DisableReport? { gatt.r22DisableRun }

    public convenience init(state: LiveState, deviceId: String = "my-whoop") {
        self.init(state: state, deviceId: deviceId, collector: nil)
    }

    init(state: LiveState, deviceId: String = "my-whoop", collector: Collector?) {
        self.state = state
        let logger: (String) -> Void = { line in Self.appendLog(line, to: state) }
        let gatt = BleGattTransport(state: state, log: logger)
        let central = BleCentralSession(state: state, log: logger)
        let offload = WhoopOffloadCoordinator(state: state, gatt: gatt, deviceId: deviceId, collector: collector, log: logger)
        self.gatt = gatt; self.centralSession = central; self.offload = offload
        super.init()
        wireModules()
        gatt.attachRelay(bleRelay)
        central.startCentral(delegate: bleRelay)
    }

    @MainActor
    private static func appendLog(_ line: String, to state: LiveState) {
        let clock = state.sessionClock.snapshot()
        let stamp = GooseFormat.clock24Seconds(clock.epochSeconds, clock.zone)
        state.append(log: "[\(stamp)] \(line)")
    }

    private func wireModules() {
        centralSession.gatt = gatt
        centralSession.offload = offload
        gatt.central = centralSession
        gatt.offload = offload
        offload.central = centralSession

        centralSession.onConnectedPeripheralUUIDChanged = { [weak self] uuid in self?.connectedPeripheralUUID = uuid }
        offload.onOffloadFreshnessChanged = { [weak self] f in self?.offloadFreshness = f }

        gatt.onECGFrame = { [weak self] in self?.ecgRecording.receive($0) }
        offload.ecgBlocksTransfer = { [weak self] in self?.ecgRecording.blocksTransfer == true }
        offload.beforeDeviceChange = { [weak self] in self?.ecgRecording.sourceEnding() }
        gatt.onSend = { [weak self] in self?.send($0, payload: $1, writeType: $2) ?? false }
        offload.onSend = { [weak self] in self?.send($0, payload: $1, writeType: $2) ?? false }
        gatt.router.onSyncTrigger = { [weak self] in self?.offload.requestSync(.strap) }
        gatt.router.onStrapSerial = { [weak self] serial in self?.gatt.noteHarvardSerial(serial) }
    }

    // MARK: - BLEDelegateRelay Funnel

    func handleBleEvent(_ event: BleEvent) {
        defer { ecgRecording.reconcile() }
        switch event {
        case .state(let st, let auth):
            centralSession.handleStateUpdate(st, authorization: auth)
        case .restore(let snapshots):
            centralSession.handleRestore(snapshots)
        case .discover(let snap, let adv, let rssi):
            centralSession.handleDiscover(snap, advertisement: adv, rssi: rssi)
        case .connect(let snap):
            centralSession.handleConnect(snap)
        case .failToConnect(let id, let error):
            centralSession.handleFailToConnect(id, error: error)
        case .disconnect(let id, let error):
            centralSession.handleDisconnect(id, error: error)
        case .rssi(let id, let rssi, let error):
            gatt.handleReadRSSI(peripheralID: id, rssi: rssi, error: error)
        case .services(let id, let serviceUUIDs, let error):
            guard id == centralSession.peripheral?.identifier else { return }
            gatt.handleServicesDiscovered(peripheralID: id, serviceUUIDStrings: serviceUUIDs, error: error)
        case .characteristics(let id, let serviceUUID, let chars, let error):
            guard id == centralSession.peripheral?.identifier else { return }
            if let p = bleRelay.peripheral(id: id) ?? centralSession.peripheral {
                peripheral(p, didDiscoverCharacteristicsFor: serviceUUID, chars: chars, error: error)
            }
        case .wrote(let id, let charUUID, let error):
            guard id == centralSession.peripheral?.identifier else { return }
            gatt.handleWroteValue(peripheralID: id, characteristicUUID: charUUID, error: error,
                                  lastBondedPeripheralUUID: centralSession.lastBondedPeripheralUUID)
        case .value(let id, let charUUID, let bytes, let error):
            gatt.handleUpdatedValue(peripheralID: id, characteristicUUID: charUUID, bytes: bytes, error: error)
        case .notifyState(let id, let charUUID, let isNotifying, let error):
            guard id == centralSession.peripheral?.identifier else { return }
            gatt.handleUpdatedNotificationState(characteristicUUID: charUUID, isNotifying: isNotifying, error: error)
        }
    }

    // MARK: - Single Write Gate (D0 / D43)

    /// False when the command did not leave the phone.
    @discardableResult
    public func send(_ command: WhoopCommand, payload: [UInt8] = [0x00],
                     writeType: CBCharacteristicWriteType = .withoutResponse) -> Bool {
        transmit(command, payload: payload, writeType: writeType, ecg: nil) != nil
    }

    private func transmit(_ command: WhoopCommand, payload: [UInt8], writeType: CBCharacteristicWriteType,
                          ecg: EcgControlPlan.Command?) -> UInt8? {
        switch CheckedBleWriter.send(command, payload: payload, writeType: writeType, ecg: ecg,
                                     disableRunInFlight: r22DisableRun != nil, gatt: gatt) {
        case .refused(let reason):
            log("send(\(command.label)) refused — \(reason)")
            return nil
        case .skipped:
            return nil
        case .sent(let prepared):
            if prepared.isHistoricalAck {
                historicalAckLogCounter += 1
                if historicalAckLogCounter == 1 || historicalAckLogCounter.isMultiple(of: 25) {
                    log("→ \(command.label) ack #\(historicalAckLogCounter) (puffin)")
                }
            } else {
                log(prepared.logLine)
            }
            return prepared.sequence
        }
    }

    private func peripheral(_ peripheral: CBPeripheral,
                            didDiscoverCharacteristicsFor serviceUUID: String,
                            chars: [BleCharacteristicSnapshot],
                            error: BleErrorSnapshot?) {
        if let error {
            log("Characteristic discovery failed for \(serviceUUID): \(error.localizedDescription)")
            return
        }
        gatt.retainDiscoveredCharacteristics(peripheralID: peripheral.identifier, chars: chars)
        for c in chars {
            switch CBUUID(string: c.uuidString) {
            case BleGattTransport.cmdWriteChar:
                guard let target = bleRelay.characteristic(peripheralID: peripheral.identifier, uuidString: c.uuidString) else { continue }
                log("Bonding: confirmed write GET_BATTERY_LEVEL to 61080002")
                CheckedBleWriter.sendWhoop4Bond(to: peripheral, characteristic: target, gatt: gatt)
            case BleGattTransport.whoop5CmdWriteChar:
                guard let target = bleRelay.characteristic(peripheralID: peripheral.identifier, uuidString: c.uuidString) else { continue }
                let helloUserAsked = gatt.helloRetryRequested
                gatt.helloRetryRequested = false
                let helloSuppressed = HelloSuppressionStore.suppressed(peripheral.identifier.uuidString)
                if !shouldSendClientHello(suppressedForDevice: helloSuppressed, userInitiated: helloUserAsked) {
                    log("WHOOP 5/MG: CLIENT_HELLO suppressed for this strap - it was never acknowledged and the write is what drops the link. Staying on live HR (not fully paired).")
                    state.pairingHint = BondRefusalGiveUp.helloSuppressedHint()
                    gatt.scheduleUnbondedDisRead()
                } else {
                    CheckedBleWriter.sendWhoop5Hello(for: selectedModel.deviceFamily, to: peripheral, characteristic: target, gatt: gatt) {
                        log("WHOOP 5/MG: writing CLIENT_HELLO to fd4b0002 with response (to trigger bonding, experimental).")
                        state.pairingHint = nil
                        gatt.clientHelloWriteAt = state.linkTime
                    }
                }
            default:
                break
            }
        }
    }

    private func log(_ s: String) { Self.appendLog(s, to: state) }

    // MARK: - Public & Internal Facade Forwarding

    public func connect(model: WhoopModel = .persisted, byUser: Bool = true) { centralSession.connect(model: model, byUser: byUser) }
    public func disconnect() { ecgRecording.sourceEnding(); centralSession.disconnect() }
    public func forgetDevice(_ peripheralId: String?) { ecgRecording.sourceEnding(); centralSession.forgetDevice(peripheralId) }
    public func setPreferredPeripheral(_ uuidString: String?) { centralSession.setPreferredPeripheral(uuidString) }
    public func setWhoopIsActiveDevice(_ active: Bool) {
        if !active { ecgRecording.sourceEnding() }
        centralSession.setWhoopIsActiveDevice(active)
    }
    public func look() { centralSession.look() }
    public func stopLooking() { centralSession.stopLooking() }
    func picked(_ strap: NearbyStrap) { centralSession.picked(strap) }

    public func setActiveDeviceId(_ id: String) { offload.setActiveDeviceId(id) }
    public func syncNow() { offload.syncNow() }
    public func abortBackfill() { offload.abortBackfill() }
    public var hasPersistedSyncHold: Bool { offload.hasPersistedSyncHold }
    public func refreshPersistedSyncHold() { offload.refreshPersistedSyncHold() }
    @discardableResult public func clearStuckSyncHold() async -> Bool { await offload.clearStuckSyncHold() }
    public func armPendingManualSync() { offload.armPendingManualSync() }
    public func pruneRaw() { offload.pruneRaw() }
    public func storageStats() async -> (decodedRows: Int, rawBatches: Int, rawBytes: Int)? { await offload.storageStats() }
    public func captureRawAccel(seconds: TimeInterval = 30) { offload.captureRawAccel(seconds: seconds) }
    @discardableResult public func startGroundTruthRawCapture(sessionId: String) -> Bool { offload.startGroundTruthRawCapture(sessionId: sessionId) }
    public func stopGroundTruthRawCapture() async { await offload.stopGroundTruthRawCapture() }
    public func groundTruthHistoryCSV(from: Int, to: Int) async -> Data { await offload.groundTruthHistoryCSV(from: from, to: to) }
    func bootstrapStore() async { await offload.bootstrapStore() }
    func pausePersistenceForSample() { offload.pausePersistenceForSample() }
    func flushStandardHRForLifecycle(reason: LivePersistTrace.StandardHRFlushReason) async { await offload.flushStandardHRForLifecycle(reason: reason) }
    public func setLowBatteryOffloadThrottle(_ thresholdPct: Int) { offload.setLowBatteryOffloadThrottle(thresholdPct) }
    public func setLowRefreshMode(_ enabled: Bool) { offload.setLowRefreshMode(enabled) }

    /// The user's answer to `LiveState.clockQuestion`.
    public func answerClockQuestion(set agrees: Bool) { gatt.clock.answerQuestion(set: agrees) }
    public func refreshBattery() { gatt.refreshBattery() }
    var canBuzzOnce: Bool {
        gatt.alarmStrapId != nil && !Self.oneShotBuzzUsesAlarm(family: gatt.alarmStrapKind)
    }
    enum BuzzOutcome { case submitted, refused, unavailable, failed }
    func buzzOnce(reason: GooseDoseReminders.Kind, source: String, generation: UInt64, model: GooseAppModel) -> BuzzOutcome {
        guard reason.isWrist, GooseDoseReminders.live(model), model.store.admission.isCurrent(generation),
              GooseDoseReminders.shared.enabled.contains(reason) else { return .refused }
        guard model.strap?.ble === self, canBuzzOnce, gatt.alarmStrapId == source else { return .unavailable }
        let clock = model.sessionSnapshot()
        let policy = SedentaryConfig(enabled: true, notificationsMasterOn: true, activeHoursEnabled: false, quietHoursEnabled: true)
        guard SedentaryDetector.mayBuzz(policy, worn: state.worn, boutEndEpochSec: Int(clock.epochSeconds),
                                        tzOffsetSec: clock.offsetSeconds) else { return .refused }
        return gatt.buzzOnce(for: source) ? .submitted : .failed
    }
    public func buzzTimeNow(is24h: Bool = false, at date: Date? = nil) { gatt.buzzTimeNow(is24h: is24h, at: date) }
    public func disableWhoop5DeepData() {
        guard !ecgRecording.blocksTransfer else { return }
        gatt.disableWhoop5DeepData()
    }
    public func clearR22DisableReport() { gatt.clearR22DisableReport() }

    // MARK: - Test Forwarding Seams
    func settleCommandWriteReceipt(success: Bool) { gatt.settleCommandWriteReceipt(success: success) }
    func prepareOffloadSettleForTest(key: GooseOffloadLedger.Key, session: UUID, generation: UInt64, coverage: GooseHistoryAckCoverage, ledger: GooseOffloadLedger = .shared) async throws {
        try await offload.prepareOffloadSettleForTest(key: key, session: session, generation: generation, coverage: coverage, ledger: ledger)
    }
    func enqueueHistoryAckForTest(session: UUID) { offload.enqueueHistoryAckForTest(session: session) }
    func completeBackfillSettleForTest(ledger: GooseOffloadLedger = .shared) async {
        await offload.completeBackfillSettleForTest(ledger: ledger)
    }
    @discardableResult func seedLastSyncFromActiveStrap(rows: [PairedDevice], peripheralId: String? = nil, defaults: UserDefaults = .standard) -> Double? {
        offload.seedLastSyncFromActiveStrap(rows: rows, peripheralId: peripheralId, defaults: defaults)
    }
    static func persistReconnectIntent(_ uuid: UUID, generation: UInt64?, admission: GooseWriterAdmission? = nil, defaults: UserDefaults = .standard) {
        BleCentralSession.persistReconnectIntent(uuid, generation: generation, admission: admission, defaults: defaults)
    }
    nonisolated static func reassemble(_ bytes: [UInt8], characteristic: CBUUID, family: DeviceFamily, using reassemblers: inout [CBUUID: Reassembler]) -> [[UInt8]] {
        BleGattTransport.reassemble(bytes, characteristic: characteristic, family: family, using: &reassemblers).filter { !$0.isEmpty }
    }
    nonisolated static func restoredPeripheralIndex(_ identifiers: [UUID], preferred: UUID?) -> Int? { BleCentralSession.restoredPeripheralIndex(identifiers, preferred: preferred) }
    nonisolated static func takeRestoredPeripheral<Peripheral>(_ pending: inout Peripheral?, centralState: CBManagerState) -> Peripheral? { BleCentralSession.takeRestoredPeripheral(&pending, centralState: centralState) }
    nonisolated static func shouldRouteWhoop5Notification(_ frame: [UInt8], commandReady: Bool) -> Bool { BleGattTransport.shouldRouteWhoop5Notification(frame, commandReady: commandReady) }
    nonisolated static func oneShotBuzzUsesAlarm(family: DeviceFamily) -> Bool { BleGattTransport.oneShotBuzzUsesAlarm(family: family) }
    nonisolated static func whoop5SetClockPayload(epochMs: Int64 = GooseClock.live().nowMs()) -> [UInt8] { BleGattTransport.whoop5SetClockPayload(epochMs: epochMs) }
}

/// Single write choke point for `CBPeripheral.writeValue`: every command write unconditionally passes through
/// `GooseBleSendPolicy.refusal(...)`, and the only two pre-session handshake writes are the fixed WHOOP 4.0
/// `GET_BATTERY_LEVEL` bond frame and the WHOOP 5/MG `clientHello` frame.
@MainActor
private enum CheckedBleWriter {
    enum SendResult {
        case refused(String)
        case skipped
        case sent(BleGattTransport.PreparedWrite)
    }

    static func send(
        _ command: WhoopCommand,
        payload: [UInt8],
        writeType: CBCharacteristicWriteType,
        ecg: EcgControlPlan.Command?,
        disableRunInFlight: Bool,
        gatt: BleGattTransport
    ) -> SendResult {
        let verifiedDisable = FeatureFlagWriteGate.admitsDisableWrite(
            opcode: command.rawValue,
            payload: payload,
            disableRunInFlight: disableRunInFlight
        )
        if let reason = GooseBleSendPolicy.refusal(
            opcode: command.rawValue,
            gates: .current,
            isVerifiedDisableWrite: verifiedDisable
        ) {
            return .refused(reason)
        }
        guard let prepared = gatt.prepareSend(command, payload: payload, writeType: writeType, ecg: ecg) else {
            return .skipped
        }
        prepared.peripheral.writeValue(Data(prepared.frame), for: prepared.characteristic, type: writeType)
        return .sent(prepared)
    }

    static func sendWhoop4Bond(to peripheral: CBPeripheral, characteristic: CBCharacteristic, gatt: BleGattTransport) {
        let bondFrame = WhoopCommand.getBatteryLevel.frame(seq: gatt.nextSeq(), payload: [0x00])
        gatt.trackCommandWrite(writeType: .withResponse)
        peripheral.writeValue(Data(bondFrame), for: characteristic, type: .withResponse)
    }

    @discardableResult
    static func sendWhoop5Hello(
        for family: DeviceFamily,
        to peripheral: CBPeripheral,
        characteristic: CBCharacteristic,
        gatt: BleGattTransport,
        beforeWrite: () -> Void
    ) -> Bool {
        guard let hello = family.clientHello else { return false }
        beforeWrite()
        gatt.trackCommandWrite(writeType: .withResponse)
        peripheral.writeValue(Data(hello), for: characteristic, type: .withResponse)
        return true
    }
}
