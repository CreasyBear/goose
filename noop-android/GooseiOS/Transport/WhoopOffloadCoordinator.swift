import Foundation
import os
@preconcurrency import CoreBluetooth
import WhoopProtocol
import WhoopStore
import StrandAnalytics
import StrandCore

/// Owns `Backfiller`, `Collector`, `GooseStrapStoreWriter`, `GooseOffloadLedger` transitions,
/// `RawHistoryArchive`, history ACK gating, periodic/manual sync scheduling, `GET_DATA_RANGE` handling,
/// and bounded raw accelerometer capture.
@MainActor
final class WhoopOffloadCoordinator {
    nonisolated static let backfillIntervalSeconds = 900
    nonisolated static let lowBatteryBackfillIntervalSeconds = 2700
    nonisolated static let lowRefreshBackfillIntervalSeconds = 3600
    nonisolated static let backfillIdleTimeoutSeconds = 60
    nonisolated static let clockSettleMaxWaitSeconds: TimeInterval = 20
    nonisolated static let abortSettleTimeout: Duration = .seconds(2)
    nonisolated static let freshRangeWaitTimeout: Duration = .seconds(3)
    nonisolated private static let backfillDrainBatchSize = 12
    nonisolated static let backfillLastAtKey = "backfillLastAt"
    nonisolated static let pendingManualSyncKey = "sync.pendingManualRequestedAt"
    nonisolated static let pendingManualSyncTTL: TimeInterval = 600

    private let state: LiveState
    private let gatt: BleGattTransport
    private let log: (String) -> Void

    private(set) var deviceId: String
    var onSerialIdentityAdopted: ((String) -> Void)?
    var onOffloadFreshnessChanged: ((GooseOffloadLedger.Freshness) -> Void)?

    private var collector: Collector?
    /// Live readings that came while no collector could take them: before the store was open, while sample data shows, or
    /// before it was known which strap is linked. And those that the store refused to a collector.
    private let waiting = LiveWaiting.whoop
    /// The last word of the linked strap about skin contact, for a frame that waits.
    private var saidContact: LiveWaiting.SaidContact?
    /// The writer of `collector`, for a reading that no collector takes.
    private var liveWriter: GooseStrapStoreWriter?
    private var clockKeeping: Task<Void, Never>?
    /// The last level of the standard battery service that was kept on this link.
    private var keptBattery: (pct: Int, at: Int)?
    private var isSettling = false
    private var settleLater: Task<Void, Never>?
    /// A link whose strap could not be looked up in the registry. Nothing of it is stored until it was: it would go under the
    /// active strap's name.
    private var unnamedLink: UUID?
    /// What had been lost between the frames when the running sync began.
    private var leftOutBefore = LeftOut()
    /// When the running sync last stored new rows. The page gets it when the sync ends.
    private var savedAt: TimeInterval?
    private var seedTask: Task<Void, Never>?
    private var persistenceStore: WhoopStore?
    private(set) var registryStore: DeviceRegistryStore?
    private var writerGeneration: UInt64?
    private var bootstrappingStore = false
    private var modelStamped = false

    /// Immutable attempt snapshot bound synchronously when a backfill starts.
    /// Prevents consent/raw-retention async races across clock/writer/ledger setup and enforces
    /// consent revision, live-mode, and raw-retention invariants at the final ACK send barrier.
    struct OffloadAttemptSnapshot: Equatable, Sendable {
        let key: GooseOffloadLedger.Key
        let session: UUID
        let generation: UInt64
        let linkGeneration: Int
        let deviceId: String
        let consentRevision: UInt64
        let ackEnabled: Bool
        let rawRetentionEnabled: Bool
        let inSample: Bool
    }

    private var backfiller: Backfiller?
    private var backfillerRawCapture = false
    private(set) var backfilling = false
    private var offloadStarting: UUID?
    private var offloadStartingRevision: UInt64?
    private(set) var durableOffload: OffloadAttemptSnapshot?
    /// The strap has taken the request of the running sync. Until then what comes belongs to an older one.
    var historyRequestIsAccepted = false
    /// Something of the running sync has come: a START or a record. Debug text and an event can be of any moment, and an END that
    /// comes first can be of an older request.
    private var syncHasBegun = false
    /// How long an end is waited with that came before anything else.
    private static let emptyEndGrace: Duration = .seconds(3)
    var abortSettleTimeoutForTest: Duration = WhoopOffloadCoordinator.abortSettleTimeout
    var freshRangeWaitTimeoutForTest: Duration = WhoopOffloadCoordinator.freshRangeWaitTimeout
    private(set) var abortFenceActive = false
    private var abortFenceLinkGeneration: Int?
    private var abortFenceWaiters: [CheckedContinuation<Void, Never>] = []
    private var abortFenceTimeoutTask: Task<Void, Never>?

    private struct PendingFreshRangeWait {
        let session: UUID
        let linkGeneration: Int
        var result: ExternalTrimRange?
        var settled = false
        var continuation: CheckedContinuation<ExternalTrimRange?, Never>?
        var timeoutTask: Task<Void, Never>?
    }
    private var pendingFreshRangeWait: PendingFreshRangeWait?
    private var lastOffloadSession: UUID?
    private let consentObserverBox = OSAllocatedUnfairLock<UInt64?>(initialState: nil)
    private(set) var offloadFreshness: GooseOffloadLedger.Freshness = .unknown {
        didSet { onOffloadFreshnessChanged?(offloadFreshness) }
    }

    private var lastOffloadFrameAt: Date?
    /// What the linked strap said about its oldest and newest record, and when it did. It belongs to the link, as the answer
    /// about the clock does. The answer can come before the store is open, and a `Backfiller` can be replaced, so each sync is
    /// given it again (`takeRange`). Only a WHOOP 4.0's is used.
    private var strapRange: (oldest: Int?, newest: Int, readAt: Int)?
    private var strapExternalRange: ExternalTrimRange?
    private var strapNewestTs: Int? { strapRange?.newest }
    private var lastSessionEndTrim: UInt32?
    private var consecutiveAutoContinues = 0
    private var consecutiveEmptyOffloads = 0
    private var emptySyncTracker = EmptySyncTracker()
    private var whoop5EmptyOffload = Whoop5EmptyOffloadTracker()
    private var stuckDetector = StuckStrapDetector(stuckAfterSeconds: 600, behindGapSeconds: 300)

    private var lowRefreshMode = false
    private var lowBatteryOffloadPct = 0

    private(set) var rawCaptureInFlight = false
    private let rawRecording: RawRecordingStop

    private struct QueuedBackfillFrame: Sendable {
        let frame: [UInt8]
        let origin: StrapFrameOrigin
    }

    private var backfillFrameQueue: [QueuedBackfillFrame] = []
    private var backfillDraining = false

    // Link-scoped counters
    private var liveHr = 0
    private var liveRr = 0
    private var offloadHr = 0
    private var offloadRr = 0
    private var offloadGravity = 0
    private var offloadResp = 0
    private var offloadSkinTemp = 0
    private var offloadSpo2 = 0
    private var offloadChunks = 0

    // Structured cancellable tasks
    private var backfillIdleTask: Task<Void, Never>?
    private var backfillPeriodicTask: Task<Void, Never>?
    private var rawAccelTask: Task<Void, Never>?
    private var connectSyncTask: Task<Void, Never>?

    var sampleIntakePaused = false {
        didSet {
            guard sampleIntakePaused != oldValue else { return }
            if sampleIntakePaused {
                // Frames are let go from now on. A sync that went on after them would tell the strap that they arrived.
                offloadStarting = nil
                offloadStartingRevision = nil
                cancelFreshRangeWait(retireQuestion: true)
                settleAbortFence()
                state.hasPersistedSyncHold = false
                if backfilling {
                    exitBackfilling(reason: "Sample mode")
                } else {
                    finishDurableOffload(terminal: false)
                }
            } else {
                settleWaiting()
                refreshPersistedSyncHold()
            }
        }
    }

    private var takesLive: Bool { !sampleIntakePaused && unnamedLink == nil && canUsePersistence && collector != nil }

    var canUsePersistence: Bool {
        guard let writerGeneration else { return false }
        return GooseWriterAdmission.shared.isCurrent(writerGeneration)
    }

    // Acquisition and the competing transfer starts run synchronously on the same actor.
    var ecgBlocksTransfer: () -> Bool = { false }
    var beforeDeviceChange: () -> Void = {}

    var ecgLease: MGECGRecordingOwner.Lease? {
        guard takesLive, let writerGeneration, persistenceStore != nil, !isSettling,
              offloadStarting == nil, durableOffload == nil, !backfilling, !backfillDraining,
              !rawCaptureInFlight else { return nil }
        return .init(device: deviceId, writer: writerGeneration)
    }

    func saveECG(_ lease: MGECGRecordingOwner.Lease, row: EcgReadingRow, packets: [EcgReadingPacketRow]) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap, expected: lease.writer) { _ in
            guard ecgLease == lease, isOfLinkedStrap, let persistenceStore else { throw GooseWriterAdmission.Refusal.stale }
            try await persistenceStore.saveEcgReading(row, packets: packets)
            try await persistenceStore.forceToDisk()
        }
    }

    // Sibling coordination wired by BLEManager
    weak var central: BleCentralSession?
    /// Returns `true` IFF the command was synchronously prepared and submitted to CoreBluetooth.
    var onSend: ((WhoopCommand, [UInt8], CBCharacteristicWriteType) -> Bool)?
    var runtimeDefaults: UserDefaults = .standard

    @discardableResult
    private func transmit(_ command: WhoopCommand, _ payload: [UInt8], _ writeType: CBCharacteristicWriteType) -> Bool {
        onSend?(command, payload, writeType) ?? false
    }
    var offloadLedger: GooseOffloadLedger = .shared
    var archivesRoot: URL = RawHistoryArchives.appRoot
    var modelOverrideForTest: WhoopModel?

    private var currentModel: WhoopModel { modelOverrideForTest ?? central?.selectedModel ?? .whoop4 }
    private var currentPeripheralID: UUID? { central?.peripheral?.identifier }
    private var currentConnectGeneration: Int { central?.connectGeneration ?? 0 }

    init(state: LiveState, gatt: BleGattTransport, deviceId: String, collector: Collector? = nil, log: @escaping (String) -> Void) {
        self.state = state
        self.gatt = gatt
        self.deviceId = deviceId
        self.collector = collector
        self.log = log
        rawRecording = RawRecordingStop(state: state, log: log)
        rawRecording.isCapturing = { [weak self] in self?.rawCaptureInFlight ?? false }
        rawRecording.tellStrap = { [weak self] in
            guard let self else { return }
            self.transmit(.stopRawData, [0x01], .withResponse)
            if self.currentModel.deviceFamily == .whoop5 { self.transmit(.toggleIMUMode, [0x01, 0x00], .withResponse) }
        }
        gatt.clock.changed = { [weak self] in self?.takeClock() }
        gatt.clock.willSet = { [weak self] in
            await self?.collector?.flush()
            await self?.keepClock()?.value
        }
        gatt.clock.maySet = { [weak self] in
            self?.sampleIntakePaused == false && GooseWriterAdmission.shared.acceptsLiveWork
        }
        gatt.clock.firstPaired = { [weak self] in
            guard let self, let store = self.persistenceStore else { return nil }
            return (try? await store.firstPaired(self.deviceId)) ?? nil
        }
        let observerId = GooseBleSafetyGates.addRevisionObserver { [weak self] in
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.handleConsentOrSampleChange() }
            } else {
                Task { @MainActor [weak self] in self?.handleConsentOrSampleChange() }
            }
        }
        consentObserverBox.withLock { $0 = observerId }
    }

    deinit {
        if let observerId = consentObserverBox.withLock({ id -> UInt64? in
            defer { id = nil }
            return id
        }) {
            GooseBleSafetyGates.removeRevisionObserver(observerId)
        }
        backfillIdleTask?.cancel()
        backfillPeriodicTask?.cancel()
        rawAccelTask?.cancel()
        connectSyncTask?.cancel()
        seedTask?.cancel()
        settleLater?.cancel()
    }

    /// Immediately invalidates any starting or active ACK-enabled attempt when consent changes or Sample mode is entered.
    /// Never upgrades an in-flight peek attempt into an ACK attempt; a new opt-in must start a fresh attempt with raw retention.
    private func handleConsentOrSampleChange() {
        let nowInSample = sampleIntakePaused || GooseBleSafetyGates.isSampleMode
        let nowRevision = GooseBleSafetyGates.historyAckRevision
        let nowAckEnabled = !nowInSample && GooseBleSafetyGates.current.historyAckEnabled
        if offloadStarting != nil,
           nowInSample || offloadStartingRevision != nowRevision {
            offloadStarting = nil
            offloadStartingRevision = nil
            cancelFreshRangeWait(retireQuestion: true)
        }
        if let offload = durableOffload {
            if nowInSample {
                offloadStarting = nil
                offloadStartingRevision = nil
                if backfilling {
                    exitBackfilling(reason: "Sample mode")
                } else {
                    finishDurableOffload(terminal: false)
                }
            } else if offload.ackEnabled && (!nowAckEnabled || offload.consentRevision != nowRevision) {
                if backfilling {
                    exitBackfilling(reason: "consent revoked")
                } else {
                    finishDurableOffload(terminal: false)
                }
            }
        }
    }

    // MARK: - Pure Static Helpers

    nonisolated static func shouldRetainRawHistoryBlocks(gates: GooseBleSafetyGates,
                                                         rawCapturePreference: Bool) -> Bool {
        rawCapturePreference || gates.historyAckEnabled
    }

    nonisolated static func lowPowerThrottleActive(batteryPct: Int, charging: Bool, thresholdPct: Int) -> Bool {
        thresholdPct > 0 && !charging && batteryPct <= thresholdPct
    }

    nonisolated static func offloadInterval(baseSeconds: Int, lowSeconds: Int,
                                            batteryPct: Int, charging: Bool, thresholdPct: Int) -> Int {
        lowPowerThrottleActive(batteryPct: batteryPct, charging: charging, thresholdPct: thresholdPct)
            ? max(baseSeconds, lowSeconds) : baseSeconds
    }

    nonisolated static func baseBackfillInterval(lowRefresh: Bool) -> Int {
        lowRefresh ? lowRefreshBackfillIntervalSeconds : backfillIntervalSeconds
    }

    nonisolated static func whoop5EmptyHistoryBackfillInterval(baseSeconds: Int, lowSeconds: Int,
                                                               historyEmpty: Bool) -> Int {
        historyEmpty ? max(baseSeconds, lowSeconds) : baseSeconds
    }

    nonisolated static func shouldRunPeriodicBackfill(connected: Bool, bonded: Bool, backfilling: Bool) -> Bool {
        connected && bonded && !backfilling
    }

    nonisolated static func offloadBankedAnything(chunks: Int, rows: Int, deepPackets: Int) -> Bool {
        chunks > 0 || rows > 0 || deepPackets > 0
    }

    nonisolated static func sessionEndedOutcome(reason: String, bankedRows: Bool) -> String {
        guard reason == "timeout" else { return "" }
        return bankedRows ? " outcome=drained" : " outcome=nothing-banked"
    }

    nonisolated static func timeoutSyncError(futureClockBanner: String?,
                                             bankedThisOffload: Bool) -> String? {
        if let futureClockBanner { return futureClockBanner }
        return bankedThisOffload
            ? nil
            : "Sync interrupted - the strap went quiet. It will retry on the next sync."
    }

    nonisolated static func classifyCompletedOffload(decodedChunks: Int, archivedFrames: Int, consoleChunks: Int,
                                                     rowsPersisted: Int)
        -> (bankedSensorRecords: Bool, bankedNothing: Bool) {
        let bankedSensorRecords = decodedChunks > 0 || archivedFrames > 0
        let bankedNothing = !bankedSensorRecords && (consoleChunks >= 3 || rowsPersisted == 0)
        return (bankedSensorRecords, bankedNothing)
    }

    nonisolated static func futureDatedStrapBanner(strapNewestTs: Int?, wallNowUnix: Int) -> String? {
        guard BackfillContinuation.isFutureDatedNewest(strapNewestTs, wallNowUnix: wallNowUnix) else { return nil }
        return "Synced, but your strap's clock is set in the future - its banked history is dated ahead of "
            + "today, so NOOP can't trust those timestamps and didn't import them (importing them would "
            + "misfile your data days or years ahead). Fully charge the strap to 100% and power-cycle it so "
            + "its clock re-syncs, then reconnect."
    }

    nonisolated static func connectSyncTrigger(pendingManualRequestedAt: Date?, now: Date,
                                               ttl: TimeInterval = pendingManualSyncTTL) -> BackfillTrigger {
        guard let at = pendingManualRequestedAt, now.timeIntervalSince(at) < ttl, now >= at else { return .connect }
        return .manual
    }

    nonisolated static func dataRangeNewestUnix(from frame: [UInt8],
                                                wallNowUnix: Int = Int(GooseClock.live().snapshot().epochSeconds)) -> Int? {
        DataRange.newestUnix(from: frame, wallNowUnix: wallNowUnix,
                             futureSkewSeconds: BackfillContinuation.defaultFutureSkewSeconds)
    }

    nonisolated static func dataRangeOldestUnix(from frame: [UInt8]) -> Int? {
        DataRange.oldestUnix(from: frame)
    }

    // MARK: - Store Bootstrap & Lifecycle

    func pausePersistenceForSample() {
        offloadStarting = nil
        offloadStartingRevision = nil
        cancelFreshRangeWait(retireQuestion: true)
        settleAbortFence()
        if backfilling {
            exitBackfilling(reason: "Sample mode")
        } else {
            finishDurableOffload(terminal: false)
        }
    }

    func flushStandardHRForLifecycle(reason: LivePersistTrace.StandardHRFlushReason) async {
        await collector?.flushStandardHR(reason: reason)
    }

    func flushStandardHRForDisconnect() {
        Task { @MainActor [weak self] in
            await self?.collector?.flush()
            await self?.collector?.flushStandardHR(reason: .disconnect)
        }
    }

    func configureCollectorFamily() {
        let family = currentModel.deviceFamily
        collector?.family = family
        takeClock()
    }

    /// Hands on what the linked strap said about its clock, or that it said nothing. The history is read by what it said first,
    /// live readings by what it said last. The last one also says where the old clock ends, once it was set (`StrapTimes`).
    private func takeClock() {
        backfiller?.clockRef = gatt.clock.reading
        collector?.clockRef = gatt.clock.latest
        guard isOfLinkedStrap else { return }
        backfiller?.heard(gatt.clock.reading)
        backfiller?.heard(gatt.clock.latest)
        keepClock()
    }

    /// Whether `deviceId` is the strap on the link. While the user changes straps it is the new one already, and the old one is still
    /// linked. The clock of the one must not date the records of the other.
    var isOfLinkedStrap: Bool {
        guard unnamedLink == nil, let link = currentPeripheralID?.uuidString, let rows = try? registryStore?.all(),
              let row = rows.first(where: { $0.id == deviceId }) else { return false }
        if let address = row.peripheralId, !address.isEmpty { return address.caseInsensitiveCompare(link) == .orderedSame }
        // The first strap: its entry takes on the address a moment after the link is up.
        return SourceIdentity.resolve(address: link, rows: rows, currentId: "") == nil
    }

    /// Keeps what the strap said about its clock, on the disk, one time after the other. When a strap that ran empty is set, the
    /// answer from before is all that ever says when its older records were. A sync may bring no block that would keep it. While
    /// one runs, the core keeps it with the next block.
    @discardableResult
    private func keepClock() -> Task<Void, Never>? {
        let said = [gatt.clock.reading, gatt.clock.latest].compactMap { $0 }
        guard !said.isEmpty, !backfilling, isOfLinkedStrap, canUsePersistence, let liveWriter else { return clockKeeping }
        let id = deviceId, before = clockKeeping
        let next = Task { @MainActor [weak self] in
            await before?.value
            do { try await StrapTimes.hear(said, from: id, in: liveWriter) } catch {
                self?.log("Clock: what the strap said could not be kept (\(error)); it is tried again with the next answer or block")
            }
        }
        clockKeeping = next
        return next
    }

    /// Hands on what the linked strap said about its range timestamps, or that it said nothing.
    /// Blocker 5: NEVER restores cached `strapExternalRange` pointers here so unmatched timestamp-bearing
    /// replies cannot re-arm stale ring pointers after a forced fresh-range reset.
    private func takeRange() {
        backfiller?.sessionOldestUnix = strapRange?.oldest
        backfiller?.sessionNewestUnix = strapRange?.newest
        backfiller?.rangeReadUnix = strapRange?.readAt
    }

    func bootstrapStore() async {
        let admission = GooseWriterAdmission.shared
        guard !sampleIntakePaused, admission.acceptsLiveWork, !bootstrappingStore, !canUsePersistence else { return }
        bootstrappingStore = true
        defer { bootstrappingStore = false }
        if let collector {
            finishDurableOffload(terminal: false)
            backfiller?.linkEnded()
            self.collector = nil
            await Self.empty(collector)
            backfiller = nil
            registryStore = nil
            persistenceStore = nil
        }
        do {
            try await admission.withWriter(.strap) { generation in
                try await bootstrapStore(generation: generation)
            }
        } catch {
            let ns = error as NSError
            log("Backfill: bootstrap FAILED opening store — \(ns.domain) code=\(ns.code): \(ns.localizedDescription)")
        }
        settleWaiting()
    }

    private func bootstrapStore(generation: UInt64) async throws {
        let store = try await GooseWhoopStoreHandle.shared.store()
        try await installStore(store, generation: generation)
    }

    private func installStore(_ store: WhoopStore, generation: UInt64) async throws {
        let admission = GooseWriterAdmission.shared
        guard admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
        let registry = store.deviceRegistry
        self.registryStore = registry
        // Which strap is which has to be known before anything is stored. When it cannot be read, the store stays closed for the
        // strap, the readings wait, and the next attempt asks again.
        let registryRows = try registry.all()
        if let activeId = try registry.activeDeviceId(), !activeId.isEmpty {
            let activeRow = registryRows.first(where: { $0.id == activeId })
            if let activeRow, !SourceIdentity.isWhoop(activeRow) {
                central?.setWhoopIsActiveDevice(false)
                log("Active device \(activeId) is not a WHOOP — leaving sample attribution on \(deviceId) (#1881)")
            } else {
                self.deviceId = activeId
            }
        }
        seedLastSyncFromActiveStrap(rows: registryRows)
        let registeredName = registryRows.first(where: { $0.id == deviceId })?.displayName
        try await store.upsertDevice(id: deviceId, mac: nil, name: registeredName)
        let enableRawCapture = Self.shouldRetainRawHistoryBlocks(
            gates: GooseBleSafetyGates.current,
            rawCapturePreference: runtimeDefaults.bool(forKey: "enableRawCapture")
        )
        guard admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
        writerGeneration = generation
        persistenceStore = store
        collector = makeLiveCollector(for: deviceId, store: store, generation: generation)
        if let saidContact { collector?.noteContact(of: saidContact.reading) }
        configureCollectorFamily()
        backfillerRawCapture = enableRawCapture
        backfiller = makeBackfiller(store: store, generation: generation, enableRawCapture: enableRawCapture)
        // The clock of a strap that is linked already, and its own name before anything is stored under one.
        takeClock()
        if let link = unnamedLink ?? (state.connected ? currentPeripheralID : nil) { adoptSourceIdentity(for: link) }

        do {
            let whoops = registryRows.filter(SourceIdentity.isWhoop).map(\.id)
            var replayedTotal = 0
            for one in try RawHistoryArchives(root: archivesRoot)
                .unread(by: GooseHost.appVersion, whoops: whoops, active: deviceId) {
                do {
                    let mark = await offloadLedger.willWrite(deviceId: one.deviceId, clockEpoch: gatt.clockEpoch)
                    guard admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
                    let rows = try await one.archive.replay(into: store, deviceId: one.deviceId)
                    await offloadLedger.didWrite(mark)
                    guard admission.isCurrent(generation) else { throw GooseWriterAdmission.Refusal.stale }
                    replayedTotal += rows
                    // The mark says that these rows are in the store for good, so they go to the disk before it does.
                    try await store.forceToDisk()
                    one.markRead(by: GooseHost.appVersion)
                } catch let refusal as GooseWriterAdmission.Refusal {
                    throw refusal
                } catch {
                    // Not marked, so it is read at the next launch. The other straps' archives do not wait for it.
                    log("Backfill: the archive of \(one.deviceId) could not be read again (\(error)) — will retry next launch.")
                }
            }
            if replayedTotal > 0 {
                GooseStoreRevisions.shared.committed()
                log("Backfill: retro-decoded \(replayedTotal) record(s) from the reject archive after an update.")
            }
        } catch {
            log("Backfill: reject-archive retro-decode deferred (\(error)) — will retry next launch.")
        }

        do {
            let charges = try await Self.lastCharges(of: deviceId, in: store, now: Int(state.sessionClock.snapshot().epochSeconds))
            if admission.isCurrent(generation) { state.seedBatterySamples(charges) }
        } catch { log("Battery: the stored charges could not be read (\(error)); the days left wait for new ones") }
        await refreshPersistedSyncHoldNow()
    }

    /// True iff a persisted strap sync hold (`strap_asked_*`) currently exists for the active strap.
    var hasPersistedSyncHold: Bool { state.hasPersistedSyncHold }

    /// Refreshes `state.hasPersistedSyncHold` asynchronously from `WhoopStore`.
    func refreshPersistedSyncHold() {
        Task { @MainActor [weak self] in
            await self?.refreshPersistedSyncHoldNow()
        }
    }

    /// Awaits a fresh check of `WhoopStore.hasPersistedStrapHold(for: deviceId)` and updates `state.hasPersistedSyncHold`.
    func refreshPersistedSyncHoldNow() async {
        guard !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode, canUsePersistence,
              let writer = liveWriter,
              let generation = writerGeneration,
              !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            state.hasPersistedSyncHold = false
            return
        }
        let owner = deviceId
        let hasHold = (try? await writer.hasPersistedStrapHold(for: owner)) ?? false
        guard !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode,
              deviceId == owner, writerGeneration == generation else { return }
        state.hasPersistedSyncHold = hasHold
    }

    /// Opt-in, user-confirmed manual recovery action: clears ONLY the persisted strap sync hold for the
    /// active `deviceId` in ONE `fullfsync = ON` durable transaction so a stuck Build 11 legacy hold can
    /// resume draining without touching biometric/sleep/dose data or `strap_trim`.
    /// Refuses fail-closed (`false`) while backfilling, in Sample mode, or when no hold exists.
    /// NEVER called automatically.
    @discardableResult
    func clearStuckSyncHold() async -> Bool {
        guard !backfilling, !backfillDraining, offloadStarting == nil, durableOffload == nil,
              !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode,
              canUsePersistence, unnamedLink == nil,
              let writer = liveWriter,
              let generation = writerGeneration else {
            return false
        }
        let owner = deviceId
        guard !owner.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        let cleared: Bool
        do {
            cleared = try await writer.clearPersistedStrapHoldAtomically(for: owner)
        } catch {
            log("Backfill: manual sync hold clear failed (\(error))")
            await refreshPersistedSyncHoldNow()
            return false
        }
        guard !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode,
              deviceId == owner, writerGeneration == generation else {
            return cleared
        }
        if cleared {
            log("Backfill: manual_sync_hold_cleared")
            if state.syncNote == .notWhole { state.syncNote = nil }
            state.hasPersistedSyncHold = false
            return true
        }
        await refreshPersistedSyncHoldNow()
        return false
    }

    /// The charges of the last 14 days, all of them. The store gives the oldest first, so one read with a limit would leave out
    /// the newest, and the days left are worked out from those.
    private static func lastCharges(of deviceId: String, in store: WhoopStore, now: Int) async throws -> [(ts: Int, soc: Double)] {
        let limit = 2_000
        var charges: [(ts: Int, soc: Double)] = [], from = now - 14 * 86_400
        while true {
            let rows = try await store.batterySamples(deviceId: deviceId, from: from, to: now, limit: limit)
            for row in rows { if let soc = row.soc { charges.append((ts: row.ts, soc: soc)) } }
            guard rows.count == limit, let last = rows.last else { return charges }
            from = last.ts + 1
        }
    }

    // MARK: - Device Identity & Registry

    /// Nil when it cannot be read. Not knowing is not a yes: the app does not link to a WHOOP by itself on that.
    func isWhoopActiveInRegistry() -> Bool? {
        guard let registry = registryStore, let activeId = try? registry.activeDeviceId(),
              let rows = try? registry.all() else { return nil }
        return rows.first(where: { $0.id == activeId }).map(SourceIdentity.isWhoop) ?? true
    }

    /// Everything that `collector` still holds leaves it: for the store, or for the file when the store refuses it.
    private static func empty(_ collector: Collector) async {
        await collector.flush()
        await collector.flushStandardHR(reason: .disconnect)
    }

    /// Hand refused batches to the waiting queue so the collector holds only the last few readings.
    private func makeLiveCollector(for id: String, store: WhoopStore, generation: UInt64) -> Collector {
        let writer = GooseStrapStoreWriter(
            store: store, generation: generation, clockEpoch: { [weak self] in self?.gatt.clockEpoch ?? 0 },
            keepRefused: { [weak self, waiting, sessionClock = state.sessionClock] rows, id, clock in
                let retention = await waiting.keep(.init(strap: .device(id), family: nil,
                                                         atMs: sessionClock.nowMs(), content: .rows(rows, clock)))
                self?.settleInAWhile(retention)
            })
        liveWriter = writer
        return makeCollector(for: id, writer: writer)
    }

    private func makeBackfiller(store: WhoopStore, generation: UInt64, enableRawCapture: Bool) -> Backfiller {
        let historyWriter = GooseStrapStoreWriter(store: store, generation: generation, clockEpoch: { [weak self] in
            self?.durableOffload?.key.clockEpoch ?? 0
        }, stillOwnsWrite: { [weak self] in self?.durableOffload != nil })
        let bf = Backfiller(store: historyWriter, sessionClock: state.sessionClock, deviceId: deviceId,
                            ackTrim: { [weak self] trim, endData in
                                guard self?.canUsePersistence == true, self?.durableOffload != nil else { return }
                                guard !GooseBleSafetyGates.isSampleMode, GooseBleSafetyGates.current.historyAckEnabled else { return }
                                self?.ackHistoricalChunk(trim: trim, endData: endData)
                            },
                            onBankedOffload: { [weak self] c in
                                guard let self else { return }
                                self.offloadChunks += 1
                                self.offloadHr += c.hr; self.offloadRr += c.rr
                                self.offloadGravity += c.gravity; self.offloadResp += c.resp
                                self.offloadSkinTemp += c.skinTemp; self.offloadSpo2 += c.spo2
                                if c.hr + c.rr + c.events + c.battery + c.spo2 + c.skinTemp + c.resp + c.gravity > 0 {
                                    self.noteSaved()
                                }
                            },
                            enableRawCapture: enableRawCapture,
                            log: { [weak self] s in self?.log(s) },
                            archives: RawHistoryArchives(root: archivesRoot),
                            onChunk: { [weak self] decoded, console in
                                if decoded { self?.state.decodedChunksThisSession += 1 }
                                if console { self?.state.consoleChunksThisSession += 1 }
                            },
                            connectionActive: { false },
                            connectionLog: { _ in },
                            firmwareLayout: { [weak self] v in self?.state.setStrapFirmwareLayout(v) })
        // Blocker 6: NEVER clear any persisted hold or advance `strap_trim` when host ACK consent / raw
        // retention is disabled (e.g. peek mode) or the attempt snapshot is no longer active.
        bf.mayClearHoldAndAdvanceTrim = { [weak self] in
            guard let self,
                  !self.sampleIntakePaused,
                  !GooseBleSafetyGates.isSampleMode,
                  GooseBleSafetyGates.current.historyAckEnabled,
                  self.canUsePersistence,
                  let attempt = self.durableOffload,
                  !attempt.inSample,
                  attempt.ackEnabled,
                  attempt.rawRetentionEnabled,
                  attempt.consentRevision == GooseBleSafetyGates.historyAckRevision,
                  attempt.session == self.lastOffloadSession,
                  attempt.linkGeneration == self.currentConnectGeneration,
                  attempt.deviceId == self.deviceId,
                  attempt.key.deviceId == self.deviceId,
                  GooseWriterAdmission.shared.isCurrent(attempt.generation),
                  self.backfiller?.rawCaptureEnabled == true else {
                return false
            }
            return true
        }
        return bf
    }

    private func makeCollector(for id: String, writer: GooseStrapStoreWriter, policy: CollectorPolicy = .default) -> Collector {
        let collector = Collector(store: writer, deviceId: id, policy: policy, enableRawCapture: runtimeDefaults.bool(forKey: "enableRawCapture"),
                                  log: { [weak self] line in self?.log(line) },
                                  onBanked: { [weak self] c in self?.liveHr += c.hr; self?.liveRr += c.rr })
        collector.hostReceivedDetail = { false }
        return collector
    }

    /// The store refused something. Whether it takes it now is asked once a minute until it does.
    private func settleInAWhile(_ retention: LiveWaiting.Retention? = nil) {
        if retention == .omitted { reportWaitingLosses() }
        guard settleLater == nil else { return }
        switch retention {
        case .onDisk: log("Live: the refused save is on disk. Retrying in a minute.")
        case .inMemory: log("Live: the refused save is waiting in memory. Retrying in a minute.")
        case .omitted, nil: log("Live: retrying pending readings in a minute.")
        }
        settleLater = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(60))
            guard let self, !Task.isCancelled else { return }
            self.settleLater = nil
            self.settleWaiting()
        }
    }

    /// Stores what waited, each reading under the strap it came from. Asked again whenever something may have changed: the store
    /// opened, sample data went, a strap got its name, or the timer of the syncs ran out.
    private func settleWaiting() {
        guard !isSettling, !sampleIntakePaused, canUsePersistence, !waiting.isEmpty else { return }
        isSettling = true
        // Not inside the lease that opens the store: a write in there is refused.
        Task.detached { [weak self] in await self?.settle() }
    }

    private func settle() async {
        defer { isSettling = false }
        guard let store = persistenceStore, let generation = writerGeneration, let rows = try? registryStore?.all() else { return }
        var isRefused = false
        await waiting.drain(isKept: {
            let isForced = (try? await GooseWriterAdmission.shared.withWriter(.strap, expected: generation) { _ in
                try await store.forceToDisk()
            }) != nil
            if !isForced { isRefused = true }
            return isForced
        }) { run in
            guard let first = run.first,
                  let owner = Self.owner(of: first.strap, in: rows, linked: self.currentPeripheralID?.uuidString) else { return nil }
            // What this one refuses stays where it is.
            let writer = GooseStrapStoreWriter(store: store, generation: generation, clockEpoch: { [weak self] in
                self?.gatt.clockEpoch ?? 0
            })
            if case .rows(let rows, let clock) = first.content {
                if (try? await writer.insert(rows, deviceId: owner, clock: clock)) != nil { return true }
                isRefused = true
                return false
            }
            // It never stores by itself, so all that it stores is answered for here.
            let collector = self.makeCollector(for: owner, writer: writer,
                                               policy: CollectorPolicy(maxFrames: .max, maxInterval: .infinity))
            let family = first.family.flatMap(DeviceFamily.init(rawValue:))
            if let family { collector.family = family }
            if let differenceSec = first.differenceSec {
                let wall = Int(first.atMs / 1_000)
                collector.clockRef = ClockRef(device: wall - differenceSec, wall: wall)
            }
            for reading in run {
                if let said = reading.contact?.reading ?? reading.standard { collector.noteContact(of: said) }
                if case .frame(let bytes) = reading.content {
                    collector.ingest([UInt8](bytes), receivedAt: Int(reading.atMs / 1_000))
                }
            }
            let standard = LiveWaiting.rows(of: run, family: family)
            if !standard.isEmpty { _ = try? await writer.insert(standard, deviceId: owner, clock: .phoneReceipt) }
            await Self.empty(collector)
            if writer.refusals == 0 { return true }
            isRefused = true
            return false
        }
        if isRefused { settleInAWhile() }
        reportWaitingLosses()
    }

    private func reportWaitingLosses() {
        let losses = waiting.takeLeftOut()
        if let collector { collector.noteLeftOut(losses) }
        else { losses.logLines("Live").forEach(log) }
    }

    /// The entry of the strap that sent a reading. Nil while nobody can say: it waits then, and goes to no other strap.
    nonisolated static func owner(of strap: LiveWaiting.Strap, in rows: [PairedDevice], linked: String?) -> String? {
        switch strap {
        case .device(let id): return id   // The store itself knows an id that the strap had before, and one that was deleted.
        case .link(let address):
            if let id = SourceIdentity.resolve(address: address, rows: rows, currentId: "") { return id }
            // Removed since. The reading is still its own.
            if let row = rows.first(where: { $0.peripheralId?.caseInsensitiveCompare(address) == .orderedSame }) {
                return SourceIdentity.isWhoop(row) ? row.id : nil
            }
            // The first strap of this phone: its entry takes on the address a moment after the link is up. So it is the one that is
            // linked. Another one that was linked before it waits until the entry has its address, and is not filed there.
            guard let linked, linked.caseInsensitiveCompare(address) == .orderedSame else { return nil }
            let straps = rows.filter { SourceIdentity.isWhoop($0) && $0.status != .archived }
            guard straps.count == 1, let only = straps.first, only.peripheralId?.isEmpty != false else { return nil }
            return only.id
        }
    }

    private func wait(_ content: LiveWaiting.Content, atMs: Int64, contact: LiveWaiting.SaidContact? = nil) {
        waiting.add(.init(strap: currentPeripheralID.map { .link($0.uuidString) } ?? .device(deviceId),
                          family: currentModel.deviceFamily.rawValue, atMs: atMs, content: content,
                          differenceSec: gatt.clock.latest.map { $0.wall - $0.device }, contact: contact),
                    onOverflow: reportWaitingLosses)
    }

    /// `renamed`: the same strap under another id, so what is buffered goes along. Else it is another strap, and what is buffered
    /// stays with the one that sent it.
    func setActiveDeviceId(_ id: String, renamed: Bool = false) {
        guard !id.isEmpty, deviceId != id else { return }
        beforeDeviceChange()
        exitBackfilling(reason: "device identity changed")
        deviceId = id
        if !renamed, let old = collector, let store = persistenceStore, let writerGeneration {
            collector = makeLiveCollector(for: id, store: store, generation: writerGeneration)
            configureCollectorFamily()
            Task.detached { await Self.empty(old) }
            settleWaiting()
        }
        state.syncNote = nil
        state.historyNote = nil
        stuckDetector = StuckStrapDetector(stuckAfterSeconds: 600, behindGapSeconds: 300)
        collector?.deviceId = id
        backfiller?.deviceId = id
        takeClock()   // The core has let go of the answers with the other name.
        seedLastSync(peripheralId: nil)
        refreshPersistedSyncHold()
    }

    /// The mark of the strap that is named, or else of the active entry's strap. The strap that is still linked while the user
    /// changes to another one is neither. When the registry cannot be read, it is read again until it can.
    private func seedLastSync(peripheralId: String?) {
        seedTask?.cancel()
        if let rows = try? registryStore?.all() {
            seedLastSyncFromActiveStrap(rows: rows, peripheralId: peripheralId)
        } else {
            state.lastSyncedAt = LastSyncAttribution.prefKey(peripheralId: peripheralId)
                .flatMap { UserDefaults.standard.object(forKey: $0) as? Double }
            // Without the list nobody knows which strap's mark is asked for, or whether there is an older one.
            state.lastSyncIsKnown = state.lastSyncedAt != nil
            log("Last sync: the list of straps could not be read; it is read again in a moment")
            seedTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(5))
                guard let self, !Task.isCancelled else { return }
                self.seedLastSync(peripheralId: peripheralId)
            }
        }
    }

    /// New history is on this phone. The mark is kept at once, so that it outlives an app that stops in the middle of a sync.
    private func noteSaved() {
        let now = state.sessionClock.commitInstant().timeIntervalSince1970
        savedAt = now
        if let key = LastSyncAttribution.prefKey(peripheralId: currentPeripheralID?.uuidString) {
            UserDefaults.standard.set(now, forKey: key)
        }
    }

    private func showSaved() {
        guard let savedAt else { return }
        state.lastSyncedAt = savedAt
        state.lastSyncIsKnown = true
        self.savedAt = nil
    }

    @discardableResult
    func seedLastSyncFromActiveStrap(rows: [PairedDevice], peripheralId: String? = nil,
                                     defaults: UserDefaults = .standard) -> Double? {
        let resolved = BleCentralSession.resolvedLastSync(
            peripheralId: peripheralId, deviceId: deviceId, registryRows: rows, defaults: defaults
        )
        state.lastSyncedAt = resolved
        state.lastSyncIsKnown = true
        return resolved
    }

    func adoptSourceIdentity(for peripheralID: UUID) {
        guard canUsePersistence, let registry = registryStore, let rows = try? registry.all() else {
            if unnamedLink != peripheralID { log("This link's strap could not be looked up yet; its readings wait") }
            unnamedLink = peripheralID
            return
        }
        if unnamedLink != nil {
            unnamedLink = nil
            settleWaiting()
        }
        guard let resolved = SourceIdentity.resolve(address: peripheralID.uuidString,
                                                    rows: rows, currentId: deviceId) else { return }
        log("Attributing this link to \(resolved) — the strap that connected, not the active device (#1881)")
        setActiveDeviceId(resolved)
    }

    func stampSeededModelIfNeeded(selectedModel: WhoopModel) {
        if canUsePersistence, !modelStamped, let rs = registryStore,
           let stale = try? rs.all().first(where: { $0.status == .active && $0.model == "WHOOP" }) {
            let correct = selectedModel == .whoop4 ? "WHOOP 4.0" : "WHOOP 5.0 / MG"
            do {
                try rs.setModel(stale.id, model: correct)
                log("Updated device model from \"WHOOP\" to \"\(correct)\" (#716)")
                modelStamped = true
            } catch { log("The device model could not be saved: \(error)") }
        }
    }

    func reconcileModelFromAttestation(_ variant: Whoop5Variant, peripheralID: UUID) {
        guard canUsePersistence, variant != .unknown, let rs = registryStore else { return }
        let attestingId = peripheralID.uuidString
        let devices = (try? rs.all())?.filter { $0.status != .archived } ?? []
        let byId = devices.first { $0.peripheralId?.caseInsensitiveCompare(attestingId) == .orderedSame }
        let soleUnadopted = (devices.count == 1 && devices[0].peripheralId == nil) ? devices[0] : nil
        guard let attesting = byId ?? soleUnadopted else {
            log("DIS attestation (variant=\(variant.label)) not applied — \(devices.count) paired devices"
                + " and none carries this strap's id, so it cannot be attributed")
            return
        }
        guard DeviceFamily.forRegistryDevice(model: attesting.model, brand: attesting.brand) == .whoop4
        else { return }
        do { try rs.setModel(attesting.id, model: "WHOOP 5.0 / MG") } catch {
            log("The device model could not be corrected: \(error)")
            return
        }
        log("Corrected device model \"\(attesting.model)\" → \"WHOOP 5.0 / MG\" from DIS attestation (variant=\(variant.label)) (#520)")
    }

    func adoptWhoopSerialIdentity(serial: String?) {
        guard canUsePersistence, let rs = registryStore, let link = currentPeripheralID?.uuidString,
              let serialId = WhoopSerialIdentity.adoptedId(serial: serial) else { return }
        // The serial belongs to the strap that is linked, which need not be the active one. The core moves the history of that
        // pairing alone, and refuses when the pairing is another strap's.
        Task { @MainActor [weak self] in
            do {
                guard let row = try rs.all().first(where: {
                    $0.status != .archived && $0.peripheralId?.caseInsensitiveCompare(link) == .orderedSame
                }), let pin = row.peripheralId, row.id != serialId, WhoopSerialIdentity.mayAdopt(currentId: row.id) else { return }
                guard try await rs.adoptVerifiedSerial(from: row.id, to: serialId, peripheralId: pin), let self else { return }
                self.log("Adopted stable serial identity (serialPrefix=\(WhoopSerialIdentity.logSafe(serial: serial))) - history re-pointed off the transient pairing id (#1303)")
                guard self.currentPeripheralID?.uuidString == link else { return }
                self.setActiveDeviceId(serialId, renamed: true)
                self.onSerialIdentityAdopted?(serialId)
            } catch { self?.log("The strap's serial was not taken as its name: \(error)") }
        }
    }

    func resetCountersOnConnect(peripheralID: UUID) {
        liveHr = 0; liveRr = 0; offloadHr = 0; offloadRr = 0
        offloadGravity = 0; offloadResp = 0; offloadSkinTemp = 0; offloadSpo2 = 0; offloadChunks = 0
        // What the last link had finished says nothing about this one, and neither does what its strap held.
        offloadFreshness = .unknown
        strapRange = nil
        strapExternalRange = nil
        saidContact = nil
        keptBattery = nil
        adoptSourceIdentity(for: peripheralID)
        seedLastSync(peripheralId: peripheralID.uuidString)
    }

    func emitLinkEpitaphAndResetOnDisconnect(
        linkUpSince: DispatchTime?, endedReason: String,
        inboundFrames: Int, inboundBytes: Int, cmdChannelFrames: Int,
        rssiDbm: Int?, rssiAgeMs: Int?, rssiReads: Int, rssiWorstDbm: Int?, rssiSumDbm: Int
    ) {
        if let since = linkUpSince {
            let upMs = Int(Double(DispatchTime.now().uptimeNanoseconds &- since.uptimeNanoseconds) / 1_000_000)
            log(ConnectionReadout.linkEpitaph(upMillis: upMs, inboundFrames: inboundFrames,
                                              inboundBytes: inboundBytes, cmdChannelFrames: cmdChannelFrames,
                                              realtimeArmed: false, ended: endedReason,
                                              rssiDbm: rssiDbm, rssiAgeMillis: rssiAgeMs,
                                              rssiReads: rssiReads, rssiWorstDbm: rssiWorstDbm,
                                              rssiSumDbm: rssiSumDbm))
            log(ConnectionReadout.linkBankedSummary(
                liveHr: liveHr, liveRr: liveRr, offloadChunks: offloadChunks,
                offloadHr: offloadHr, offloadRr: offloadRr, offloadGravity: offloadGravity,
                offloadResp: offloadResp, offloadSkinTemp: offloadSkinTemp, offloadSpo2: offloadSpo2,
                offloadSteps: nil))
        }
        liveHr = 0; liveRr = 0; offloadHr = 0; offloadRr = 0
        offloadGravity = 0; offloadResp = 0; offloadSkinTemp = 0; offloadSpo2 = 0; offloadChunks = 0
        showSaved()
        cancelFreshRangeWait(retireQuestion: true)
        settleAbortFence()
        finishDurableOffload(terminal: false)
        backfiller?.linkEnded()
        consecutiveAutoContinues = 0
        lastSessionEndTrim = nil
        backfilling = false
        state.backfilling = false
        state.historyPendingSync = false
        state.syncChunksThisSession = 0
        state.decodedChunksThisSession = 0
        state.consoleChunksThisSession = 0
        state.r22FlagsAccepted = 0
        state.deepPacketsThisSession = 0
        lastOffloadFrameAt = nil
        strapRange = nil
        strapExternalRange = nil
        whoop5EmptyOffload.reset()
        state.historySyncExperimental = false
        state.pagesBehindAtConnect = nil
        rawRecording.linkEnded()
        rawCaptureInFlight = false
        backfillIdleTask?.cancel()
        backfillIdleTask = nil
        backfillPeriodicTask?.cancel()
        backfillPeriodicTask = nil
        connectSyncTask?.cancel()
        connectSyncTask = nil
        rawAccelTask?.cancel()
        rawAccelTask = nil
        backfillFrameQueue.removeAll()
    }

    // MARK: - Live Frame & Offload Routing

    func ingestStandardHR(rr: [Int], contact: StandardHRContact, hr: Int) {
        let family = currentModel.deviceFamily, now = Int64(self.state.arrival.timeIntervalSince1970 * 1000)
        saidContact = .init(contact: contact, atMs: now)
        if let unnamedLink, canUsePersistence { adoptSourceIdentity(for: unnamedLink) }
        if takesLive, let collector {
            collector.ingestStandardHR(hr: hr, rr: rr, contact: contact, family: family, atRecvMs: now)
        } else {
            wait(.heartRate(bpm: hr, rr: rr, contact: contact), atMs: now)
        }
    }

    /// Keeps a level of the standard battery service. A 5.0 or MG says one when it changes, and nothing brings a lost one back. The
    /// app also reads it now and then, so the same one is kept again only after ten minutes, as in `LiveState.bankBatterySample`.
    func ingestBattery(_ pct: Int) {
        let now = Int(self.state.arrival.timeIntervalSince1970)
        guard (0...100).contains(pct) else { return }
        if let keptBattery, keptBattery.pct == pct, now - keptBattery.at < 600 { return }
        keptBattery = (pct, now)
        var rows = Streams(battery: [BatterySample(ts: now, soc: Double(pct), mv: nil, source: BatterySample.sourceStd2a19)])
        rows.isOnlyCopy = true
        guard takesLive, let liveWriter else { return wait(.rows(rows, .phoneReceipt), atMs: Int64(now) * 1_000) }
        let id = deviceId
        // What the store refuses goes into the file by itself.
        Task { _ = try? await liveWriter.insert(rows, deviceId: id, clock: .phoneReceipt) }
    }

    /// Gives what the strap says now to the collector. While that takes nothing, it waits in the file.
    private func keepLive(_ frame: [UInt8], _ parsed: ParsedFrame) {
        if takesLive {
            collector?.ingest(frame: frame, parsed: parsed)
        } else if parsed.ok, holdsLiveReading(parsed) {
            wait(.frame(Data(frame)), atMs: Int64(self.state.arrival.timeIntervalSince1970 * 1_000), contact: saidContact)
        }
    }

    func handleWhoop4Frame(_ frame: [UInt8], parsed: ParsedFrame, isOffload: Bool,
                           origin: StrapFrameOrigin = .unknown) {
        if isOffload {
            // An event that comes during a sync is new, or of the history: nothing in it says which. So it goes the live way at
            // once as well as into its block, and is not lost with the block when the link drops. The store has it once.
            if parsed.ok, parsed.typeName == "EVENT" { keepLive(frame, parsed) }
            // Keep non-DATA_05 live channels (EVENT_04, AUX_07, non-metadata CMD_03) strictly out of history chunk/broken latches.
            if origin == .eventChannel || origin == .auxChannel
                || (origin == .commandChannel && !(parsed.ok && parsed.typeName == "METADATA")) {
                gatt.router.dispatchLiveGestureIfFresh(frame: frame, now: gatt.strapClockNow)
                return
            }
            gatt.router.noteOffloadFrameVerdict(verifyFrame(frame, family: .whoop4))
            if (origin == .dataChannel && parsed.ok) || Self.isOfHistory(frame, isIntact: parsed.ok, family: .whoop4) {
                armBackfillTimeout()
            }
            routeBackfillFrame(frame, origin: origin)
            gatt.router.dispatchLiveGestureIfFresh(frame: frame, now: gatt.strapClockNow)
            gatt.router.mirrorStrapConsoleIfPresent(frame: frame)
            return
        }
        if parsed.typeName == "COMMAND_RESPONSE", parsed.ok,
           frame.count > 6, frame[6] == WhoopCommand.abortHistoricalTransmits.rawValue {
            handleAbortHistoricalTransmitsResponse(parsed)
        }
        if parsed.typeName == "COMMAND_RESPONSE",
           DataRange.acceptsReply(frame, cmdOff: 6, opcode: WhoopCommand.getDataRange.rawValue,
                                  verdictOK: parsed.ok) {
            handleDataRangeResponse(frame, parsed: parsed, cmdOff: 6, feedsSync: true)
        }
        if let ref = ClockCorrelation.clockRef(from: parsed, wall: Int(self.state.arrival.timeIntervalSince1970)) { gatt.heardClock(ref, in: parsed) }
        // Also during a sync: what the strap says now is not part of the history that is arriving.
        keepLive(frame, parsed)
    }

    func handleWhoop5Frame(_ frame: [UInt8], isOffload: Bool,
                           origin: StrapFrameOrigin = .unknown) {
        // Its heart rate comes by the standard service. Of its own frames only the events are kept here, also those of a sync.
        if frame.count > 8, frame[8] == 48 {
            let parsed = parseFrame(frame, family: .whoop5)
            if parsed.ok || !isOffload { keepLive(frame, parsed) }
        }
        noteWhoop5R22Telemetry(frame, duringOffload: isOffload)
        watchRawRecording(frame, isOffload: isOffload)
        if isOffload {
            // Keep non-DATA_05 live channels (EVENT_04, AUX_07, non-metadata CMD_03) strictly out of history chunk/broken latches.
            if origin == .eventChannel || origin == .auxChannel {
                gatt.router.dispatchLiveGestureIfFresh(frame: frame, now: gatt.strapClockNow)
                return
            }
            if origin == .commandChannel {
                let parsedMeta = parseFrame(frame, family: .whoop5)
                guard parsedMeta.ok && parsedMeta.typeName == "METADATA" else {
                    gatt.router.dispatchLiveGestureIfFresh(frame: frame, now: gatt.strapClockNow)
                    return
                }
            }
            let verdict = verifyFrame(frame, family: .whoop5,
                                      allowUnfamiliarHistoryWrapperRouting: backfilling && origin == .dataChannel)
            gatt.router.noteOffloadFrameVerdict(verdict)
            if (origin == .dataChannel && verdict.ok) || Self.isOfHistory(frame, isIntact: verdict.ok, family: .whoop5) {
                armBackfillTimeout()
            }
            routeBackfillFrame(frame, origin: origin)
            gatt.router.dispatchLiveGestureIfFresh(frame: frame, now: gatt.strapClockNow)
            gatt.router.mirrorStrapConsoleIfPresent(frame: frame)
            return
        }
        if frame.count > 10, (frame[8] == 0x24 || Int(frame[8]) == PuffinPacketType.puffinCommandResponse) {
            let parsed = parseFrame(frame, family: .whoop5)
            if parsed.typeName == "COMMAND_RESPONSE", parsed.ok,
               frame[10] == WhoopCommand.abortHistoricalTransmits.rawValue {
                handleAbortHistoricalTransmitsResponse(parsed)
            }
            if parsed.typeName == "COMMAND_RESPONSE",
               DataRange.acceptsReply(frame, cmdOff: 10, opcode: WhoopCommand.getDataRange.rawValue,
                                      verdictOK: parsed.ok) {
                handleDataRangeResponse(frame, parsed: parsed, cmdOff: 10, feedsSync: true)
            }
        }
        if frame.count > 10, frame[10] == WhoopCommand.getClock.rawValue,
           let ref = ClockCorrelation.clockRef(from: frame, family: .whoop5, wall: Int(self.state.arrival.timeIntervalSince1970)) {
            gatt.heardClock(ref, in: parseFrame(frame, family: .whoop5))
        }
    }

    private func noteWhoop5R22Telemetry(_ frame: [UInt8], duringOffload: Bool) {
        guard currentModel.deviceFamily == .whoop5, frame.count > 10 else { return }
        if frame[8] == 0x24, frame[10] == WhoopCommand.setConfig.rawValue, gatt.r22DisableRun == nil {
            state.r22FlagsAccepted += 1
            let total = Whoop5Config.enableR22Sequence.count
            if state.r22FlagsAccepted == total {
                log("Deep-data: strap ACCEPTED all \(total)/\(total) R22 flags ✓ — keep it on; watching for deep packets.")
            }
        }
        if frame[8] == 0x2F {
            if duringOffload {
                lastOffloadFrameAt = state.linkTime
                return
            }
            if let last = lastOffloadFrameAt,
               state.linkTime.timeIntervalSince(last) < BleGattTransport.deepPacketLiveCooldownSeconds {
                return
            }
            state.deepPacketsThisSession += 1
            if state.deepPacketsThisSession == 1 {
                log("Deep-data: type-0x2F received outside our offload — this is historical-offload data (another BLE client pulling the strap's history, or a trailing flush), not a live R22 stream (#494).")
            } else if state.deepPacketsThisSession.isMultiple(of: 50) {
                log("Deep-data: \(state.deepPacketsThisSession) type-0x2F historical-offload frames seen outside our session.")
            }
        }
    }

    // MARK: - Historical Offload & Sync Scheduling

    func ackHistoricalChunk(trim: UInt32, endData: [UInt8]) {
        guard !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode else {
            log("History ack skipped — Sample mode active")
            return
        }
        guard GooseBleSafetyGates.current.historyAckEnabled else {
            log("History ack skipped — history acknowledgement is off")
            return
        }
        guard canUsePersistence,
              let attempt = durableOffload,
              !attempt.inSample,
              attempt.ackEnabled,
              attempt.rawRetentionEnabled,
              attempt.consentRevision == GooseBleSafetyGates.historyAckRevision,
              attempt.session == lastOffloadSession,
              attempt.linkGeneration == currentConnectGeneration,
              attempt.deviceId == deviceId,
              attempt.key.deviceId == deviceId,
              GooseWriterAdmission.shared.isCurrent(attempt.generation),
              backfiller?.rawCaptureEnabled == true,
              backfiller?.lastAckChunkRawDurable == true,
              endData.count == 8,
              gatt.cmdCharacteristic?.properties.contains(.write) == true else { return }
        let scope = backfiller?.pendingHostAckSubmissionScope
        let sent = transmit(.historicalDataResult, [0x01] + endData, .withResponse)
        if sent, let scope,
           scope.source == attempt.deviceId,
           scope.generation == attempt.linkGeneration,
           scope.attempt == attempt.session,
           scope.end == endData {
            backfiller?.confirmHostAckSubmitted(
                source: scope.source,
                generation: scope.generation,
                attempt: scope.attempt,
                sequence: scope.sequence,
                revision: scope.revision,
                digest: scope.digest,
                end: endData,
                rawDurable: backfiller?.lastAckChunkRawDurable == true
            )
        }
    }

    func scheduleConnectSync() {
        rawRecording.linked(to: currentPeripheralID?.uuidString)
        connectSyncTask?.cancel()
        connectSyncTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(1.5))
            // Bound the wait for GET_CLOCK so an unanswered clock never spins silently forever.
            let deadline = ContinuousClock.now + .seconds(Self.clockSettleMaxWaitSeconds)
            while let self, !Task.isCancelled, !self.gatt.clock.isSettled, !self.gatt.clock.gaveUp,
                  ContinuousClock.now < deadline {
                try? await Task.sleep(for: .seconds(0.5))
            }
            guard let self, !Task.isCancelled else { return }
            self.requestConnectSync()
        }
    }

    func setLowBatteryOffloadThrottle(_ thresholdPct: Int) {
        lowBatteryOffloadPct = thresholdPct
    }

    func setLowRefreshMode(_ enabled: Bool) {
        lowRefreshMode = enabled
    }

    private func nextBackfillInterval() -> Int {
        let base = Self.baseBackfillInterval(lowRefresh: lowRefreshMode)
        if currentModel.deviceFamily == .whoop5 {
            let stretched = Self.whoop5EmptyHistoryBackfillInterval(
                baseSeconds: base,
                lowSeconds: max(base, Self.lowBatteryBackfillIntervalSeconds),
                historyEmpty: whoop5EmptyOffload.historyEmpty
            )
            if stretched != base { return stretched }
        }
        guard lowBatteryOffloadPct > 0 else { return base }
        let pct = state.batteryPct.map { Int($0.rounded()) } ?? 100
        let charging = state.charging == true
        return Self.offloadInterval(
            baseSeconds: base,
            lowSeconds: max(base, Self.lowBatteryBackfillIntervalSeconds),
            batteryPct: pct, charging: charging, thresholdPct: lowBatteryOffloadPct
        )
    }

    func startBackfillTimer() {
        backfillPeriodicTask?.cancel()
        let interval = nextBackfillInterval()
        backfillPeriodicTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(interval))
            guard let self, !Task.isCancelled else { return }
            self.triggerPeriodicBackfill()
        }
    }

    func requestSync(_ trigger: BackfillTrigger) {
        guard Self.shouldRunPeriodicBackfill(
            connected: state.connected, bonded: state.bonded, backfilling: backfilling) else { return }
        let clockUnsettledAfterExhaustedReads = !gatt.clock.isSettled && gatt.clock.gaveUp
        guard gatt.clock.isSettled || clockUnsettledAfterExhaustedReads else {
            // The sync at connect waits for the clock, and takes a tapped one along.
            if trigger == .manual { pendingManualSyncRequestedAt = self.state.arrival }
            if trigger != .strap { gatt.clock.askIfUnread() }
            log("Backfill: \(trigger) waits until the strap has said what its clock reads")
            return
        }
        let now = self.state.arrival.timeIntervalSince1970
        let last = runtimeDefaults.object(forKey: Self.backfillLastAtKey) as? Double
        let clockUntrusted = BackfillContinuation.isFutureDatedNewest(strapNewestTs, wallNowUnix: Int(now))
        guard BackfillPolicy.shouldRun(trigger: trigger, now: now, lastBackfillAt: last,
                                       emptyStreak: max(emptySyncTracker.consecutiveEmptySyncs, consecutiveEmptyOffloads),
                                       clockUntrusted: clockUntrusted) else {
            log("Backfill: \(trigger) skipped (rate-limited; last \(last.map { Int(now - $0) } ?? -1)s ago)")
            return
        }
        if trigger != .autoContinue {
            consecutiveAutoContinues = 0
        }
        if beginBackfill(forceReceiveOnly: clockUnsettledAfterExhaustedReads) {
            runtimeDefaults.set(now, forKey: Self.backfillLastAtKey)
        }
    }

    private func triggerPeriodicBackfill() {
        settleWaiting()
        requestSync(.periodic)
        startBackfillTimer()
    }

    func syncNow() {
        guard state.connected, state.bonded else {
            log("Sync now: no strap connected — ignored.")
            return
        }
        if backfilling {
            log("Sync now: a sync is already in progress.")
            return
        }
        log("Sync now: manual sync requested by user.")
        requestSync(.manual)
    }

    private var pendingManualSyncRequestedAt: Date? {
        get { (runtimeDefaults.object(forKey: Self.pendingManualSyncKey) as? Double).map(Date.init(timeIntervalSince1970:)) }
        set {
            if let newValue { runtimeDefaults.set(newValue.timeIntervalSince1970, forKey: Self.pendingManualSyncKey) }
            else { runtimeDefaults.removeObject(forKey: Self.pendingManualSyncKey) }
        }
    }

    func armPendingManualSync() {
        pendingManualSyncRequestedAt = self.state.arrival
        log("Sync now: requested before the strap link was ready — will run once the connect handshake settles.")
    }

    private func requestConnectSync() {
        let trigger = Self.connectSyncTrigger(pendingManualRequestedAt: pendingManualSyncRequestedAt, now: self.state.arrival)
        pendingManualSyncRequestedAt = nil
        if trigger == .manual { log("Sync now: running the sync requested before the link was ready.") }
        requestSync(trigger)
    }

    @discardableResult
    private func beginBackfill(forceReceiveOnly: Bool = false) -> Bool {
        guard !ecgBlocksTransfer() else { return false }
        let inSample = sampleIntakePaused || GooseBleSafetyGates.isSampleMode
        guard !inSample, GooseWriterAdmission.shared.acceptsLiveWork,
              offloadStarting == nil, durableOffload == nil, !backfilling, !backfillDraining else { return false }
        guard gatt.connectHandshakeDone else {
            log("Backfill: deferred — connect handshake not done yet")
            return false
        }
        if let unnamedLink { adoptSourceIdentity(for: unnamedLink) }
        guard canUsePersistence, unnamedLink == nil, let writerGeneration else {
            log("Backfill: store not ready — re-attempting bootstrap, will retry next tick")
            Task { @MainActor [weak self] in await self?.bootstrapStore() }
            return false
        }
        let session = UUID(), link = currentConnectGeneration
        let owner = deviceId
        let epoch = gatt.clockEpoch
        // Bind consent revision, live mode, and raw retention into ONE immutable attempt snapshot
        // synchronously at start. Never re-sample consent separately after async setup work.
        let consentRevision = GooseBleSafetyGates.historyAckRevision
        let gates = GooseBleSafetyGates.current
        let ack = forceReceiveOnly ? false : gates.historyAckEnabled
        if forceReceiveOnly {
            log("Backfill: strap clock did not answer after exhausted reads while previously >1d off — running receive-only (no trim ACK) so history is captured safely without unprovable trim.")
        }
        let rawRetention = Self.shouldRetainRawHistoryBlocks(
            gates: gates,
            rawCapturePreference: runtimeDefaults.bool(forKey: "enableRawCapture")
        )
        offloadStarting = session
        offloadStartingRevision = consentRevision
        let ledger = offloadLedger
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.offloadStarting == session {
                    self.offloadStarting = nil
                    self.offloadStartingRevision = nil
                }
            }
            await self.clockKeeping?.value   // The core reads and writes the same answers with each block.
            if self.abortFenceActive {
                await self.awaitAbortSettlement(linkGeneration: link)
            }
            do {
                try await GooseWriterAdmission.shared.withWriter(.strap, expected: writerGeneration) { generation in
                    guard self.offloadStarting == session,
                          self.offloadStartingRevision == consentRevision,
                          !self.sampleIntakePaused,
                          !GooseBleSafetyGates.isSampleMode,
                          GooseBleSafetyGates.historyAckRevision == consentRevision,
                          self.currentConnectGeneration == link,
                          self.deviceId == owner,
                          self.gatt.connectHandshakeDone,
                          GooseWriterAdmission.shared.isCurrent(generation) else {
                        return
                    }
                    // The ledger holds no reading. When it cannot take its note, the history comes in all the same.
                    var key: GooseOffloadLedger.Key
                    do {
                        key = try await ledger.key(deviceId: owner, clockEpoch: epoch)
                        try await ledger.begin(key, session: session, ackEnabled: ack)
                    } catch {
                        key = .init(deviceId: owner, clockEpoch: epoch, storeRevision: .max)
                        self.log("History offload: its state could not be noted (\(error)); the history is fetched all the same")
                    }
                    guard self.offloadStarting == session,
                          self.offloadStartingRevision == consentRevision,
                          !self.sampleIntakePaused,
                          !GooseBleSafetyGates.isSampleMode,
                          GooseBleSafetyGates.historyAckRevision == consentRevision,
                          self.currentConnectGeneration == link,
                          self.deviceId == owner,
                          self.gatt.connectHandshakeDone,
                          GooseWriterAdmission.shared.isCurrent(generation),
                          let currentBackfiller = self.backfiller else {
                        try? await ledger.finish(key, session: session, terminal: false)
                        return
                    }
                    let snapshot = OffloadAttemptSnapshot(
                        key: key,
                        session: session,
                        generation: generation,
                        linkGeneration: link,
                        deviceId: owner,
                        consentRevision: consentRevision,
                        ackEnabled: ack,
                        rawRetentionEnabled: rawRetention,
                        inSample: inSample
                    )
                    let activeBackfiller: Backfiller
                    if snapshot.rawRetentionEnabled != self.backfillerRawCapture, let store = self.persistenceStore {
                        let rebuilt = self.makeBackfiller(store: store, generation: generation,
                                                          enableRawCapture: snapshot.rawRetentionEnabled)
                        self.backfillerRawCapture = snapshot.rawRetentionEnabled
                        self.backfiller = rebuilt
                        activeBackfiller = rebuilt
                    } else {
                        activeBackfiller = currentBackfiller
                    }
                    guard !snapshot.ackEnabled || activeBackfiller.rawCaptureEnabled else {
                        try? await ledger.finish(key, session: session, terminal: false)
                        return
                    }
                    let needsFreshRange = await activeBackfiller.hasCoveredCandidateHold()
                    var obtainedFreshRange: ExternalTrimRange? = nil
                    if needsFreshRange {
                        // Blocker 10: wait for owned correlated fresh 65/67-byte rev-1 GET_DATA_RANGE(34)
                        // SUCCESS(1) reply BEFORE transmitting SEND_HISTORICAL_DATA(22) and admitting frames.
                        obtainedFreshRange = await self.requestAndAwaitFreshExternalRange(
                            session: session,
                            linkGeneration: link
                        )
                        guard obtainedFreshRange != nil else {
                            self.log("Backfill: fresh correlated GET_DATA_RANGE did not settle while covered-candidate hold is active — failing closed without transmitting SEND_HISTORICAL_DATA.")
                            try? await ledger.finish(key, session: session, terminal: false)
                            return
                        }
                    }
                    guard self.offloadStarting == session,
                          self.offloadStartingRevision == consentRevision,
                          !self.sampleIntakePaused,
                          !GooseBleSafetyGates.isSampleMode,
                          GooseBleSafetyGates.historyAckRevision == consentRevision,
                          self.currentConnectGeneration == link,
                          self.deviceId == owner,
                          self.gatt.connectHandshakeDone,
                          GooseWriterAdmission.shared.isCurrent(generation) else {
                        try? await ledger.finish(key, session: session, terminal: false)
                        return
                    }
                    self.durableOffload = snapshot
                    self.lastOffloadSession = session
                    self.gatt.offloadAckCoverage = GooseHistoryAckCoverage()
                    self.offloadFreshness = snapshot.ackEnabled ? .draining : .peekOnly
                    self.startBackfillOnWire(activeBackfiller, freshRangeForAttempt: obtainedFreshRange)
                }
            } catch { self.log("History offload deferred: \(error)") }
        }
        return true
    }

    private func startBackfillOnWire(_ backfiller: Backfiller, freshRangeForAttempt: ExternalTrimRange? = nil) {
        let family = currentModel.deviceFamily
        leftOutBefore = gatt.framesLeftOut
        guard let session = durableOffload?.session else { return }
        backfiller.begin(family: family, continuedAfterRows: consecutiveAutoContinues > 0,
                         linkGeneration: currentConnectGeneration, attempt: session)
        takeRange()
        if let freshRangeForAttempt {
            backfiller.recordFreshExternalRange(freshRangeForAttempt)
        } else {
            backfiller.externalRange = strapExternalRange
            if strapRange == nil {
                gatt.beginGetDataRangeQuestion()
                transmit(.getDataRange, [0x00], .withoutResponse)
            }
        }
        rawRecording.syncBegan()
        backfilling = true
        state.backfilling = true
        state.syncChunksThisSession = 0
        state.decodedChunksThisSession = 0
        state.consoleChunksThisSession = 0
        state.r22FlagsAccepted = 0
        state.deepPacketsThisSession = 0
        // Keep acceptance false until CoreBluetooth synchronously accepts the write; set true right on
        // confirmed submission so fast HISTORY_START/type-47 notifications ahead of didWriteValueFor are
        // never dropped. If dispatch is refused synchronously (disconnected / missing write char / policy),
        // tear down immediately so zero stale frames can enter an unsubmitted attempt.
        historyRequestIsAccepted = false
        syncHasBegun = false
        state.historyNote = nil
        guard transmit(.sendHistoricalData, [0x00], .withResponse) else {
            handleHistoryRequestWriteFailed()
            return
        }
        historyRequestIsAccepted = true
        armBackfillTimeout()
        log("Backfill: session started — historical offload requested")
    }

    /// CoreBluetooth rejected the `.withResponse` write for `SEND_HISTORICAL_DATA(22)`.
    func handleHistoryRequestWriteFailed() {
        historyRequestIsAccepted = false
        if backfilling {
            exitBackfilling(reason: "history request write failed")
        }
    }

    /// Bytes came just here that became no frame. The core holds their block, unless it has every frame that its END says.
    func historyBytesLost() {
        guard backfilling else { return }
        routeBackfillFrame([], origin: .unknown)
    }

    private func routeBackfillFrame(_ frame: [UInt8], origin: StrapFrameOrigin = .unknown) {
        if abortFenceActive {
            // Blocker 10: drop trailing offload frames & repeated ENDs from an aborted transfer while
            // ABORT_HISTORICAL_TRANSMITS(20) is settling so they never latch `frameMissed()` onto Attempt 2.
            return
        }
        guard !sampleIntakePaused, !GooseBleSafetyGates.isSampleMode, durableOffload != nil, canUsePersistence else {
            // This frame is let go. A later block of the same sync must not tell the strap that it arrived.
            exitBackfilling(reason: "nothing can be stored")
            return
        }
        if !historyRequestIsAccepted {
            // This belongs to an older request. The strap keeps what was not acknowledged and sends it again for this one, so
            // nothing of it joins this sync: it would count towards a block that lacks a frame. The END of its block can still
            // come, and stands for this frame too, so the next END is held.
            let family = currentModel.deviceFamily, parsed = parseFrame(frame, family: family)
            let isStored = parsed.ok && parsed.typeName == "EVENT"   // It went the live way.
            if HistoryStep(parsed, family: family) != .complete, !isStored { backfiller?.frameMissed() }
            return
        }
        backfillFrameQueue.append(QueuedBackfillFrame(frame: frame, origin: origin))
        guard !backfillDraining else { return }
        backfillDraining = true
        Task { @MainActor [weak self] in await self?.drainBackfillFrames() }
    }

    private func drainBackfillFrames() async {
        guard let session = durableOffload?.session else {
            backfillDraining = false
            return
        }
        defer {
            backfillDraining = false
            if !backfillFrameQueue.isEmpty, backfilling, canUsePersistence {
                backfillDraining = true
                Task { @MainActor [weak self] in await self?.drainBackfillFrames() }
            }
        }
        while !backfillFrameQueue.isEmpty, durableOffload?.session == session {
            let count = min(Self.backfillDrainBatchSize, backfillFrameQueue.count)
            let batch = Array(backfillFrameQueue.prefix(count))
            backfillFrameQueue.removeFirst(count)
            for item in batch {
                let frame = item.frame
                let origin = item.origin
                guard durableOffload?.session == session else { return }
                guard canUsePersistence else { return exitBackfilling(reason: "nothing can be stored") }
                let family = currentModel.deviceFamily
                let parsed = parseFrame(frame, family: family,
                                        allowUnfamiliarHistoryWrapperRouting: backfilling && origin == .dataChannel)
                let terminal = gatt.offloadAckCoverage.observe(frame, parsed: parsed, family: family) == .complete
                if !syncHasBegun {
                    switch HistoryStep(parsed, family: family) {
                    case .complete:
                        endUnlessItBegins(session, with: frame)
                        continue
                    case .end: backfiller?.frameMissed()   // Nothing of its block came here.
                    case .start: syncHasBegun = true
                    case .record:
                        syncHasBegun = !frame.isEmpty
                            && ((origin == .dataChannel && parsed.ok) || Self.isOfHistory(frame, isIntact: parsed.ok, family: family))
                    }
                }
                let blockAnswer = await backfiller?.take(frame, origin: origin)
                guard durableOffload?.session == session else { return }
                guard canUsePersistence else { return exitBackfilling(reason: "nothing can be stored") }
                if blockAnswer?.heldBecause != nil {
                    refreshPersistedSyncHold()
                }
                if blockAnswer?.heldBecause != nil, backfiller?.isBackfilling == false {
                    abortBackfill(reason: "held-block-stop")
                    return
                }
                if terminal {
                    exitBackfilling(reason: "HISTORY_COMPLETE")
                    return
                }
            }
            await Task.yield()
        }
    }

    /// The strap says that it has no more, before it sent anything. That is so when it has nothing, or it is the end of an older
    /// request that came late. Nothing in it tells the two apart, but in the second case this sync begins right after.
    /// `complete` goes to the core only then, which stores what came without an END and says whether all of it is here.
    private func endUnlessItBegins(_ session: UUID, with complete: [UInt8]) {
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.emptyEndGrace)
            guard let self, self.durableOffload?.session == session, !self.syncHasBegun else { return }
            await self.backfiller?.ingest(complete)
            guard self.durableOffload?.session == session, !self.syncHasBegun else { return }
            self.exitBackfilling(reason: "HISTORY_COMPLETE")
        }
    }

    /// What the sync came to is worked out here. The ledger only takes a note of it, so a phone without room for the note still
    /// knows how fresh its history is.
    @discardableResult
    private func finishDurableOffload(terminal: Bool, expectedSession: UUID? = nil,
                                      ledger: GooseOffloadLedger? = nil) -> Task<Void, Never>? {
        let ledger = ledger ?? offloadLedger
        offloadStarting = nil
        offloadStartingRevision = nil
        guard let offload = durableOffload else { return nil }
        if let expectedSession, offload.session != expectedSession { return nil }
        durableOffload = nil
        gatt.pendingAckWaiters.removeValue(forKey: offload.session)?.resume()
        let coverage = gatt.offloadAckCoverage
        var ended = GooseOffloadLedger.Entry(key: offload.key)
        ended.ackEnabled = offload.ackEnabled
        ended.end(terminal: terminal, coverage: coverage)
        offloadFreshness = ended.freshness
        if ended.freshness == .drained { gatt.clock.historyIsComplete() }
        return Task { @MainActor [weak self] in
            do {
                try await ledger.finish(offload.key, session: offload.session, terminal: terminal, coverage: coverage)
            } catch { self?.log("History offload: how it ended could not be noted: \(error)") }
        }
    }

    /// Whether a frame says that history is coming. Records, high-rate records and the marks between blocks do. An event, a line of
    /// the strap's own text and a type that nobody knows can come at any time, also long after the strap has ended the sync. What a
    /// damaged frame says about its type does not count. Android has the same four in `historyTailTypes`.
    nonisolated static func isOfHistory(_ frame: [UInt8], isIntact: Bool, family: DeviceFamily) -> Bool {
        let place = family == .whoop5 ? 8 : 4
        return !isIntact || (frame.count > place && [47, 49, 52, 56].contains(frame[place]))
    }

    private func armBackfillTimeout() {
        backfillIdleTask?.cancel()
        backfillIdleTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(Self.backfillIdleTimeoutSeconds))
            guard let self, !Task.isCancelled else { return }
            // First: it finds what came without its END, and that is part of the answer to `holdsBack`.
            self.backfiller?.timeoutFired()
            self.exitBackfilling(reason: "timeout")
        }
    }

    func abortBackfill() {
        abortBackfill(reason: "aborted by user")
    }

    private func beginAbortFence(linkGeneration: Int) {
        settleAbortFence()
        abortFenceActive = true
        abortFenceLinkGeneration = linkGeneration
        let timeout = abortSettleTimeoutForTest
        abortFenceTimeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: timeout)
            guard let self, !Task.isCancelled, self.abortFenceActive, self.abortFenceLinkGeneration == linkGeneration else { return }
            self.gatt.beginAbortHistoricalTransmitsQuestion()
            self.log("Abort sync: ABORT_HISTORICAL_TRANSMITS (20) settle timeout fired — releasing abort fence")
            self.settleAbortFence()
        }
    }

    private func settleAbortFence() {
        abortFenceTimeoutTask?.cancel()
        abortFenceTimeoutTask = nil
        abortFenceActive = false
        abortFenceLinkGeneration = nil
        let waiters = abortFenceWaiters
        abortFenceWaiters.removeAll()
        for waiter in waiters {
            waiter.resume()
        }
    }

    private func awaitAbortSettlement(linkGeneration: Int) async {
        guard abortFenceActive, abortFenceLinkGeneration == linkGeneration else { return }
        await withCheckedContinuation { continuation in
            if abortFenceActive, abortFenceLinkGeneration == linkGeneration {
                abortFenceWaiters.append(continuation)
            } else {
                continuation.resume()
            }
        }
    }

    func handleAbortHistoricalTransmitsResponse(_ parsed: ParsedFrame) {
        guard gatt.acceptAbortHistoricalTransmitsReply(parsed) else { return }
        log("Abort sync: ABORT_HISTORICAL_TRANSMITS (20) settled by COMMAND_RESPONSE")
        settleAbortFence()
    }

    private func cancelFreshRangeWait(retireQuestion: Bool) {
        guard let pending = pendingFreshRangeWait else {
            if retireQuestion { gatt.beginGetDataRangeQuestion() }
            return
        }
        pendingFreshRangeWait = nil
        pending.timeoutTask?.cancel()
        if retireQuestion { gatt.beginGetDataRangeQuestion() }
        pending.continuation?.resume(returning: nil)
    }

    private func resolveFreshRangeWait(_ range: ExternalTrimRange) {
        guard var pending = pendingFreshRangeWait,
              !pending.settled,
              pending.linkGeneration == currentConnectGeneration else { return }
        pending.settled = true
        pending.result = range
        pending.timeoutTask?.cancel()
        pending.timeoutTask = nil
        let continuation = pending.continuation
        pending.continuation = nil
        if let continuation {
            pendingFreshRangeWait = nil
            continuation.resume(returning: range)
        } else {
            pendingFreshRangeWait = pending
        }
    }

    private func requestAndAwaitFreshExternalRange(session: UUID, linkGeneration: Int) async -> ExternalTrimRange? {
        cancelFreshRangeWait(retireQuestion: true)
        strapExternalRange = nil
        backfiller?.recordFreshExternalRange(nil)
        pendingFreshRangeWait = PendingFreshRangeWait(session: session, linkGeneration: linkGeneration)
        gatt.beginGetDataRangeQuestion()
        guard transmit(.getDataRange, [0x00], .withoutResponse) else {
            cancelFreshRangeWait(retireQuestion: true)
            return nil
        }
        if let pending = pendingFreshRangeWait, pending.session == session, pending.settled {
            pendingFreshRangeWait = nil
            return pending.result
        }
        let timeout = freshRangeWaitTimeoutForTest
        let timeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: timeout)
            guard let self, !Task.isCancelled, self.pendingFreshRangeWait?.session == session else { return }
            self.cancelFreshRangeWait(retireQuestion: true)
        }
        pendingFreshRangeWait?.timeoutTask = timeoutTask
        return await withCheckedContinuation { continuation in
            guard var pending = pendingFreshRangeWait, pending.session == session else {
                continuation.resume(returning: nil)
                return
            }
            if pending.settled {
                let result = pending.result
                pendingFreshRangeWait = nil
                pending.timeoutTask?.cancel()
                continuation.resume(returning: result)
            } else {
                pending.continuation = continuation
                pendingFreshRangeWait = pending
            }
        }
    }

    private func abortBackfill(reason: String) {
        guard backfilling else {
            log("Abort sync ignored — no offload in flight")
            return
        }
        if state.connected {
            gatt.beginAbortHistoricalTransmitsQuestion()
            if transmit(.abortHistoricalTransmits, [0x00], .withResponse) {
                beginAbortFence(linkGeneration: currentConnectGeneration)
                log("Abort sync: ABORT_HISTORICAL_TRANSMITS (20) sent (\(reason)); fencing old transfer until abort settles")
            } else {
                log("Abort sync: ABORT_HISTORICAL_TRANSMITS (20) transmit declined (\(reason)); unacked records stay on the strap")
            }
        } else {
            log("Abort sync: not connected — tearing down the local session only (\(reason))")
        }
        exitBackfilling(reason: reason)
    }

    private func exitBackfilling(reason: String) {
        guard backfilling else { return }
        let isWhole = backfiller?.holdsBack == false
        let terminal = reason == "HISTORY_COMPLETE" && isWhole
        showSaved()
        let sessionToSettle = durableOffload?.session
        let shouldWaitForAcks = reason == "HISTORY_COMPLETE" && gatt.offloadAckCoverage.hasPendingAcknowledgements
            && state.connected && sessionToSettle != nil
        if !shouldWaitForAcks {
            finishDurableOffload(terminal: terminal)
        }
        backfiller?.noteLeftOut(gatt.framesLeftOut.growth(since: leftOutBefore))
        backfiller?.linkEnded()
        backfilling = false
        state.backfilling = false
        lastOffloadFrameAt = state.linkTime
        backfillIdleTask?.cancel()
        backfillIdleTask = nil
        backfillFrameQueue.removeAll()
        log("Backfill: session ended — reason=\(reason)"
            + Self.sessionEndedOutcome(reason: reason, bankedRows: (backfiller?.sessionRowsPersisted ?? 0) > 0))
        backfiller?.linesAtEnd().forEach { log($0) }
        let currentTrim = backfiller?.lastAckedTrim
        let trimAdvanced = currentTrim != nil && currentTrim != lastSessionEndTrim
        lastSessionEndTrim = currentTrim
        let wallNowForBanner = Int(self.state.arrival.timeIntervalSince1970)
        let futureClockBanner = Self.futureDatedStrapBanner(
            strapNewestTs: strapNewestTs, wallNowUnix: wallNowForBanner)
        if futureClockBanner != nil {
            let aheadH = ((strapNewestTs ?? 0) - wallNowForBanner) / 3600
            log("Backfill: the strap's newest banked record is \(aheadH)h AHEAD of the wall clock (#324/#928) - clock set in the future; showing the future-clock banner and importing nothing from this range.")
        }
        let persistedSensorRows = (backfiller?.sessionRowsPersisted ?? 0) > 0
        // A record that could not be used is a record all the same: the strap does keep history.
        let kept = backfiller?.syncAnswer.leftOut ?? LeftOut()
        if persistedSensorRows || kept.total > 0 { consecutiveEmptyOffloads = 0 }
        else if consecutiveAutoContinues == 0, isWhole { consecutiveEmptyOffloads += 1 }
        let family = currentModel.deviceFamily
        var broughtNothing = false

        if reason == "HISTORY_COMPLETE" {
            let archived = kept.count(.unknownType) + kept.count(.failedCheck)
            let banking = Self.classifyCompletedOffload(
                decodedChunks: state.decodedChunksThisSession,
                archivedFrames: kept.total,
                consoleChunks: state.consoleChunksThisSession,
                rowsPersisted: backfiller?.sessionRowsPersisted ?? 0)
            let bankedSensorRecords = banking.bankedSensorRecords
            let productiveBurstTail = consecutiveAutoContinues > 0
            // A sync that held something back does not say that the strap has nothing.
            let bankedNothing = banking.bankedNothing && !productiveBurstTail && isWhole
            let sustainedEmpty = productiveBurstTail || !isWhole ? false : emptySyncTracker.recordCompletedSync(
                bankedSensorRecords: bankedSensorRecords, consoleOnly: banking.bankedNothing)
            broughtNothing = sustainedEmpty
            let du = runtimeDefaults
            let committedAt = state.sessionClock.commitInstant().timeIntervalSince1970
            let whoOk = LastSyncAttribution.writeHealthPrefKey(peripheralId: currentPeripheralID?.uuidString,
                                                               kind: "lastWriteOkAt")
            let whoStalled = LastSyncAttribution.writeHealthPrefKey(peripheralId: currentPeripheralID?.uuidString,
                                                                    kind: "lastWriteStalledAt")
            if (backfiller?.sessionRowsPersisted ?? 0) > 0 {
                du.set(committedAt, forKey: "sync.lastWriteOkAt")
                if let k = whoOk { du.set(committedAt, forKey: k) }
            }
            if backfiller?.persistStalled == true {
                du.set(committedAt, forKey: "sync.lastWriteStalledAt")
                if let k = whoStalled { du.set(committedAt, forKey: k) }
            }
            if archived > 0 {
                state.lastSyncError = "Synced, but \(archived) record(s) couldn't be decoded (unrecognised strap firmware layout). The raw bytes were saved on this phone - please share a strap log so the layout can be mapped."
            } else if bankedNothing {
                let detail = state.consoleChunksThisSession >= 3
                    ? "console-only across \(state.consoleChunksThisSession) chunks"
                    : "metadata-only, 0 sensor rows persisted"
                log("Backfill: completed but the strap banked no sensor history (\(detail)); consecutive empty syncs = \(emptySyncTracker.consecutiveEmptySyncs).")
                let wallNowUnix = Int(self.state.arrival.timeIntervalSince1970)
                let nothing = Backfiller.aboutNothing(newestUnix: family == .whoop4 ? strapNewestTs : nil,
                                                      noFlashCursor: backfiller?.sawNoFlashCursor == true, now: wallNowUnix)
                if let line = nothing.line { log(line) }
                state.lastSyncError = sustainedEmpty ? nothing.text : nil
            } else if let futureBanner = futureClockBanner {
                state.lastSyncError = futureBanner
            } else {
                state.lastSyncError = nil
            }
            if family == .whoop5, bankedSensorRecords {
                whoop5EmptyOffload.reset()
                state.historySyncExperimental = false
            }
        } else if reason == "timeout" {
            let bankedThisOffload = Self.offloadBankedAnything(
                chunks: state.syncChunksThisSession,
                rows: backfiller?.sessionRowsPersisted ?? 0,
                deepPackets: state.deepPacketsThisSession)
            if family == .whoop5 {
                // One that held something back does not say that the strap has nothing.
                let crossed = (isWhole || bankedThisOffload) && whoop5EmptyOffload.recordOffload(bankedRecords: bankedThisOffload)
                if whoop5EmptyOffload.historyEmpty {
                    state.historySyncExperimental = true
                    state.lastSyncError = nil
                    if crossed {
                        log("Backfill: WHOOP 5/MG offload empty \(whoop5EmptyOffload.consecutiveEmpty)× — history sync is experimental on 5.0; surfacing 'connected, history experimental' (not a sync error) and backing off the bounce loop.")
                    }
                } else {
                    state.historySyncExperimental = false
                    state.lastSyncError = nil
                }
            } else {
                state.lastSyncError = Self.timeoutSyncError(futureClockBanner: futureClockBanner,
                                                            bankedThisOffload: bankedThisOffload)
            }
        }
        noteSync(isWhole: isWhole || !["HISTORY_COMPLETE", "timeout", "held-block-stop"].contains(reason), broughtNothing: broughtNothing)
        refreshPersistedSyncHold()
        rawRecording.syncEnded(complete: terminal)
        checkStrapLiveness()
        let historyComplete = reason == "HISTORY_COMPLETE"
        let mayContinue = reason == "timeout" || historyComplete || reason == "held-block-stop"
        if shouldWaitForAcks, let sessionToSettle {
            let timeout = gatt.ackSettleTimeout
            Task { @MainActor [weak self] in
                guard let self else { return }
                await self.gatt.waitForPendingAckReceipts(session: sessionToSettle, timeout: timeout)
                self.finishDurableOffload(terminal: terminal, expectedSession: sessionToSettle)
                if mayContinue {
                    self.maybeAutoContinueBackfill(trimAdvanced: trimAdvanced,
                                                   persistedSensorRows: persistedSensorRows,
                                                   historyComplete: historyComplete)
                }
            }
        } else if mayContinue {
            maybeAutoContinueBackfill(trimAdvanced: trimAdvanced,
                                      persistedSensorRows: persistedSensorRows,
                                      historyComplete: historyComplete)
        }
    }

    /// What the sync that just ended came to, for the page. What cannot be stored comes first: it holds back everything after it.
    private func noteSync(isWhole: Bool, broughtNothing: Bool) {
        guard let answer = backfiller?.syncAnswer else { return }
        state.historyNote = answer.note
        state.syncNote = answer.stalled ? .notStored
            : !isWhole ? .notWhole
            : broughtNothing ? .nothingSeveralTimes
            : answer.leftOut.total > 0 ? .leftOut(answer.leftOut.total) : nil
    }

    private func checkStrapLiveness() {
        let strapNewest = strapNewestTs
        let source = deviceId, link = currentConnectGeneration
        Task { @MainActor [weak self] in
            guard let self else { return }
            let frontier = try? await self.persistenceStore?.latestHRSampleTs(deviceId: source)
            guard self.canUsePersistence, self.state.connected, self.deviceId == source,
                  self.currentConnectGeneration == link else { return }
            let front: Int? = frontier ?? nil
            let now = self.state.linkTime.timeIntervalSinceReferenceDate
            let stuck = self.stuckDetector.observe(strapNewestTs: strapNewest, ourFrontierTs: front, now: now)
            self.state.strapNeedsReboot = stuck
            if stuck {
                // Nothing on the strap is changed for this. Its clock is read again, and the one rule decides.
                self.log("Watchdog: the strap has newer records and stored heart rate stands still; reading its clock again")
                self.gatt.clock.ask()
            }
        }
    }

    private func maybeAutoContinueBackfill(trimAdvanced: Bool, persistedSensorRows: Bool,
                                           historyComplete: Bool = false) {
        guard state.connected, state.bonded else { return }
        let newest = strapNewestTs
        let count = consecutiveAutoContinues
        let source = deviceId, link = currentConnectGeneration, session = lastOffloadSession
        Task { @MainActor [weak self] in
            guard let self else { return }
            let frontier = try? await self.persistenceStore?.latestHRSampleTs(deviceId: source)
            guard self.canUsePersistence, self.state.connected, self.deviceId == source,
                  self.currentConnectGeneration == link,
                  self.lastOffloadSession == session else { return }
            let wallNow = Int(self.state.arrival.timeIntervalSince1970)
            if let n = newest, let f = frontier {
                let pending = !BackfillContinuation.isFutureDatedNewest(n, wallNowUnix: wallNow)
                    && persistedSensorRows
                    && (n - f) > BackfillContinuation.defaultBehindGapSeconds
                if self.state.historyPendingSync != pending {
                    self.log(PendingSyncDiagnostic.line(
                        pending: pending, site: PendingSyncDiagnostic.sitePostOffload,
                        newestUnix: n, frontierUnix: f,
                        futureDated: BackfillContinuation.isFutureDatedNewest(n, wallNowUnix: wallNow),
                        persistedRows: persistedSensorRows,
                        thresholdSec: BackfillContinuation.defaultBehindGapSeconds))
                }
                self.state.historyPendingSync = pending
            }
            let stillConnected = self.state.connected && self.state.bonded
            guard BackfillContinuation.shouldAutoContinue(
                stillConnected: stillConnected,
                strapNewestTs: newest,
                ourFrontierTs: frontier,
                wallNowUnix: wallNow,
                persistedSensorRows: persistedSensorRows,
                lastTrimAdvanced: trimAdvanced,
                consecutiveCount: count,
                historyComplete: historyComplete) else {
                if stillConnected, persistedSensorRows, trimAdvanced,
                   count < BackfillContinuation.defaultMaxAutoContinues,
                   BackfillContinuation.isFutureDatedNewest(newest, wallNowUnix: wallNow) {
                    let aheadH = ((newest ?? wallNow) - wallNow) / 3600
                    self.log("Backfill: not auto-continuing (#1012) - the strap-reported newest banked record reads \(aheadH)h AHEAD of the wall clock, so the range is future-dated and the strap clock is likely wrong (#928). Stopping after one pass instead of chasing future-dated ranges; the periodic sync keeps draining across connects.")
                }
                if count < BackfillContinuation.defaultMaxAutoContinues {
                    self.consecutiveAutoContinues = 0
                }
                return
            }
            guard !self.backfilling else { return }
            self.consecutiveAutoContinues += 1
            self.log("Backfill: auto-continuing (#364/#451) — the trim advanced and the strap is still handing over real records (frontier \(frontier.map(String.init) ?? "?"), strap-reported newest \(newest.map(String.init) ?? "?")); re-kicking offload \(self.consecutiveAutoContinues)/\(BackfillContinuation.defaultMaxAutoContinues) without waiting the 15-min floor.")
            self.requestSync(.autoContinue)
        }
    }

    // MARK: - Data Range & Raw Capture

    private func handleDataRangeResponse(_ frame: [UInt8], parsed: ParsedFrame, cmdOff: Int, feedsSync: Bool) {
        log("Get Data Range raw frame (#451 — for offset analysis): \(gatt.hex(frame))")
        if !DataRange.isPendingResponse(frame, cmdOff: cmdOff) {
            if feedsSync,
               DataRange.isSuccessResponse(frame, cmdOff: cmdOff),
               gatt.acceptDataRangeReply(parsed),
               let range = DataRange.externalTrimRange(from: frame, cmdOff: cmdOff) {
                strapExternalRange = range
                backfiller?.externalRange = range
                if backfilling || backfiller?.isBackfilling == true {
                    backfiller?.recordFreshExternalRange(range)
                }
                resolveFreshRangeWait(range)
            }
            if let pages = DataRange.pagesBehind(from: frame, cmdOff: cmdOff) {
                log("Strap backlog pages behind: \(pages) (#689 — GET_DATA_RANGE ring backlog, diagnostic only)")
                state.pagesBehindAtConnect = Int(pages)
            } else {
                log("Strap backlog pages behind: not decodable from this frame (#689 — offsets may have moved; "
                    + "the raw frame above is the input). Diagnostic only, sync is unaffected.")
            }
        }
        let wallNowForSkew = Int(state.arrival.timeIntervalSince1970)
        if let newest = Self.dataRangeNewestUnix(from: frame, wallNowUnix: wallNowForSkew) {
            if newest > wallNowForSkew + BackfillContinuation.defaultFutureSkewSeconds {
                log("Strap newest banked record reads \((newest - wallNowForSkew) / 3600)h AHEAD of the wall clock (implausible; strap clock set in the future, #928). Auto-continue will not trust this range.")
            }
            let oldest = Self.dataRangeOldestUnix(from: frame)
            if feedsSync {
                strapRange = (oldest.flatMap { $0 < newest ? $0 : nil }, newest, wallNowForSkew)
                takeRange()
            }
            let formattedNewest = Self.formatUtcDateTime(unix: newest)
            log("Strap newest banked record: \(formattedNewest) (from data range)")
            if let oldest, oldest < newest {
                let spanDays = (newest - oldest) / 86_400
                let formattedOldest = Self.formatUtcDateTime(unix: oldest)
                log("Strap banked history span: \(formattedOldest) → newest (~\(spanDays) day\(spanDays == 1 ? "" : "s") of backlog, drained oldest-first)")
            }
            if feedsSync {
                state.setStrapRange(newestUnix: newest, oldestUnix: strapRange?.oldest)
                if let clockKey = LastSyncAttribution.strapClockPrefKey(peripheralId: currentPeripheralID?.uuidString) {
                    UserDefaults.standard.set(newest, forKey: clockKey)
                }
            }
            if feedsSync {
                let newestForPending = newest
                let source = deviceId, link = currentConnectGeneration, session = lastOffloadSession
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let frontier = try? await self.persistenceStore?.latestHRSampleTs(deviceId: source)
                    guard self.canUsePersistence, self.state.connected, self.deviceId == source,
                          self.currentConnectGeneration == link,
                          self.lastOffloadSession == session else { return }
                    if let f = frontier {
                        let wallNowP = Int(self.state.arrival.timeIntervalSince1970)
                        let pendingAtConnect =
                            !BackfillContinuation.isFutureDatedNewest(newestForPending, wallNowUnix: wallNowP)
                            && (newestForPending - f) > BackfillContinuation.defaultBehindGapSeconds
                        if self.state.historyPendingSync != pendingAtConnect {
                            self.log(PendingSyncDiagnostic.line(
                                pending: pendingAtConnect, site: PendingSyncDiagnostic.siteConnect,
                                newestUnix: newestForPending, frontierUnix: f,
                                futureDated: BackfillContinuation.isFutureDatedNewest(
                                    newestForPending, wallNowUnix: wallNowP),
                                persistedRows: nil,
                                thresholdSec: BackfillContinuation.defaultBehindGapSeconds))
                        }
                        self.state.historyPendingSync = pendingAtConnect
                    }
                }
            }
        }
    }

    private static func formatUtcDateTime(unix: Int) -> String {
        Date(timeIntervalSince1970: TimeInterval(unix)).formatted(
            Date.VerbatimFormatStyle(
                format: "\(year: .padded(4))-\(month: .twoDigits)-\(day: .twoDigits) \(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits):\(second: .twoDigits)",
                locale: Locale(identifier: "en_US_POSIX"),
                timeZone: TimeZone(secondsFromGMT: 0)!,
                calendar: Calendar(identifier: .gregorian)
            )
        )
    }

    func pruneRaw() {
        Task { @MainActor [weak self] in
            guard let self else { return }
            #if canImport(Compression)
            guard let persistenceStore = self.persistenceStore, let writerGeneration = self.writerGeneration else { return }
            do {
                try await GooseWriterAdmission.shared.withWriter(.strap, expected: writerGeneration) { _ in
                    _ = try await persistenceStore.pruneRaw(now: Int(self.state.arrival.timeIntervalSince1970),
                                                           keepWindowSeconds: PrunePolicy.keepWindowSeconds,
                                                           maxUnsyncedBytes: PrunePolicy.maxUnsyncedBytes)
                }
            } catch { self.log("Raw maintenance deferred: \(error)") }
            #endif
        }
    }

    func storageStats() async -> (decodedRows: Int, rawBatches: Int, rawBytes: Int)? {
        try? await persistenceStore?.storageStats()
    }

    func captureRawAccel(seconds: TimeInterval = 30) {
        guard !ecgBlocksTransfer() else { return }
        guard !rawCaptureInFlight else {
            log("Raw-accel capture: already in flight — ignoring")
            return
        }
        rawCaptureInFlight = true
        rawRecording.captureBegan()
        let secs = RawCaptureWindow.clamp(seconds)
        collector?.beginRawCapture(seconds: secs)
        let family = currentModel.deviceFamily
        transmit(.startRawData, [0x01], .withResponse)
        transmit(.toggleIMUMode, family == .whoop5 ? [0x01, 0x01] : [0x01], .withResponse)
        log("Raw-accel capture: started for \(secs)s")
        rawAccelTask?.cancel()
        rawAccelTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(secs))
            guard let self, !Task.isCancelled else { return }
            self.rawCaptureInFlight = false
            self.rawRecording.captureEnded()
            await self.collector?.endRawCapture()
            self.log("Raw-accel capture: stopped + flushed")
        }
    }

    @discardableResult
    func startGroundTruthRawCapture(sessionId: String) -> Bool {
        guard !ecgBlocksTransfer() else { return false }
        guard !rawCaptureInFlight else { return false }
        rawCaptureInFlight = true
        rawRecording.captureBegan()
        let family = currentModel.deviceFamily
        transmit(.startRawData, [0x01], .withResponse)
        transmit(.toggleIMUMode, family == .whoop5 ? [0x01, 0x01] : [0x01], .withResponse)
        log("Raw-data session: started")
        return true
    }

    func stopGroundTruthRawCapture() async {
        let wasRunning = rawCaptureInFlight
        rawCaptureInFlight = false
        if wasRunning { rawRecording.captureEnded() }
        log("Raw-data session: stopped + flushed")
    }

    /// Whether the strap records raw data now, by what just came from it. An ECG packet has the same type and is none.
    private func watchRawRecording(_ frame: [UInt8], isOffload: Bool) {
        guard currentModel.deviceFamily == .whoop5, frame.count > 8 else { return }
        if isOffload {
            guard isHighRateHistoryFrame(frame, family: .whoop5),
                  let at = parseFrame(frame, family: .whoop5).parsed["unix"]?.intValue, at > 0,
                  let ref = gatt.clock.reading, ref.source == .strapAnswer else { return }
            rawRecording.sawRecord(at: at + (ref.wall - ref.device))
        } else if frame[8] == 43 || frame[8] == 51, verifyFrame(frame, family: .whoop5).ok, Whoop5Ecg.r17FromFrame(frame) == nil {
            rawRecording.sawPacket()
        }
    }

    func groundTruthHistoryCSV(from: Int, to: Int) async -> Data {
        guard let persistenceStore else { return Data("stream,unix_s,v1,v2,v3,v4\n".utf8) }
        return await Collector(store: persistenceStore, deviceId: deviceId).historySensorsCSV(from: from, to: to)
    }

    // MARK: - Test Support

    func bootstrapStoreForTest(_ store: WhoopStore) async throws {
        try await GooseWriterAdmission.shared.withWriter(.strap) { generation in
            try await self.installStore(store, generation: generation)
        }
    }

    func flushBackfillQueueForTest() async {
        var spins = 0
        let deadline = ContinuousClock.now + .seconds(5)
        while offloadStarting != nil || backfillDraining || !backfillFrameQueue.isEmpty {
            if spins < 32 {
                spins += 1
                await Task.yield()
            } else {
                guard ContinuousClock.now < deadline else { break }
                try? await Task.sleep(for: .milliseconds(2))
            }
        }
    }

    func prepareOffloadSettleForTest(key: GooseOffloadLedger.Key, session: UUID, generation: UInt64,
                                    coverage: GooseHistoryAckCoverage, ledger: GooseOffloadLedger = .shared) async throws {
        try await ledger.begin(key, session: session, ackEnabled: true)
        durableOffload = OffloadAttemptSnapshot(
            key: key,
            session: session,
            generation: generation,
            linkGeneration: currentConnectGeneration,
            deviceId: key.deviceId,
            consentRevision: GooseBleSafetyGates.historyAckRevision,
            ackEnabled: true,
            rawRetentionEnabled: true,
            inSample: false
        )
        lastOffloadSession = session
        gatt.offloadAckCoverage = coverage
        backfilling = true
        state.backfilling = true
        state.connected = true
    }

    func enqueueHistoryAckForTest(session: UUID) {
        gatt.commandWriteReceipts.enqueue(historySession: session)
        gatt.offloadAckCoverage.queuedAcknowledgement()
    }

    func completeBackfillSettleForTest(ledger: GooseOffloadLedger = .shared) async {
        let session = durableOffload?.session
        let shouldWait = gatt.offloadAckCoverage.hasPendingAcknowledgements && state.connected && session != nil
        backfilling = false
        state.backfilling = false
        if shouldWait, let session {
            await gatt.waitForPendingAckReceipts(session: session, timeout: gatt.ackSettleTimeout)
        }
        await finishDurableOffload(terminal: true, ledger: ledger)?.value
    }
}
