import Foundation
@preconcurrency import CoreBluetooth
import UIKit
import StrandAnalytics
import WhoopProtocol
import WhoopStore
import StrandCore

/// Owns CoreBluetooth central lifecycle, scanning, standing-connect reconnects,
/// state restoration, peripheral selection/pinning, and radio/bond-loop heuristics.
@MainActor
final class BleCentralSession {
    nonisolated static let restoreID = "io.github.creasybear.goose.ble.central"
    nonisolated static let lastConnectedPeripheralKey = "ble.lastConnectedPeripheralUUID"
    nonisolated static let standingConnectRetryFloor: TimeInterval = 30
    nonisolated static let standingConnectFastFailureS: TimeInterval = 2
    nonisolated static let bondLoopSalvageFloorSeconds: TimeInterval = 10 * 60
    nonisolated static let pendingConnectProbeSeconds: TimeInterval = 15
    nonisolated static let unauthorizedSettleSeconds = 120

    enum ReconnectStep: Equatable, Sendable {
        case standingConnect
        case standingConnectAfter(delay: TimeInterval)
    }

    enum UnauthorizedAction: Equatable, Sendable {
        case showRegrantBanner
        case waitForSettle
    }

    private let state: LiveState
    private let log: (String) -> Void
    private weak var relay: BLEDelegateRelay?
    private var central: CBCentralManager!

    private(set) var peripheral: CBPeripheral?
    private(set) var restoredPeripheral: CBPeripheral?
    private(set) var preferredPeripheralUUID: UUID?
    var lastBondedPeripheralUUID: UUID?
    var selectedModel: WhoopModel = .persisted {
        didSet { rateBattery() }
    }

    /// What a search is for.
    private enum Search {
        /// The user picks from what answers. Nothing connects.
        case list
        /// The strap of this phone, or without one the only strap that is near.
        case connect
    }

    private var search: Search?
    /// What this search heard, and the kind that each of them is.
    private var heard: [HeardStrap] = []
    private var heardModels: [String: WhoopModel] = [:]
    /// The user asked to connect, and Goose is not through with it. Without that, a strap that nobody paired is never connected to.
    private var askedByUser = false
    var connectedPeripheralUUID: String? {
        didSet { onConnectedPeripheralUUIDChanged?(connectedPeripheralUUID) }
    }

    var sampleIntakePaused = false
    var whoopIsActiveDevice = true
    private var lastBlockedConnectReason: String?
    private var intentionalDisconnect = false
    private var failedConnectAttempts = 0
    private var standingConnectAt: Date?
    private var reconnectPreferenceGeneration: UInt64?

    private(set) var connectGeneration = 0
    var bondedAt: Date?

    var bondRefusalStreak = 0
    var pinnedBondRefusals = 0
    let pinBondRefusalLimit = 3
    private var readoptingTo: UUID?

    var postBondLoop = PostBondTimeoutLoopDetector()
    var bondGiveUp = BondRefusalGiveUp()
    var autoReconnectPausedForBondLoop = false
    var bondLoopPausedAt: Date?
    private var radioStateErrorShown = false

    private var reconnectTask: Task<Void, Never>?
    private var searchTask: Task<Void, Never>?
    private var listenTask: Task<Void, Never>?
    private var connectProbeTask: Task<Void, Never>?
    private var unauthorizedSettleTask: Task<Void, Never>?
    private var postBondTimeoutTask: Task<Void, Never>?
    private var foregroundSalvageObserver: ObserverToken?

    private final class ObserverToken: @unchecked Sendable {
        let token: NSObjectProtocol
        init(_ token: NSObjectProtocol) { self.token = token }
        deinit { NotificationCenter.default.removeObserver(token) }
    }

    // Sibling modules wired by BLEManager (weak to avoid retain cycles)
    weak var gatt: BleGattTransport?
    weak var offload: WhoopOffloadCoordinator?
    var onConnectedPeripheralUUIDChanged: ((String?) -> Void)?

    init(state: LiveState, log: @escaping (String) -> Void) {
        self.state = state
        self.log = log
        rateBattery()
    }

    func startCentral(delegate: BLEDelegateRelay) {
        self.relay = delegate
        central = CBCentralManager(
            delegate: delegate,
            queue: GooseBLE.queue,
            options: [CBCentralManagerOptionRestoreIdentifierKey: Self.restoreID]
        )
        installForegroundSalvageProbe()
    }

    deinit {
        reconnectTask?.cancel()
        searchTask?.cancel()
        listenTask?.cancel()
        connectProbeTask?.cancel()
        unauthorizedSettleTask?.cancel()
        postBondTimeoutTask?.cancel()
    }

    // MARK: - Pure Policies & Helpers

    nonisolated static func reconnectStep(secondsSinceStandingConnect: TimeInterval?) -> ReconnectStep {
        let since = secondsSinceStandingConnect ?? .greatestFiniteMagnitude
        guard since < standingConnectFastFailureS else { return .standingConnect }
        return .standingConnectAfter(delay: standingConnectRetryFloor - since)
    }

    nonisolated static func shouldSalvageProbe(pausedForBondLoop: Bool,
                                               connected: Bool,
                                               intentionalDisconnect: Bool,
                                               secondsSincePauseTripped: TimeInterval?) -> Bool {
        guard pausedForBondLoop, !connected, !intentionalDisconnect else { return false }
        guard let s = secondsSincePauseTripped else { return false }
        return s >= bondLoopSalvageFloorSeconds
    }

    nonisolated static func shouldStandingConnectWhilePaused(pausedForBondLoop: Bool,
                                                             connected: Bool,
                                                             intentionalDisconnect: Bool,
                                                             secondsSincePauseTripped: TimeInterval?) -> Bool {
        guard pausedForBondLoop, !connected, !intentionalDisconnect else { return false }
        guard let s = secondsSincePauseTripped else { return true }
        return s >= bondLoopSalvageFloorSeconds
    }

    nonisolated static func unauthorizedAction(_ authorization: CBManagerAuthorization) -> UnauthorizedAction {
        switch authorization {
        case .denied, .restricted: return .showRegrantBanner
        default: return .waitForSettle
        }
    }

    nonisolated static func restoredPeripheralIndex(_ identifiers: [UUID], preferred: UUID?) -> Int? {
        if let preferred { return identifiers.firstIndex(of: preferred) }
        return identifiers.indices.first
    }

    nonisolated static func takeRestoredPeripheral<Peripheral>(_ pending: inout Peripheral?,
                                                               centralState: CBManagerState) -> Peripheral? {
        guard centralState == .poweredOn, let peripheral = pending else { return nil }
        pending = nil
        return peripheral
    }

    nonisolated static func bleErrorToken(_ error: Error?) -> String {
        guard let error else { return "unknown" }
        if let cb = error as? CBError { return "cbError\(cb.code.rawValue)" }
        if let att = error as? CBATTError { return "cbAttError\(att.code.rawValue)" }
        return "code?"
    }

    nonisolated static func bleErrorSuffix(_ error: Error?) -> String {
        guard error != nil else { return "" }
        return " [\(bleErrorToken(error))]"
    }

    nonisolated static func bleErrorSuffix(_ error: BleErrorSnapshot?) -> String {
        guard let error else { return "" }
        return " [\(error.token)]"
    }

    static func persistReconnectIntent(_ uuid: UUID, generation: UInt64?,
                                       admission: GooseWriterAdmission? = nil, defaults: UserDefaults = .standard) {
        let resolvedAdmission = admission ?? .shared
        guard let generation, resolvedAdmission.isCurrent(generation) else { return }
        defaults.set(uuid.uuidString, forKey: lastConnectedPeripheralKey)
    }

    private static var lastConnectedPeripheralUUID: UUID? {
        UserDefaults.standard.string(forKey: lastConnectedPeripheralKey).flatMap(UUID.init(uuidString:))
    }

    nonisolated static func resolvedLastSync(peripheralId: String?,
                                             deviceId: String,
                                             registryRows: [PairedDevice],
                                             defaults: UserDefaults = .standard) -> Double? {
        let whoopRows = registryRows.filter(SourceIdentity.isWhoop)
        let matchedId = peripheralId
            ?? whoopRows.first(where: { $0.id == deviceId })?.peripheralId
            ?? (whoopRows.count <= 1 ? defaults.string(forKey: lastConnectedPeripheralKey) : nil)
        let perDevice = LastSyncAttribution.prefKey(peripheralId: matchedId)
            .flatMap { defaults.object(forKey: $0) as? Double }
        let legacyGlobal = defaults.object(forKey: "noop.lastSyncAt") as? Double
            ?? defaults.object(forKey: "lastSyncedAt") as? Double
        return LastSyncAttribution.resolve(perDevice: perDevice,
                                           legacyGlobal: legacyGlobal,
                                           pairedCount: max(whoopRows.count, 1))
    }

    // MARK: - Connection Control

    /// `byUser`: they tapped Connect. Then a strap that nobody paired may be connected to, and the page hears how the search goes.
    func connect(model: WhoopModel = .persisted, byUser: Bool = true) {
        if autoReconnectPausedForBondLoop {
            bondGiveUp.reset()
            autoReconnectPausedForBondLoop = false
            bondLoopPausedAt = nil
        }
        gatt?.helloRetryRequested = true
        bondGiveUp.reset()
        askedByUser = byUser
        connectCore(model: model)
    }

    /// The strap that this phone has: the chosen one, or else the last one that was linked. Nil while nobody paired one.
    private var ownStrap: UUID? { preferredPeripheralUUID ?? Self.lastConnectedPeripheralUUID }

    /// How long a full charge lasts goes with the model, whoever chose it: the user, or a scan that found the other one.
    private func rateBattery() {
        state.batteryRatedHours = selectedModel.deviceFamily == .whoop5
            ? BatteryEstimator.ratedLifeHoursWhoop5 : BatteryEstimator.ratedLifeHoursWhoop4
    }

    /// The user tapped Disconnect. It holds until they tap Connect, also after the app or Bluetooth was off.
    nonisolated static var disconnectedByUser: Bool {
        get { UserDefaults.standard.bool(forKey: "ble.disconnectedByUser") }
        set { UserDefaults.standard.set(newValue, forKey: "ble.disconnectedByUser") }
    }

    func connectFromSystem(model: WhoopModel = .persisted) {
        guard !Self.disconnectedByUser else { return log("Not connecting: the user disconnected the strap") }
        // The user looks at the straps that are near, and picks one.
        guard search != .list else { return }
        guard whoopConnectAllowed("connect-from-system") else { return }
        connectCore(model: model)
    }

    private func connectCore(model: WhoopModel) {
        intentionalDisconnect = false
        stopSearch()
        reconnectTask?.cancel()
        reconnectTask = nil
        selectedModel = model
        gatt?.prepareForConnect(model: model)
        offload?.configureCollectorFamily()

        guard central.state == .poweredOn else {
            log("Bluetooth not powered on (state=\(central.state.rawValue)); cannot scan yet")
            return
        }
        if let p = peripheral, p.state == .connected, isPreferredPeripheral(p) {
            state.connected = true
            p.delegate = relay
            log("Already connected to \(model.displayName) — refreshing services and notifications")
            gatt?.discoverPrimaryServices(on: p)
            gatt?.enableLiveNotifications(reason: "manual refresh")
            return
        }

        let existing = connectedStraps()
        if preferredPeripheralUUID != nil {
            for other in existing where !isPreferredPeripheral(other) {
                log("Dropping non-active WHOOP connection \(other.identifier) — not the selected strap")
                central.cancelPeripheralConnection(other)
            }
        }
        if let own = ownStrap, let p = existing.first(where: { $0.identifier == own }) {
            log("Found existing \(model.displayName) connection \(p.identifier) — attaching")
            preparePeripheral(p)
            central.connect(p, options: nil)
            return
        }
        // This stands until the strap is near, also while the app is not on screen, where a scan would not find it.
        if let own = ownStrap, let p = central.retrievePeripherals(withIdentifiers: [own]).first {
            log("Connecting to this phone's strap \(own) — targeted")
            preparePeripheral(p)
            central.connect(p, options: nil)
            // So the page can say that it is not near, or that others are. The connect above goes on standing after that.
            if askedByUser { beginSearch(.connect) }
            return
        }
        guard askedByUser || ownStrap != nil else { return log("Not connecting: no strap is paired") }
        beginSearch(.connect)
    }

    private func connectedStraps() -> [CBPeripheral] {
        central.retrieveConnectedPeripherals(withServices: WhoopModel.allCases.map(\.scanService))
    }

    func disconnect() {
        guard !sampleIntakePaused, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        intentionalDisconnect = true
        askedByUser = false
        stopSearch()
        reconnectTask?.cancel()
        reconnectTask = nil
        postBondTimeoutTask?.cancel()
        postBondTimeoutTask = nil
        postBondLoop.reset()
        bondGiveUp.reset()
        autoReconnectPausedForBondLoop = false
        bondLoopPausedAt = nil
        state.reconnectGuide = nil
        readoptingTo = nil
        standingConnectAt = nil
        if let p = peripheral {
            central.cancelPeripheralConnection(p)
        }
    }

    /// The app does not go back to this strap at its next start. Nil: to none.
    static func forgetLast(_ peripheralId: String?) {
        let target = peripheralId.flatMap { UUID(uuidString: $0) }
        if target == nil || lastConnectedPeripheralUUID == target { UserDefaults.standard.removeObject(forKey: lastConnectedPeripheralKey) }
    }

    func forgetDevice(_ peripheralId: String?) {
        let target = peripheralId.flatMap { UUID(uuidString: $0) }
        let isCurrent = target == nil || peripheral?.identifier == target
        let releasedUUID = peripheralId ?? peripheral?.identifier.uuidString
        intentionalDisconnect = true
        askedByUser = false
        stopSearch()
        reconnectTask?.cancel()
        reconnectTask = nil
        connectProbeTask?.cancel()
        connectProbeTask = nil
        postBondTimeoutTask?.cancel()
        postBondTimeoutTask = nil
        readoptingTo = nil
        if target == nil || preferredPeripheralUUID == target { setPreferredPeripheral(nil) }
        if target == nil || restoredPeripheral?.identifier == target { restoredPeripheral = nil }
        Self.forgetLast(peripheralId)
        if isCurrent, let p = peripheral {
            central.cancelPeripheralConnection(p)
            peripheral = nil
            gatt?.resetCharacteristics()
            state.connected = false
            state.bonded = false
            state.encryptedBond = false
            state.pairingHint = nil
            bondRefusalStreak = 0
        }
        HelloSuppressionStore.setSuppressed(releasedUUID, false)
        bondGiveUp.reset()
        autoReconnectPausedForBondLoop = false
        bondLoopPausedAt = nil
        log("Device removed — released the strap: stopped auto-reconnect, dropped the link, cleared targeting. Put it in pairing mode (blue LEDs) to re-pair if you want it back. (#78)")
    }

    // MARK: - Looking for a strap

    /// The user looks for straps. What answers stands in `LiveState.strapSearch`, and nothing connects until one is picked. It ends by
    /// itself, and a link that is up stays up.
    func look() { beginSearch(.list) }

    /// The user is through with the list, and with the straps that a search ended with.
    func stopLooking() {
        if search == .list { stopSearch() }
        if search == nil { state.strapSearch = .idle }
    }

    /// The user picked `strap`. The caller points Goose at it and connects.
    func picked(_ strap: NearbyStrap) {
        stopSearch()
        state.strapSearch = .idle
        persistSelectedModel(strap.model)
    }

    private func beginSearch(_ purpose: Search) {
        stopSearch()
        search = purpose
        // `handleStateUpdate` begins it once Bluetooth is on.
        guard central.state == .poweredOn else { return log("Search: Bluetooth is not on (state=\(central.state.rawValue))") }
        // One that is connected to this phone already, by Goose or by another app, is not heard.
        if purpose == .list || ownStrap == nil {
            for p in connectedStraps() {
                hear(HeardStrap(address: p.identifier.uuidString, name: p.name, rssi: NearbyStrap.connected), selectedModel)
            }
        }
        state.strapSearch = .looking(nearby)
        log("Search: looking for \(purpose == .list ? "the straps that are near" : ownStrap == nil ? "a strap" : "this phone's strap")")
        // Both kinds at once, so that the kind that was linked last does not decide what is found.
        central.scanForPeripherals(
            withServices: WhoopModel.allCases.map(\.scanService)
                + WhoopGattServiceFamily.unsupportedServiceUUIDStrings.map { CBUUID(string: $0) },
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: purpose == .list]
        )
        searchTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(StrapClaim.searchMilliseconds))
            guard let self, !Task.isCancelled else { return }
            self.endSearch("its time is up")
        }
        if purpose == .connect, !heard.isEmpty { listenForOthers() }
    }

    /// Stops it. What it found stays for the user to pick from, and none is an answer as well.
    private func endSearch(_ why: String) {
        let found = nearby
        log("Search: over with \(found.count) strap(s), \(why)")
        stopSearch()
        askedByUser = false
        state.strapSearch = .ended(found)
    }

    private func stopSearch() {
        searchTask?.cancel()
        searchTask = nil
        listenTask?.cancel()
        listenTask = nil
        if search != nil, central.state == .poweredOn { central.stopScan() }
        search = nil
        heard = []
        heardModels = [:]
        if case .looking = state.strapSearch { state.strapSearch = .idle }
    }

    private func hear(_ strap: HeardStrap, _ model: WhoopModel) {
        heard = StrapClaim.distinct(heard + [strap])
        heardModels[strap.address] = model
    }

    private var nearby: [NearbyStrap] {
        heard.map { NearbyStrap($0, model: heardModels[$0.address] ?? selectedModel) }
    }

    /// Nobody has said which strap is this phone's, and the first one that answers need not be. So others get a moment too.
    private func listenForOthers() {
        guard listenTask == nil else { return }
        listenTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(StrapClaim.listenMilliseconds))
            guard let self, !Task.isCancelled else { return }
            self.listenTask = nil
            let choice = StrapClaim.choose(heard: self.heard, claimed: nil)
            switch choice.verdict {
            case .connect: if let one = self.nearby.first(where: { $0.id == choice.address }) { self.take(one) }
            case .ask: self.endSearch("and the user says which one is theirs")
            case .keepLooking: break
            }
        }
    }

    private func take(_ strap: NearbyStrap) {
        guard let id = UUID(uuidString: strap.id),
              let p = relay?.peripheral(id: id) ?? central.retrievePeripherals(withIdentifiers: [id]).first else { return }
        stopSearch()
        selectedModel = strap.model
        gatt?.prepareForConnect(model: strap.model)
        offload?.configureCollectorFamily()
        persistSelectedModel(strap.model)
        log("Search: connecting to \(LiveState.logSafeDeviceName(strap.name ?? "unknown"))")
        preparePeripheral(p)
        central.connect(p, options: nil)
    }

    func cancelConnection(for peripheralID: UUID) {
        if let p = peripheral, p.identifier == peripheralID {
            central.cancelPeripheralConnection(p)
        }
    }

    // MARK: - Peripheral Selection & Bond Recovery

    func setPreferredPeripheral(_ uuidString: String?) {
        let resolved = uuidString.flatMap { UUID(uuidString: $0) }
        if resolved != preferredPeripheralUUID {
            pinnedBondRefusals = 0
            if resolved != readoptingTo { readoptingTo = nil }
        }
        preferredPeripheralUUID = resolved
        // Only here: `readoptWorkingStrap` points at another strap by itself, and that is not the user's choice.
        if let resolved { gatt?.strapChosen(resolved) }
    }

    private func isPreferredPeripheral(_ p: CBPeripheral) -> Bool {
        guard let preferred = preferredPeripheralUUID else { return true }
        return p.identifier == preferred
    }

    func noteGenuineBond(of peripheralID: UUID) {
        lastBondedPeripheralUUID = peripheralID
        pinnedBondRefusals = 0
        if readoptingTo == peripheralID {
            readoptingTo = nil
            log("Multi-WHOOP (#52): working strap bonded — confirming re-adoption to the registry.")
            connectedPeripheralUUID = nil
            connectedPeripheralUUID = peripheralID.uuidString
        }
    }

    func noteAuthRefusalOnPinnedPeripheral(_ peripheralID: UUID) {
        if let pinned = preferredPeripheralUUID, peripheralID == pinned {
            pinnedBondRefusals += 1
            if pinnedBondRefusals >= pinBondRefusalLimit,
               let working = lastBondedPeripheralUUID, working != pinned {
                readoptWorkingStrap(working, awayFrom: pinned)
            }
        }
    }

    private func readoptWorkingStrap(_ working: UUID, awayFrom stalePin: UUID) {
        log("Multi-WHOOP (#52): pinned strap refused the bond \(pinnedBondRefusals)× but another strap is bonded — handing the pin off to the working strap.")
        preferredPeripheralUUID = working
        pinnedBondRefusals = 0
        readoptingTo = working
        if let p = peripheral, p.identifier == working, p.state == .connected, state.encryptedBond {
            noteGenuineBond(of: p.identifier)
        } else if !intentionalDisconnect {
            connect(model: selectedModel)
        }
    }

    func setWhoopIsActiveDevice(_ active: Bool) {
        guard whoopIsActiveDevice != active else { return }
        whoopIsActiveDevice = active
        log(active
            ? "WHOOP is the active device again — scanning and reconnecting are allowed"
            : "WHOOP is no longer the active device — not scanning or connecting until it is again (#1881)")
    }

    private func whoopConnectAllowed(_ reason: String) -> Bool {
        if whoopIsActiveDevice { return true }
        if offload?.isWhoopActiveInRegistry() == true {
            setWhoopIsActiveDevice(true)
            return true
        }
        if lastBlockedConnectReason != reason {
            lastBlockedConnectReason = reason
            log("Not connecting the WHOOP (\(reason)): a different device is active (#1881)")
        }
        return false
    }

    // MARK: - Standing-Connect Reconnect & Salvage

    private func scheduleReconnect() {
        guard !intentionalDisconnect, !autoReconnectPausedForBondLoop else { return }
        failedConnectAttempts += 1
        switch Self.reconnectStep(secondsSinceStandingConnect: standingConnectAt.map { state.linkTime.timeIntervalSince($0) }) {
        case .standingConnect:
            issueStandingConnect()
        case .standingConnectAfter(let wait):
            log("Standing connect failed instantly — re-issuing in \(Int(wait))s (attempt \(failedConnectAttempts))")
            standingConnectAt = nil
            reconnectTask?.cancel()
            reconnectTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(wait))
                guard let self, !Task.isCancelled, !self.intentionalDisconnect,
                      !self.autoReconnectPausedForBondLoop else { return }
                self.issueStandingConnect()
            }
        }
    }

    private func issueStandingConnect(whilePausedForBondLoop: Bool = false) {
        guard whoopConnectAllowed("standing-connect") else { return }
        guard !intentionalDisconnect else { return }
        guard whilePausedForBondLoop || !autoReconnectPausedForBondLoop else { return }
        guard central.state == .poweredOn else {
            log("Standing reconnect deferred — Bluetooth not powered on (state=\(central.state.rawValue))")
            return
        }
        let target: CBPeripheral? = {
            if let p = peripheral, isPreferredPeripheral(p) { return p }
            if let id = preferredPeripheralUUID { return central.retrievePeripherals(withIdentifiers: [id]).first }
            return peripheral
        }()
        guard let p = target else {
            guard !whilePausedForBondLoop else {
                log("Bond-loop pause: no cached strap to park a standing connect against — staying passive (#1539)")
                return
            }
            log("No cached strap for a standing connect — scanning instead")
            connectFromSystem()
            return
        }
        preparePeripheral(p)
        standingConnectAt = state.linkTime
        log("Leaving a STANDING connect outstanding for \(p.identifier) — CoreBluetooth will reconnect "
            + "whenever the strap is reachable, including while the app is suspended (#1413)")
        central.connect(p, options: nil)
    }

    func salvageProbeIfBondLoopPaused(now: Date? = nil) {
        let now = now ?? state.linkTime
        let since = bondLoopPausedAt.map { now.timeIntervalSince($0) }
        guard Self.shouldSalvageProbe(pausedForBondLoop: autoReconnectPausedForBondLoop,
                                      connected: state.connected,
                                      intentionalDisconnect: intentionalDisconnect,
                                      secondsSincePauseTripped: since) else { return }
        bondLoopPausedAt = now
        log("Bond-loop pause: one salvage probe (the strap may have been freed since the give-up) - the give-up stays latched")
        connectFromSystem()
    }

    func standingConnectWhilePausedIfDue(now: Date? = nil, justTripped: Bool = false) {
        let now = now ?? state.linkTime
        let since = justTripped ? nil : bondLoopPausedAt.map { now.timeIntervalSince($0) }
        guard Self.shouldStandingConnectWhilePaused(
            pausedForBondLoop: autoReconnectPausedForBondLoop,
            connected: state.connected,
            intentionalDisconnect: intentionalDisconnect,
            secondsSincePauseTripped: since) else { return }
        bondLoopPausedAt = now
        log("Bond-loop pause: parking a standing connect so the strap is claimed the moment it is reachable (#1539) - the give-up stays latched")
        issueStandingConnect(whilePausedForBondLoop: true)
    }

    private func installForegroundSalvageProbe() {
        foregroundSalvageObserver = ObserverToken(NotificationCenter.default.addObserver(
            forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.salvageProbeIfBondLoopPaused() }
        })
    }

    func incrementBondRefusalStreak() -> Int {
        bondRefusalStreak += 1
        return bondRefusalStreak
    }

    func resetBondRefusalState() {
        bondRefusalStreak = 0
        bondGiveUp.reset()
        autoReconnectPausedForBondLoop = false
        bondLoopPausedAt = nil
    }

    func markBonded(at date: Date? = nil) {
        bondedAt = date ?? state.linkTime
    }

    func recordWhoop5BondRefusal(authRefusal: Bool, peripheralUUID: String) {
        guard bondGiveUp.recordRefusal(
            threshold: giveUpThresholdFor(authRefusal: authRefusal, pauseThreshold: bondGiveUp.giveUpThreshold)
        ) else { return }
        let opaque = BondRefusalGiveUp.opaqueId(fromLocalUUID: peripheralUUID)
        let suppress = giveUpSuppressesHello(authRefusal: authRefusal)
        if suppress {
            HelloSuppressionStore.setSuppressed(peripheralUUID, true)
            log(BondRefusalGiveUp.helloSuppressedEpitaph(refusals: bondGiveUp.refusals, opaqueId: opaque))
        } else {
            autoReconnectPausedForBondLoop = true
            bondLoopPausedAt = state.linkTime
            standingConnectWhilePausedIfDue(justTripped: true)
            log(BondRefusalGiveUp.epitaphLine(refusals: bondGiveUp.refusals, opaqueId: opaque))
        }
        if suppress {
            state.pairingHint = BondRefusalGiveUp.helloSuppressedHint()
        } else if authRefusal {
            state.pairingHint = BondRefusalGiveUp.pausedHint()
        } else {
            state.pairingHint = BondRefusalGiveUp.pausedHintHandshakeUnanswered()
        }
    }

    // MARK: - Scan & Restore Helpers

    private func preparePeripheral(_ p: CBPeripheral) {
        let admission = GooseWriterAdmission.shared
        reconnectPreferenceGeneration = !sampleIntakePaused && admission.acceptsLiveWork ? admission.generation : nil
        peripheral = p
        p.delegate = relay
        relay?.rememberPeripheral(p)
        gatt?.resetCharacteristics()
    }

    private func cancelPendingConnectProbe() {
        connectProbeTask?.cancel()
        connectProbeTask = nil
    }

    private func connectRestored(_ p: CBPeripheral, reason: String) {
        guard whoopConnectAllowed("restored/\(reason)") else { return }
        log("Connecting to restored peripheral (\(reason)) — peripheral state=\(peripheralStateName(p.state))")
        central.connect(p, options: nil)
        connectProbeTask?.cancel()
        connectProbeTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(Self.pendingConnectProbeSeconds))
            guard let self, !Task.isCancelled, !self.state.connected, self.peripheral?.state != .connected else { return }
            self.log("Still not connected \(Int(Self.pendingConnectProbeSeconds))s after the restored "
                     + "connect (\(reason)) — CoreBluetooth connect has no timeout, so it is still PENDING "
                     + "(no didFailToConnect). The strap is likely out of range, asleep, or bonded elsewhere.")
        }
    }

    private func peripheralStateName(_ s: CBPeripheralState) -> String {
        switch s {
        case .disconnected: return "disconnected"
        case .connecting: return "connecting"
        case .connected: return "connected"
        case .disconnecting: return "disconnecting"
        @unknown default: return "unknown"
        }
    }

    private func showBluetoothRegrantBanner() {
        state.radio = .refused
        state.lastSyncError = "NOOP isn't allowed to use Bluetooth. Open iPhone Settings → NOOP → Bluetooth — if it's already on, toggle it off and back on, then quit and reopen NOOP."
        log("Bluetooth permission not granted (unauthorized) — cannot scan or connect")
        radioStateErrorShown = true
    }

    private func armUnauthorizedSettleDeadline() {
        unauthorizedSettleTask?.cancel()
        unauthorizedSettleTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(Self.unauthorizedSettleSeconds))
            guard let self, !Task.isCancelled, self.central?.state == .unauthorized else { return }
            self.log("Central still unauthorized \(Self.unauthorizedSettleSeconds)s after a granted TCC read — not cold-start settling (#391); treating as a wedged grant (#429) and showing the re-grant banner")
            self.showBluetoothRegrantBanner()
        }
    }

    @discardableResult
    private func resumeRestoredPeripheral(centralState: CBManagerState) -> Bool {
        guard let p = Self.takeRestoredPeripheral(&restoredPeripheral, centralState: centralState) else {
            return false
        }
        if p.state == .connected {
            gatt?.discoverPrimaryServices(on: p)
        } else {
            connectRestored(p, reason: "poweredOn")
        }
        return true
    }

    // MARK: - Central Event Handling

    func handleStateUpdate(_ centralState: CBManagerState, authorization: CBManagerAuthorization) {
        log("Central state: \(centralState.rawValue) (5 = poweredOn)")
        unauthorizedSettleTask?.cancel()
        unauthorizedSettleTask = nil
        guard centralState == .poweredOn else {
            // iOS may say nothing about the link that went with the radio.
            if state.connected, let p = peripheral { handleDisconnect(p.identifier, error: nil) }
            switch centralState {
            case .unauthorized:
                switch Self.unauthorizedAction(authorization) {
                case .showRegrantBanner:
                    showBluetoothRegrantBanner()
                case .waitForSettle:
                    log("Central reported unauthorized but the Bluetooth grant reads OK — transient cold-start settling (#391); re-grant banner deferred \(Self.unauthorizedSettleSeconds)s")
                    armUnauthorizedSettleDeadline()
                }
            case .poweredOff:
                state.radio = .off
                state.lastSyncError = "Bluetooth is off. Turn it on to connect to your strap."
                log("Bluetooth is off — cannot scan or connect")
                radioStateErrorShown = true
            case .unsupported:
                state.lastSyncError = "This device can't use Bluetooth Low Energy."
                log("Bluetooth LE unsupported on this device")
                radioStateErrorShown = true
            default:
                break
            }
            return
        }
        state.radio = .ready
        if radioStateErrorShown {
            state.lastSyncError = nil
            radioStateErrorShown = false
        }
        Task { @MainActor [weak self] in await self?.offload?.bootstrapStore() }
        let isResumed = resumeRestoredPeripheral(centralState: centralState)
        if search == .list { beginSearch(.list) } else if !isResumed { connectFromSystem() }
    }

    func handleRestore(_ snapshots: [BlePeripheralSnapshot]) {
        guard let index = Self.restoredPeripheralIndex(snapshots.map(\.id), preferred: preferredPeripheralUUID) else {
            log("Restore: no matching peripheral in state dict")
            return
        }
        let restoredID = snapshots[index].id
        guard let p = relay?.peripheral(id: restoredID) ?? central.retrievePeripherals(withIdentifiers: [restoredID]).first else {
            log("Restore: unable to resolve peripheral handle for \(restoredID)")
            return
        }
        self.peripheral = p
        self.restoredPeripheral = p
        connectGeneration &+= 1
        state.linkOwner = .init(source: restoredID.uuidString, generation: connectGeneration)
        let restoredGeneration = connectGeneration
        gatt?.resetCharacteristics()
        gatt?.beginRestore(restoredID, generation: restoredGeneration)
        p.delegate = relay
        selectedModel = .persisted
        gatt?.prepareForConnect(model: selectedModel)
        offload?.configureCollectorFamily()
        state.bonded = true
        if p.state == .connected { connectedPeripheralUUID = p.identifier.uuidString }
        state.encryptedBond = true
        noteGenuineBond(of: p.identifier)
        gatt?.prepareRestoredSession(connected: p.state == .connected)
        let restoredIDSnapshot = p.identifier
        Task { @MainActor [weak self] in
            guard let self else { return }
            await self.offload?.bootstrapStore()
            guard self.connectGeneration == restoredGeneration,
                  self.peripheral?.identifier == restoredIDSnapshot else { return }
            self.offload?.adoptSourceIdentity(for: restoredIDSnapshot)
            self.gatt?.drainRestore(restoredIDSnapshot, generation: restoredGeneration)
        }
        _ = resumeRestoredPeripheral(centralState: central.state)
    }

    func handleDiscover(_ snapshot: BlePeripheralSnapshot, advertisement: BleAdvertisementSnapshot, rssi: Int) {
        let name = advertisement.localName ?? snapshot.name ?? "unknown"
        let safeName = LiveState.logSafeDeviceName(name)
        let services = advertisement.serviceUUIDs
        func decision(_ model: WhoopModel) -> WhoopGattScanDecision {
            whoopGattScanDecision(selectedServiceUUIDString: model.scanService.uuidString, advertisedServiceUUIDStrings: services)
        }
        // One that names no service is taken for the kind that was linked last.
        guard let model = ([selectedModel] + WhoopModel.allCases).first(where: { decision($0).shouldConnect }) else {
            if let family = decision(selectedModel).unsupportedFamily {
                log("Discovered \(safeName) (rssi \(rssi)) — \(family.diagnosticUnsupportedMessage)")
            }
            return
        }
        guard let search else { return }
        let id = snapshot.id.uuidString, isNew = !heard.contains { $0.address == id }
        // iOS says 127 when it does not know the signal.
        hear(HeardStrap(address: id, name: advertisement.localName ?? snapshot.name, rssi: rssi < 0 ? rssi : NearbyStrap.weakest), model)
        if isNew { log("Discovered \(safeName) (rssi \(rssi)), a \(model.displayName)") }
        if state.strapSearch != .looking(nearby) { state.strapSearch = .looking(nearby) }
        guard search == .connect else { return }
        guard let own = ownStrap else { return listenForOthers() }
        guard snapshot.id == own, let strap = nearby.first(where: { $0.id == id }) else { return }
        take(strap)
    }

    func handleConnect(_ snapshot: BlePeripheralSnapshot) {
        let preferenceGeneration = reconnectPreferenceGeneration
        askedByUser = false
        if search == .connect { stopSearch() }
        cancelPendingConnectProbe()
        failedConnectAttempts = 0
        standingConnectAt = nil
        restoredPeripheral = nil

        guard let p = relay?.peripheral(id: snapshot.id) ?? central.retrievePeripherals(withIdentifiers: [snapshot.id]).first else {
            return
        }
        preparePeripheral(p)
        reconnectPreferenceGeneration = preferenceGeneration
        state.encryptedBond = false
        connectedPeripheralUUID = snapshot.id.uuidString
        if !sampleIntakePaused {
            Self.persistReconnectIntent(snapshot.id, generation: preferenceGeneration)
        }
        connectGeneration &+= 1
        state.linkOwner = .init(source: snapshot.id.uuidString, generation: connectGeneration)
        state.connected = true
        if postBondLoop.tripped {
            let gen = connectGeneration
            let wait = postBondLoop.quickTimeoutWindow + 1
            postBondTimeoutTask?.cancel()
            postBondTimeoutTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(wait))
                guard let self, !Task.isCancelled, self.state.connected, self.connectGeneration == gen else { return }
                self.postBondLoop.reset()
                self.state.reconnectGuide = nil
            }
        } else {
            state.reconnectGuide = nil
        }
        log("Connected — discovering services")
        gatt?.resetAccountingOnConnect()
        offload?.resetCountersOnConnect(peripheralID: snapshot.id)
        gatt?.discoverPrimaryServices(on: p)
    }

    func handleDisconnect(_ peripheralID: UUID, error: BleErrorSnapshot?) {
        offload?.flushStandardHRForDisconnect()
        let endedReason: String
        if intentionalDisconnect {
            endedReason = "intentional"
        } else if let error {
            endedReason = error.caseLabel
        } else {
            endedReason = "no error reported"
        }
        gatt?.handleWillDisconnect(peripheralID: peripheralID, error: error, intentionalDisconnect: intentionalDisconnect)

        let timedOut = !intentionalDisconnect && (error?.isConnectionTimeout ?? false)
        let sinceBond = bondedAt.map { state.linkTime.timeIntervalSince($0) }
        if postBondLoop.connectionEnded(wasBonded: bondedAt != nil, secondsSinceBond: sinceBond, timedOut: timedOut) {
            log("Bond-loop detected (#617: \(postBondLoop.consecutiveBondTimeouts)× bond-then-timeout cycles) — surfacing re-pair guide")
            autoReconnectPausedForBondLoop = true
            bondLoopPausedAt = state.linkTime
            standingConnectWhilePausedIfDue(justTripped: true)
            if state.reconnectGuide == nil {
                state.reconnectGuide = """
                Your strap keeps connecting and then dropping a second later. This is almost always a stale Bluetooth pairing - usually after a WHOOP firmware update, or the official WHOOP app holding the strap. NOOP works fine once it's re-paired:

                1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
                2. Open System Settings → Bluetooth and Forget your WHOOP if it's listed.
                3. Tap the strap repeatedly until its LEDs flash blue (pairing mode).
                4. Come back here and reconnect.
                """
            }
        }
        bondedAt = nil
        postBondTimeoutTask?.cancel()
        postBondTimeoutTask = nil
        state.connected = false
        state.encryptedBond = false
        state.charging = nil
        state.batteryMv = nil
        state.strapFirmware = nil
        state.whoop5Variant = nil
        state.clearBiometrics()
        gatt?.resetCharacteristics()

        if autoReconnectPausedForBondLoop {
            log("Disconnected\(error.map { ": \($0.localizedDescription)" } ?? "")\(Self.bleErrorSuffix(error)); auto-reconnect paused (strap keeps refusing to pair; tap Connect once it's free)")
            standingConnectWhilePausedIfDue()
        } else if !intentionalDisconnect {
            log("Disconnected\(error.map { " — \($0.localizedDescription)" } ?? "")\(Self.bleErrorSuffix(error)) (ended=\(endedReason))")
            scheduleReconnect()
        } else {
            log("Disconnected (intentional)")
        }
    }

    func handleFailToConnect(_ peripheralID: UUID, error: BleErrorSnapshot?) {
        cancelPendingConnectProbe()
        log("Failed to connect\(error.map { " — \($0.localizedDescription)" } ?? "")\(Self.bleErrorSuffix(error))")
        if error?.isPeerRemovedPairing == true {
            state.reconnectGuide = """
            Your strap's Bluetooth pairing was reset - usually by a WHOOP firmware update, or the official WHOOP app reconnecting. NOOP works fine on the new firmware; you just need to re-pair:

            1. Quit the official WHOOP app (or turn off Bluetooth on that phone).
            2. Open System Settings → Bluetooth and Forget “WHOOP MG” if it's listed.
            3. Tap the strap repeatedly until its LEDs flash blue (pairing mode).
            4. Come back here and reconnect.
            """
            return
        }
        standingConnectWhilePausedIfDue()
        scheduleReconnect()
    }

    func persistSelectedModel(_ model: WhoopModel) {
        guard !sampleIntakePaused, GooseWriterAdmission.shared.acceptsLiveWork else { return }
        let previous = UserDefaults.standard.string(forKey: "selectedWhoopModel")
        UserDefaults.standard.set(model.rawValue, forKey: "selectedWhoopModel")
        guard let previous,
              let previousModel = WhoopModel(rawValue: previous),
              previousModel.deviceFamily != model.deviceFamily else { return }
        log("Strap family switched (\(previous) → \(model.rawValue)).")
    }
}
