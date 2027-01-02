import Foundation
import Combine
@preconcurrency import CoreBluetooth
import WhoopProtocol
import WhoopStore

/// An ISOLATED standard-Bluetooth Heart-Rate source for generic HR straps
/// (Polar / Wahoo / Coospo / Garmin HRM / Amazfit Helio broadcast) that expose the standard
/// BLE Heart Rate Service (0x180D) with the Heart Rate Measurement characteristic (0x2A37).
///
/// WHOOP-FIRST ISOLATION: this class runs its OWN `CBCentralManager` and never imports, calls, or
/// shares state with `BLEManager`. The WHOOP path cannot regress because of anything here — the two
/// CoreBluetooth flows are fully independent. The only shared surfaces are `LiveState` (so the
/// existing Live UI shows the strap's HR) and the `take` closure, which hands each reading to the core's
/// `Collector` with the time it came. Nothing is kept here.
@MainActor
public final class StandardHRSource: NSObject, ObservableObject {

    // MARK: - Public model

    /// A generic HR strap seen during a scan.
    public struct DiscoveredStrap: Identifiable, Equatable {
        public let id: UUID
        public let name: String
        public let rssi: Int
    }

    /// Straps discovered during the current scan, keyed by peripheral identifier, ordered by proximity —
    /// strongest signal (closest) FIRST — so the strap the user is standing next to surfaces at the top of
    /// a crowded gym list. Maintained by `upsertByProximity`.
    @Published public private(set) var discovered: [DiscoveredStrap] = []

    /// Upsert a freshly-seen strap into the discovered list (same peripheral id updates in place with the
    /// newest RSSI) and keep it ordered by proximity — strongest RSSI first. Pure so the dedup + ordering
    /// contract is unit-testable without CoreBluetooth. Live RSSI is noisy, so a busy list can reorder as
    /// signals fluctuate; that's the accepted cost of "closest first" and matches every BLE scanner UI.
    nonisolated static func upsertByProximity(_ list: [DiscoveredStrap], _ strap: DiscoveredStrap) -> [DiscoveredStrap] {
        var out = list
        if let idx = out.firstIndex(where: { $0.id == strap.id }) {
            out[idx] = strap
        } else {
            out.append(strap)
        }
        // Stable descending by RSSI: a higher (less negative) dBm is closer. `sorted` is a stable sort in
        // Swift, so straps at equal RSSI keep their existing relative order (no needless churn).
        return out.sorted { $0.rssi > $1.rssi }
    }
    /// True while a scan is running (UI affordance).
    @Published public private(set) var scanning: Bool = false
    /// The connected strap's standard Battery Service (0x180F) level, 0–100, once read. nil until then
    /// or for a strap that doesn't expose the battery service. Surfaced on the device card the same way
    /// the WHOOP strap battery is. Cleared on disconnect/stop so a stale value can't outlive the link.
    @Published public private(set) var batteryPct: Int? = nil

    // MARK: - Standard BLE UUIDs

    private static let heartRateService = CBUUID(string: "180D")
    private static let heartRateMeasurement = CBUUID(string: "2A37")
    /// Standard Battery Service + Battery Level characteristic (a generic strap usually exposes these).
    private static let batteryService = CBUUID(string: "180F")
    private static let batteryLevel = CBUUID(string: "2A19")

    // Standard fitness-sensor services + measurement characteristics — discovered and subscribed
    // ADDITIVELY alongside HR if the connected device exposes them (a footpod / bike speed-cadence sensor
    // / power meter). A device without these simply yields no such characteristic; the HR path is wholly
    // unaffected. Speed/cadence/power surface on `LiveState.sensor*`, NEVER on `heartRate`.
    private static let rscService = CBUUID(string: "1814")           // Running Speed and Cadence
    private static let rscMeasurement = CBUUID(string: "2A53")
    private static let cscService = CBUUID(string: "1816")           // Cycling Speed and Cadence
    private static let cscMeasurement = CBUUID(string: "2A5B")
    private static let cpsService = CBUUID(string: "1818")           // Cycling Power
    private static let cpsMeasurement = CBUUID(string: "2A63")
    /// The three fitness-sensor measurement characteristics we read, mapped to their UUID16 short form.
    private static let fitnessSensorChars: [(CBUUID, String)] = [
        (rscMeasurement, "2A53"), (cscMeasurement, "2A5B"), (cpsMeasurement, "2A63"),
    ]
    private static func fitnessSensorUUID16(for uuid: CBUUID) -> String? {
        fitnessSensorChars.first(where: { $0.0 == uuid })?.1
    }

    /// Derives instantaneous speed/cadence from successive CSC/CPS cumulative counters. Per-source so a
    /// reconnect / new session starts fresh (reset on stop/disconnect). Pure value type in WhoopProtocol.
    private var rateComputer = FitnessRateComputer()
    /// Logs the first fitness-sensor sample of a connection only; reset on stop/disconnect.
    private var loggedFirstSensor = false

    // MARK: - Dependencies (injected — no BLEManager reference)

    private let live: LiveState
    private let take: (_ hr: Int, _ rr: [Int], _ contact: StandardHRContact, _ atRecvMs: Int64) -> Void
    /// The stream has ended: what is waiting is stored now.
    private let ended: () -> Void
    private let deviceId: String
    /// Optional hook fired with the strap's battery percent (0–100) whenever it's read off 0x2A19.
    /// Wired (via `SourceCoordinator`) into `LiveState.setBattery` so a generic strap surfaces its
    /// charge the same place the WHOOP strap does. Default no-op keeps the discovery-only scanner and
    /// existing call sites silent / compiling unchanged.
    private let onBattery: (Int) -> Void
    /// Diagnostic sink for the connect lifecycle. Wired (via `SourceCoordinator`) to the SAME strap-log
    /// sink `BLEManager` uses, so the generic-HR path is no longer invisible in a bug report (issue #421).
    /// Every line is prefixed `"HR-strap: "` so it's distinguishable from WHOOP lines in the shared log.
    /// Default no-op keeps existing call sites compiling and the discovery-only scanner silent.
    private let log: (String) -> Void

    /// Logs the FIRST HR sample of a connection only (never every notification); reset on stop/disconnect.
    private var loggedFirstHR = false

    // MARK: - CoreBluetooth state (OWN central, separate from WHOOP)

    private lazy var relay = BLEDelegateRelay(target: self)
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    /// A peripheral asked to connect before `centralManagerDidUpdateState` reported `.poweredOn`.
    private var pendingConnectID: UUID?
    /// Peripherals retained by identifier so a chosen one survives until connection.
    private var seenPeripherals: [UUID: CBPeripheral] = [:]

    // MARK: - Init

    /// - Parameters:
    ///   - live: the shared `LiveState` the Live UI observes.
    ///   - deviceId: the datastore device id these samples are attributed to.
    ///   - take: every reading as it comes. ended: the link is gone.
    ///   - log: connect-lifecycle diagnostics sink, wired at the composition root to the same strap log
    ///     `BLEManager` writes to (issue #421). Defaults to a no-op so the discovery-only scanner and
    ///     existing call sites stay silent / compile unchanged.
    public init(live: LiveState,
                deviceId: String,
                take: @escaping (_ hr: Int, _ rr: [Int], _ contact: StandardHRContact, _ atRecvMs: Int64) -> Void,
                ended: @escaping () -> Void,
                log: @escaping (String) -> Void = { _ in },
                onBattery: @escaping (Int) -> Void = { _ in }) {
        self.live = live
        self.deviceId = deviceId
        self.take = take
        self.ended = ended
        self.log = log
        self.onBattery = onBattery
        super.init()
        // Goose: callbacks arrive on `GooseBLE.queue` and `relay` replays them on the main actor.
        self.central = CBCentralManager(delegate: relay, queue: GooseBLE.queue)
    }

    // MARK: - Scanning

    /// Begin scanning for generic HR straps advertising the 0x180D service.
    public func scan() {
        discovered.removeAll()
        seenPeripherals.removeAll()
        scanning = true
        log("HR-strap: scanning for standard heart-rate straps (0x180D)…")
        guard central.state == .poweredOn else {
            log("HR-strap: Bluetooth not powered on (state=\(central.state.rawValue)) — scan deferred until ready")
            return   // deferred until poweredOn
        }
        central.scanForPeripherals(withServices: [Self.heartRateService],
                                   options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
    }

    /// Stop an in-progress scan.
    public func stopScan() {
        scanning = false
        if central.state == .poweredOn { central.stopScan() }
    }

    // MARK: - Connecting

    /// Connect to the chosen discovered strap and start streaming its HR.
    public func connect(_ id: UUID) {
        stopScan()
        // Before the radio is up a retrieve answers nothing even for a strap this device has been bonded
        // to for weeks, and the branch below would read that as "never seen" and arm a scan (#2433).
        // Park the intent instead: `centralManagerDidUpdateState` asks again once the answer means
        // something.
        guard central.state == .poweredOn else {
            pendingConnectID = id
            log("HR-strap: connect to \(id) deferred - Bluetooth not powered on (state=\(central.state.rawValue))")
            return
        }
        // Reach the peripheral directly: use the freshly-discovered handle if we have it, else ask
        // CoreBluetooth for the cached peripheral by identifier (a strap we've connected before). This is
        // what lets the active-strap switch CONNECT without depending on a fresh scan — the switchToStrap
        // path only ever scanned before, so a Polar etc. was discovered but never connected (#421).
        let p = seenPeripherals[id] ?? central.retrievePeripherals(withIdentifiers: [id]).first
        guard let p else {
            // Never seen by this Mac/iPhone yet → remember it and scan; didDiscover connects it on sight.
            pendingConnectID = id
            log("HR-strap: strap \(id) not cached yet — scanning to find it")
            scan()
            return
        }
        seenPeripherals[id] = p
        peripheral = p
        p.delegate = relay
        log("HR-strap: connecting to \(id)")
        central.connect(p, options: nil)
    }

    /// Tear down: cancel the peripheral connection and stop scanning. Idempotent.
    public func stop() {
        stopScan()
        pendingConnectID = nil
        if let p = peripheral {
            central.cancelPeripheralConnection(p)
        }
        peripheral = nil
        loggedFirstHR = false         // a later reconnect should log its first sample again
        loggedFirstSensor = false
        batteryPct = nil              // a stale charge must not outlive the link
        ended()
        live.clearBiometrics()
        live.clearSensorMetrics()     // a stale speed/cadence/power panel must not outlive the link
        rateComputer.reset()          // next CSC/CPS packet is a first packet again (no carry-over)
        live.connected = false
    }

    // MARK: - Fitness-sensor ingest (additive — never touches HR / scoring)

    /// Decode one RSC/CSC/CPS measurement and fold it onto `LiveState`'s additive sensor channel. RSC
    /// carries speed + cadence directly; CSC/CPS carry cumulative counters that the rate computer turns
    /// into instantaneous speed/cadence; CPS carries power directly. A field we can't derive yet (a first
    /// CSC/CPS packet) is left as-is rather than zeroed, so the panel shows the last good value, not a
    /// fabricated 0. Nothing here writes `live.heartRate`, `live.rr`, a stored reading, or any scorer.
    private func ingestFitnessSensor(uuid16: String, bytes: [UInt8]) {
        guard let reading = FitnessSensorDecode.decode(uuid16: uuid16, bytes) else { return }
        if !loggedFirstSensor {
            loggedFirstSensor = true
            log("HR-strap: receiving \(reading.kind.displayName) data — first reading")
        }
        // RSC: direct instantaneous speed + cadence.
        if let kmh = reading.speedKmh { live.sensorSpeedKmh = kmh }
        if let spm = reading.runningCadenceSpm { live.sensorCadence = Double(spm) }
        // CPS: direct instantaneous power.
        if let w = reading.instantaneousPowerWatts { live.sensorPowerWatts = w }
        // CSC / CPS: derive instantaneous speed/cadence from successive cumulative counters.
        let rates = rateComputer.update(reading)
        if let kmh = rates.speedKmh { live.sensorSpeedKmh = kmh }
        if let rpm = rates.crankRpm { live.sensorCadence = rpm }
    }

    // CB delegate callbacks live in the extensions below. Goose: `BLEDelegateRelay` receives them on
    // `GooseBLE.queue` and replays them on the main actor, so MainActor isolation is sound.
}

// MARK: - BLEDelegateRelay Target

extension StandardHRSource: BLERelayTarget {
    func handleBleEvent(_ event: BleEvent) {
        switch event {
        case .state(let state, _):
            handleStateUpdate(state)
        case .restore:
            break
        case .discover(let snap, let adv, let rssi):
            handleDiscover(snap, advertisement: adv, rssi: rssi)
        case .connect(let snap):
            handleConnect(snap)
        case .failToConnect(_, let error):
            log("HR-strap: WARNING failed to connect — \(error?.localizedDescription ?? "unknown error")")
            live.connected = false
        case .disconnect(let id, let error):
            handleDisconnect(id, error: error)
        case .rssi:
            break
        case .services(let id, let serviceUUIDs, let error):
            handleServicesDiscovered(peripheralID: id, serviceUUIDs: serviceUUIDs, error: error)
        case .characteristics(let id, let serviceUUID, let chars, let error):
            handleCharacteristicsDiscovered(peripheralID: id, serviceUUID: serviceUUID, chars: chars, error: error)
        case .wrote:
            break
        case .value(_, let charUUID, let bytes, let error):
            handleUpdatedValue(charUUIDString: charUUID, bytes: bytes, error: error)
        case .notifyState(_, let charUUID, let isNotifying, let error):
            guard CBUUID(string: charUUID) == Self.heartRateMeasurement else { return }
            if let error {
                log("HR-strap: WARNING enabling notifications FAILED — \(error.localizedDescription) — strap will send no HR data")
            } else {
                log("HR-strap: notifications enabled (isNotifying=\(isNotifying))")
            }
        }
    }

    private func handleStateUpdate(_ centralState: CBManagerState) {
        switch centralState {
        case .poweredOn:
            let parked = pendingConnectID
            let held = parked.flatMap { seenPeripherals[$0] }
            let fresh = held == nil
                ? parked.flatMap { central.retrievePeripherals(withIdentifiers: [$0]).first }
                : nil
            switch PendingConnect.replay(isPending: parked != nil,
                                         isHeld: held != nil,
                                         didRetrieve: fresh != nil,
                                         isScanning: scanning) {
            case .connect:
                if let id = parked, let p = held ?? fresh {
                    pendingConnectID = nil
                    seenPeripherals[id] = p
                    peripheral = p
                    p.delegate = relay
                    log("HR-strap: connecting to \(id) - targeted (the radio was not up when it was asked for)")
                    central.connect(p, options: nil)
                }
            case .scan:
                central.scanForPeripherals(withServices: [Self.heartRateService],
                                           options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            case .discover:
                if let id = parked { log("HR-strap: \(id) is not resolvable yet - discovering to find it") }
                scan()
            case .idle:
                break
            }
        default:
            live.connected = false
        }
    }

    private func handleDiscover(_ snapshot: BlePeripheralSnapshot, advertisement: BleAdvertisementSnapshot, rssi: Int) {
        let id = snapshot.id
        guard let p = relay.peripheral(id: id) ?? central.retrievePeripherals(withIdentifiers: [id]).first else { return }
        let firstSight = seenPeripherals[id] == nil
        seenPeripherals[id] = p
        let name = advertisement.localName ?? snapshot.name ?? "Heart Rate Strap"
        if firstSight { log("HR-strap: found \(LiveState.logSafeDeviceName(name)) (\(id)) rssi \(rssi)") }
        let strap = DiscoveredStrap(id: id, name: name, rssi: rssi)
        discovered = Self.upsertByProximity(discovered, strap)
        if pendingConnectID == id {
            pendingConnectID = nil
            connect(id)
        }
    }

    private func handleConnect(_ snapshot: BlePeripheralSnapshot) {
        guard let p = relay.peripheral(id: snapshot.id) ?? seenPeripherals[snapshot.id] else { return }
        log("HR-strap: connected — discovering services")
        live.clearBiometrics()        // nothing of the strap before this one stands beside "Connected"
        p.delegate = relay
        p.discoverServices([Self.heartRateService, Self.batteryService,
                            Self.rscService, Self.cscService, Self.cpsService])
    }

    private func handleDisconnect(_ peripheralID: UUID, error: BleErrorSnapshot?) {
        if let error {
            log("HR-strap: disconnected — \(error.localizedDescription)")
        } else {
            log("HR-strap: disconnected (clean)")
        }
        loggedFirstHR = false
        loggedFirstSensor = false
        batteryPct = nil
        ended()
        live.clearBiometrics()
        live.clearSensorMetrics()
        rateComputer.reset()
        live.connected = false
        if self.peripheral?.identifier == peripheralID {
            self.peripheral = nil
        }
    }

    private func handleServicesDiscovered(peripheralID: UUID, serviceUUIDs: [String], error: Error?) {
        if let error {
            log("HR-strap: WARNING service discovery failed — \(error.localizedDescription)")
            return
        }
        guard !serviceUUIDs.isEmpty else {
            log("HR-strap: services discovered but the list was empty")
            return
        }
        guard let p = relay.peripheral(id: peripheralID) ?? seenPeripherals[peripheralID] else { return }
        log("HR-strap: services discovered")
        let uuids = Set(serviceUUIDs.map { CBUUID(string: $0) })
        if uuids.contains(Self.heartRateService) {
            log("HR-strap: 0x180D heart-rate service FOUND")
        } else {
            log("HR-strap: 0x180D heart-rate service NOT FOUND — this strap may not expose standard HR")
        }
        for sUUID in serviceUUIDs {
            guard let svc = relay.service(peripheralID: peripheralID, uuidString: sUUID) else { continue }
            switch svc.uuid {
            case Self.heartRateService:
                p.discoverCharacteristics([Self.heartRateMeasurement], for: svc)
            case Self.batteryService:
                log("HR-strap: 0x180F battery service found — reading level")
                p.discoverCharacteristics([Self.batteryLevel], for: svc)
            case Self.rscService:
                log("HR-strap: 0x1814 running speed/cadence service found")
                p.discoverCharacteristics([Self.rscMeasurement], for: svc)
            case Self.cscService:
                log("HR-strap: 0x1816 cycling speed/cadence service found")
                p.discoverCharacteristics([Self.cscMeasurement], for: svc)
            case Self.cpsService:
                log("HR-strap: 0x1818 cycling power service found")
                p.discoverCharacteristics([Self.cpsMeasurement], for: svc)
            default:
                break
            }
        }
    }

    private func handleCharacteristicsDiscovered(peripheralID: UUID, serviceUUID: String, chars: [BleCharacteristicSnapshot], error: Error?) {
        if let error {
            log("HR-strap: WARNING characteristic discovery failed — \(error.localizedDescription)")
            return
        }
        guard !chars.isEmpty else {
            log("HR-strap: characteristics discovered but the list was empty")
            return
        }
        guard let p = relay.peripheral(id: peripheralID) ?? seenPeripherals[peripheralID] else { return }
        let charUUIDs = Set(chars.map { CBUUID(string: $0.uuidString) })
        if charUUIDs.contains(Self.heartRateMeasurement) {
            log("HR-strap: 0x2A37 measurement characteristic found — enabling notifications on 0x2A37")
        } else if CBUUID(string: serviceUUID) == Self.heartRateService {
            log("HR-strap: 0x2A37 measurement characteristic NOT FOUND — cannot read HR from this strap")
        }
        for snap in chars {
            guard let ch = relay.characteristic(peripheralID: peripheralID, uuidString: snap.uuidString) else { continue }
            if ch.uuid == Self.batteryLevel {
                p.readValue(for: ch)
                if ch.properties.contains(.notify) { p.setNotifyValue(true, for: ch) }
            } else if ch.uuid == Self.heartRateMeasurement {
                p.setNotifyValue(true, for: ch)
            } else if Self.fitnessSensorUUID16(for: ch.uuid) != nil {
                log("HR-strap: fitness-sensor characteristic \(ch.uuid) found — enabling notifications")
                p.setNotifyValue(true, for: ch)
            }
        }
    }

    private func handleUpdatedValue(charUUIDString: String, bytes: [UInt8]?, error: Error?) {
        guard error == nil, let bytes else { return }
        let charUUID = CBUUID(string: charUUIDString)
        if charUUID == Self.batteryLevel {
            if let pct = StandardBattery.parse(bytes) {
                log("HR-strap: battery \(pct)%")
                batteryPct = pct
                onBattery(pct)
            }
            return
        }
        if let uuid16 = Self.fitnessSensorUUID16(for: charUUID) {
            ingestFitnessSensor(uuid16: uuid16, bytes: bytes)
            return
        }
        guard charUUID == Self.heartRateMeasurement else { return }
        guard let parsed = StandardHeartRate.parse(bytes) else { return }
        if !loggedFirstHR {
            loggedFirstHR = true
            log("HR-strap: receiving data — first sample \(parsed.hr) bpm (rr beats: \(parsed.rr.count))")
        }
        live.connected = true
        if StandardHRMapping.isHeartRate(parsed.hr, contact: parsed.contact) { live.hear(parsed.hr) }
        if SkinContact(parsed.contact).hasHeart { live.setRRIntervals(parsed.rr) }
        take(parsed.hr, parsed.rr, parsed.contact, Int64(Date().timeIntervalSince1970 * 1000))
    }
}
