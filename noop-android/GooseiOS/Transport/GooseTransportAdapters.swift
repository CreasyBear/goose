import Foundation
@preconcurrency import CoreBluetooth
import Combine
import os
import OSLog
import WhoopStore
import StrandAnalytics
import StrandCore
import WhoopProtocol

// Goose stand-ins for the upstream app-layer types (`up:Strand/Collect/StorePaths.swift`,
// `up:Strand/Data/DeviceRegistry.swift`), plus the relay that moves CoreBluetooth off the main queue (arch §0.7 b).

// MARK: - CoreBluetooth queue

/// The one serial queue every Goose `CBCentralManager` delivers on. Upstream delivered on the main queue.
enum GooseBLE {
    static let queue = DispatchQueue(label: "io.github.creasybear.goose.ble.queue", qos: .userInitiated)
}

/// Value-typed snapshot of a `CBPeripheral` extracted on `GooseBLE.queue`.
struct BlePeripheralSnapshot: Sendable, Equatable {
    let id: UUID
    let name: String?
    let state: CBPeripheralState

    init(_ peripheral: CBPeripheral) {
        self.id = peripheral.identifier
        self.name = peripheral.name
        self.state = peripheral.state
    }
}

/// Value-typed snapshot of CoreBluetooth advertisement metadata extracted on `GooseBLE.queue`.
struct BleAdvertisementSnapshot: Sendable, Equatable {
    let localName: String?
    let serviceUUIDs: [String]

    init(_ advertisementData: [String: Any]) {
        self.localName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        self.serviceUUIDs = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? [])
            .map { $0.uuidString.lowercased() }
    }
}

/// Value-typed snapshot of a `CBCharacteristic` extracted on `GooseBLE.queue`.
struct BleCharacteristicSnapshot: Sendable, Equatable {
    let uuidString: String
    let isNotifying: Bool
    let canRead: Bool
    let canWrite: Bool
    let canNotify: Bool
    let canIndicate: Bool

    init(_ characteristic: CBCharacteristic) {
        self.uuidString = characteristic.uuid.uuidString
        self.isNotifying = characteristic.isNotifying
        self.canRead = characteristic.properties.contains(.read)
        self.canWrite = characteristic.properties.contains(.write)
        self.canNotify = characteristic.properties.contains(.notify)
        self.canIndicate = characteristic.properties.contains(.indicate)
    }
}

/// Value-typed snapshot of a CoreBluetooth/ATT error extracted on `GooseBLE.queue`.
struct BleErrorSnapshot: Error, Sendable, Equatable {
    let localizedDescription: String
    let token: String
    let isInsufficientAuth: Bool
    let isPeerRemovedPairing: Bool
    let isConnectionTimeout: Bool
    let caseLabel: String

    init(_ error: Error) {
        self.localizedDescription = error.localizedDescription
        if let cb = error as? CBError {
            self.token = "cbError\(cb.code.rawValue)"
            self.caseLabel = "CBError.\(cb.code)(\(cb.code.rawValue))"
            self.isPeerRemovedPairing = cb.code == .peerRemovedPairingInformation
            self.isConnectionTimeout = cb.code == .connectionTimeout
        } else if let att = error as? CBATTError {
            self.token = "cbAttError\(att.code.rawValue)"
            self.caseLabel = "\(error)"
            self.isPeerRemovedPairing = false
            self.isConnectionTimeout = false
        } else {
            self.token = "code?"
            self.caseLabel = "\(error)"
            self.isPeerRemovedPairing = false
            self.isConnectionTimeout = false
        }
        if let att = error as? CBATTError,
           att.code == .insufficientEncryption || att.code == .insufficientAuthentication {
            self.isInsufficientAuth = true
        } else {
            let text = error.localizedDescription.lowercased()
            self.isInsufficientAuth = text.contains("encryption") || text.contains("authentication")
        }
    }
}

/// Pure value-typed CoreBluetooth event snapshots emitted on `GooseBLE.queue` and replayed on `@MainActor`.
enum BleEvent: Sendable {
    case state(CBManagerState, CBManagerAuthorization)
    case restore([BlePeripheralSnapshot])
    case discover(BlePeripheralSnapshot, BleAdvertisementSnapshot, Int)
    case connect(BlePeripheralSnapshot)
    case failToConnect(UUID, BleErrorSnapshot?)
    case disconnect(UUID, BleErrorSnapshot?)
    case rssi(UUID, Int, BleErrorSnapshot?)
    case services(UUID, [String], BleErrorSnapshot?)
    case characteristics(UUID, String, [BleCharacteristicSnapshot], BleErrorSnapshot?)
    case wrote(UUID, String, BleErrorSnapshot?)
    case value(UUID, String, [UInt8]?, BleErrorSnapshot?)
    case notifyState(UUID, String, Bool, BleErrorSnapshot?)
}

/// The CoreBluetooth callbacks an adopted BLE engine handles, on the main actor. `didUpdateValueFor` carries the
/// value read on the BLE queue: CoreBluetooth overwrites `characteristic.value` with the next notification, so a
/// later read on main could drop frames of a fast history offload.
@MainActor
protocol BLERelayTarget: AnyObject {
    func handleBleEvent(_ event: BleEvent)
}

/// The `CBCentralManagerDelegate`/`CBPeripheralDelegate` CoreBluetooth calls on `GooseBLE.queue`. It replays each
/// callback as a value-typed `BleEvent` on the main actor in arrival order (one `AsyncStream`, one consumer), so the
/// main-actor state machines keep single-queue ordering without shipping mutable CoreBluetooth objects across actors.
final class BLEDelegateRelay: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, Sendable {
    private struct ServiceKey: Hashable {
        let peripheralID: UUID
        let uuidString: String
    }

    private struct CharacteristicKey: Hashable {
        let peripheralID: UUID
        let uuidString: String
    }

    /// Lock-protected handle table keeping live CoreBluetooth references accessible for outbound GATT calls
    /// while `BleEvent` carries strictly value-typed `Sendable` snapshots.
    private struct HandleStore: @unchecked Sendable {
        var peripherals: [UUID: CBPeripheral] = [:]
        var services: [ServiceKey: CBService] = [:]
        var characteristics: [CharacteristicKey: CBCharacteristic] = [:]
    }

    private let events: AsyncStream<BleEvent>.Continuation
    private let handles = OSAllocatedUnfairLock(initialState: HandleStore())

    @MainActor
    init(target: some BLERelayTarget) {
        let (stream, events) = AsyncStream.makeStream(of: BleEvent.self)
        self.events = events
        super.init()
        Task { @MainActor [weak target] in
            for await event in stream {
                guard let target else { return }
                target.handleBleEvent(event)
            }
        }
    }

    deinit { events.finish() }

    func rememberPeripheral(_ peripheral: CBPeripheral) {
        handles.withLock { $0.peripherals[peripheral.identifier] = peripheral }
    }

    func peripheral(id: UUID) -> CBPeripheral? {
        handles.withLock { $0.peripherals[id] }
    }

    func service(peripheralID: UUID, uuidString: String) -> CBService? {
        handles.withLock { $0.services[ServiceKey(peripheralID: peripheralID, uuidString: uuidString.lowercased())] }
    }

    func characteristic(peripheralID: UUID, uuidString: String) -> CBCharacteristic? {
        handles.withLock { $0.characteristics[CharacteristicKey(peripheralID: peripheralID, uuidString: uuidString.lowercased())] }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        events.yield(.state(central.state, CBCentralManager.authorization))
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        // Claim restored peripherals here, on the BLE queue, so none of their callbacks land on a nil delegate
        // before the main-actor handler runs.
        let restored = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
        let snapshots = handles.withLock { store -> [BlePeripheralSnapshot] in
            restored.map { p in
                p.delegate = self
                store.peripherals[p.identifier] = p
                return BlePeripheralSnapshot(p)
            }
        }
        events.yield(.restore(snapshots))
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        handles.withLock { $0.peripherals[peripheral.identifier] = peripheral }
        events.yield(.discover(BlePeripheralSnapshot(peripheral), BleAdvertisementSnapshot(advertisementData), RSSI.intValue))
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        handles.withLock { $0.peripherals[peripheral.identifier] = peripheral }
        events.yield(.connect(BlePeripheralSnapshot(peripheral)))
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        events.yield(.failToConnect(peripheral.identifier, error.map(BleErrorSnapshot.init)))
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        events.yield(.disconnect(peripheral.identifier, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        events.yield(.rssi(peripheral.identifier, RSSI.intValue, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let serviceUUIDs = handles.withLock { store -> [String] in
            let services = peripheral.services ?? []
            for service in services {
                store.services[ServiceKey(peripheralID: peripheral.identifier, uuidString: service.uuid.uuidString.lowercased())] = service
            }
            return services.map { $0.uuid.uuidString }
        }
        events.yield(.services(peripheral.identifier, serviceUUIDs, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let charSnapshots = handles.withLock { store -> [BleCharacteristicSnapshot] in
            let chars = service.characteristics ?? []
            for ch in chars {
                store.characteristics[CharacteristicKey(peripheralID: peripheral.identifier, uuidString: ch.uuid.uuidString.lowercased())] = ch
            }
            return chars.map(BleCharacteristicSnapshot.init)
        }
        events.yield(.characteristics(peripheral.identifier, service.uuid.uuidString, charSnapshots, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        events.yield(.wrote(peripheral.identifier, characteristic.uuid.uuidString, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let bytes = characteristic.value.map { [UInt8]($0) }
        events.yield(.value(peripheral.identifier, characteristic.uuid.uuidString, bytes, error.map(BleErrorSnapshot.init)))
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic,
                    error: Error?) {
        events.yield(.notifyState(peripheral.identifier, characteristic.uuid.uuidString, characteristic.isNotifying, error.map(BleErrorSnapshot.init)))
    }
}

// MARK: - Send policy

/// Opcodes Goose never writes to any strap, whatever the family or opt-in (D0). The same list as Android's
/// `CommandSendPolicy.FORBIDDEN`: force-trim, reboot (29), power-cycle (32), set-read-pointer, the firmware-load,
/// DFU and fuel-gauge-reset family, and the undocumented 155–159. `BLEManager.send` checks it before framing.
enum GooseBleSendPolicy {
    static let forbiddenOpcodes: Set<UInt8> = [25, 29, 32, 33, 36, 37, 38, 45, 83, 99, 142, 143, 144,
                                               155, 156, 157, 158, 159]

    static func isForbidden(opcode: UInt8) -> Bool { forbiddenOpcodes.contains(opcode) }

    /// `HISTORICAL_DATA_RESULT`: the history-chunk ack that can move the strap's trim pointer (D43-1).
    static let historyAckOpcode: UInt8 = 23
    /// Android `CommandSendPolicy.PERSISTENT_SETTING_WRITES`: rename (77 on 4.0, 140 on 5/MG), SET_DEVICE_CONFIG (119)
    /// and SET_CONFIG (120) change what the strap stores (D43-2).
    static let persistentSettingWrites: Set<UInt8> = [77, 119, 120, 140]

    /// Why `send` must refuse `opcode`, or nil when it may go on to the family checks. Forbidden opcodes are refused
    /// whatever the gates say. `isVerifiedDisableWrite` is the 120 undo a disable run is walking
    /// (`FeatureFlagWriteGate.admitsDisableWrite`), which Android also lets through with the opt-in off
    /// (`isVerifiedSafeStopOrRestore`).
    static func refusal(opcode: UInt8, gates: GooseBleSafetyGates, isVerifiedDisableWrite: Bool = false) -> String? {
        if isForbidden(opcode: opcode) { return "opcode \(opcode) is forbidden on every strap" }
        if opcode == historyAckOpcode && !gates.historyAckEnabled { return "history acknowledgement is off" }
        if persistentSettingWrites.contains(opcode) && !gates.persistentStrapWritesEnabled
            && !(opcode == 120 && isVerifiedDisableWrite) {
            return "persistent strap setting writes are off"
        }
        return nil
    }
}

/// The owner's two BLE safety opt-ins, both off in a fresh install (Android `NoopPrefs.historyAckEnabled` and the
/// persistent-setting-writes owner action). Stored in the App Group defaults; an unreadable setting counts as off.
struct GooseBleSafetyGates: Equatable, Sendable {
    static let historyAckKey = "goose.ble.history_ack_enabled"
    static let persistentWritesKey = "goose.ble.persistent_writes_enabled"
    /// Set once somebody answered the question or used its switch. Before this key, a tap on either switch stored both, so an
    /// "off" without it may be nobody's answer (strap-88).
    static let historyAckAnsweredKey = "goose.ble.history_ack_answered"

    /// May Goose tell the strap what it has saved (`GooseFormatter.tellStrapQuestion`)? The one stored choice, with three
    /// states: nil until somebody answers, then yes or no.
    var historyAck: Bool?
    var persistentStrapWritesEnabled = false

    private struct RevisionObserverBox {
        var nextId: UInt64 = 1
        var observers: [UInt64: @Sendable () -> Void] = [:]
    }

    private static let historyAckOfferedBox = OSAllocatedUnfairLock(initialState: true)
    private static let defaultsSuiteOverrideBox = OSAllocatedUnfairLock<String?>(initialState: nil)
    private static let sampleModeBox = OSAllocatedUnfairLock(initialState: false)
    private static let historyAckRevisionBox = OSAllocatedUnfairLock<UInt64>(initialState: 0)
    private static let revisionObservers = OSAllocatedUnfairLock(initialState: RevisionObserverBox())

    /// Whether Goose offers this choice at all. Production offers it (`true`, strictly default `false` until answered)
    /// now that lost-frame holding (`Backfiller.swift:1410-1430`, `StrapFrameCount.swift`) holds incomplete blocks;
    /// tests may override to verify withheld states.
    static var historyAckOffered: Bool {
        get { historyAckOfferedBox.withLock { $0 } }
        set {
            let changed = historyAckOfferedBox.withLock { current -> Bool in
                guard current != newValue else { return false }
                current = newValue
                return true
            }
            if changed { bumpHistoryAckRevision() }
        }
    }

    /// Whether Sample mode is active or switching. While true, `current` returns default-off gates
    /// without reading or exposing live preferences.
    static var isSampleMode: Bool {
        sampleModeBox.withLock { $0 }
    }

    /// Updates Sample-mode gating state in a Swift 6 concurrency-safe manner; any transition increments
    /// `historyAckRevision` and notifies active offload coordinators to invalidate in-flight attempts.
    static func setSampleMode(_ active: Bool) {
        let changed = sampleModeBox.withLock { current -> Bool in
            guard current != active else { return false }
            current = active
            return true
        }
        if changed { bumpHistoryAckRevision() }
    }

    /// Resets Sample-mode gating state in tests.
    static func resetSampleModeForTest() {
        setSampleMode(false)
    }

    /// Monotonic counter incremented on every history-ACK consent change, offer-gate change, or Sample transition.
    static var historyAckRevision: UInt64 {
        historyAckRevisionBox.withLock { $0 }
    }

    static func bumpHistoryAckRevision() {
        historyAckRevisionBox.withLock { $0 &+= 1 }
        let handlers = revisionObservers.withLock { Array($0.observers.values) }
        for handler in handlers { handler() }
    }

    static func addRevisionObserver(_ handler: @escaping @Sendable () -> Void) -> UInt64 {
        revisionObservers.withLock { box in
            let id = box.nextId
            box.nextId &+= 1
            box.observers[id] = handler
            return id
        }
    }

    static func removeRevisionObserver(_ id: UInt64) {
        revisionObservers.withLock { _ = $0.observers.removeValue(forKey: id) }
    }

    /// Isolates `GooseBleSafetyGates.current` to a scratch `UserDefaults(suiteName:)` in tests so live App Group
    /// defaults are never read or mutated.
    static func setDefaultsSuiteForTest(_ suiteName: String?) {
        defaultsSuiteOverrideBox.withLock { $0 = suiteName }
    }

    /// Whether Goose tells the strap. A question nobody has answered counts as no.
    var historyAckEnabled: Bool {
        get { Self.historyAckOffered && historyAck == true }
        set { historyAck = newValue }
    }

    init(historyAckEnabled: Bool? = nil, persistentStrapWritesEnabled: Bool = false) {
        historyAck = historyAckEnabled
        self.persistentStrapWritesEnabled = persistentStrapWritesEnabled
    }

    init(defaults: UserDefaults) {
        // An "on" is somebody's in any case: only its own switch could store it.
        let isOn = defaults.bool(forKey: Self.historyAckKey)
        historyAck = isOn || defaults.bool(forKey: Self.historyAckAnsweredKey) ? isOn : nil
        persistentStrapWritesEnabled = defaults.bool(forKey: Self.persistentWritesKey)
    }

    /// Read at each send, so a toggle in More applies to the next write without reconnecting.
    /// Strictly Sample-aware: while Sample mode is active or switching, returns default-off gates
    /// without reading or exposing live preferences.
    static var current: GooseBleSafetyGates {
        if sampleModeBox.withLock({ $0 }) {
            return GooseBleSafetyGates()
        }
        if let suite = defaultsSuiteOverrideBox.withLock({ $0 }), let isolated = UserDefaults(suiteName: suite) {
            return GooseBleSafetyGates(defaults: isolated)
        }
        return GooseBleSafetyGates(defaults: WidgetSnapshot.sharedDefaults())
    }

    /// It is on the disk before this returns: an "off" that a dying phone forgets would tell the strap again. An answer
    /// that nobody gave is not written, so a change of the other switch does not answer the question.
    func save(to defaults: UserDefaults = WidgetSnapshot.sharedDefaults()) {
        let previous = GooseBleSafetyGates(defaults: defaults)
        if let historyAck {
            defaults.set(historyAck, forKey: Self.historyAckKey)
            defaults.set(true, forKey: Self.historyAckAnsweredKey)
        }
        defaults.set(persistentStrapWritesEnabled, forKey: Self.persistentWritesKey)
        defaults.synchronize()
        if previous.historyAck != historyAck {
            Self.bumpHistoryAckRevision()
        }
    }
}

// MARK: - Storage paths

/// Where the strap store and strap log live. The store stays in the app's own Application Support, never the
/// App Group: the background BLE session keeps it open, and a lock held in a shared container while suspended
/// gets the app killed (`0xdead10cc`).
enum StorePaths {
    static func defaultDatabasePath() throws -> String {
        #if DEBUG
        if let overrideDir = WidgetSnapshot.uiTestStoreDirectory() {
            try FileManager.default.createDirectory(at: overrideDir, withIntermediateDirectories: true)
            let db = overrideDir.appendingPathComponent("whoop.sqlite")
            for suffix in ["", "-wal", "-shm"] where FileManager.default.fileExists(atPath: db.path + suffix) {
                protect(db.path + suffix)
            }
            return db.path
        }
        #endif
        let dir = try directory("Goose")
        let db = dir.appendingPathComponent("whoop.sqlite")
        // The strap reconnects while the phone is locked, so the files must stay readable after first unlock.
        for suffix in ["", "-wal", "-shm"] where FileManager.default.fileExists(atPath: db.path + suffix) {
            protect(db.path + suffix)
        }
        return db.path
    }

    static func strapLogDirectory() throws -> URL {
        var dir = try directory("Goose/strap-log")
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
        return dir
    }

    private static func directory(_ path: String) throws -> URL {
        let dir = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                              appropriateFor: nil, create: true)
            .appendingPathComponent(path, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        protect(dir.path)
        return dir
    }

    private static func protect(_ path: String) {
        #if os(iOS)
        try? FileManager.default.setAttributes([.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                                               ofItemAtPath: path)
        #endif
    }
}

/// The paired-device cache `SourceCoordinator` watches. Only the reads and sightings it uses; registry writes run
/// off the main actor (`DeviceRegistryStore` is synchronous GRDB), then the cache reloads.
@MainActor
final class DeviceRegistry: ObservableObject {
    @Published private(set) var devices: [PairedDevice] = []
    @Published private(set) var activeDeviceId: String = "my-whoop"
    @Published private(set) var lastWriteError: String?

    private static let logger = Logger(subsystem: "io.github.creasybear.goose", category: "DeviceRegistry")
    private let store: DeviceRegistryStore

    private let clock: GooseClock
    init(store: DeviceRegistryStore, clock: GooseClock = .live()) {
        self.store = store
        self.clock = clock
    }

    @discardableResult
    func reload() -> Task<Void, Never> { update { _ in } }

    func setPeripheralId(_ id: String, peripheralId: String?) {
        update { try $0.setPeripheralId(id, peripheralId: peripheralId) }
    }

    func touchLastSeen(_ id: String, at ts: Int? = nil) {
        let ts = ts ?? Int(clock.snapshot().epochSeconds)
        update { try $0.touchLastSeen(id, at: ts) }
    }

    func device(forPeripheralId peripheralId: String) -> PairedDevice? {
        devices.first { $0.peripheralId == peripheralId }
    }

    /// The last queued write. Each write waits for the one before, so an older `all()` snapshot can never be
    /// published after a newer one.
    private var pendingUpdate: Task<Void, Never>?

    /// Runs `write` then reloads, off the main actor and after every earlier update. The returned task finishes once
    /// the reload is published.
    @discardableResult
    func update(_ write: @escaping @Sendable (DeviceRegistryStore) throws -> Void) -> Task<Void, Never> {
        let store = store, prior = pendingUpdate
        let task = Task {
            await prior?.value
            let result = await Task.detached { () -> Result<[PairedDevice], Error> in
                do {
                    try write(store)
                    return .success(try store.all())
                } catch {
                    return .failure(error)
                }
            }.value
            switch result {
            case .success(let rows):
                lastWriteError = nil
                devices = rows
                if let active = rows.first(where: { $0.status == .active })?.id { activeDeviceId = active }
            case .failure(let error):
                lastWriteError = error.localizedDescription
                Self.logger.error("DeviceRegistry update failed: \(error.localizedDescription, privacy: .public)")
            }
        }
        pendingUpdate = task
        return task
    }
}

/// Counts the END records the Backfiller must retain until CoreBluetooth confirms their writes.
struct GooseHistoryAckCoverage: Codable, Equatable, Sendable {
    private(set) var endsSeen = 0
    private(set) var sawShortEnd = false
    private(set) var sawComplete = false
    private(set) var queued = 0
    private(set) var confirmed = 0
    private(set) var failed = 0

    init() {}

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        endsSeen = try c.decode(Int.self, forKey: .endsSeen)
        sawShortEnd = try c.decode(Bool.self, forKey: .sawShortEnd)
        sawComplete = try c.decodeIfPresent(Bool.self, forKey: .sawComplete) ?? false
        queued = try c.decode(Int.self, forKey: .queued)
        confirmed = try c.decode(Int.self, forKey: .confirmed)
        failed = try c.decode(Int.self, forKey: .failed)
    }

    var hasPendingAcknowledgements: Bool {
        queued > confirmed + failed
    }

    var isComplete: Bool {
        !sawShortEnd && queued == endsSeen && confirmed == endsSeen && failed == 0
            && (endsSeen > 0 || sawComplete)
    }

    @MainActor mutating func observe(_ frame: [UInt8], parsed: ParsedFrame, family: DeviceFamily) -> HistoricalMeta {
        let meta = classifyHistoricalMeta(parsed)
        // Backfiller also banks a short WHOOP 5 END which lacks enough bytes for classifyHistoricalMeta.
        switch meta {
        case .end:
            recordEnd(hasTrimToken: Backfiller.endData(from: frame, family: family) != nil)
        case .complete:
            sawComplete = true
        case .other where family == .whoop5 && parsed.ok && parsed.typeName == "METADATA"
            && parsed.parsed["meta_type"] == .string("HISTORY_END(2)"):
            recordEnd(hasTrimToken: false)
        default:
            break
        }
        return meta
    }

    private mutating func recordEnd(hasTrimToken: Bool) {
        endsSeen += 1
        sawShortEnd = sawShortEnd || !hasTrimToken
    }

    mutating func queuedAcknowledgement() { queued += 1 }

    mutating func completedAcknowledgement(success: Bool) {
        if success { confirmed += 1 }
        else { failed += 1 }
    }
}

/// Which question to the strap an answer is to. The strap gives the number of a command back with its answer. One question can be
/// sent in more than one form, each with a number of its own. An answer that names a question from before the last one is of a
/// moment that is over. One that names none (a WHOOP 4.0 sometimes gives 0 back), or one that this app never asked, tells nothing
/// about that and is read.
struct GooseStrapQuestions: Sendable {
    private var now: [UInt8: Set<UInt8>] = [:], past: [UInt8: Set<UInt8>] = [:]

    /// A new question goes out with this command, or what it asks about is changed.
    mutating func begin(_ command: WhoopCommand) {
        past[command.rawValue, default: []].formUnion(now[command.rawValue] ?? [])
        now[command.rawValue] = []
    }

    /// The numbers go round, so one can be of a past question and of this one.
    mutating func sent(_ command: WhoopCommand, number: UInt8) {
        now[command.rawValue, default: []].insert(number)
        past[command.rawValue]?.remove(number)
    }

    /// Unlike isPast, positive attribution requires an outstanding question. Both payload
    /// variants of a clock request complete together, so its second reply cannot advance twice.
    mutating func accept(_ command: WhoopCommand, number: Int?) -> Bool {
        guard let value = number.flatMap({ UInt8(exactly: $0) }), value != 0,
              now[command.rawValue]?.contains(value) == true else { return false }
        begin(command)
        return true
    }

    func isPast(_ command: WhoopCommand, number: Int?) -> Bool {
        guard let number = number.flatMap({ UInt8(exactly: $0) }), number != 0 else { return false }
        return past[command.rawValue]?.contains(number) == true
    }
}

/// CoreBluetooth gives each confirmed write a FIFO callback with no command bytes.
/// Keep ordinary command writes in the queue so their callbacks cannot confirm a history ACK.
struct GooseCommandWriteReceipts: Sendable {
    private var sessions: [UUID?] = []

    mutating func enqueue(historySession: UUID? = nil) { sessions.append(historySession) }
    mutating func complete() -> UUID? { sessions.isEmpty ? nil : sessions.removeFirst() }
}

/// Collector and Backfiller both keep this lease with their buffered frames. After a mode change
/// or restore, an old buffer can neither write into a new store incarnation nor publish a receipt.
///
/// With `keepRefused` nothing is ever refused to the collector of a live stream: what the store does not take is handed there,
/// and that keeps it. The collector is answered when that is done. Nobody else has such a reading. History has none, because an
/// END may only be told for what was stored.
@MainActor
final class GooseStrapStoreWriter: StoreWriting, BackfillStoreWriting {
    private let store: WhoopStore
    private let generation: UInt64
    private let clockEpoch: () -> Int
    private let stillOwnsWrite: () -> Bool
    private let keepRefused: ((Streams, String, WriteClock) async -> Void)?
    /// How many batches were not stored. A collector takes such a batch back and says nothing.
    private(set) var refusals = 0

    init(store: WhoopStore, generation: UInt64, clockEpoch: @escaping () -> Int,
         stillOwnsWrite: @escaping () -> Bool = { true },
         keepRefused: ((Streams, String, WriteClock) async -> Void)? = nil) {
        self.store = store
        self.generation = generation
        self.clockEpoch = clockEpoch
        self.stillOwnsWrite = stillOwnsWrite
        self.keepRefused = keepRefused
    }

    func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        do { return try await write(streams, deviceId: deviceId, clock: clock) } catch {
            refusals += 1
            guard let keepRefused else { throw error }
            if !streams.isEmpty { await keepRefused(streams, deviceId, clock) }
            return (0, 0, 0, 0, 0, 0, 0, 0)
        }
    }

    private func write(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { generation in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            let mark = await GooseOffloadLedger.shared.willWrite(deviceId: deviceId, clockEpoch: clockEpoch())
            guard GooseWriterAdmission.shared.isCurrent(generation), stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            let counts = try await store.insert(streams, deviceId: deviceId, clock: clock)
            await GooseOffloadLedger.shared.didWrite(mark)
            guard GooseWriterAdmission.shared.isCurrent(generation), stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            GooseStoreRevisions.shared.committed()
            return counts
        }
    }

    #if canImport(Compression)
    func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            try await store.enqueueRawBatch(meta, frames: frames)
        }
    }
    #endif

    func recordHistoryReceipt(_ entry: HistoryBlockReceipt.Entry) async throws -> Int {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            return try await store.recordHistoryReceipt(entry)
        }
    }

    func commitHistoryBlockClearingHold(
        _ entry: HistoryBlockReceipt.Entry,
        trimCursor: Int,
        clearHoldCursors: [String],
        clearStateKey: String?,
        expectedPriorReceipt: ExpectedPriorReceiptCheck?,
        permit: HistoryCommitPermit?
    ) async throws -> Int {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            return try await store.commitHistoryBlockClearingHold(
                entry,
                trimCursor: trimCursor,
                clearHoldCursors: clearHoldCursors,
                clearStateKey: clearStateKey,
                expectedPriorReceipt: expectedPriorReceipt,
                permit: permit
            )
        }
    }

    func persistStrapHoldAtomically(
        cursors: [StrapHoldWriteEntry],
        stateKey: String,
        stateMutation: HistoryStateMutation
    ) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            try await store.persistStrapHoldAtomically(
                cursors: cursors,
                stateKey: stateKey,
                stateMutation: stateMutation
            )
        }
    }

    func hasPersistedStrapHold(for deviceId: String) async throws -> Bool {
        try await store.hasPersistedStrapHold(for: deviceId)
    }

    func clearPersistedStrapHoldAtomically(for deviceId: String) async throws -> Bool {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            return try await store.clearPersistedStrapHoldAtomically(for: deviceId)
        }
    }

    func verifyLatestHistoryReceipt(source: String, revision: Int, digest: String, endHex: String) async throws -> Bool {
        try await store.verifyLatestHistoryReceipt(source: source, revision: revision, digest: digest, endHex: endHex)
    }

    func historyStateString(forKey key: String) async throws -> String? {
        try await store.historyStateString(forKey: key)
    }

    func setHistoryStateString(_ value: String?, forKey key: String) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            try await store.setHistoryStateString(value, forKey: key)
        }
    }

    func setCursor(_ name: String, _ value: Int) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
            guard stillOwnsWrite() else { throw GooseWriterAdmission.Refusal.stale }
            try await store.setCursor(name, value)
        }
    }

    func cursor(_ name: String) async throws -> Int? { try await store.cursor(name) }
}
