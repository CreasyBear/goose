import Foundation
import Combine
import WhoopStore
import WhoopProtocol
import StrandAnalytics
import StrandCore

/// Runs exactly ONE device's live BLE at a time, driven by `DeviceRegistry.activeDeviceId`.
///
/// WHOOP-FIRST, ZERO REGRESSION
/// ----------------------------
/// This coordinator is a deliberate **NO-OP for the single-WHOOP user** (one row, id "my-whoop",
/// `peripheralId` nil, no other device). That is the default state and EVERY state where no second
/// device is paired: WHOOP is active, `setPreferredPeripheral(nil)` keeps "connect to the first WHOOP
/// found", the WHOOP's deviceId stays "my-whoop", and the existing WHOOP flow (`BLEManager` via
/// `AppModel.scan(...)`) runs exactly as it does today. On a plain launch with one WHOOP it issues NO
/// scan, NO disconnect, NO re-point — the only side effect is one `setPreferredPeripheral(nil)`, which
/// is the BLEManager default and a no-op there.
///
/// It only ever *acts* beyond that when the registry has more than the seeded WHOOP:
///
///   • switching TO a generic strap → `stopWhoop()` (BLEManager's existing `disconnect()`), then
///     `start` the isolated `StandardHRSource` for that strap's deviceId.
///   • switching BACK to WHOOP     → `stop()` the `StandardHRSource`, re-point the WHOOP connection to
///     the now-active WHOOP, then `startWhoop()` (BLEManager's existing scan entry point).
///   • switching WHOOP → a DIFFERENT WHOOP → tear down the current WHOOP link, set its preferred
///     peripheral + active deviceId to the new WHOOP, and reconnect.
///
/// It never imports or references `BLEManager`: the WHOOP start/stop AND the WHOOP targeting hooks
/// (preferred peripheral, active deviceId) are injected closures from the app model, so the two BLE
/// flows stay fully decoupled (mirrors `StandardHRSource`'s isolation). The one input it observes off
/// the BLE engine — `connectedPeripheralUUID` — arrives as a plain publisher, not the manager itself.
@MainActor
final class SourceCoordinator: ObservableObject {

    // MARK: - Dependencies

    private var devices: [PairedDevice] = []
    private typealias Registry = (devices: [PairedDevice], generations: [String: String])
    private var recordingGenerations: [String: String] = [:]
    private let live: LiveState
    /// Resolves the shared on-device store for the strap persist closure (opened lazily by the app's
    /// `Repository`, matching the existing async store lifecycle — we never force it open early).
    private let storeHandle: @Sendable () async throws -> WhoopStore
    private let admission: GooseWriterAdmission
    private let plainWaiting: LiveWaiting
    /// Re-trigger WHOOP's EXISTING scan/connect entry point (e.g. `AppModel.scan()` → `BLEManager.connect`).
    private let startWhoop: () -> Void
    /// Pause WHOOP via its EXISTING teardown (e.g. `AppModel.disconnect()` → `BLEManager.disconnect`).
    private let stopWhoop: () -> Void
    private let pickWhoop: (NearbyStrap) -> Void
    /// Pin the WHOOP connection to a specific strap (nil = first WHOOP found = single-WHOOP default).
    /// Wraps `BLEManager.setPreferredPeripheral`. Called only on a WHOOP transition.
    private let setWhoopPreferredPeripheral: (String?) -> Void
    /// Re-point which device id live WHOOP samples store under. Wraps `BLEManager.setActiveDeviceId`.
    /// Called only when the active WHOOP is NOT the seeded "my-whoop" — the legacy path never invokes it.
    private let setWhoopActiveDeviceId: (String) -> Void
    /// The most-recently-connected WHOOP peripheral's uuid, from `BLEManager.$connectedPeripheralUUID`.
    private let connectedPeripheralUUID: AnyPublisher<String?, Never>
    private let didRebindStore: () -> Void
    /// Diagnostic sink for the ISOLATED generic-HR source's connect lifecycle. Wired at the composition
    /// root (`AppModel`) to the SAME strap log `BLEManager` writes to (`live.append(log:)`), so generic-HR
    /// lines land in the one log the user exports (issue #421 — the Polar/Wahoo/Coospo/Garmin-HRM path was
    /// previously invisible). Passed straight into `StandardHRSource`. Defaults to a no-op so existing
    /// call sites (and tests) compile unchanged.
    private let straplog: (String) -> Void
    // MARK: - State

    /// The single non-WHOOP source currently live — a generic HR strap, FTMS machine, Huami band, or Oura
    /// ring — held behind the `LiveHRSource` protocol. nil while WHOOP is active or nothing else is paired.
    /// Exactly one non-WHOOP source is ever live at a time, and the coordinator only ever `connect`s /
    /// `scan`s / `stop`s it. Built by `makeSource(for:)`; each source owns its OWN `CBCentralManager` and
    /// never references `BLEManager`/`WhoopBleClient`, so the WHOOP path cannot regress.
    private var activeSource: (any LiveHRSource)?
    /// The deviceId the active non-WHOOP source (`activeSource`) runs for.
    private var activeStrapId: String?
    /// True once we've transitioned onto a generic strap. While false (the default / WHOOP-active
    /// state), switching to WHOOP is a pure no-op — we never issue a redundant WHOOP (re)scan.
    private var onStrap = false
    /// The WHOOP device id we're currently pointed at, set the first time WHOOP becomes active and on
    /// every WHOOP→WHOOP re-point. nil until the first WHOOP activation is handled. Lets us tell "same
    /// WHOOP, no change" (no churn) from "a DIFFERENT WHOOP became active" (re-point + reconnect).
    private var activeWhoopId: String?
    /// The uuid of the strap the WHOOP link is CURRENTLY connected to (from `connectedPeripheralUUID`).
    /// Lets a WHOOP→WHOOP make-active adopt IN PLACE when the newly-activated row is the same physical
    /// strap (#74 keep): a stop/start churn there would drop the live link and reconnect via scan. Cleared
    /// on disconnect (nil uuid).
    private var connectedWhoopUuid: String?

    private var cancellables = Set<AnyCancellable>()
    private var revisionObserver: Task<Void, Never>?
    private var intakePaused = false
    private var routableSource: UUID?
    private var settleLater: Task<Void, Never>?
    private var routingGeneration: UInt64?
    private var intakeEpoch: UInt64 = 0

    struct Callback: Sendable, Equatable {
        fileprivate let generation: UInt64
        fileprivate let epoch: UInt64
    }

    // MARK: - Init

    /// - Parameters:
    ///   - live: the shared `LiveState` the Live UI observes (fed by whichever source is running).
    ///   - storeHandle: resolves the shared `WhoopStore` for the strap persist closure.
    ///   - startWhoop: WHOOP's existing scan entry point (injected so we never touch `BLEManager`).
    ///   - stopWhoop: WHOOP's existing disconnect (injected for the same reason).
    ///   - pickWhoop: the search ends, and its kind is the one that is connected to next.
    ///   - setWhoopPreferredPeripheral: pin the WHOOP scan to one strap (nil = first found).
    ///   - setWhoopActiveDeviceId: re-point which id WHOOP samples store under (multi-WHOOP only).
    ///   - connectedPeripheralUUID: the BLE engine's last-connected WHOOP uuid, for identity adoption.
    ///   - didRebindStore: lets the connected WHOOP transport refresh its own handle after admission changes.
    ///   - straplog: connect-lifecycle diagnostics for the isolated `StandardHRSource`, wired to the same
    ///     strap log `BLEManager` uses (issue #421). Defaults to no-op so existing call sites compile.
    init(live: LiveState,
         storeHandle: @escaping @Sendable () async throws -> WhoopStore,
         admission: GooseWriterAdmission = .shared,
         plainWaiting: LiveWaiting = .plain,
         startWhoop: @escaping () -> Void,
         stopWhoop: @escaping () -> Void,
         pickWhoop: @escaping (NearbyStrap) -> Void = { _ in },
         setWhoopPreferredPeripheral: @escaping (String?) -> Void,
         setWhoopActiveDeviceId: @escaping (String) -> Void,
         connectedPeripheralUUID: AnyPublisher<String?, Never>,
         didRebindStore: @escaping () -> Void = {},
         straplog: @escaping (String) -> Void = { _ in }) {
        self.live = live
        self.storeHandle = storeHandle
        self.admission = admission
        self.plainWaiting = plainWaiting
        self.startWhoop = startWhoop
        self.stopWhoop = stopWhoop
        self.pickWhoop = pickWhoop
        self.setWhoopPreferredPeripheral = setWhoopPreferredPeripheral
        self.setWhoopActiveDeviceId = setWhoopActiveDeviceId
        self.connectedPeripheralUUID = connectedPeripheralUUID
        self.didRebindStore = didRebindStore
        self.straplog = straplog
    }

    // MARK: - Wiring

    func start() {
        guard revisionObserver == nil else { return }
        connectedPeripheralUUID.sink { [weak self] uuid in
            self?.receiveConnection(uuid)
        }.store(in: &cancellables)
        revisionObserver = Task { [weak self] in
            for await _ in GooseStoreRevisions.shared.commits() {
                guard let self else { return }
                if self.routingGeneration != self.admission.generation { self.refreshRouting() }
            }
        }
    }

    deinit {
        revisionObserver?.cancel()
        settleLater?.cancel()
    }

    func pauseIntake() {
        intakePaused = true
        intakeEpoch &+= 1
    }

    func resumeIntake() {
        intakePaused = false
        refreshRouting()
    }

    func callback() -> Callback? {
        guard !intakePaused, admission.acceptsLiveWork else { return nil }
        return Callback(generation: admission.generation, epoch: intakeEpoch)
    }

    private func isCurrent(_ callback: Callback) -> Bool {
        !intakePaused && callback.epoch == intakeEpoch && admission.isCurrent(callback.generation)
    }

    private func withActiveStore<T: Sendable>(_ callback: Callback,
                                               _ operation: (WhoopStore) async throws -> T) async throws -> T {
        try await admission.withWriter(.strap, expected: callback.generation) { _ in
            guard isCurrent(callback) else { throw GooseWriterAdmission.Refusal.stale }
            let store = try await storeHandle()
            guard isCurrent(callback) else { throw GooseWriterAdmission.Refusal.stale }
            return try await operation(store)
        }
    }

    func refreshRouting() {
        guard let callback = callback() else { return }
        Task { [weak self] in
            guard let self else { return }
            do {
                let rows = try await withActiveStore(callback) { store in
                    try await Self.registryRows(store)
                }
                apply(rows, callback: callback)
            } catch { report(error) }
        }
    }

    private func apply(_ registry: Registry, callback: Callback) {
        guard isCurrent(callback) else { return }
        let rebound = routingGeneration.map { $0 != callback.generation } ?? false
        routingGeneration = callback.generation
        if let id = activeStrapId, recordingGenerations[id] != registry.generations[id] {
            // A reused id needs a fresh collector. The old one keeps its original generation on disconnect.
            tearDownNonWhoopSource()
            activeStrapId = nil
        }
        recordingGenerations = registry.generations
        devices = registry.devices
        settleWaiting()   // The store takes writes again.
        if let active = devices.first(where: { $0.status == .active }) { activeDeviceChanged(to: active.id) } else { noDeviceIsActive() }
        if rebound { didRebindStore() }
    }

    /// The user took the device that was in use out of the list, so nothing is looked for by itself. The next strap that is paired gets
    /// its entry in `receiveConnection` or `pair`.
    private func noDeviceIsActive() {
        if onStrap {
            tearDownNonWhoopSource()
            activeStrapId = nil
            onStrap = false
        }
        guard activeWhoopId != nil else { return }
        activeWhoopId = nil
        setWhoopPreferredPeripheral(nil)
        setWhoopActiveDeviceId(GooseStrapLink.canonicalDeviceId)
    }

    /// The user picked this strap out of those that are near. The core says which entry is its own: with `replaces` it takes the place of the
    /// strap before it, and the days of both stand together.
    func pair(_ strap: NearbyStrap, replaces: Bool) async throws {
        guard let callback = callback() else { throw GooseWriterAdmission.Refusal.stale }
        let clock = live.sessionClock
        let (id, rows) = try await withActiveStore(callback) { store in
            try await Task.detached {
                let registry = store.deviceRegistry, now = Int(clock.commitInstant().timeIntervalSince1970)
                let id = try registry.pairWhoop(peripheralId: strap.id, model: strap.model.rawValue, nickname: strap.name, replaces: replaces, at: now)
                try await store.notePaired(id, at: now)
                return (id, try registry.liveRegistry())
            }.value
        }
        if connectedWhoopUuid?.caseInsensitiveCompare(strap.id) != .orderedSame, live.connected { stopWhoop() }
        pickWhoop(strap)
        // `apply` finds it in use already: another strap under the same id is no other device to it.
        if onStrap {
            tearDownNonWhoopSource()
            activeStrapId = nil
            onStrap = false
        }
        pointWhoop(at: id, peripheralId: strap.id)
        apply(rows, callback: callback)
        startWhoop()
    }

    private nonisolated static func registryRows(_ store: WhoopStore) async throws -> Registry {
        try await Task.detached { try store.deviceRegistry.liveRegistry() }.value
    }

    private func report(_ error: Error) {
        guard !(error is GooseWriterAdmission.Refusal) else { return }
        straplog("Source store: \(error.localizedDescription)")
    }

    // MARK: - Transitions

    /// Resolve the device for `id` and reconcile which live source is running. Idempotent and guarded
    /// against redundant churn:
    ///   • An Apple Watch (`.liveAppleWatch`) → a HealthKit pseudo-device, NOT a BLE peripheral. Hand it
    ///     to the HealthKit-backed path and DO NOTHING to the BLE world (no scan/connect, and crucially
    ///     no `stopWhoop()`: the watch must never tear down a live WHOOP link).
    ///   • A WHOOP, same one we're already on (incl. the single-WHOOP first launch) → DO NOTHING new.
    ///   • A DIFFERENT WHOOP → re-point the WHOOP connection (preferred peripheral + deviceId) + reconnect.
    ///   • WHOOP active after a strap → stop the strap source + resume WHOOP.
    ///   • A generic strap → pause WHOOP + (re)start `StandardHRSource` for that strap's id.
    func activeDeviceChanged(to id: String) {
        // The Apple Watch is a HealthKit source with `peripheralId: nil` (see `AppleWatchDevice`): there is
        // no BLE peripheral to connect, and the M1 live read happens entirely in `HealthKitBridge`'s
        // observers + sync, off this BLE coordinator. Short-circuit BEFORE the WHOOP branch so we never
        // route it through `switchToStrap` (which would `stopWhoop()` and then BLE-scan a peripheral that
        // doesn't exist, tearing down the real WHOOP for nothing).
        if sourceKind(for: id) == .liveAppleWatch {
            switchToAppleWatch(id: id)
            return
        }

        if isWhoop(id) {
            switchToWhoop(id: id)
        } else {
            switchToStrap(id: id)
        }
    }

    /// Active device is the Apple Watch (a `.liveAppleWatch` HealthKit pseudo-device). It has no BLE
    /// peripheral, so this coordinator owns NONE of its data path: `HealthKitBridge` already streams it
    /// via HealthKit observers + background delivery and persists under the `apple-health` source. The one
    /// thing we MUST do here is leave the BLE world alone: do NOT `stopWhoop()` (a HealthKit device can't
    /// be allowed to drop a live WHOOP link) and do NOT start any BLE source. If a non-WHOOP BLE source
    /// (a strap / FTMS machine / Huami band) was the previously-active live source, tear it down so we're
    /// not streaming a strap that's no longer the active device, then mark ourselves off-strap so the
    /// next WHOOP activation resumes cleanly. The WHOOP, if it was active, is deliberately untouched.
    private func switchToAppleWatch(id: String) {
        if onStrap {
            tearDownNonWhoopSource()
            activeStrapId = nil
            onStrap = false
        }
        // No `stopWhoop()`, no BLE scan/connect: the watch lives entirely in HealthKitBridge.
    }

    /// Active device is a WHOOP (`id`). Three sub-cases, all churn-guarded:
    ///   • We were already on this exact WHOOP and not on a strap → pure no-op (the dormant default;
    ///     the single-WHOOP launch lands here and touches nothing but the initial preferred-peripheral).
    ///   • We were on a generic strap → stop that source and resume WHOOP, pointed at this WHOOP.
    ///   • We were on a DIFFERENT WHOOP → drop that WHOOP link and reconnect to this one.
    private func switchToWhoop(id: String) {
        // Already streaming this exact WHOOP with no strap in between → nothing to do.
        if !onStrap, activeWhoopId == id { return }

        let peripheralId = peripheralId(for: id)

        if onStrap {
            // Coming back from a generic strap / FTMS machine: tear that source down first.
            tearDownNonWhoopSource()
            activeStrapId = nil
            onStrap = false
            pointWhoop(at: id, peripheralId: peripheralId)
            startWhoop()
        } else if activeWhoopId == nil {
            // First WHOOP activation of the session (the normal launch path). Set the targeting so the
            // existing WHOOP flow — already kicked off elsewhere on launch — uses it. For the single
            // seeded "my-whoop" (peripheralId nil, id "my-whoop") this is setPreferredPeripheral(nil)
            // and NO setActiveDeviceId / NO scan / NO disconnect: byte-for-byte today's behaviour.
            pointWhoop(at: id, peripheralId: peripheralId)
        } else if let peripheralId, peripheralId.caseInsensitiveCompare(connectedWhoopUuid ?? "") == .orderedSame {
            // WHOOP → the SAME physical strap (make-active on the row we're already connected to): adopt IN
            // PLACE. A stop/start churn here would drop the #74-kept live link and force a scan reconnect.
            // Just re-point the targeting so samples land under this id; the connection is untouched.
            pointWhoop(at: id, peripheralId: peripheralId)
        } else {
            // WHOOP → a DIFFERENT WHOOP: drop the current link, re-point, and reconnect.
            stopWhoop()
            pointWhoop(at: id, peripheralId: peripheralId)
            startWhoop()
        }
    }

    /// Apply the WHOOP targeting for the now-active WHOOP `id`. Always sets the preferred peripheral
    /// (nil for the legacy "my-whoop" → connect to any WHOOP, unchanged). Re-points the sample deviceId
    /// ONLY for a non-legacy WHOOP — the seeded "my-whoop" keeps the bootstrap-set id, so the single-
    /// WHOOP path never calls `setActiveDeviceId`. Records `activeWhoopId` for future change detection.
    private func pointWhoop(at id: String, peripheralId: String?) {
        setWhoopPreferredPeripheral(peripheralId)
        if id != "my-whoop" {
            setWhoopActiveDeviceId(id)
        } else if activeWhoopId != nil && activeWhoopId != id {
            setWhoopActiveDeviceId(id)
        }
        activeWhoopId = id
    }

    /// Active device is a generic strap. Pause WHOOP (once, on the WHOOP→strap edge) and run the
    /// isolated `StandardHRSource` for this strap's deviceId. Re-running for the SAME id is a no-op.
    private func switchToStrap(id: String) {
        // Belt-and-braces: the Apple Watch is handled (and returned) in `activeDeviceChanged` before we
        // ever get here, but guard the case explicitly so a future caller reaching `switchToStrap`
        // directly can NEVER stop the WHOOP or BLE-scan a non-existent peripheral for a HealthKit device.
        if sourceKind(for: id) == .liveAppleWatch {
            switchToAppleWatch(id: id)
            return
        }

        guard activeStrapId != id else { return }   // already streaming this strap → no churn

        // Leaving WHOOP for the first non-WHOOP source: pause WHOOP's BLE via its existing teardown.
        if !onStrap { stopWhoop() }

        // Switching source→source: stop the previous non-WHOOP source before starting the new one.
        tearDownNonWhoopSource()

        // Build the isolated source for this device's registered kind (the ONE place that maps a kind to a
        // concrete driver), then bring it up. `.liveAppleWatch` never reaches here — it's short-circuited
        // above — so `makeSource` only ever sees a real BLE source kind.
        let source = makeSource(for: id)
        // CONNECT to the active strap's known peripheral, don't just scan. scan() only discovered + listed
        // it but never connected, so a Polar etc. showed as "found" yet never streamed (#421). connect()
        // reaches the cached peripheral by identifier (or scans-then-connects if not yet cached); a bare
        // scan is the fallback only when the registry row has no/invalid identifier.
        if let pid = peripheralId(for: id), let uuid = UUID(uuidString: pid) {
            source.connect(uuid)
        } else {
            source.scan()
        }
        activeSource = source
        activeStrapId = id
        onStrap = true
    }

    /// Build the isolated `LiveHRSource` for a device id from its registered `sourceKind` — the ONE place
    /// that maps a kind to a concrete driver. Adding a brand adds ONE arm here (and a conforming source);
    /// nothing else in the coordinator changes. Each arm keeps its own bespoke construction (persist / log /
    /// onBattery closures, plus Oura's ringGen / authKey / adoptIntent). Returns the source WITHOUT
    /// connecting — the caller (`switchToStrap`) does the connect-by-identifier-else-scan bring-up.
    /// Goose: the FTMS, Huami and Oura sources are not adopted, so every non-WHOOP BLE kind runs the standard
    /// 0x180D source.
    private func makeSource(for id: String) -> any LiveHRSource {
        makeStandardSource(id: id)
    }

    /// Build the isolated `StandardHRSource` for a generic HR strap `id`.
    private func makeStandardSource(id: String) -> any LiveHRSource {
        let source = UUID()
        routableSource = source
        let readings = PlainStrapReadings(deviceId: id, collector: Collector(store: makePlainStore(), deviceId: id, log: straplog),
                                          waiting: plainWaiting, recordingGeneration: recordingGenerations[id],
                                          isOpen: { [weak self] in self?.callback() != nil }, log: straplog)
        return StandardHRSource(
            live: live,
            deviceId: id,
            take: { readings.take(hr: $0, rr: $1, contact: $2, atRecvMs: $3) },
            ended: { Task { await readings.save() } },
            log: straplog,
            onBattery: { [weak self] pct in
                guard let self, self.routableSource == source, self.callback() != nil else { return }
                self.live.setBattery(Double(pct))
            })
    }

    /// Hand refused saves to the plain strap's own waiting queue.
    func makePlainStore() -> any StoreWriting {
        PlainStrapStore { [weak self, clock = live.sessionClock, straplog, plainWaiting, recordingGenerations] streams, id in
            let generation = recordingGenerations[id]
            let batch = LiveWaiting.Reading(strap: .device(id), family: nil, atMs: clock.nowMs(),
                                            content: .rows(streams, .phoneReceipt), recordingGeneration: generation)
            switch await self?.insert(waiting: streams, for: id, generation: generation) {
            case .banked(let counts): return counts
            case .removed:
                straplog("HR-strap: left out \(batch.omittedReadings) after removal or erasure.")
                throw Collector.StandardHRHandoff.removed
            case nil: break
            }
            let retention = await plainWaiting.keep(batch)
            self?.settleInAWhile()
            switch retention {
            case .onDisk: straplog("HR-strap: the refused save is on disk.")
            case .inMemory: straplog("HR-strap: the refused save is waiting in memory.")
            case .omitted:
                plainWaiting.takeLeftOut().logLines("HR-strap").forEach(straplog)
                throw Collector.StandardHRHandoff.omitted
            }
            throw Collector.StandardHRHandoff.waiting
        }
    }

    private enum PlainWrite: Sendable {
        case banked(Collector.BankedCounts)
        case removed
    }

    /// Only a transient refusal leaves ownership with the caller.
    private func insert(waiting streams: Streams, for id: String, generation: String?) async -> PlainWrite? {
        guard let callback = callback() else { return nil }
        do { return try await insert(streams, deviceId: id, generation: generation, callback: callback) } catch {
            report(error)
            return nil
        }
    }

    /// The store refused something. Whether it takes it now is asked once a minute until it does.
    private func settleInAWhile() {
        guard settleLater == nil else { return }
        settleLater = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(60))
            guard let self, !Task.isCancelled else { return }
            self.settleLater = nil
            self.settleWaiting()
        }
    }

    /// Stores what a plain strap sent while nothing could be stored, also before the app was stopped.
    private func settleWaiting() {
        guard callback() != nil, !plainWaiting.isDraining, !plainWaiting.isEmpty else { return }
        // Not inside a lease that somebody else holds: a write in there is refused.
        Task.detached { [weak self] in await self?.drainWaiting() }
    }

    func drainWaiting() async {
        let removed = await plainWaiting.drainAndCountRemoved(isKept: {
            guard let callback = self.callback() else { return false }
            if (try? await self.withActiveStore(callback) { try await $0.forceToDisk() }) != nil { return true }
            self.settleInAWhile()
            return false
        }) { run in
            guard let first = run.first, case .device(let id) = first.strap else { return .retry }
            return await self.store(run, for: id)
        }
        if removed > 0 { straplog("HR-strap: left out \(removed) from the waiting queue after removal or erasure.") }
        for line in plainWaiting.takeLeftOut().logLines("HR-strap") { straplog(line) }
    }

    private func store(_ run: [LiveWaiting.Reading], for id: String) async -> LiveWaiting.Disposition {
        var rows = LiveWaiting.rows(of: run, family: nil)
        if case .rows(let refused, _)? = run.first?.content { rows = refused }
        if rows.isEmpty { return .stored }
        switch await insert(waiting: rows, for: id, generation: run.first?.recordingGeneration) {
        case .banked: return .stored
        case .removed: return .removed
        case nil:
            settleInAWhile()
            return .retry
        }
    }

    func persist(_ streams: Streams, deviceId: String, callback: Callback) async throws -> Bool {
        let result = try await insert(streams, deviceId: deviceId, generation: recordingGenerations[deviceId], callback: callback)
        if case .banked = result { return true }
        return false
    }

    /// The registry and samples come from the same admitted pool. A strap that is no longer the
    /// active one still gets its last readings: they were taken under its name.
    private func insert(_ streams: Streams, deviceId: String, generation: String?, callback: Callback) async throws -> PlainWrite {
        let (rows, result) = try await withActiveStore(callback) { store -> (Registry, PlainWrite) in
            let rows = try await Self.registryRows(store)
            guard isCurrent(callback) else { throw GooseWriterAdmission.Refusal.stale }
            guard rows.devices.contains(where: { $0.id == deviceId && $0.status != .archived }),
                  rows.generations[deviceId] == generation else { return (rows, .removed) }
            return (rows, .banked(try await store.insert(streams, deviceId: deviceId, clock: .phoneReceipt)))
        }
        apply(rows, callback: callback)
        return result
    }

    private func tearDownNonWhoopSource() {
        routableSource = nil
        activeSource?.stop()
        activeSource = nil
    }

    // MARK: - Identity adoption

    private func receiveConnection(_ uuid: String?) {
        guard let callback = callback() else { return }
        let previous = connectedWhoopUuid
        connectedWhoopUuid = uuid
        guard uuid != nil || previous != nil else { return }
        let clock = live.sessionClock
        let confirmedBond = live.encryptedBond
        Task { [weak self] in
            guard let self else { return }
            do {
                let rows = try await withActiveStore(callback) { store in
                    try await Task.detached {
                        let registry = store.deviceRegistry
                        let rows = try registry.all()
                        if let uuid, let active = rows.first(where: { $0.status == .active }), Self.isWhoop(active) {
                            // Preserve the stable pin until the vetted post-bond handoff.
                            if active.peripheralId == nil || (active.peripheralId != uuid && confirmedBond) {
                                try registry.setPeripheralId(active.id, peripheralId: uuid)
                                // The pairing itself. A clock that reads a time from before it is lost (`ClockPolicy`).
                                if active.peripheralId == nil {
                                    try await store.notePaired(active.id, at: Int(clock.commitInstant().timeIntervalSince1970))
                                }
                            }
                            if active.peripheralId == nil || active.peripheralId == uuid || confirmedBond {
                                try registry.touchLastSeen(active.id, at: Int(clock.commitInstant().timeIntervalSince1970))
                            }
                        } else if let uuid, !rows.contains(where: { $0.status == .active }) {
                            // The entry that was in use was taken out of the list, and the user connected a strap since.
                            let now = Int(clock.commitInstant().timeIntervalSince1970)
                            let id = try registry.pairWhoop(peripheralId: uuid, model: WhoopModel.persisted.rawValue, nickname: nil, at: now)
                            try await store.notePaired(id, at: now)
                        } else if uuid == nil, let previous, let device = rows.first(where: { $0.peripheralId == previous }) {
                            try registry.touchLastSeen(device.id, at: Int(clock.commitInstant().timeIntervalSince1970))
                        }
                        return try registry.liveRegistry()
                    }.value
                }
                apply(rows, callback: callback)
            } catch { report(error) }
        }
    }

    // MARK: - Lookups / classification

    /// The stored `peripheralId` for a device id, if the registry knows it. nil for the legacy
    /// "my-whoop" until it adopts one (→ connect to any WHOOP, unchanged) and for an unknown id.
    private func peripheralId(for id: String) -> String? {
        devices.first(where: { $0.id == id })?.peripheralId
    }

    /// The registered `sourceKind` for a device id, or nil if the registry doesn't know it.
    private func sourceKind(for id: String) -> SourceKind? {
        devices.first(where: { $0.id == id })?.sourceKind
    }

    /// Classify a device id as WHOOP vs a generic strap. WHOOP if the id is the canonical
    /// "my-whoop", or the registry row's `brand` is "WHOOP" (case-insensitive). Unknown ids default
    /// to WHOOP so the coordinator stays dormant rather than ever stealing the WHOOP's BLE.
    private func isWhoop(_ id: String) -> Bool {
        if id == "my-whoop" { return true }
        guard let device = devices.first(where: { $0.id == id }) else { return true }
        return Self.isWhoop(device)
    }

    /// A device is WHOOP when its brand is "WHOOP" (the seeded `my-whoop` row's brand).
    ///
    /// #1881 gave the BLE engine the same question to answer, so the rule now lives in ONE place
    /// (`SourceIdentity`, beside `PairedDevice`) and this delegates. Two spellings of "is this a WHOOP"
    /// that could disagree is precisely how a strap's samples end up filed under a ring.
    nonisolated static func isWhoop(_ device: PairedDevice) -> Bool { SourceIdentity.isWhoop(device) }
}

/// What a plain heart-rate strap sends, on its way to the store. `LiveWaiting` keeps what comes while nothing may be stored,
/// and what the store refuses.
@MainActor
private final class PlainStrapReadings {
    private let deviceId: String
    private let collector: Collector
    private let waiting: LiveWaiting
    private let recordingGeneration: String?
    private let isOpen: () -> Bool
    private let log: (String) -> Void

    init(deviceId: String, collector: Collector, waiting: LiveWaiting, recordingGeneration: String?,
         isOpen: @escaping () -> Bool, log: @escaping (String) -> Void) {
        self.deviceId = deviceId
        self.collector = collector
        self.waiting = waiting
        self.recordingGeneration = recordingGeneration
        self.isOpen = isOpen
        self.log = log
    }

    func take(hr: Int, rr: [Int], contact: StandardHRContact, atRecvMs: Int64) {
        guard isOpen() else {
            return waiting.add(.init(strap: .device(deviceId), family: nil, atMs: atRecvMs,
                                     content: .heartRate(bpm: hr, rr: rr, contact: contact),
                                     recordingGeneration: recordingGeneration)) {
                waiting.takeLeftOut().logLines("HR-strap").forEach(log)
            }
        }
        collector.ingestStandardHR(hr: hr, rr: rr, contact: contact, atRecvMs: atRecvMs)
    }

    func save() async { await collector.flushStandardHR(reason: .disconnect) }
}

/// The store as the collector of a plain strap writes to it. Such a strap has no history and no raw frames.
@MainActor
private final class PlainStrapStore: StoreWriting {
    private let write: (Streams, String) async throws -> Collector.BankedCounts

    init(_ write: @escaping (Streams, String) async throws -> Collector.BankedCounts) { self.write = write }

    func insert(_ streams: Streams, deviceId: String, clock: WriteClock) async throws
        -> (hr: Int, rr: Int, events: Int, battery: Int, spo2: Int, skinTemp: Int, resp: Int, gravity: Int) {
        try await write(streams, deviceId)
    }

    #if canImport(Compression)
    func enqueueRawBatch(_ meta: RawBatchMeta, frames: [[UInt8]]) async throws {}
    #endif
}
