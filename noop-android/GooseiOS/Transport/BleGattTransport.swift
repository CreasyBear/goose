import Foundation
@preconcurrency import CoreBluetooth
import WhoopProtocol
import WhoopStore
import StrandCore

/// Owns GATT UUIDs, characteristic discovery/subscription state, frame reassembly,
/// command framing/allowlist, write receipts, R22 disable verification, keep-alive,
/// DIS identity reads, live HR/RR parsing, and haptic buzz scheduling.
@MainActor
final class BleGattTransport {
    // MARK: GATT UUIDs
    static let customService   = CBUUID(string: "61080001-8d6d-82b8-614a-1c8cb0f8dcc6")
    static let whoop5Service   = CBUUID(string: "fd4b0001-cce1-4033-93ce-002d5875f58a")
    static let cmdWriteChar    = CBUUID(string: "61080002-8d6d-82b8-614a-1c8cb0f8dcc6")
    static let cmdNotifyChar   = CBUUID(string: "61080003-8d6d-82b8-614a-1c8cb0f8dcc6")
    static let eventNotifyChar = CBUUID(string: "61080004-8d6d-82b8-614a-1c8cb0f8dcc6")
    static let dataNotifyChar  = CBUUID(string: "61080005-8d6d-82b8-614a-1c8cb0f8dcc6")
    static let whoop5CmdWriteChar = CBUUID(string: "fd4b0002-cce1-4033-93ce-002d5875f58a")
    static let whoop5CmdNotifyChar = CBUUID(string: "fd4b0003-cce1-4033-93ce-002d5875f58a")
    static let whoop5EventNotifyChar = CBUUID(string: "fd4b0004-cce1-4033-93ce-002d5875f58a")
    static let whoop5DataNotifyChar = CBUUID(string: "fd4b0005-cce1-4033-93ce-002d5875f58a")
    /// It can carry something else than frames.
    static let whoop5UnnamedNotifyChar = CBUUID(string: "fd4b0007-cce1-4033-93ce-002d5875f58a")
    static let whoop5NotifyChars: [CBUUID] = [
        whoop5CmdNotifyChar,
        whoop5EventNotifyChar,
        whoop5DataNotifyChar,
        whoop5UnnamedNotifyChar,
    ]

    static func frameOrigin(for characteristic: CBUUID) -> StrapFrameOrigin {
        switch characteristic {
        case dataNotifyChar, whoop5DataNotifyChar:
            return .dataChannel
        case eventNotifyChar, whoop5EventNotifyChar:
            return .eventChannel
        case cmdNotifyChar, whoop5CmdNotifyChar:
            return .commandChannel
        case whoop5UnnamedNotifyChar:
            return .auxChannel
        default:
            return .unknown
        }
    }
    static let heartRateService = CBUUID(string: "180D")
    static let heartRateChar    = CBUUID(string: "2A37")
    static let batteryService   = CBUUID(string: "180F")
    static let batteryChar      = CBUUID(string: "2A19")
    static let disService       = CBUUID(string: "180A")
    static let disSerialChar    = CBUUID(string: "2A25")
    static let disHwRevChar     = CBUUID(string: "2A27")
    static let disFwRevChar     = CBUUID(string: "2A26")
    static let disManufacturerChar = CBUUID(string: "2A29")
    static let disModelNumberChar  = CBUUID(string: "2A24")
    static let disSwRevChar     = CBUUID(string: "2A28")
    static let disChars: Set<CBUUID> = [
        disSerialChar, disHwRevChar, disFwRevChar,
        disManufacturerChar, disModelNumberChar, disSwRevChar,
    ]

    nonisolated static let keepAliveIntervalSeconds = 30
    nonisolated static let whoop5BatteryReadMinIntervalSeconds: TimeInterval = 60
    nonisolated static let rssiReadIntervalSeconds: TimeInterval = 60
    nonisolated static let unbondedDisReadDelay: TimeInterval = 3.0
    nonisolated static let deepPacketLiveCooldownSeconds: TimeInterval = 10
    private static let r22DisableStepTimeout: TimeInterval = 8
    private static let r22ProbeWaiting = "__waiting__"

    private let state: LiveState
    let router: FrameRouter
    private let log: (String) -> Void
    private weak var relay: BLEDelegateRelay?

    // Characteristics
    var cmdCharacteristic: CBCharacteristic? {
        didSet {
            if oldValue !== cmdCharacteristic { commandWriteReceipts = GooseCommandWriteReceipts() }
        }
    }
    var cmdNotifyCharacteristic: CBCharacteristic?
    var eventNotifyCharacteristic: CBCharacteristic?
    var dataNotifyCharacteristic: CBCharacteristic?
    var heartRateCharacteristic: CBCharacteristic?
    var batteryCharacteristic: CBCharacteristic?
    var disSerialCharacteristic: CBCharacteristic?
    var disHwRevCharacteristic: CBCharacteristic?
    var disExtraCharacteristics: [CBCharacteristic] = []
    var whoop5NotifyCharacteristics: [CBCharacteristic] = []

    var reassemblers: [CBUUID: Reassembler] = [:]
    /// Values of the strap's own channels that Bluetooth said came, without what was in them.
    private var lostValues = 0
    private var sawValueOfEndedLink = false
    var seq: UInt8 = 0
    private var questions = GooseStrapQuestions()
    var didBond = false
    var helloRetryRequested = false
    var clientHelloWriteAt: Date?
    var whoop5SessionStarted = false
    var connectHandshakeDone = false
    var cmdNotifyConfirmedActive = false
    var connectSettledSignaled = false
    var restoreNeedsResubscribe = false

    // DIS identity
    var disRead = false
    var disSerial: String?
    var disHwRev: String?
    var disFirmware: String?
    private var harvardSerialGate = RepeatedSerialGate()
    private var harvardSerialConfirmed: String?

    // Keep-alive
    var lastDataAt = Date.distantPast
    private var lastBatteryReadAt: Date?
    private var lastRssiReadAt: Date?
    private var keepAliveTick = 0
    let clock: StrapClock

    // Link accounting
    var inboundFrames = 0
    var inboundBytes = 0
    var cmdChannelFrames = 0
    var rssiReads = 0
    var rssiWorstDbm: Int?
    var rssiSumDbm = 0
    var lastRssiDbm: Int?
    var lastRssiAt: DispatchTime?
    var linkUpSince: DispatchTime?
    private var lastStandardHRLogAt: Date?
    private var heartRateReadability = LiveHeartRateReadability()
    private var lastLoggedHRContact: StandardHRContact?

    // Write receipts & history ack coverage
    var commandWriteReceipts = GooseCommandWriteReceipts()
    /// The last request for history, in the same queue. An answer to an older one is for nobody.
    private var historyRequest: UUID?
    /// The last command that changes the strap's alarm, in the same queue.
    private var alarmWrite: UUID?
    var offloadAckCoverage = GooseHistoryAckCoverage()
    var pendingAckWaiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    var ackSettleTimeout: Duration = .seconds(5)

    // R22 disable state
    private(set) var r22DisableRun: R22DisableReport?
    private var r22DisableAwaiting: R22DisableReport.Step?
    private var r22DisableStep = 0

    // Structured cancellable tasks
    private var keepAliveTask: Task<Void, Never>?
    private var r22DisableTask: Task<Void, Never>?
    private var unbondedDisTask: Task<Void, Never>?
    private var buzzTask: Task<Void, Never>?

    // Sibling coordination wired by BLEManager
    weak var central: BleCentralSession?
    weak var offload: WhoopOffloadCoordinator?
    var onECGFrame: (([UInt8]) -> Void)?
    /// False when the command did not leave the phone.
    var onSend: ((WhoopCommand, [UInt8], CBCharacteristicWriteType) -> Bool)?

    private let wristAlarm: GooseWristAlarm

    private var currentPeripheral: CBPeripheral? { central?.peripheral }
    private var currentModel: WhoopModel { central?.selectedModel ?? .whoop4 }
    private var currentBackfilling: Bool { offload?.backfilling ?? false }
    private var currentDurableOffloadSession: UUID? { offload?.durableOffload?.session }
    private var currentRawCaptureInFlight: Bool { offload?.rawCaptureInFlight ?? false }

    var adoptableSerial: String? { disSerial ?? harvardSerialConfirmed }

    var whoop5Variant: Whoop5Variant {
        guard currentModel.deviceFamily == .whoop5 else { return .unknown }
        return Whoop5Variant.from(serial: disSerial, hardwareRevision: disHwRev)
    }

    /// The part of a ledger key that says by which clock the data was dated. The core moves nothing under a day, so all of
    /// that is one key, and a second more or less at the next connection is no other key.
    var clockEpoch: Int {
        guard let read = clock.reading, abs(read.wall - read.device) > histStaleClockThresholdSec else { return 0 }
        return Int((Double(read.wall - read.device) / 300).rounded()) * 300
    }

    /// What the strap's clock reads now, nil while the strap has not said it.
    var strapClockNow: Int? {
        clock.latest.map { $0.device + Int(state.arrival.timeIntervalSince1970) - $0.wall }
    }

    init(state: LiveState, log: @escaping (String) -> Void, wristAlarm: GooseWristAlarm = .shared) {
        self.state = state
        self.router = FrameRouter(state: state)
        self.log = log
        self.wristAlarm = wristAlarm
        clock = StrapClock(state: state, log: log)
        router.eventSource = { [weak self] in self?.currentPeripheral?.identifier.uuidString ?? "" }
        router.strapClockNow = { [weak self] in self?.strapClockNow }
        router.lastSkinContact = { [weak self] in self?.lastLoggedHRContact }
        clock.askStrap = { [weak self] in self?.sendGetClock() }
        clock.setStrap = { [weak self] in self?.sendSetClock() }
        clock.strap = { [weak self] in self?.currentPeripheral?.identifier.uuidString }
        clock.told = { [weak self] in self?.wristAlarm.heard(.clock($0)) }
        clock.asksAnew = { [weak self] in self?.questions.begin(.getClock) }
        router.onAlarmChanged = { [weak self] in self?.wristAlarm.strapChangedAlarm(isSet: $0) }
        router.onAlarmAnswer = { [weak self] command, frame in self?.hearAlarmAnswer(command, frame) }
    }

    func attachRelay(_ relay: BLEDelegateRelay) {
        self.relay = relay
    }

    deinit {
        keepAliveTask?.cancel()
        r22DisableTask?.cancel()
        unbondedDisTask?.cancel()
        buzzTask?.cancel()
    }

    // MARK: - Pure Static Helpers

    /// The whole frames in `bytes`, and an empty one in each place where bytes became none.
    nonisolated static func reassemble(_ bytes: [UInt8], characteristic: CBUUID, family: DeviceFamily,
                                       using reassemblers: inout [CBUUID: Reassembler]) -> [[UInt8]] {
        let reassembler = reassemblers[characteristic] ?? Reassembler(family: family)
        reassemblers[characteristic] = reassembler
        return reassembler.feedMarkingLoss(bytes)
    }

    nonisolated static func shouldRouteWhoop5Notification(_ frame: [UInt8], commandReady: Bool) -> Bool {
        if commandReady || frame.count <= 10 { return true }
        let isResponse = frame[8] == 0x24 || Int(frame[8]) == PuffinPacketType.puffinCommandResponse
        return !isResponse || frame[10] != WhoopCommand.getHello.rawValue
    }

    /// Whether a completed BLE frame arriving on `origin` during active backfill should route into
    /// the historical offload (`Backfiller`).
    ///
    /// Strictly scopes body frames AND broken/CRC-failed frames to `DATA_NOTIFY_CHAR` (`.dataChannel`:
    /// `61080005` / `fd4b0005`), plus intact `METADATA` (`49`/`56`) if delivered on `CMD_03`.
    /// Live channels (`EVENT_04`, non-metadata `CMD_03`, and `AUX_07` / `fd4b0007`) and their CRC errors
    /// stay completely out of history `chunk` counts and `broken` latches.
    nonisolated static func shouldRouteFrameToOffload(_ frame: [UInt8], origin: StrapFrameOrigin,
                                                      family: DeviceFamily) -> Bool {
        if origin == .dataChannel {
            return belongsToSync(frame, family: family)
        }
        if origin == .commandChannel {
            let parsed = parseFrame(frame, family: family)
            return parsed.ok && parsed.typeName == "METADATA"
        }
        return false
    }

    nonisolated static func oneShotBuzzUsesAlarm(family: DeviceFamily) -> Bool {
        family == .whoop4
    }

    nonisolated static func whoop5SetClockPayload(epochMs: Int64 = GooseClock.live().nowMs()) -> [UInt8] {
        SetClockPayload.withSubseconds(epochMs: epochMs)
    }

    nonisolated static func setClockPayload(now: UInt32 = UInt32(clamping: GooseClock.live().snapshot().epochSeconds)) -> [UInt8] {
        [UInt8(now & 0xFF), UInt8((now >> 8) & 0xFF),
         UInt8((now >> 16) & 0xFF), UInt8((now >> 24) & 0xFF),
         0, 0, 0, 0]
    }

    nonisolated static func setClockPayloadLegacy(now: UInt32 = UInt32(clamping: GooseClock.live().snapshot().epochSeconds)) -> [UInt8] {
        [UInt8(now & 0xFF), UInt8((now >> 8) & 0xFF),
         UInt8((now >> 16) & 0xFF), UInt8((now >> 24) & 0xFF),
         0, 0, 0, 0, 0]
    }

    nonisolated static func batteryPollDue(tick: Int, charging: Bool) -> Bool {
        charging || tick % 2 == 0
    }

    nonisolated static func shouldPollWhoop5Battery(lastReadAt: Date?, now: Date = GooseClock.live().snapshot().instant,
                                                    charging: Bool = false) -> Bool {
        guard let last = lastReadAt else { return true }
        let minInterval = charging
            ? whoop5BatteryReadMinIntervalSeconds / 2
            : whoop5BatteryReadMinIntervalSeconds
        return now.timeIntervalSince(last) >= minInterval
    }

    nonisolated static func standardHrNotifyLine(hr: Int, rrCount: Int) -> String {
        let plausibility = (30...220).contains(hr) ? "" : " ignored"
        return "HR notify: \(hr) bpm\(plausibility), rr=\(rrCount)"
    }

    // MARK: - Session Prep & Teardown

    /// This also comes on a link that stays up, when the user taps Connect once more. What is half here then goes on. A new link
    /// begins with nothing (`resetCharacteristics`), and the other kind of strap is read in another way.
    func prepareForConnect(model: WhoopModel) {
        if router.family != model.deviceFamily, !reassemblers.isEmpty {
            reassemblers.removeAll()
            offload?.historyBytesLost()
        }
        router.family = model.deviceFamily
    }

    private struct RestoredValue: Equatable, Sendable {
        let characteristic: String
        let bytes: [UInt8]?
        let error: BleErrorSnapshot?
        let arrival: Date
    }

    private var restoring: (id: UUID, generation: Int)?
    private var pendingValues: [RestoredValue] = []
    private var pendingBytes = 0
    private var restoreIncomplete = false

    func beginRestore(_ id: UUID, generation: Int) {
        restoring = (id, generation)
    }

    func drainRestore(_ id: UUID, generation: Int) {
        guard restoring?.id == id, restoring?.generation == generation else { return }
        restoring = nil
        let values = pendingValues
        pendingValues.removeAll()
        pendingBytes = 0
        defer { state.replayArrival = nil }
        for value in values {
            state.replayArrival = value.arrival
            handleUpdatedValue(peripheralID: id, characteristicUUID: value.characteristic,
                               bytes: value.bytes, error: value.error)
        }
    }

    func resetCharacteristics() {
        questions = GooseStrapQuestions()
        if !pendingValues.isEmpty || restoreIncomplete {
            log("Restore superseded with incomplete input")
            offload?.historyBytesLost()
        }
        restoring = nil
        pendingValues.removeAll()
        pendingBytes = 0
        restoreIncomplete = false
        lastBatteryReadAt = nil
        lastRssiReadAt = nil
        clientHelloWriteAt = nil
        reassemblers.removeAll()
        lostValues = 0
        // What the strap said about skin was said on the link that is gone.
        lastLoggedHRContact = nil
        cmdCharacteristic = nil
        cmdNotifyCharacteristic = nil
        eventNotifyCharacteristic = nil
        dataNotifyCharacteristic = nil
        heartRateCharacteristic = nil
        batteryCharacteristic = nil
        disSerialCharacteristic = nil
        disHwRevCharacteristic = nil
        disExtraCharacteristics = []
        disRead = false
        disSerial = nil
        disHwRev = nil
        disFirmware = nil
        whoop5NotifyCharacteristics.removeAll()
        questions.begin(.getDataRange)
        questions.begin(.abortHistoricalTransmits)
    }

    func resetAccountingOnConnect() {
        inboundFrames = 0
        inboundBytes = 0
        cmdChannelFrames = 0
        rssiReads = 0
        rssiWorstDbm = nil
        rssiSumDbm = 0
        lastDataAt = state.linkTime
        lastBatteryReadAt = nil
        lastRssiReadAt = nil
        lastStandardHRLogAt = nil
        linkUpSince = DispatchTime.now()
        sawValueOfEndedLink = false
        clock.reset()
    }

    func handleWillDisconnect(peripheralID: UUID, error: BleErrorSnapshot?, intentionalDisconnect: Bool) {
        let endedReason = intentionalDisconnect ? "intentional" : (error?.caseLabel ?? "no error reported")
        let rssiAgeMs = lastRssiDbm == nil ? nil : lastRssiAt.map {
            Int(Double(DispatchTime.now().uptimeNanoseconds &- $0.uptimeNanoseconds) / 1_000_000)
        }
        offload?.emitLinkEpitaphAndResetOnDisconnect(
            linkUpSince: linkUpSince, endedReason: endedReason,
            inboundFrames: inboundFrames, inboundBytes: inboundBytes, cmdChannelFrames: cmdChannelFrames,
            rssiDbm: lastRssiDbm, rssiAgeMs: rssiAgeMs, rssiReads: rssiReads,
            rssiWorstDbm: rssiWorstDbm, rssiSumDbm: rssiSumDbm
        )
        inboundFrames = 0; inboundBytes = 0; cmdChannelFrames = 0
        rssiReads = 0; rssiWorstDbm = nil; rssiSumDbm = 0
        linkUpSince = nil
        lastRssiDbm = nil
        lastRssiAt = nil
        lastRssiReadAt = nil
        lastBatteryReadAt = nil

        abandonR22DisableRun("the strap disconnected mid-run")
        if countsAsBondRefusal(isAuthRefusalStatus: false,
                               helloUnacked: clientHelloWriteAt != nil,
                               alreadyBonded: didBond,
                               family: currentModel.deviceFamily) {
            central?.recordWhoop5BondRefusal(authRefusal: false, peripheralUUID: peripheralID.uuidString)
        }
        didBond = false
        clientHelloWriteAt = nil
        whoop5SessionStarted = false
        clock.reset()
        questions.begin(.getDataRange)
        questions.begin(.abortHistoricalTransmits)
        connectHandshakeDone = false
        state.historyReady = false
        cmdNotifyConfirmedActive = false
        connectSettledSignaled = false
        restoreNeedsResubscribe = false

        keepAliveTask?.cancel()
        keepAliveTask = nil
        r22DisableTask?.cancel()
        r22DisableTask = nil
        unbondedDisTask?.cancel()
        unbondedDisTask = nil
        buzzTask?.cancel()
        buzzTask = nil
        wristAlarm.linkLost()
    }

    func prepareRestoredSession(connected: Bool) {
        clock.reset()
        didBond = true
        if connected {
            state.connected = true
            restoreNeedsResubscribe = true
        } else {
            state.connected = false
        }
    }

    // MARK: - Outbound Command Framing & Policy Prep

    /// Never 0: a strap that gives no number back says 0, and that must not look like one of ours (`GooseStrapQuestions`).
    func nextSeq() -> UInt8 {
        seq = seq == .max ? 1 : seq + 1
        return seq
    }

    func trackCommandWrite(_ command: WhoopCommand? = nil, writeType: CBCharacteristicWriteType) {
        guard writeType == .withResponse else { return }
        if command == .sendHistoricalData {
            let request = UUID()
            historyRequest = request
            offload?.historyRequestIsAccepted = true
            return commandWriteReceipts.enqueue(historySession: request)
        }
        if command == .setAlarmTime || command == .disableAlarm {
            let write = UUID()
            alarmWrite = write
            return commandWriteReceipts.enqueue(historySession: write)
        }
        let session = command == .historicalDataResult ? currentDurableOffloadSession : nil
        commandWriteReceipts.enqueue(historySession: session)
        if session != nil { offloadAckCoverage.queuedAcknowledgement() }
    }

    struct PreparedWrite {
        let peripheral: CBPeripheral
        let characteristic: CBCharacteristic
        let frame: [UInt8]
        let logLine: String
        let sequence: UInt8
        let isHistoricalAck: Bool
    }

    private func isEcgCommand(_ command: WhoopCommand) -> Bool {
        command == .selectWrist || command == .toggleLabradorDataGeneration
            || command == .toggleLabradorRawSave || command == .toggleLabradorFiltered
    }

    func prepareSend(_ command: WhoopCommand, payload: [UInt8], writeType: CBCharacteristicWriteType,
                     ecg: EcgControlPlan.Command? = nil) -> PreparedWrite? {
        guard state.connected, let p = currentPeripheral, p.state == .connected, let ch = cmdCharacteristic else {
            let reason = state.connected ? "command characteristic unavailable" : "not connected"
            log("send(\(command.label)) ignored — \(reason)")
            return nil
        }
        let family = currentModel.deviceFamily
        if let ecg {
            guard whoop5Variant.isMG, state.encryptedBond, state.bondIsProven,
                  ecg.opcode == command.rawValue, ecg.payload == payload,
                  EcgControlPlan.startWithoutWristChange.contains(ecg) || EcgControlPlan.restart.contains(ecg)
                    || EcgControlPlan.cleanup.contains(ecg) else { return nil }
        }
        if isEcgCommand(command), ecg == nil {
            log("send(\(command.label)) skipped — MG ECG requires the recording owner")
            return nil
        }
        if family == .whoop5 {
            // The last gate before the wire, as Android's `MgCommandGate`: the alarm of a 5/MG is changed only after
            // the user's own yes for that strap, also when it is cleared: it can be another app's. Reading it (67) needs none.
            if command == .setAlarmTime || command == .disableAlarm, !wristAlarm.isAllowed {
                log("send(\(command.label)) refused — the user has not allowed Goose to change the alarm on this strap")
                return nil
            }
            let backfilling = currentBackfilling
            let rawCaptureInFlight = currentRawCaptureInFlight
            guard ecg != nil || command == .toggleRealtimeHR || command == .runHapticsPattern
                || command == .setAlarmTime || command == .getAlarmTime
                || command == .runAlarm || command == .disableAlarm
                || command == .getExtendedBatteryInfo
                || command == .getBodyLocationAndStatus
                || (command == .abortHistoricalTransmits && backfilling)
                || command == .sendHistoricalData || command == .historicalDataResult
                || command == .getDataRange
                || command == .setClock || command == .getClock
                // The stop may always go out: `RawRecordingStop` sends it when no capture runs.
                || command == .stopRawData || (command == .toggleIMUMode && payload == [0x01, 0x00])
                || (rawCaptureInFlight && (command == .startRawData || command == .toggleIMUMode))
                || FeatureFlagWriteGate.admitsDisableWrite(opcode: command.rawValue,
                                                           payload: payload,
                                                           disableRunInFlight: r22DisableRun != nil)
                || (FeatureFlagWriteGate.isReadBackOpcode(command.rawValue) && r22DisableRun != nil) else {
                log("send(\(command.label)) skipped — no WHOOP 5/MG framing for this command yet")
                return nil
            }
            let isHaptics = command == .runHapticsPattern
            let puffinCmd: UInt8 = isHaptics ? 0x13 : command.rawValue
            let buzzLoops = payload.count >= 2 ? Int(payload[1]) : 1
            let puffinPayload: [UInt8] = isHaptics
                ? MaverickHaptics.notificationBuzz(loops: buzzLoops) : payload
            let next = nextSeq()
            questions.sent(command, number: next)
            let frame = puffinCommandFrame(cmd: puffinCmd, seq: next, payload: puffinPayload)
            trackCommandWrite(command, writeType: writeType)
            let cmdNote = isHaptics ? " cmd=0x13" : ""
            return PreparedWrite(
                peripheral: p, characteristic: ch, frame: frame,
                logLine: "→ \(command.label) payload=\(hex(puffinPayload)) (puffin\(cmdNote))",
                sequence: next, isHistoricalAck: command == .historicalDataResult
            )
        }
        let next = nextSeq()
        questions.sent(command, number: next)
        let frame = command.frame(seq: next, payload: payload)
        trackCommandWrite(command, writeType: writeType)
        return PreparedWrite(
            peripheral: p, characteristic: ch, frame: frame,
            logLine: "→ \(command.label) payload=\(hex(payload))",
            sequence: next, isHistoricalAck: false
        )
    }

    func completeCommandWrite(on peripheralID: UUID, characteristicUUID: String, success: Bool) {
        guard peripheralID == currentPeripheral?.identifier,
              characteristicUUID.caseInsensitiveCompare(cmdCharacteristic?.uuid.uuidString ?? "") == .orderedSame else { return }
        settleCommandWriteReceipt(success: success)
    }

    func settleCommandWriteReceipt(success: Bool) {
        guard let session = commandWriteReceipts.complete() else { return }
        if session == historyRequest {
            if success {
                offload?.historyRequestIsAccepted = true
            } else {
                offload?.handleHistoryRequestWriteFailed()
            }
            return
        }
        if session == alarmWrite {
            if !success { wristAlarm.writeFailed() }
            return
        }
        guard session == currentDurableOffloadSession else { return }
        offloadAckCoverage.completedAcknowledgement(success: success)
        if success { state.syncChunksThisSession += 1 }
        if !offloadAckCoverage.hasPendingAcknowledgements {
            pendingAckWaiters.removeValue(forKey: session)?.resume()
        }
    }

    func waitForPendingAckReceipts(session: UUID, timeout: Duration) async {
        guard currentDurableOffloadSession == session, offloadAckCoverage.hasPendingAcknowledgements else { return }
        let timer = Task { @MainActor [weak self] in
            try? await Task.sleep(for: timeout)
            self?.pendingAckWaiters.removeValue(forKey: session)?.resume()
        }
        await withCheckedContinuation { continuation in
            if currentDurableOffloadSession == session, offloadAckCoverage.hasPendingAcknowledgements {
                pendingAckWaiters[session] = continuation
            } else {
                continuation.resume()
            }
        }
        timer.cancel()
    }

    // MARK: - Discovery & Notifications

    func discoverPrimaryServices(on p: CBPeripheral) {
        let model = currentModel
        p.discoverServices([
            model.scanService, Self.heartRateService, Self.batteryService, Self.disService,
        ])
    }

    func handleServicesDiscovered(peripheralID: UUID, serviceUUIDStrings: [String], error: BleErrorSnapshot?) {
        if let error {
            log("Service discovery failed: \(error.localizedDescription)")
            return
        }
        guard let p = relay?.peripheral(id: peripheralID) ?? currentPeripheral else { return }
        log("Services discovered: \(serviceUUIDStrings.joined(separator: ", "))")
        let uuids = Set(serviceUUIDStrings.map { $0.lowercased() })
        if uuids.contains(Self.whoop5Service.uuidString.lowercased()) {
            central?.persistSelectedModel(.whoop5mg)
            offload?.stampSeededModelIfNeeded(selectedModel: .whoop5mg)
        } else if uuids.contains(Self.customService.uuidString.lowercased()) {
            central?.persistSelectedModel(.whoop4)
            offload?.stampSeededModelIfNeeded(selectedModel: .whoop4)
        }
        for sUUID in serviceUUIDStrings {
            guard let s = relay?.service(peripheralID: peripheralID, uuidString: sUUID) else { continue }
            switch s.uuid {
            case Self.customService:
                p.discoverCharacteristics(
                    [Self.cmdWriteChar, Self.cmdNotifyChar, Self.eventNotifyChar, Self.dataNotifyChar], for: s)
            case Self.heartRateService:
                p.discoverCharacteristics([Self.heartRateChar], for: s)
            case Self.batteryService:
                p.discoverCharacteristics([Self.batteryChar], for: s)
            case Self.disService:
                p.discoverCharacteristics(Self.disChars.map { $0 }, for: s)
            case Self.whoop5Service:
                log("WHOOP 5/MG detected — discovering puffin characteristics (experimental).")
                p.discoverCharacteristics([Self.whoop5CmdWriteChar] + Self.whoop5NotifyChars, for: s)
            default: break
            }
        }
    }

    func retainDiscoveredCharacteristics(peripheralID: UUID, chars: [BleCharacteristicSnapshot]) {
        guard let p = relay?.peripheral(id: peripheralID) ?? currentPeripheral else { return }
        for snap in chars {
            guard let c = relay?.characteristic(peripheralID: peripheralID, uuidString: snap.uuidString) else { continue }
            switch c.uuid {
            case Self.cmdWriteChar, Self.whoop5CmdWriteChar:
                cmdCharacteristic = c
            case Self.cmdNotifyChar:
                cmdNotifyCharacteristic = c
                requestNotify(c, on: p, reason: "discovery")
            case Self.eventNotifyChar:
                eventNotifyCharacteristic = c
                requestNotify(c, on: p, reason: "discovery")
            case Self.dataNotifyChar:
                dataNotifyCharacteristic = c
                requestNotify(c, on: p, reason: "discovery")
            case Self.heartRateChar:
                heartRateCharacteristic = c
                requestNotify(c, on: p, reason: "discovery")
            case Self.batteryChar:
                batteryCharacteristic = c
                if c.properties.contains(.read) { p.readValue(for: c) }
                requestNotify(c, on: p, reason: "discovery")
            case Self.disSerialChar:
                disSerialCharacteristic = c
            case Self.disHwRevChar:
                disHwRevCharacteristic = c
            case Self.disFwRevChar, Self.disManufacturerChar, Self.disModelNumberChar, Self.disSwRevChar:
                if !disExtraCharacteristics.contains(where: { $0.uuid == c.uuid }) {
                    disExtraCharacteristics.append(c)
                }
            default:
                if Self.whoop5NotifyChars.contains(c.uuid) {
                    whoop5NotifyCharacteristics.append(c)
                }
            }
        }
    }

    func enableLiveNotifications(reason: String) {
        guard let p = currentPeripheral, p.state == .connected else { return }
        let chars = [
            cmdNotifyCharacteristic,
            eventNotifyCharacteristic,
            dataNotifyCharacteristic,
            heartRateCharacteristic,
            batteryCharacteristic,
        ].compactMap { $0 }
        for c in chars where !c.isNotifying || restoreNeedsResubscribe {
            requestNotify(c, on: p, reason: reason)
        }
        let family = currentModel.deviceFamily
        if let b = batteryCharacteristic, b.properties.contains(.read),
           family != .whoop4,
           Self.shouldPollWhoop5Battery(lastReadAt: lastBatteryReadAt, now: state.linkTime, charging: state.charging == true) {
            p.readValue(for: b)
            lastBatteryReadAt = state.linkTime
        }
        if !disRead, family != .whoop4,
           let serialChar = disSerialCharacteristic, serialChar.properties.contains(.read) {
            disRead = true
            p.readValue(for: serialChar)
            if let c = disHwRevCharacteristic, c.properties.contains(.read) { p.readValue(for: c) }
            readDisExtras(p)
        }
    }

    private func requestNotify(_ c: CBCharacteristic, on p: CBPeripheral, reason: String) {
        guard c.properties.contains(.notify) || c.properties.contains(.indicate) else {
            log("Notify unavailable \(c.uuid) (\(reason))")
            return
        }
        if c.isNotifying {
            if restoreNeedsResubscribe {
                log("Notify re-arming after restore \(c.uuid) (\(reason))")
                p.setNotifyValue(false, for: c)
                p.setNotifyValue(true, for: c)
                return
            }
            log("Notify already active \(c.uuid) (\(reason))")
            return
        }
        p.setNotifyValue(true, for: c)
        log("Notify requested \(c.uuid) (\(reason))")
    }

    private func readDisExtras(_ p: CBPeripheral) {
        for c in disExtraCharacteristics where c.properties.contains(.read) {
            p.readValue(for: c)
        }
    }

    func scheduleUnbondedDisRead() {
        unbondedDisTask?.cancel()
        unbondedDisTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(Self.unbondedDisReadDelay))
            guard let self, !Task.isCancelled else { return }
            self.readDisIdentityUnbonded()
        }
    }

    private func readDisIdentityUnbonded() {
        guard state.connected, let p = currentPeripheral else { return }
        let refused = disRefusedPrefKey(p.identifier.uuidString)
            .map { UserDefaults.standard.bool(forKey: $0) } ?? false
        let family = currentModel.deviceFamily
        guard shouldReadDisUnbonded(isWhoop5: family == .whoop5,
                                    bonded: didBond,
                                    alreadyReadThisLink: disRead,
                                    previouslyRefused: refused) else { return }
        guard let serialChar = disSerialCharacteristic, serialChar.properties.contains(.read) else {
            log("DIS: serial characteristic unavailable — hardware variant stays unknown")
            return
        }
        log("DIS: trying the identity read on an UNbonded link — unproven, and a refusal is itself the answer to whether DIS needs an encrypted bond (#490)")
        disRead = true
        p.readValue(for: serialChar)
        if let c = disHwRevCharacteristic, c.properties.contains(.read) { p.readValue(for: c) }
        readDisExtras(p)
    }

    private func noteDisReadFailure(_ uuid: CBUUID, _ error: BleErrorSnapshot) {
        guard Self.disChars.contains(uuid) else { return }
        log(disReadFailureLine(uuid: uuid.uuidString, status: error.localizedDescription))
        guard !didBond else {
            log("DIS: not latching that refusal — the link is bonded, so the failure is not attributable to the strap's unbonded-read policy")
            return
        }
        guard let key = disRefusedPrefKey(currentPeripheral?.identifier.uuidString) else { return }
        UserDefaults.standard.set(true, forKey: key)
    }

    private func noteWhoop5VariantFromDIS() {
        let variant = Whoop5Variant.from(serial: disSerial, hardwareRevision: disHwRev)
        let prefix = (disSerial?.trimmingCharacters(in: .whitespacesAndNewlines).uppercased())
            .map { String($0.prefix(3)) } ?? "?"
        log("DIS: serialPrefix=\(prefix) hwRev=\(disHwRev ?? "?") -> variant=\(variant.label)")
        state.whoop5Variant = variant.label
        if let id = currentPeripheral?.identifier {
            offload?.reconcileModelFromAttestation(variant, peripheralID: id)
        }
        offload?.adoptWhoopSerialIdentity(serial: adoptableSerial)
    }

    func noteHarvardSerial(_ serial: String) {
        guard offload?.canUsePersistence == true else { return }
        guard let confirmed = harvardSerialGate.offer(serial) else { return }
        harvardSerialConfirmed = confirmed
        offload?.adoptWhoopSerialIdentity(serial: adoptableSerial)
    }

    @discardableResult
    private func transmit(_ command: WhoopCommand, _ payload: [UInt8], _ writeType: CBCharacteristicWriteType) -> Bool {
        onSend?(command, payload, writeType) ?? false
    }

    // MARK: - Write Ack & Notification Handling

    func handleWroteValue(peripheralID: UUID, characteristicUUID: String, error: BleErrorSnapshot?, lastBondedPeripheralUUID: UUID?) {
        completeCommandWrite(on: peripheralID, characteristicUUID: characteristicUUID, success: error == nil)
        let whoop5CmdUUID = Self.whoop5CmdWriteChar.uuidString
        let isHelloChar = characteristicUUID.caseInsensitiveCompare(whoop5CmdUUID) == .orderedSame
        let family = currentModel.deviceFamily

        if let error {
            log("Confirmed write failed: \(error.localizedDescription)\(BleCentralSession.bleErrorSuffix(error))")
            if isHelloChar { clientHelloWriteAt = nil }
            let insufficient = error.isInsufficientAuth
            if family == .whoop5, !didBond, insufficient {
                let streak = central?.incrementBondRefusalStreak() ?? 0
                if central?.bondGiveUp.gaveUp == true {
                    log("WHOOP 5/MG: bond still refused during a paused-state probe (streak \(streak)) - the give-up stays latched")
                } else if streak >= 2 {
                    state.pairingHint = "NOOP can see your strap but it's refusing to pair - it's likely still bonded to the official WHOOP app, or your phone is holding an old pairing. To fix it: (1) fully close the WHOOP app, (2) on a 5.0/MG, tap the band repeatedly until the LEDs flash blue (pairing mode), (3) if your strap is listed under iPhone Settings → Bluetooth, tap it and choose Forget This Device, then reconnect in NOOP."
                    log("WHOOP 5/MG: bond refused \(streak)× with no successful bond — the strap is refusing the encrypted link (WHOOP app holds it, or a stale iOS pairing). Surfacing pairing-mode + forget-device guidance (#78).")
                } else {
                    log("WHOOP 5/MG: bond write refused (insufficient) — retrying once; will surface pairing-mode guidance if it persists (#78).")
                }
                central?.recordWhoop5BondRefusal(authRefusal: true, peripheralUUID: peripheralID.uuidString)
            }
            if insufficient, !didBond {
                central?.noteAuthRefusalOnPinnedPeripheral(peripheralID)
            }
            return
        }

        if family == .whoop5 {
            guard cmdCharacteristic != nil else { return }
            let helloOutstanding = clientHelloWriteAt != nil
            let helloElapsedMs = clientHelloWriteAt.map { Int(state.linkTime.timeIntervalSince($0) * 1000) }
            if isHelloChar { clientHelloWriteAt = nil }
            if !helloOutstanding, !didBond {
                log(ClientHelloOutcome.declinedLine(charUuid: characteristicUUID, status: nil))
            }
            let answer = ClientHelloOutcome.classify(
                isHelloChar: isHelloChar,
                helloOutstanding: helloOutstanding,
                alreadyBonded: didBond,
                encryptedBond: state.encryptedBond,
                samePeripheralAsBond: lastBondedPeripheralUUID == peripheralID,
                isWhoop5: true
            )
            switch answer {
            case .firstBond:
                didBond = true
                HelloSuppressionStore.setSuppressed(peripheralID.uuidString, false)
                state.bonded = true
                state.encryptedBond = true
                central?.markBonded()
                state.pairingHint = nil
                central?.resetBondRefusalState()
                central?.noteGenuineBond(of: peripheralID)
                log("WHOOP 5/MG: CLIENT_HELLO acked — link established; subscribing notify chars (experimental).")
                if let elapsed = helloElapsedMs, let timingLine = ClientHelloOutcome.unverifiedBondTimingLine(elapsedMs: elapsed) {
                    log(timingLine)
                }
            case .reprove:
                state.encryptedBond = true
                central?.noteGenuineBond(of: peripheralID)
                log("WHOOP 5/MG: CLIENT_HELLO acked again on a re-entered link — encrypted bond restored.")
                if let elapsed = helloElapsedMs, let timingLine = ClientHelloOutcome.unverifiedBondTimingLine(elapsedMs: elapsed) {
                    log(timingLine)
                }
            case .alreadyProven, .notAnAck:
                break
            }
            if answer != .notAnAck, ClientHelloOutcome.provesBond(elapsedMs: helloElapsedMs) { state.bondIsProven = true }
            if let p = relay?.peripheral(id: peripheralID) ?? currentPeripheral {
                for c in whoop5NotifyCharacteristics where !c.isNotifying || restoreNeedsResubscribe {
                    requestNotify(c, on: p, reason: "post-bond puffin")
                }
            }
            enableLiveNotifications(reason: "post-bond 5/MG")
            startKeepAlive()
            if !whoop5SessionStarted {
                whoop5SessionStarted = true
                connectHandshakeDone = true
                state.historyReady = true
                log("WHOOP 5/MG: connect handshake done — backfill unblocked")
                clock.begin()
                beginGetDataRangeQuestion()
                transmit(.getDataRange, [0x00], .withoutResponse)
                log("WHOOP 5/MG: scheduling first historical offload (connect)")
                offload?.scheduleConnectSync()
                offload?.startBackfillTimer()
                if !connectSettledSignaled {
                    connectSettledSignaled = true
                    state.connectSettled &+= 1
                    restoreNeedsResubscribe = false
                    wristAlarm.linkSettled(self)
                }
                offload?.configureCollectorFamily()
            }
            return
        }

        switch Whoop4BondAck.classify(didBond: didBond,
                                      encryptedBond: state.encryptedBond,
                                      samePeripheralAsBond: lastBondedPeripheralUUID == peripheralID) {
        case .firstBond:
            didBond = true
            state.bonded = true
            state.encryptedBond = true
            central?.markBonded()
            central?.noteGenuineBond(of: peripheralID)
            log("BONDED (confirmed write acknowledged) — custom channels should now flow")
        case .reprove:
            state.encryptedBond = true
            central?.noteGenuineBond(of: peripheralID)
            log("BONDED again (confirmed write acknowledged on a re-entered link)")
        case .alreadyProven:
            break
        }
        if !state.bondIsProven { state.bondIsProven = true }
        guard !connectHandshakeDone else { return }
        connectHandshakeDone = true
        state.historyReady = true
        offload?.configureCollectorFamily()

        transmit(.getHelloHarvard, [0x00], .withoutResponse)
        transmit(.getAdvertisingNameHarvard, [0x00], .withoutResponse)
        transmit(.reportVersionInfo, [0x00], .withoutResponse)
        clock.begin()
        transmit(.sendR10R11Realtime, [0x00], .withoutResponse)
        beginGetDataRangeQuestion()
        transmit(.getDataRange, [0x00], .withoutResponse)
        offload?.scheduleConnectSync()
        offload?.startBackfillTimer()
        startKeepAlive()
        enableLiveNotifications(reason: "post-bond")

        maybeSignalConnectSettled()
    }

    func handleReadRSSI(peripheralID: UUID, rssi: Int, error: BleErrorSnapshot?) {
        guard error == nil else { return }
        guard rssiReadingIsUsable(rssi) else {
            log("Signal: RSSI read returned \(rssi) dBm (out of band) — not recorded")
            return
        }
        let stale = peripheralID != currentPeripheral?.identifier
        log("Signal: RSSI \(rssi) dBm" + (stale ? " (from a link that has already ended)" : ""))
        guard !stale else { return }
        lastRssiDbm = rssi
        lastRssiAt = DispatchTime.now()
        rssiReads += 1
        rssiSumDbm += rssi
        rssiWorstDbm = rssiWorstDbm.map { min($0, rssi) } ?? rssi
    }

    func handleUpdatedValue(peripheralID: UUID, characteristicUUID: String, bytes: [UInt8]?, error: BleErrorSnapshot?) {
        // A value of a link that ended can still be handed over. Read here, it would be taken for the word of the strap that is
        // linked now: its heart rate, its clock, its alarm, or a piece of its history.
        guard peripheralID == currentPeripheral?.identifier else {
            if !sawValueOfEndedLink { log("A value came from a link that has already ended; it is not read") }
            sawValueOfEndedLink = true
            return
        }
        if let restoring, restoring.id == peripheralID {
            let size = bytes?.count ?? 0
            guard pendingValues.count < 512, size <= 512 * 1024 - pendingBytes else {
                restoreIncomplete = true
                lostValues += 1
                offload?.historyBytesLost()
                return
            }
            pendingBytes += size
            pendingValues.append(.init(characteristic: characteristicUUID, bytes: bytes,
                                       error: error, arrival: state.arrival))
            return
        }
        let charUUID = CBUUID(string: characteristicUUID)
        if let error {
            noteDisReadFailure(charUUID, error)
            log("Notify update failed for \(charUUID): \(error.localizedDescription)")
            noteLostValue(charUUID)
            return
        }
        guard let bytes, !bytes.isEmpty else { return noteLostValue(charUUID) }
        lastDataAt = state.linkTime
        inboundFrames += 1
        inboundBytes += bytes.count
        if charUUID == Self.cmdNotifyChar { cmdChannelFrames += 1 }
        let family = currentModel.deviceFamily

        switch charUUID {
        case Self.heartRateChar:
            parseStandardHR(bytes, family: family)
            if family == .whoop5, !state.bonded {
                state.bonded = true
                log("WHOOP 5/MG: live HR streaming — marking the link established (experimental).")
                startKeepAlive()
            }
        case Self.batteryChar:
            if family != .whoop4, let pct = bytes.first {
                state.setBattery(Double(pct))
                offload?.ingestBattery(Int(pct))
            }
        case Self.disSerialChar:
            disSerial = String(decoding: bytes, as: UTF8.self)
                .trimmingCharacters(in: CharacterSet(charactersIn: "\0").union(.whitespacesAndNewlines))
            noteWhoop5VariantFromDIS()
        case Self.disHwRevChar:
            disHwRev = String(decoding: bytes, as: UTF8.self)
                .trimmingCharacters(in: CharacterSet(charactersIn: "\0").union(.whitespacesAndNewlines))
            noteWhoop5VariantFromDIS()
        case Self.disFwRevChar:
            disFirmware = String(decoding: bytes, as: UTF8.self)
                .trimmingCharacters(in: CharacterSet(charactersIn: "\0").union(.whitespacesAndNewlines))
            if shouldPublishDisFirmware(disFirmware: disFirmware, alreadyDecoded: state.strapFirmware) {
                state.strapFirmware = disFirmware
                if let key = FirmwareAttribution.prefKey(peripheralId: peripheralID.uuidString),
                   let fw = disFirmware {
                    UserDefaults.standard.set(fw, forKey: key)
                }
                log("DIS: firmware=\(disFirmware ?? "?") (standard profile, no bond required)")
            } else {
                let shown = (disFirmware?.isEmpty ?? true) ? "?" : (disFirmware ?? "?")
                log("DIS: firmware=\(shown) not published — a decoded value already stands")
            }
        case Self.disManufacturerChar, Self.disModelNumberChar, Self.disSwRevChar:
            let v = String(decoding: bytes, as: UTF8.self)
                .trimmingCharacters(in: CharacterSet(charactersIn: "\0").union(.whitespacesAndNewlines))
            if !v.isEmpty { log("DIS: \(charUUID.uuidString) = \(v)") }
        case Self.dataNotifyChar, Self.cmdNotifyChar, Self.eventNotifyChar:
            let origin = Self.frameOrigin(for: charUUID)
            let completedFrames = reassemble(bytes, characteristic: charUUID, family: family)
            let backfilling = currentBackfilling
            for frame in completedFrames {
                if frame.isEmpty {
                    if origin == .dataChannel { offload?.historyBytesLost() }
                    continue
                }
                if backfilling, Self.shouldRouteFrameToOffload(frame, origin: origin, family: .whoop4) {
                    noteHalfFrames(at: frame, on: charUUID, family: .whoop4)
                    offload?.handleWhoop4Frame(frame, parsed: parseFrame(frame, family: .whoop4),
                                               isOffload: true, origin: origin)
                    continue
                }
                let parsed = parseFrame(frame, family: .whoop4)
                router.handle(parsed: parsed, frame: frame)
                offload?.handleWhoop4Frame(frame, parsed: parsed, isOffload: false, origin: origin)
            }
        default:
            if Self.whoop5NotifyChars.contains(charUUID) {
                let origin = Self.frameOrigin(for: charUUID)
                let completedFrames = reassemble(bytes, characteristic: charUUID, family: family)
                let backfilling = currentBackfilling
                for frame in completedFrames {
                    if frame.isEmpty {
                        if origin == .dataChannel { offload?.historyBytesLost() }
                        continue
                    }
                    onECGFrame?(frame)
                    let isOffload = backfilling && Self.shouldRouteFrameToOffload(frame, origin: origin, family: .whoop5)
                    if isOffload { noteHalfFrames(at: frame, on: charUUID, family: .whoop5) }
                    offload?.handleWhoop5Frame(frame, isOffload: isOffload, origin: origin)
                    if isOffload { continue }
                    guard Self.shouldRouteWhoop5Notification(frame, commandReady: cmdCharacteristic != nil) else {
                        continue
                    }
                    router.handle(frame: frame)
                    if frame.count > 10, frame[8] == 0x24,
                       frame[10] == WhoopCommand.setConfig.rawValue
                        || frame[10] == WhoopCommand.getFeatureFlagValue.rawValue {
                        handleR22DisableResponse(frame, isWhoop5: true)
                    }
                }
            }
        }
    }

    func handleUpdatedNotificationState(characteristicUUID: String, isNotifying: Bool, error: BleErrorSnapshot?) {
        if let error {
            log("Notify enable failed for \(characteristicUUID): \(error.localizedDescription)")
        } else {
            log("Notify \(isNotifying ? "active" : "off") \(characteristicUUID)")
            if let cmdNotifyUUID = cmdNotifyCharacteristic?.uuid.uuidString,
               characteristicUUID.caseInsensitiveCompare(cmdNotifyUUID) == .orderedSame,
               isNotifying {
                cmdNotifyConfirmedActive = true
                maybeSignalConnectSettled()
            }
        }
    }

    private func maybeSignalConnectSettled() {
        guard connectHandshakeDone, cmdNotifyConfirmedActive, !connectSettledSignaled else { return }
        connectSettledSignaled = true
        state.connectSettled &+= 1
        restoreNeedsResubscribe = false
        log("Connect settled: handshake done + cmd-notify confirmed — alarm re-arm (if due) can fire now")
        wristAlarm.linkSettled(self)
    }

    /// Bytes that never became a frame on this connection, by reason.
    var framesLeftOut: LeftOut {
        var out = reassemblers.reduce(into: LeftOut()) { acc, entry in
            // Ignore the unnamed 0007 channel until it has actually carried a valid frame (Android parity).
            if entry.key == Self.whoop5UnnamedNotifyChar && !entry.value.hasBroughtFrame { return }
            acc.merge(entry.value.leftOut)
        }
        out.add(.badLength, lostValues)
        return out
    }

    /// Something came on a channel of the strap that nobody could read.
    private func noteLostValue(_ channel: CBUUID) {
        guard [Self.dataNotifyChar, Self.cmdNotifyChar, Self.eventNotifyChar].contains(channel)
            || Self.whoop5NotifyChars.contains(channel) else { return }
        lostValues += 1
        if Self.frameOrigin(for: channel) == .dataChannel {
            offload?.historyBytesLost()
        }
    }

    /// Check for an incomplete half-frame at `HISTORY_END` strictly on `DATA_NOTIFY_CHAR` (`61080005` /
    /// `fd4b0005`). Asynchronous live fragments on `04`/`03`/`07` never poison history `lost = .somewhere`,
    /// and `fd4b0007` is ignored until it has actually carried a valid frame (`hasBroughtFrame`).
    func noteHalfFrames(at frame: [UInt8], on channel: CBUUID, family: DeviceFamily) {
        guard case .end = HistoryStep(parseFrame(frame, family: family), family: family) else { return }
        let dataChar = family == .whoop5 ? Self.whoop5DataNotifyChar : Self.dataNotifyChar
        let dataWaiting = reassemblers[dataChar]?.noteHalfFrame() ?? false
        for (uuid, reassembler) in reassemblers where uuid != dataChar {
            if uuid == Self.whoop5UnnamedNotifyChar && !reassembler.hasBroughtFrame { continue }
            _ = reassembler.noteHalfFrame()
        }
        if restoreIncomplete || dataWaiting { offload?.historyBytesLost() }
    }

    /// An empty frame stands where bytes became none: the sync hears of it in its place, because one piece can end a block and
    /// begin the next.
    private func reassemble(_ bytes: [UInt8], characteristic: CBUUID, family: DeviceFamily) -> [[UInt8]] {
        let frames = Self.reassemble(bytes, characteristic: characteristic, family: family, using: &reassemblers)
        router.noteReassemblerDrops(reassemblers.values.reduce(0) { $0 + $1.belowMinimumLengthDrops })
        router.noteReassemblerHeaderDrops(reassemblers.values.reduce(0) { $0 + $1.headerChecksumDrops })
        return frames
    }

    // MARK: - Keep-Alive & Battery

    func refreshBattery() {
        guard state.connected, let p = currentPeripheral, p.state == .connected else {
            log("refreshBattery ignored — not connected")
            return
        }
        let family = currentModel.deviceFamily
        if family == .whoop4 {
            transmit(.getBatteryLevel, [0x00], .withoutResponse)
            return
        }
        if let batteryCharacteristic {
            if batteryCharacteristic.properties.contains(.read) {
                p.readValue(for: batteryCharacteristic)
                log("Reading standard Battery Level")
            } else {
                log("Battery Level read unavailable; waiting for notifications")
            }
        } else {
            log("Battery Level characteristic unavailable")
        }
    }

    func startKeepAlive() {
        keepAliveTask?.cancel()
        keepAliveTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(Self.keepAliveIntervalSeconds))
                guard let self, !Task.isCancelled else { return }
                self.keepAliveFire()
            }
        }
    }

    private func keepAliveFire() {
        let family = currentModel.deviceFamily
        guard keepAliveMayRun(connected: state.connected, didBond: didBond,
                              bonded: state.bonded, family: family) else { return }
        if didBond { enableLiveNotifications(reason: "keepalive") }
        let bounceFuse: TimeInterval = family == .whoop5 ? 600 : 120
        if state.linkTime.timeIntervalSince(lastDataAt) > bounceFuse {
            log("No data for >\(Int(bounceFuse))s — bouncing link to resume streaming")
            if let id = currentPeripheral?.identifier {
                central?.cancelConnection(for: id)
            }
            return
        }
        if let p = currentPeripheral,
           state.linkTime.timeIntervalSince(lastRssiReadAt ?? .distantPast) >= Self.rssiReadIntervalSeconds {
            lastRssiReadAt = state.linkTime
            p.readRSSI()
        }
        if !didBond, family == .whoop5,
           let p = currentPeripheral, let b = batteryCharacteristic, b.properties.contains(.read),
           Self.shouldPollWhoop5Battery(lastReadAt: lastBatteryReadAt, now: state.linkTime, charging: state.charging == true) {
            p.readValue(for: b)
            lastBatteryReadAt = state.linkTime
            log("Reading 5/MG battery (unbonded keep-alive) (#1953)")
        }
        guard didBond else { return }
        guard !currentBackfilling else { return }
        guard family == .whoop4 else { return }
        keepAliveTick += 1
        if Self.batteryPollDue(tick: keepAliveTick, charging: state.charging == true) {
            transmit(.getBatteryLevel, [], .withoutResponse)
        }
    }

    private func parseStandardHR(_ data: [UInt8], family: DeviceFamily) {
        guard let m = StandardHeartRate.parse(data) else {
            log("HR notify parse failed: \(hex(data))")
            return
        }
        let now = state.linkTime
        if lastStandardHRLogAt.map({ now.timeIntervalSince($0) >= 30 }) ?? true {
            lastStandardHRLogAt = now
            log(Self.standardHrNotifyLine(hr: m.hr, rrCount: m.rr.count))
        }
        let rr = family == .whoop5 ? m.rrRawTicks : m.rr
        let readable = StandardHRMapping.isHeartRate(m.hr, contact: m.contact)
        if m.contact != lastLoggedHRContact {
            log("HR: skin contact \(m.contact.rawValue) (was \(lastLoggedHRContact?.rawValue ?? "unknown")), \(m.hr) bpm")
            lastLoggedHRContact = m.contact
        }
        if !rr.isEmpty, readable { state.setRRIntervals(rr) }
        if heartRateReadability.clearsShownHeartRate(bpm: m.hr, contact: m.contact), state.heartRate != nil {
            state.clearLiveHeartRate()
            log("HR: \(LiveHeartRateReadability.clearAfter) unreadable samples in a row (last \(m.hr) bpm, "
                + "contact \(m.contact.rawValue)); live heart rate cleared")
        }
        if readable { state.hear(m.hr) }
        offload?.ingestStandardHR(rr: rr, contact: m.contact, hr: m.hr)
    }

    // MARK: - Clock & Haptics

    /// Retire any prior outstanding `GET_DATA_RANGE(34)` question before sending a new one.
    func beginGetDataRangeQuestion() {
        questions.begin(.getDataRange)
    }

    /// True IFF `parsed` is an intact `COMMAND_RESPONSE` matching the sequence number of the current
    /// outstanding `GET_DATA_RANGE(34)` request on this link.
    func acceptDataRangeReply(_ parsed: ParsedFrame) -> Bool {
        guard parsed.ok, parsed.typeName == "COMMAND_RESPONSE" else { return false }
        return isOfNow(.getDataRange, parsed)
    }

    func recordSentGetDataRangeForTest(seq: UInt8) {
        questions.begin(.getDataRange)
        questions.sent(.getDataRange, number: seq)
    }

    /// Retire any prior outstanding `ABORT_HISTORICAL_TRANSMITS(20)` question before sending a new one (Blocker 10).
    func beginAbortHistoricalTransmitsQuestion() {
        questions.begin(.abortHistoricalTransmits)
    }

    /// True IFF `parsed` is an intact `COMMAND_RESPONSE` matching the sequence number of the current
    /// outstanding `ABORT_HISTORICAL_TRANSMITS(20)` request on this link (Blocker 10).
    func acceptAbortHistoricalTransmitsReply(_ parsed: ParsedFrame) -> Bool {
        guard parsed.ok, parsed.typeName == "COMMAND_RESPONSE" else { return false }
        return isOfNow(.abortHistoricalTransmits, parsed)
    }

    func recordSentAbortHistoricalTransmitsForTest(seq: UInt8) {
        questions.begin(.abortHistoricalTransmits)
        questions.sent(.abortHistoricalTransmits, number: seq)
    }

    /// The strap said what its clock reads.
    func heardClock(_ ref: ClockRef, in answer: ParsedFrame) {
        if isOfNow(.getClock, answer) { clock.heard(ref) }
    }

    /// False when the strap answers a question from before the last one.
    private func isOfNow(_ command: WhoopCommand, _ answer: ParsedFrame) -> Bool {
        if questions.accept(command, number: answer.parsed["resp_seq"]?.intValue) { return true }
        log("\(command.label): ignored an unmatched reply")
        return false
    }

    /// `StrapClock` alone calls these two.
    private func sendSetClock() {
        let family = currentModel.deviceFamily
        if family == .whoop5 {
            transmit(.setClock, Self.whoop5SetClockPayload(epochMs: state.sessionClock.nowMs()), .withoutResponse)
        } else {
            let now = UInt32(clamping: state.sessionClock.snapshot().epochSeconds)
            transmit(.setClock, Self.setClockPayload(now: now), .withoutResponse)
            transmit(.setClock, Self.setClockPayloadLegacy(now: now), .withoutResponse)
        }
    }

    private func sendGetClock() {
        transmit(.getClock, [], .withoutResponse)
        if currentModel.deviceFamily != .whoop5 { transmit(.getClock, [0x00], .withoutResponse) }
    }

    /// One-shot alerts must never take the wake alarm slot on a 4.0.
    func buzzOnce(for strap: String) -> Bool {
        guard GooseInSample.files == .users, alarmStrapId == strap, state.worn, !Self.oneShotBuzzUsesAlarm(family: currentModel.deviceFamily),
              GooseWriterAdmission.shared.acceptsLiveWork else { return false }
        return transmit(.runHapticsPattern, [2, 1, 0, 0, 0], .withoutResponse)
    }

    func buzzTimeNow(is24h: Bool = false, at date: Date? = nil) {
        guard GooseInSample.files == .users, let strap = alarmStrapId, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        let date = date ?? state.sessionClock.commitInstant()
        buzzTask?.cancel()
        let cal = Calendar.current
        let comps = cal.dateComponents([.hour, .minute], from: date)
        let pulses = HapticClock.pulses(hour: comps.hour ?? 0, minute: comps.minute ?? 0, is24h: is24h)
        guard !pulses.isEmpty else {
            log("Haptic Clock: nothing to buzz (00:00 in 24h form).")
            return
        }
        log("Haptic Clock: buzzing \(pulses.count) pulses for the current time (\(is24h ? "24h" : "12h")).")
        buzzTask = Task { @MainActor [weak self] in
            for pulse in pulses {
                guard let self, !Task.isCancelled, GooseInSample.files == .users,
                      self.alarmStrapId == strap, GooseWriterAdmission.shared.acceptsLiveWork else { return }
                let loops = pulse.isLong ? 2 : 1
                self.transmit(.runHapticsPattern, [2, UInt8(clamping: loops), 0, 0, 0], .withoutResponse)
                try? await Task.sleep(for: .milliseconds(pulse.durationMs + pulse.gapMs))
            }
        }
    }

    // MARK: - Wrist alarm

    /// The user chose this strap. It can take a while until it links.
    func strapChosen(_ strap: UUID) { wristAlarm.strapChosen(strap.uuidString) }

    /// Sample data went. The alarm was left alone while it showed.
    func sampleEnded() { wristAlarm.lookAgain() }

    /// Reads the strap's answer and gives it to the alarm. The alarm's rule decides what it means (`StrapAlarm`).
    private func hearAlarmAnswer(_ command: WhoopCommand, _ frame: [UInt8]) {
        let family = currentModel.deviceFamily
        guard alarmStrapId == wristAlarm.strapInHand, isOfNow(command, parseFrame(frame, family: family)) else { return }
        switch command {
        case .getAlarmTime:
            wristAlarm.heardAlarm(body: FrameRouter.commandResponsePayload(in: frame, family: family) ?? [], kind: family,
                                             isAccepted: FrameRouter.isAccepted(in: frame) == true)
        case .setAlarmTime, .disableAlarm:
            // A WHOOP 4.0's result codes are not established, so there only the read-back counts.
            guard family == .whoop5, let isAccepted = FrameRouter.isAccepted(in: frame) else { return }
            wristAlarm.heard(command == .setAlarmTime ? .setResult(isAccepted) : .clearResult(isAccepted))
        default: break
        }
    }

    // MARK: - R22 Disable Safe Undo Path (#174)

    func disableWhoop5DeepData() {
        let family = currentModel.deviceFamily
        guard family == .whoop5 else {
            log("Deep-data disable: needs a WHOOP 5.0/MG strap selected — ignored."); return
        }
        guard state.connected, state.encryptedBond else {
            log("Deep-data disable: needs the full encrypted bond, not the live-HR-only link. Close the official WHOOP app, put the strap in pairing mode, and bond it to NOOP first — ignored."); return
        }
        guard r22DisableRun == nil else {
            log("Deep-data disable: a disable run is already walking its plan — ignored."); return
        }
        r22DisableRun = R22DisableReport()
        state.r22DisableReport = Self.r22ProbeWaiting
        log("Deep-data disable (#174): clearing the \(Whoop5Config.disableR22Sequence.count)-flag R22 sequence — writing '0' via SET_FF_VALUE(120), each verified with GET_FF_VALUE(128). Probing \(R22DisableReport.probeKey) first; the other flags are only written if that one moves.")
        advanceR22Disable()
    }

    func clearR22DisableReport() { state.r22DisableReport = nil }

    private func advanceR22Disable() {
        guard let step = r22DisableRun?.nextStep() else {
            finishR22Disable()
            return
        }
        guard let command = WhoopCommand(rawValue: step.opcode) else {
            log("Deep-data disable: refusing to send unknown opcode \(step.opcode)")
            finishR22Disable()
            return
        }
        let payload: [UInt8]
        if step.isWrite {
            payload = [0x01] + Whoop5Config.payloadBody(name: step.key, value: Whoop5Config.featureFlagOffValue)
            guard FeatureFlagWriteGate.admitsDisableWrite(opcode: step.opcode, payload: payload,
                                                          disableRunInFlight: r22DisableRun != nil) else {
                log("Deep-data disable: refusing to write \(step.key) — not admitted by the feature-flag gate")
                finishR22Disable()
                return
            }
        } else {
            guard FeatureFlagWriteGate.isReadBackOpcode(step.opcode) else {
                log("Deep-data disable: refusing to read with opcode \(step.opcode)")
                finishR22Disable()
                return
            }
            payload = DeviceConfigReadProbe.requestBody(key: step.key)
        }
        r22DisableStep &+= 1
        r22DisableAwaiting = step
        let armed = r22DisableStep
        transmit(command, payload, .withResponse)
        r22DisableTask?.cancel()
        r22DisableTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(Self.r22DisableStepTimeout))
            guard let self, !Task.isCancelled, self.r22DisableRun != nil, self.r22DisableStep == armed,
                  self.r22DisableAwaiting != nil else { return }
            self.r22DisableAwaiting = nil
            self.r22DisableRun?.noteTimeout(for: step, seconds: Int(Self.r22DisableStepTimeout))
            self.advanceR22Disable()
        }
    }

    private func finishR22Disable() {
        r22DisableTask?.cancel()
        r22DisableTask = nil
        guard let report = r22DisableRun else { return }
        r22DisableRun = nil
        r22DisableAwaiting = nil
        if report.outcomes.values.contains(where: { $0.isSuccess }) {
            state.r22FlagsAccepted = 0
        }
        let text = report.render()
        log("Deep-data disable (#174):\n\(text)")
        state.r22DisableReport = text
    }

    func handleR22DisableResponse(_ frame: [UInt8], isWhoop5: Bool) {
        guard r22DisableRun != nil, let step = r22DisableAwaiting else { return }
        r22DisableAwaiting = nil
        if step.isWrite {
            let resultCode: Int? = frame.count > 12 ? Int(frame[12]) : nil
            r22DisableRun?.noteWriteAck(resultCode: resultCode, for: step)
        } else {
            switch DeviceConfigReadProbe.parse(frame: frame, family: isWhoop5 ? .whoop5 : .whoop4,
                                               expecting: step.opcode) {
            case .success(let r): r22DisableRun?.noteReadBack(r, for: step)
            case .failure(let f): r22DisableRun?.noteReadFailure(f, for: step)
            }
        }
        advanceR22Disable()
    }

    func abandonR22DisableRun(_ why: String) {
        guard r22DisableRun != nil else { return }
        r22DisableRun?.noteAbandoned(why)
        finishR22Disable()
    }

    func hex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }
}

// MARK: - The link the wrist alarm is written over

extension BleGattTransport: GooseWristAlarmLink {
    /// Nil until an alarm command would reach the strap: linked, paired for real (`encryptedBond`, not the live heart
    /// rate shortcut), and past the connect handshake, which sets up the notifications the answers come on.
    var alarmStrapId: String? {
        guard state.connected, state.encryptedBond, connectSettledSignaled, cmdCharacteristic != nil,
              let strap = currentPeripheral, strap.state == .connected else { return nil }
        return strap.identifier.uuidString
    }

    var alarmStrapKind: DeviceFamily { currentModel.deviceFamily }
    var isActingOnClock: Bool { clock.isActing }
    var clockNote: StrapClockNote? { state.clockNote }

    func firstPaired() async -> Int? { await clock.firstPaired() }

    func agreeToSetClock() {
        if let read = clock.latest { clock.agree(toSetBy: read.wall - read.device) }
    }

    /// Carries out one step of `StrapAlarm`. The two that change the alarm ask the link for a receipt, so a busy link
    /// cannot drop them unseen (`writeFailed`).
    func writeAlarm(_ step: StrapAlarm.Step) -> Bool {
        let family = currentModel.deviceFamily
        switch step {
        case .wait: return true
        case .readClock: clock.ask()   // `StrapClock` alone tells the alarm what the strap said (`told`).
        case .setClock(let differenceSec):
            // Nothing is sent from here. `StrapClock` heard the same answer and sets the clock by the core's one rule
            // (`ClockPolicy`), which also says what the user is asked first.
            // What came of it is told by `told`: the new time, or that the clock is not set.
            log("Alarm: the strap's clock is \(abs(differenceSec)) s \(differenceSec > 0 ? "behind" : "ahead"); the alarm waits until it is set")
        case .readAlarm:
            questions.begin(.getAlarmTime)
            return transmit(.getAlarmTime, WhoopCommand.readAlarmPayload, .withoutResponse)
        case .setAlarm(let sec):
            // What it held before is not the answer to what it holds after this.
            questions.begin(.getAlarmTime)
            questions.begin(.disableAlarm)
            questions.begin(.setAlarmTime)
            return transmit(.setAlarmTime, WhoopCommand.setAlarmPayload(epochSec: UInt32(clamping: sec), family: family), .withResponse)
        case .clearAlarm:
            questions.begin(.getAlarmTime)
            questions.begin(.disableAlarm)
            questions.begin(.setAlarmTime)
            return transmit(.disableAlarm, WhoopCommand.clearAlarmPayload(family: family), .withResponse)
        }
        return true
    }
}
