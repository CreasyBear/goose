import Combine
import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

/// The strap connection, built only when the owner asks for it in More (or when a strap paired earlier is remembered):
/// `BLEManager.init` creates the `CBCentralManager`, which is what shows the Bluetooth prompt, so nothing here runs at
/// cold launch. The send policy (forbidden opcodes, the D43 opt-ins) lives inside `BLEManager.send`.
@MainActor
final class GooseStrapLink {
    /// Where WHOOP samples bank on a single-strap install (the transport's default device id).
    nonisolated static let canonicalDeviceId = "my-whoop"

    let live: LiveState
    lazy var ble = BLEManager(state: live, deviceId: Self.canonicalDeviceId)
    private(set) var sources: SourceCoordinator?
    private let admission: GooseWriterAdmission
    private let openStore: @Sendable () async throws -> WhoopStore
    private let disconnectAction: (() -> Void)?
    private var intakePaused = false
    private var observations = Set<AnyCancellable>()

    /// Whether an earlier session paired a strap, read without touching CoreBluetooth.
    static var hasPairedStrap: Bool {
        UserDefaults.standard.string(forKey: BLEManager.lastConnectedPeripheralKey) != nil
    }

    /// Whether an entry of the device list is a strap that somebody paired: a WHOOP that has taken on a strap and was not
    /// removed. The entry every new store starts with has none.
    nonisolated static func isPaired(_ device: PairedDevice) -> Bool {
        SourceIdentity.isWhoop(device) && device.status != .archived && device.peripheralId?.isEmpty == false
    }

    /// Whether the app connects by itself: to a strap it knows, unless the user tapped Disconnect.
    static var reconnects: Bool { hasPairedStrap && !BleCentralSession.disconnectedByUser }

    init(onSync: @escaping @MainActor () -> Void = {},
         onCardiac: @escaping @MainActor (Int?, TwinWearStatus) -> Void = { _, _ in },
         onReading: @escaping @MainActor (LiveReading) -> Void = { _ in },
         admission: GooseWriterAdmission = .shared,
         openStore: @escaping @Sendable () async throws -> WhoopStore = { try await GooseWhoopStoreHandle.shared.store() },
         disconnectAction: (() -> Void)? = nil) {
        live = LiveState()
        self.admission = admission
        self.openStore = openStore
        self.disconnectAction = disconnectAction
        live.$backfilling.removeDuplicates().dropFirst().filter { !$0 }
            .sink { _ in onSync() }.store(in: &observations)
        live.$lastSyncedAt.removeDuplicates().dropFirst().compactMap { $0 }
            .sink { _ in onSync() }.store(in: &observations)
        live.$heartRate.combineLatest(live.$worn, live.$connected)
            .sink { [weak live = self.live] bpm, worn, observed in
                guard let status = live?.linkStatus(connected: observed) else { return }
                let connected = ![StrapLinkStatus.State.disconnected, .radioOff, .revoked, .deferred].contains(status.state)
                let wear: TwinWearStatus
                if !connected { wear = .unscoredOther }
                else if !worn { wear = .offWrist }
                else { wear = bpm == nil ? .warmingUp : .settling }
                onCardiac(connected && worn ? bpm : nil, wear)
            }.store(in: &observations)
        // The same number again is a new reading too: without it a steady heart rate would look like one that stopped.
        live.arrivals.sink { reading in
            if let bpm = reading.value(now: reading.at) { onCardiac(bpm, .settling) }
            onReading(reading)
        }.store(in: &observations)
    }

    /// Scans for and connects the strap, then wires the source coordinator once the strap store opens (off main).
    /// `byUser`: they tapped Connect, and it is not the app that goes back to a strap it knows.
    func connect(byUser: Bool = true) {
        guard !intakePaused, admission.acceptsLiveWork else { return }
        if sources == nil { attachSources() }
        ble.connect(byUser: byUser)
    }

    /// The user looks for straps that are near. They stand in `live.strapSearch`, and nothing connects until one is picked (`pair`).
    func look() {
        guard !intakePaused, admission.acceptsLiveWork else { return }
        if sources == nil { attachSources() }
        ble.look()
    }

    /// The user picked `strap`. It gets its entry in the list of devices first, so that nothing it sends is filed under another one.
    func pair(_ strap: NearbyStrap, replaces: Bool) async throws {
        guard !intakePaused, admission.acceptsLiveWork else { throw GooseWriterAdmission.Refusal.stale }
        if sources == nil { attachSources() }
        try await sources?.pair(strap, replaces: replaces)
    }

    /// The strap at `peripheralId` was taken out of the list of devices. What it still sends is its own, and Goose does not go back to it.
    func forget(peripheralId: String?) {
        ble.forgetDevice(peripheralId)
        sources?.refreshRouting()
    }

    func pauseSourceIntake() {
        intakePaused = true
        if sources != nil { ble.sampleIntakePaused = true }
        sources?.pauseIntake()
    }

    func resumeSourceIntake() {
        intakePaused = false
        if sources != nil { ble.sampleIntakePaused = false }
        sources?.resumeIntake()
    }

    /// The user's own Disconnect.
    func disconnect() { disconnectActionForCurrentMode()?() }

    /// A delayed control action is valid only for the live generation that offered it.
    func disconnectActionForCurrentMode() -> (@MainActor () -> Void)? {
        guard !intakePaused, admission.acceptsLiveWork else { return nil }
        let generation = admission.generation
        return { [weak self] in
            guard let self, !self.intakePaused, self.admission.isCurrent(generation) else { return }
            if let action = self.disconnectAction { return action() }
            BleCentralSession.disconnectedByUser = true
            self.ble.disconnect()
        }
    }

    private func attachSources() {
        let ble = ble
        let coordinator = SourceCoordinator(
            live: live, storeHandle: openStore, admission: admission,
            startWhoop: { ble.connect(byUser: false) }, stopWhoop: { ble.disconnect() }, pickWhoop: { ble.picked($0) },
            setWhoopPreferredPeripheral: { ble.setPreferredPeripheral($0) },
            setWhoopActiveDeviceId: { ble.setActiveDeviceId($0) },
            connectedPeripheralUUID: ble.$connectedPeripheralUUID.eraseToAnyPublisher(),
            didRebindStore: { Task { await ble.bootstrapStore() } },
            straplog: { [weak self] in self?.live.append(log: $0) })
        coordinator.start()
        sources = coordinator
    }
}
