import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

/// `biohack.*` snapshot, horizon, body-response rollup, due-stack & supply ops backed by
/// `GooseBiohack.SqliteBiohackStore` (`goose_biohack.sqlite`) and read-only `WhoopStore` joins.
///
/// The caller owns the clock: `nowEpochSec` / `nowMs` is a required argument of every op whose answer depends on the time,
/// and a call without it returns `{"error": "invalid arguments: …"}`. Nothing here reads the host's clock, so the same
/// arguments give the same JSON on both platforms.
enum CoreBiohack {
    static func run(_ op: String, _ argsJSON: String) async -> String? {
        switch op {
        case "biohack.snapshot24h":
            return await decodeAndRun(argsJSON) { (input: Snapshot24hArgs) in try await snapshot24h(input) }
        case "biohack.overlay":
            return await decodeAndRun(argsJSON) { (input: OverlayArgs) in try await overlay(input) }
        case "biohack.levelChoice":
            return await decodeAndRun(argsJSON) { (input: LevelChoiceArgs) in try levelChoice(input) }
        case "biohack.compoundPlaces":
            return await decodeAndRun(argsJSON) { (input: CompoundPlacesArgs) in try await compoundPlaces(input) }
        case "biohack.doseDetail":
            return await decodeAndRun(argsJSON) { (input: DoseDetailArgs) in try await doseDetail(input) }
        case "biohack.dueGroups":
            return await decodeAndRun(argsJSON) { (input: DueGroupsArgs) in try await dueGroups(input) }
        case "biohack.doorBundle":
            return await decodeAndRun(argsJSON) { (input: DoorBundleArgs) in try await doorBundle(input) }
        case "biohack.programHorizon":
            return await decodeAndRun(argsJSON) { (input: ProgramHorizonArgs) in try await programHorizon(input) }
        case "biohack.programOverview":
            return await decodeAndRun(argsJSON) { (input: ProgramOverviewArgs) in try await programOverview(input) }
        case "biohack.programResponseRollup":
            return await decodeAndRun(argsJSON) { (input: ProgramResponseRollupArgs) in try await programResponseRollup(input) }
        case "biohack.adherenceCalendar":
            return await decodeAndRun(argsJSON) { (input: AdherenceCalendarArgs) in try await adherenceCalendar(input) }
        case "biohack.vialLots":
            return await decodeAndRun(argsJSON) { (input: VialLotsArgs) in try await vialLots(input) }
        case "biohack.vialDraft":
            return await decodeAndRun(argsJSON) { (input: VialDraftArgs) in try await vialDraft(input) }
        case "biohack.saveVial":
            return await decodeAndRun(argsJSON) { (input: VialDraftArgs) in try await saveVial(input) }
        case "biohack.reconstituteVial":
            return await decodeAndRun(argsJSON) { (input: ReconstituteVialArgs) in try await reconstituteVial(input) }
        case "biohack.stackRecipes":
            return await decodeAndRun(argsJSON) { (input: StackRecipesArgs) in try await stackRecipes(input) }
        case "biohack.saveStackRecipe":
            return await decodeAndRun(argsJSON) { (input: SaveStackRecipeArgs) in try await saveStackRecipe(input) }
        case "biohack.deleteStackRecipe":
            return await decodeAndRun(argsJSON) { (input: DeleteStackRecipeArgs) in try await deleteStackRecipe(input) }
        case "biohack.undoStackBatch":
            return await decodeAndRun(argsJSON) { (input: UndoStackBatchArgs) in try await undoStackBatch(input) }
        case "biohack.caffeineAtBedtime":
            return await decodeAndRun(argsJSON) { (input: CaffeineAtBedtimeArgs) in try await caffeineAtBedtime(input) }
        case "biohack.caffeineOnBoard":
            return await decodeAndRun(argsJSON) { (input: CaffeineOnBoardArgs) in try await caffeineOnBoard(input) }
        case "biohack.mealTiming":
            return await decodeAndRun(argsJSON) { (input: MealTimingArgs) in try await mealTiming(input) }
        case "biohack.dosePreview":
            return await decodeAndRun(argsJSON) { (input: DosePreviewArgs) in try await dosePreview(input) }
        case "biohack.steadyState":
            return await decodeAndRun(argsJSON) { (input: SteadyStateArgs) in try steadyState(input) }
        case "biohack.trialProtocolAdvice":
            return await decodeAndRun(argsJSON) { (input: TrialProtocolAdviceArgs) in try trialProtocolAdvice(input) }
        case "biohack.regimeShifts":
            return await decodeAndRun(argsJSON) { (input: RegimeShiftsArgs) in await regimeShifts(input) }
        case "biohack.spo2Deviation":
            return await decodeAndRun(argsJSON) { (input: Spo2DeviationArgs) in spo2Deviation(input) }
        default:
            return await runV3Op(op, argsJSON)
        }
    }

    /// Captures any SQLite close failure during a `biohack.*` RPC so `decodeAndRun` hard-blocks returning
    /// a success payload when a handle stayed open (preventing Android/Swift dual-handle WAL corruption).
    final class CloseErrorBox: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: Error?
        func record(_ error: Error) { lock.withLock { stored = error } }
        func take() -> Error? { lock.withLock { let err = stored; stored = nil; return err } }
    }

    enum CloseGuard {
        @TaskLocal static var box: CloseErrorBox?
    }

    /// What an op answers when it fails. `error` is for the log, and no page prints it. The rest is there when the core says what the
    /// user is told: `refusal` when a dose was refused (which compound, which vial and why), `said` when it says no to something
    /// else they typed or picked, `hold` when the journal does not open, and `notRestored` when a backup cannot be restored.
    struct ErrorAnswer: Encodable {
        let error: String
        let refusal: DoseRefusal?
        let hold: JournalHold?
        let notRestored: String?
        let said: String?

        init(_ error: any Error) {
            self.error = "\(error)"
            refusal = DoseRefusal(error)
            hold = (error as? BiohackStoreError)?.hold
            notRestored = (error as? JournalRestoreRefusal)?.description
            said = (error as? PkInvalidArgument).flatMap { $0.isForTheUser ? $0.message : nil }
        }
    }

    static func decodeAndRun<Input: Decodable, Output: Encodable>(
        _ argsJSON: String,
        _ work: (Input) async throws -> Output
    ) async -> String {
        let input: Input
        do {
            input = try JSONDecoder().decode(Input.self, from: Data(argsJSON.utf8))
        } catch {
            return CoreRead.json(["error": "invalid arguments: \(error)"])
        }
        let closeBox = CloseErrorBox()
        do {
            let output = try await CloseGuard.$box.withValue(closeBox) {
                try await work(input)
            }
            if let closeErr = closeBox.take() {
                return CoreRead.json(["error": "biohackStoreCloseFailed: \(closeErr)"])
            }
            return String(decoding: try CoreGoose.encoder.encode(output), as: UTF8.self)
        } catch {
            if let closeErr = closeBox.take() {
                return CoreRead.json(["error": "biohackStoreCloseFailed: \(closeErr) (op error: \(error))"])
            }
            return CoreRead.json(ErrorAnswer(error))
        }
    }

    /// Variant of `decodeAndRun` for ops that already return a serialized JSON object string,
    /// avoiding double-JSON-encoding into a quoted string literal.
    static func decodeAndRunRawJSON<Input: Decodable>(
        _ argsJSON: String,
        _ work: (Input) async throws -> String
    ) async -> String {
        let input: Input
        do {
            input = try JSONDecoder().decode(Input.self, from: Data(argsJSON.utf8))
        } catch {
            return CoreRead.json(["error": "invalid arguments: \(error)"])
        }
        let closeBox = CloseErrorBox()
        do {
            let raw = try await CloseGuard.$box.withValue(closeBox) {
                try await work(input)
            }
            if let closeErr = closeBox.take() {
                return CoreRead.json(["error": "biohackStoreCloseFailed: \(closeErr)"])
            }
            return raw
        } catch {
            if let closeErr = closeBox.take() {
                return CoreRead.json(["error": "biohackStoreCloseFailed: \(closeErr) (op error: \(error))"])
            }
            return CoreRead.json(ErrorAnswer(error))
        }
    }

    // MARK: - Store & Mapping Helpers

    // MARK: - Persistent Process-Wide WAL Store Cache (L5 / Zero Per-Read Copies)

    /// Holds ONE live writable WAL `SqliteBiohackStore` per `(canonicalPath, admissionGeneration)` for the process lifetime.
    /// Read ops execute `writer.read { }` on this live store (`0` file copies). Released only via `biohack.releaseStore`
    /// (called by `BiohackFileGate.enterKotlinSide` before Android SQLite opens the file) or when generation changes.
    final class LiveStoreCache: @unchecked Sendable {
        private let lock = NSLock()
        private var entries: [String: (generation: Int64, store: SqliteBiohackStore)] = [:]
        private var cachedIDs: Set<ObjectIdentifier> = []

        private func canonicalKey(_ path: String) -> String {
            URL(fileURLWithPath: path).standardizedFileURL.resolvingSymlinksInPath().path
        }

        func get(path: String, generation: Int64) -> SqliteBiohackStore? {
            let key = canonicalKey(path)
            return lock.withLock {
                guard let hit = entries[key], hit.generation == generation else { return nil }
                return hit.store
            }
        }

        private static func checkpointAndClose(
            _ s: SqliteBiohackStore,
            checkpoint: @escaping @Sendable (SqliteBiohackStore) async throws -> Void = { _ = try await $0.checkpointWalTruncate() }
        ) -> (checkpointError: Error?, closeError: Error?) {
            let ckptBox = CloseErrorBox()
            let closeBox = CloseErrorBox()
            let sem = DispatchSemaphore(value: 0)
            Task.detached {
                do {
                    try await checkpoint(s)
                } catch {
                    ckptBox.record(error)
                }
                do {
                    try s.closeAllConnections()
                } catch {
                    closeBox.record(error)
                }
                sem.signal()
            }
            sem.wait()
            return (ckptBox.take(), closeBox.take())
        }

        func store(_ s: SqliteBiohackStore, forPath path: String, generation: Int64) -> SqliteBiohackStore {
            let key = canonicalKey(path)
            var evicted: SqliteBiohackStore?
            lock.withLock {
                if let prev = entries[key] {
                    if prev.generation == generation {
                        // Another concurrent call raced to open; keep the first and close the duplicate outside the lock.
                        evicted = s
                        return
                    }
                    cachedIDs.remove(ObjectIdentifier(prev.store))
                    evicted = prev.store
                }
                entries[key] = (generation, s)
                cachedIDs.insert(ObjectIdentifier(s))
            }
            if let evicted {
                _ = Self.checkpointAndClose(evicted)
            }
            return lock.withLock { entries[key]?.store ?? s }
        }

        func contains(_ s: SqliteBiohackStore) -> Bool {
            lock.withLock { cachedIDs.contains(ObjectIdentifier(s)) }
        }

        func release(
            path: String?,
            checkpoint: @escaping @Sendable (SqliteBiohackStore) async throws -> Void = { _ = try await $0.checkpointWalTruncate() }
        ) -> (released: Bool, error: Error?) {
            let candidates: [(key: String, store: SqliteBiohackStore)] = lock.withLock {
                if let path, !path.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    let key = canonicalKey(path)
                    if let hit = entries[key] {
                        return [(key, hit.store)]
                    }
                    return []
                } else {
                    return entries.map { ($0.key, $0.value.store) }
                }
            }
            guard !candidates.isEmpty else { return (false, nil) }
            var firstErr: Error?
            var closedKeys: [(String, ObjectIdentifier)] = []
            for (key, s) in candidates {
                let (ckptErr, closeErr) = Self.checkpointAndClose(s, checkpoint: checkpoint)
                if let err = ckptErr ?? closeErr, firstErr == nil {
                    firstErr = err
                }
                // R3-P1-1: Remove from cache whenever `close()` succeeded — even if checkpoint failed!
                // Unflushed WAL stays on disk and SQLite recovers it on next open. Keep entry ONLY if close() itself failed.
                if closeErr == nil {
                    closedKeys.append((key, ObjectIdentifier(s)))
                }
            }
            lock.withLock {
                for (key, objId) in closedKeys {
                    if let cur = entries[key], ObjectIdentifier(cur.store) == objId {
                        entries.removeValue(forKey: key)
                        cachedIDs.remove(objId)
                    }
                }
            }
            return (firstErr == nil, firstErr)
        }

        var count: Int { lock.withLock { entries.count } }
    }

    static let liveStoreCache = LiveStoreCache()

    /// Reads `PRAGMA user_version` directly from SQLite file header bytes 60..63 when there is no non-empty `-wal`,
    /// avoiding opening SQLite or creating temp copies on pre-v6 / closed-WAL files.
    static func peekSchemaVersion(path: String) throws -> Int {
        guard FileManager.default.fileExists(atPath: path) else { return 0 }
        let walPath = path + "-wal"
        let walSize = (try? FileManager.default.attributesOfItem(atPath: walPath)[.size] as? NSNumber)?.int64Value ?? 0
        if walSize == 0, let handle = FileHandle(forReadingAtPath: path) {
            defer { try? handle.close() }
            if let header = try? handle.read(upToCount: 64), header.count >= 64,
               header.starts(with: Array("SQLite format 3".utf8)) {
                let b = [UInt8](header)
                let v = (UInt32(b[60]) << 24) | (UInt32(b[61]) << 16) | (UInt32(b[62]) << 8) | UInt32(b[63])
                return Int(v)
            }
        }
        return try SqliteBiohackStore.inspectSchemaVersion(path: path)
    }

    /// Internal lifecycle hook handler (`biohack.releaseStore`): checkpoints and closes any cached live store.
    static func releaseCachedStore(_ argsJSON: String) -> String {
        let parsed = (try? JSONSerialization.jsonObject(with: Data(argsJSON.utf8)) as? [String: Any]) ?? [:]
        let dbPath = parsed["dbPath"] as? String
        let (released, err) = liveStoreCache.release(path: dbPath)
        if let err {
            struct ErrOut: Encodable { let ok: Bool; let released: Bool; let error: String }
            return CoreRead.json(ErrOut(ok: false, released: released, error: "\(err)"))
        }
        struct Out: Encodable { let ok: Bool; let released: Bool }
        return CoreRead.json(Out(ok: true, released: released))
    }

    /// The zone of a call that decides a day: when a dose falls, which day one was taken on, the last day of a vial. Nothing
    /// stands in for it. By UTC a dose set for 08:00 in Perth falls at midnight. A call that decides no day passes what it has.
    static func known(_ zone: GooseZoneRecord?) throws -> GooseZoneRecord {
        guard let zone else { throw GooseSnapshotError.invalid("zone") }
        return zone
    }

    /// The same for a call that can name its zone (`Australia/Perth`).
    static func knownZone(_ zone: GooseZoneRecord?, id: String?) throws -> PkZone {
        if zone == nil, let named = id.flatMap(PkZone.identifier) { return named }
        return try known(zone).pkZone
    }

    static func openStore(dbPath: String?, zone: PkZone?, nowEpochSec: Int64, generation: Int64 = 1, countUnindexedDoses: Bool = false) throws -> SqliteBiohackStore {
        let resolvedPath: String?
        if let dbPath, !dbPath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            resolvedPath = dbPath
        } else if let (_, storePath) = ShadowSession.storeAndPath, !storePath.isEmpty {
            let sibling = URL(fileURLWithPath: storePath).deletingLastPathComponent()
                .appendingPathComponent("goose_biohack.sqlite").path
            resolvedPath = sibling
        } else {
            resolvedPath = ":memory:"
        }
        guard let path = resolvedPath, path != ":memory:" else {
            return try SqliteBiohackStore(
                path: ":memory:",
                zone: zone,
                clock: { nowEpochSec },
                observesSuspensionNotifications: false,
                countUnindexedDoses: countUnindexedDoses
            )
        }
        if !countUnindexedDoses, let cached = liveStoreCache.get(path: path, generation: generation) {
            cached.updateOpContext(zone: zone, clock: { nowEpochSec })
            return cached
        }
        // The upgrade of an older file puts every dose and vial on its day.
        if zone == nil, FileManager.default.fileExists(atPath: path), try peekSchemaVersion(path: path) < BiohackSchema.version {
            throw GooseSnapshotError.invalid("zone")
        }
        let opened = try SqliteBiohackStore(
            path: path,
            zone: zone,
            clock: { nowEpochSec },
            observesSuspensionNotifications: false,
            countUnindexedDoses: countUnindexedDoses
        )
        return liveStoreCache.store(opened, forPath: path, generation: generation)
    }

    /// Reads against the persistent per-process live WAL store when already open (zero file copies).
    /// If cold, checks `user_version` WITHOUT migrating: refuses pre-v6 with `schemaUpgradeRequired`,
    /// refuses post-v6 with `unsupportedSchemaVersion`, and opens/caches v6 live WAL store with zero temp copies.
    static func openReadOnlyStore(dbPath: String?, zone: PkZone?, nowEpochSec: Int64, generation: Int64 = 1) throws -> SqliteBiohackStore {
        let resolvedPath: String
        if let dbPath {
            let trimmed = dbPath.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed == ":memory:" {
                return try SqliteBiohackStore(
                    path: ":memory:",
                    zone: zone,
                    clock: { nowEpochSec },
                    observesSuspensionNotifications: false,
                    countUnindexedDoses: false
                )
            }
            if !trimmed.isEmpty {
                resolvedPath = trimmed
            } else if let (_, storePath) = ShadowSession.storeAndPath, !storePath.isEmpty {
                resolvedPath = URL(fileURLWithPath: storePath).deletingLastPathComponent()
                    .appendingPathComponent("goose_biohack.sqlite").path
            } else {
                throw BiohackStoreError.illegalState("Read-only biohack store requires an existing dbPath.")
            }
        } else if let (_, storePath) = ShadowSession.storeAndPath, !storePath.isEmpty {
            resolvedPath = URL(fileURLWithPath: storePath).deletingLastPathComponent()
                .appendingPathComponent("goose_biohack.sqlite").path
        } else {
            throw BiohackStoreError.illegalState("Read-only biohack store requires an existing dbPath.")
        }
        if let cached = liveStoreCache.get(path: resolvedPath, generation: generation) {
            cached.updateOpContext(zone: zone, clock: { nowEpochSec })
            return cached
        }
        guard FileManager.default.fileExists(atPath: resolvedPath) else {
            throw BiohackStoreError.illegalState("Read-only biohack store requires an existing SQLite file path.")
        }
        let version = try peekSchemaVersion(path: resolvedPath)
        if version > BiohackSchema.version {
            throw BiohackStoreError.unsupportedSchemaVersion(found: version, supported: BiohackSchema.version)
        }
        if version < BiohackSchema.version {
            throw BiohackStoreError.schemaUpgradeRequired(found: version, supported: BiohackSchema.version)
        }
        let opened = try SqliteBiohackStore(
            path: resolvedPath,
            zone: zone,
            clock: { nowEpochSec },
            observesSuspensionNotifications: false,
            countUnindexedDoses: false
        )
        return liveStoreCache.store(opened, forPath: resolvedPath, generation: generation)
    }

    /// Leak guard after a `biohack.*` op. Cached process-shared live WAL stores stay open until `biohack.releaseStore`
    /// or admission-generation rollover; uncached (`:memory:`) stores are closed immediately.
    static func closeBeforeAnswering(_ store: SqliteBiohackStore) {
        if liveStoreCache.contains(store) {
            return
        }
        do {
            try store.closeAllConnections()
        } catch {
            CoreAnalysis.PassLog.append("biohack: goose_biohack.sqlite stayed open after the op: \(error)")
            CloseGuard.box?.record(error)
        }
    }

    /// The meals the fed state may see (spec §1.2). The caller's meals, plus the metabolic-log meals inside the window
    /// this op reads its doses from, widened by the fed reach: `PkSolver.fedLookbackBeforeDoseSec` (2 h) before it and
    /// `fedLookaheadAfterDoseSec` (30 min) after it. Every dose in `[lookbackStart, windowEnd]` has its own fed window
    /// `[takenAt - 7200, takenAt + 1800]` inside those bounds, so no dose the op evaluates loses a meal that surrounded
    /// it; a logged meal that sits beside no dose of this window is simply not consulted any more. An explicit `FED` or
    /// `FASTED` on a dose still wins (`PkSolver.isDoseFed`). Union, de-duplicate, sort: unchanged otherwise.
    static func mealsForDoseWindow(
        store: SqliteBiohackStore,
        requested: [Int64]?,
        lookbackStart: Int64,
        windowEnd: Int64
    ) async throws -> [Int64] {
        let low = lookbackStart &- PkSolver.fedLookbackBeforeDoseSec
        let high = windowEnd &+ PkSolver.fedLookaheadAfterDoseSec
        let logged = try await store.listMetabolicLogs()
            .compactMap(\.lastMealEpochSec)
            .filter { $0 >= low && $0 <= high }
        return Array(Set((requested ?? []) + logged)).sorted()
    }

    private static func resolveWhoopStore(whoopDbPath: String?) async throws -> WhoopStore? {
        if let trimmed = whoopDbPath?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty {
            if let active = ShadowSession.activeStore(forPath: trimmed) {
                return active
            }
            return try await WhoopStore(path: trimmed, pruneUndoOnOpen: false)
        }
        return ShadowSession.storeAndPath?.store
    }

    static func mergedSpecs(store: SqliteBiohackStore) async throws -> (
        customs: [PkCompoundSpec],
        overrides: [PkCompoundOverride],
        overrideHoursById: [String: Double],
        specs: [PkCompoundSpec]
    ) {
        let customs = try await store.listCustomCompounds()
        let rawOverrides = try await store.listCompoundOverrides()
        var hoursMap: [String: Double] = [:]
        for item in rawOverrides {
            let cid = GoosePkSampling.resolveSpec(item.compoundId, customCompounds: customs)?.id ?? item.compoundId
            hoursMap[cid] = item.overrideHalfLifeHours
        }
        return (customs, rawOverrides, hoursMap, PkCompoundCatalog.specs(customCompounds: customs, overrides: rawOverrides))
    }

    private static func resolvedMaxLookbackHours(
        requested: Double?,
        specs: [PkCompoundSpec],
        schedules: [DoseSchedule] = []
    ) -> Double {
        let specMax = specs.compactMap(\.halfLifeHours).max() ?? 168.0
        let schedSpecsMax = schedules.compactMap { s in
            specs.first { $0.id.caseInsensitiveCompare(s.compoundId) == .orderedSame }?.halfLifeHours
        }.max() ?? 0.0
        return max(requested ?? 0.0, specMax, schedSpecsMax, 168.0)
    }

    static func toGooseDose(
        _ event: DoseEvent,
        customs: [PkCompoundSpec],
        overrides: [String: Double],
        canonicalId: String? = nil
    ) -> GooseDoseRecord {
        let canonical = canonicalId ?? GoosePkSampling.resolveSpec(event.compoundId, customCompounds: customs)?.id ?? event.compoundId
        return GooseDoseRecord(
            id: event.id,
            compoundId: canonical,
            amount: event.doseAmount,
            unit: event.doseUnit,
            takenAtEpochSec: event.takenAtEpochSec,
            route: event.recordedRoute,
            formulation: event.formulation,
            fedState: event.fedState,
            doseUnknown: event.doseUnknown,
            overrideHalfLifeHours: event.overrideHalfLifeHours ?? overrides[canonical],
            scheduleId: event.scheduleId,
            externalRefId: event.externalRefId,
            injectionSite: event.injectionSite,
            programId: event.programId,
            lotId: event.lotId,
            presetId: event.presetId,
            stackCaptureId: event.stackCaptureId,
            scheduleStepIndex: event.scheduleStepIndex,
            trialId: event.trialId,
            utcOffsetSeconds: event.utcOffsetSeconds,
            heldMg: event.heldMg,
            unreadable: event.unreadable == nil ? nil : true,
            routeUnrecorded: event.recordedRoute == nil ? true : nil,
            journalQuantity: event.journalQuantity
        )
    }

    private static func lotStatusWire(
        _ lot: InventoryLot,
        presets: [PkPreset],
        schedules: [DoseSchedule],
        doses: [ScheduleDose],
        nowEpochSec: Int64,
        zone: PkZone
    ) throws -> InventoryLotStatus {
        try InventoryLotStatus.evaluated(lot: lot, presets: presets, schedules: schedules, doses: doses,
                                         nowEpochSec: nowEpochSec, zone: zone)
    }

    // MARK: - biohack.snapshot24h

    struct Snapshot24hArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let riverStartEpochSec: Int64?
        let riverEndEpochSec: Int64?
        let bedtimeEpochSec: Int64?
        let mealEpochsSec: [Int64]?
        let forecastDays: Int?
        let maxLookbackHalfLifeHours: Double?
        /// The wearer's weight and sex for the ethanol model. Both absent gives `PkBodyContext.standard`, the body every
        /// call used before these keys existed; see `PkBodyContext.resolved` for the fallbacks.
        let bodyWeightKg: Double?
        let bodySex: String?
    }

    struct Snapshot24hResponse: Encodable {
        let riverStartEpochSec: Int64
        let riverEndEpochSec: Int64
        let sampleCount: Int
        let nowEpochSec: Int64
        let rivers: [SubstancesSnapshot.River]
        /// The level of each compound on board. How many there are is the count, on every page (`GooseOnBoard`).
        let onBoard: [SubstancesSnapshot.OnBoard]
        /// Under 1% of the last dose: named in one line under the rows.
        let almostGoneIds: [String]
        /// Logged today, with no level that anyone can give.
        let withoutLevelIds: [String]
        let onBoardMassTotalMg: Double
        let forecasts: [SubstancesSnapshot.Forecast]
        let overlaps: [SubstancesSnapshot.Overlap]
        let dueCheckIns: [GooseDueCheckIn]
        let stackRecipes: [GooseStackRecipeSummary]
        let programs: [ProgramSummary]
        let inventoryLots: [InventoryLotStatus]
        let siteRecommendations: [String: InjectionSite]
        /// `Assumes 75 kg`, beside a level of alcohol. Absent when the weight was given.
        let weightAssumed: String?
    }

    private static func snapshot24h(_ args: Snapshot24hArgs) async throws -> Snapshot24hResponse {
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let start = args.riverStartEpochSec ?? (args.nowEpochSec - GoosePkSampling.daySeconds)
        let end = args.riverEndEpochSec ?? args.nowEpochSec

        let (customs, rawOverrides, overridesMap, allSpecs) = try await mergedSpecs(store: store)
        let schedules = try await store.activeSchedules()
        let lookbackHours = resolvedMaxLookbackHours(
            requested: args.maxLookbackHalfLifeHours, specs: allSpecs, schedules: schedules)

        let doseLookbackSec = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: lookbackHours)
        let forecastDays = args.forecastDays ?? 7
        // The same floor `SubstancesSnapshot.build` projects with (`horizonDays: max(1, input.forecastDays)`): a caller
        // that asks for 0 or fewer forecast days still gets one day of projected doses, so the meal window must cover it.
        let doseWindowEnd = max(end, args.nowEpochSec) &+ Int64(max(1, forecastDays)) &* 86_400
        let rawDoses = try await store.dosesForWindowWithLookback(
            startEpochSec: start,
            endEpochSec: max(end, args.nowEpochSec),
            maxHalfLifeHours: lookbackHours
        )
        // The window end carries the forecast horizon too: `SubstancesSnapshot.build` projects the schedules that far
        // ahead and judges those doses' fed state against this same list.
        let allMeals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec,
            lookbackStart: start &- doseLookbackSec, windowEnd: doseWindowEnd)
        let recipes = try await store.listStackRecipes(activeOnly: true)
        let programs = try await store.listPrograms(activeOnly: false)
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: false)
        let presets = try await store.listPresets(compoundId: nil)

        let recipeSummaries = recipes.map(GooseStackRecipeSummary.init)
        let todayIso = DoseDueSlots.logicalDay(nowSec: args.nowEpochSec, zone: pkZone).description
        let skipped = DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: schedules, zone: pkZone)
        let programSummaries = programs.map {
            ProgramSummary.build(
                program: $0, schedules: schedules, doses: rawDoses, specs: allSpecs,
                customCompounds: customs, compoundOverrides: overridesMap, mealEpochsSec: allMeals,
                todayIso: todayIso, nowEpochSec: args.nowEpochSec, zone: pkZone, skippedSlotKeys: skipped)
        }
        let supplyDoses = try await store.supplyHistory(schedules, nowEpochSec: args.nowEpochSec, zone: pkZone).doses
        let lotStatuses = try lots.map {
            try lotStatusWire($0, presets: presets, schedules: schedules, doses: supplyDoses, nowEpochSec: args.nowEpochSec,
                              zone: pkZone)
        }
        let overrideRecords = rawOverrides.map {
            GooseCompoundOverrideRecord(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }

        var canonicalByRawId: [String: String] = [:]
        let gooseDoses = rawDoses.map { dose -> GooseDoseRecord in
            let canonical: String
            if let hit = canonicalByRawId[dose.compoundId] {
                canonical = hit
            } else {
                let resolved = GoosePkSampling.resolveSpec(dose.compoundId, customCompounds: customs)?.id ?? dose.compoundId
                canonicalByRawId[dose.compoundId] = resolved
                canonical = resolved
            }
            return toGooseDose(dose, customs: customs, overrides: overridesMap, canonicalId: canonical)
        }

        // The store's own list, so a slot the wearer has skipped is not due here either.
        let dueState = try await DoseDueSlots.resolve(store: store, nowSec: args.nowEpochSec, zone: pkZone)
        let places = try await store.compoundPlaces()
        let (snapshot, onBoard, weightAssumed) = try SubstancesSnapshot.answer(SubstancesInputs(
            zone: zoneRecord,
            riverStartEpochSec: start,
            riverEndEpochSec: end,
            nowEpochSec: args.nowEpochSec,
            bedtimeEpochSec: args.bedtimeEpochSec,
            doses: gooseDoses,
            mealEpochsSec: allMeals,
            schedules: schedules.map(GooseScheduleRecord.init),
            forecastDays: forecastDays,
            customCompounds: customs,
            compoundOverrides: overrideRecords,
            stackRecipes: recipeSummaries,
            programs: programSummaries,
            inventoryLots: lotStatuses,
            bodyContext: PkBodyContext.resolved(weightKg: args.bodyWeightKg, sex: args.bodySex),
            due: GooseDueList(dueState),
            compoundPlaces: places
        ))

        return Snapshot24hResponse(
            riverStartEpochSec: snapshot.riverStartEpochSec,
            riverEndEpochSec: snapshot.riverEndEpochSec,
            sampleCount: snapshot.sampleCount,
            nowEpochSec: snapshot.nowEpochSec,
            rivers: snapshot.rivers,
            onBoard: snapshot.onBoard,
            almostGoneIds: onBoard.almostGoneIds,
            withoutLevelIds: onBoard.withoutLevelIds,
            onBoardMassTotalMg: snapshot.onBoardMassTotalMg,
            forecasts: snapshot.forecasts,
            overlaps: snapshot.overlaps,
            dueCheckIns: snapshot.dueCheckIns,
            stackRecipes: snapshot.stackRecipes,
            programs: snapshot.programs,
            inventoryLots: snapshot.inventoryLots,
            siteRecommendations: snapshot.siteRecommendations,
            weightAssumed: weightAssumed
        )
    }

    // MARK: - biohack.overlay

    struct OverlayArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let endDayIso: String
        let windowDays: Int?
        /// The compounds the caller chose, all of them answered, in its order. Without any, `GooseLevelChoice` chooses.
        let compoundIds: [String]?
        let days: [TrendsInputs.Day]?
        let mealEpochsSec: [Int64]?
        let maxLookbackHalfLifeHours: Double?
        /// The compound the page's figure is about.
        let figureCompoundId: String?
        /// Now, when the end day is today. Without it the end day is a past one.
        let nowEpochSec: Int64?
    }

    struct OverlayItem: Encodable {
        let compoundId: String
        let slot: Int
        let days: Int
        let displayUnitLabel: String
        let pkMeanCanonical: Float32Samples
        let pkPeakCanonical: Float32Samples
        let pkTroughCanonical: Float32Samples
        let preStartBaselineRhrBpm: Double?
        let recent14dMeanRhrBpm: Double?
        let deltaRhrBpm: Double?
        let preStartBaselineHrvMs: Double?
        let recent14dMeanHrvMs: Double?
        let deltaHrvMs: Double?
        /// The days the four means rest on. With fewer than `MeanStretch` asks for there is no mean.
        let preStartRhrDays: Int, recentRhrDays: Int, preStartHrvDays: Int, recentHrvDays: Int
    }

    struct OverlayResponse: Encodable {
        let endDayIso: String
        /// In the order the compounds were chosen, each with its windows.
        let overlays: [OverlayItem]
        /// What the choice left out, the highest share first, to be named under the plot. Empty when the caller chose.
        let notDrawn: [GooseLevelChoice.Curve]
        /// True when the rest and sick days could not be read: the means before the start and of the last 14 days are then
        /// missing. Else left out.
        let daysNotLoaded: Bool?
    }

    private static func overlay(_ args: OverlayArgs) async throws -> OverlayResponse {
        guard let endDate = PkLocalDate(iso: args.endDayIso) else {
            throw GooseSnapshotError.invalid("endDayIso")
        }
        let windows: [Int]
        if let requested = args.windowDays {
            windows = [max(7, min(requested, 180))]
        } else {
            windows = [30, 90]
        }
        let maxWindow = windows.max() ?? 90
        let startDate = endDate.plusDays(Int64(1 - maxWindow))
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let windowStartEpoch = DoseDueSlots.logicalDayWindow(startDate, zone: pkZone).start
        let endDay = DoseDueSlots.logicalDayWindow(endDate, zone: pkZone)

        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: endDay.end)
        defer { closeBeforeAnswering(store) }
        let (customs, rawOverrides, overridesMap, allSpecs) = try await mergedSpecs(store: store)
        let lookbackHours = resolvedMaxLookbackHours(requested: args.maxLookbackHalfLifeHours, specs: allSpecs)

        let rawDoses = try await store.dosesForWindowWithLookback(
            startEpochSec: windowStartEpoch,
            endEpochSec: endDay.end,
            maxHalfLifeHours: lookbackHours
        )
        let pkInputs = try rawDoses.map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }
        var groups = GoosePkSampling.groupByCompound(
            pkInputs.filter { $0.takenAtEpochSec < endDay.end }, customCompounds: customs, compoundOverrides: rawOverrides)
            .filter { GoosePkSampling.isDrawn($0.spec) }

        let doseLookbackSec = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: lookbackHours)
        let allMeals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec,
            lookbackStart: windowStartEpoch &- doseLookbackSec, windowEnd: endDay.end)

        func canonical(_ id: String) -> String { GoosePkSampling.resolveSpec(id, customCompounds: customs)?.id ?? id }
        let places = try await store.compoundPlaces()
        let palette = GooseColorRoles.dark.compoundPalette.count
        let chosen: [String]
        var notDrawn: [GooseLevelChoice.Curve] = []
        if let asked = args.compoundIds, !asked.isEmpty {
            chosen = asked.map(canonical)
        } else {
            let channels = try TodaySnapshot.allRankedStreamChannels(
                doses: pkInputs, meals: allMeals, windowStart: endDay.start, windowEnd: endDay.end, customCompounds: customs,
                compoundOverrides: rawOverrides, compoundPlaces: places).map(\.channel)
            let moment = args.nowEpochSec.flatMap { (endDay.start..<endDay.end).contains($0) ? $0 : nil }
            // A compound with nothing left on the end day has a curve further back in the window. Its share is 0.
            let choice = GooseLevelChoice(groups.map { group -> GooseLevelChoice.Curve in
                guard let channel = channels.first(where: { $0.compoundId == group.spec.id }) else {
                    return GooseLevelChoice.Curve(compoundId: group.spec.id, slot: (places[group.spec.id] ?? 0) % palette, share: 0)
                }
                return GooseLevelChoice.Curve(compoundId: channel.compoundId, slot: channel.slot, samples: channel.samples,
                                              windowStart: endDay.start, windowEnd: endDay.end, moment: moment)
            }, figure: args.figureCompoundId.map(canonical))
            chosen = choice.drawn.map(\.compoundId)
            notDrawn = choice.notDrawn
        }
        groups = chosen.compactMap { id in groups.first { $0.spec.id == id } }

        var dailyRhr: [String: Double] = [:]
        var dailyHrv: [String: Double] = [:]
        if let suppliedDays = args.days {
            for day in suppliedDays {
                if let v = day.restingHrBpm, v.isFinite { dailyRhr[day.dayIso] = v }
                if let v = day.hrvMs, v.isFinite { dailyHrv[day.dayIso] = v }
            }
        } else if let reader = ShadowSession.reader {
            let rows = await CoreRead.dailyRows(from: startDate.description, to: endDate.description, reader: reader)
            for row in rows {
                if let rhr = row.restingHr { dailyRhr[row.day] = Double(rhr) }
                if let hrv = row.avgHrv, hrv.isFinite { dailyHrv[row.day] = hrv }
            }
        }

        // The days of the window before a start are set against the last 14. Rest and sick days are in neither.
        var leftOut: Set<String>? = []
        if let reader = ShadowSession.reader, let first = (Array(dailyRhr.keys) + Array(dailyHrv.keys)).min() {
            leftOut = try? await CoreRead.daysLeftOut(from: first, to: endDate.description, reader: reader)
        }
        dailyRhr = dailyRhr.filter { leftOut?.contains($0.key) == false }
        dailyHrv = dailyHrv.filter { leftOut?.contains($0.key) == false }

        var items: [OverlayItem] = []
        for (spec, list) in groups {
            for days in windows {
                let winStart = endDate.plusDays(Int64(1 - days))
                let result = try PkEngine.evaluateBiometricOverlay(
                    compound: spec,
                    confirmedDoses: list,
                    dailyRhrBpm: dailyRhr,
                    dailyHrvMs: dailyHrv,
                    windowStartDayIso: winStart.description,
                    windowEndDayIso: endDate.description,
                    mealEpochsSec: allMeals,
                    zone: pkZone,
                    daysNeeded: { MeanStretch(days: $0).daysNeeded }
                )
                items.append(OverlayItem(
                    compoundId: spec.id,
                    slot: (places[spec.id] ?? 0) % palette,
                    days: days,
                    displayUnitLabel: GoosePkSampling.displayUnitLabel(spec),
                    pkMeanCanonical: Float32Samples(result.days.map { Float($0.pkMeanCanonical) }),
                    pkPeakCanonical: Float32Samples(result.days.map { Float($0.pkPeakCanonical) }),
                    pkTroughCanonical: Float32Samples(result.days.map { Float($0.pkTroughCanonical) }),
                    preStartBaselineRhrBpm: finiteOrNil(result.preStartBaselineRhrBpm),
                    recent14dMeanRhrBpm: finiteOrNil(result.recent14dMeanRhrBpm),
                    deltaRhrBpm: finiteOrNil(result.deltaRhrBpm),
                    preStartBaselineHrvMs: finiteOrNil(result.preStartBaselineHrvMs),
                    recent14dMeanHrvMs: finiteOrNil(result.recent14dMeanHrvMs),
                    deltaHrvMs: finiteOrNil(result.deltaHrvMs),
                    preStartRhrDays: result.preStartRhrDays, recentRhrDays: result.recentRhrDays,
                    preStartHrvDays: result.preStartHrvDays, recentHrvDays: result.recentHrvDays
                ))
            }
        }
        return OverlayResponse(endDayIso: endDate.description, overlays: items, notDrawn: notDrawn, daysNotLoaded: leftOut == nil ? true : nil)
    }

    // MARK: - biohack.levelChoice

    /// The curves a page holds. Pure: what is drawn is what is weighed, so nothing is read again.
    struct LevelChoiceArgs: Decodable {
        /// One of the channels of `goose.todayCore`, with the fields the choice needs.
        struct Curve: Decodable {
            let compoundId: String
            let slot: Int
            /// Shares of the compound's peak over 8 days, evenly over the window.
            let samples: Float32Samples
        }

        let curves: [Curve]
        let windowStartEpochSec: Int64
        let windowEndEpochSec: Int64
        /// Now, or bedtime on Recovery. A past day has none, and is chosen by the highest of the day.
        let momentEpochSec: Int64?
        /// The compound the page's figure is about, by the id its curve has.
        let figureCompoundId: String?
    }

    private static func levelChoice(_ args: LevelChoiceArgs) throws -> GooseLevelChoice {
        guard args.windowEndEpochSec > args.windowStartEpochSec else { throw GooseSnapshotError.invalid("windowEndEpochSec") }
        return GooseLevelChoice(args.curves.map {
            GooseLevelChoice.Curve(compoundId: $0.compoundId, slot: $0.slot, samples: $0.samples, windowStart: args.windowStartEpochSec,
                                   windowEnd: args.windowEndEpochSec, moment: args.momentEpochSec)
        }, figure: args.figureCompoundId)
    }

    // MARK: - biohack.compoundPlaces

    struct CompoundPlacesArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct CompoundPlacesResponse: Encodable {
        /// Compound id to place, from 0 (`GooseCompoundPlaces`).
        let places: [String: Int]
    }

    private static func compoundPlaces(_ args: CompoundPlacesArgs) async throws -> CompoundPlacesResponse {
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return CompoundPlacesResponse(places: try await store.compoundPlaces())
    }

    // MARK: - biohack.doseDetail

    struct DoseDetailArgs: Decodable {
        let dbPath: String?
        let whoopDbPath: String?
        let zone: GooseZoneRecord?
        let compoundId: String
        let nowEpochSec: Int64
        let startDayIso: String?
        let endDayIso: String?
        /// `DoseNights.windowDays` for a compound's page: the core reads that many nights itself, up to `endDayIso` or today, and
        /// takes neither `startDayIso` nor `outcomes`. A phone that picks the nights leaves some out.
        let nightsBack: Int?
        let curveWindowHours: Double?
        let mealEpochsSec: [Int64]?
        let outcomes: [DoseDetailInputs.Outcome]?
        let behaviours: [DoseDetailInputs.Behaviour]?
        let sleepCovariateKey: String?
        /// The wearer's weight and sex for the ethanol model; both absent gives `PkBodyContext.standard`, as before.
        let bodyWeightKg: Double?
        let bodySex: String?
    }

    struct DoseHistoryRow: Encodable, ExplicitNullEncoding {
        let id: String
        let takenAtEpochSec: Int64
        let doseAmount: Double
        let doseUnit: DoseUnit
        let doseMg: Double
        let route: Route?
        let formulation: Formulation
        let fedState: FedState
        let doseUnknown: Bool
        let note: String
        let injectionSite: InjectionSite?
        let programId: String?
        let lotId: String?
        let presetId: String?
        let sessionNotes: [SessionNoteWire]
    }

    struct SessionNoteWire: Encodable {
        let id: String
        let recordedAtEpochSec: Int64
        let text: String
    }

    struct DoseDetailResponse: Encodable {
        let compoundId: String
        let displayName: String
        let displayUnitLabel: String
        let halfLifeHours: Double?
        let overrideHalfLifeHours: Double?
        /// Absent when nobody can give a level: the compound has no curve, or it was taken and no dose of it can be used.
        let activeNowCanonical: Double?
        /// The doses within the reach of this answer that are in none of its levels. `history` has them all.
        let dosesLeftOut: DosesLeftOut?
        let clearBelowEpochSec: Int64?
        let curveStartEpochSec: Int64
        let curveEndEpochSec: Int64
        let curveStepSec: Int64
        let curveSamples: Float32Samples
        /// Every night of the window in order, for the page to draw. The ones of a kind that have a value for an outcome are as many as
        /// `nightCounts` says. Absent without `analysis`, and empty with `daysNotLoaded`.
        let nights: [DoseNights.Night]?
        let history: [DoseHistoryRow]
        let analysis: DoseDetailSnapshot?
        let activeLot: InventoryLotStatus?
        let siteHistory: [InjectionSite]
        let recommendedSite: InjectionSite?
        let biomarkerDeltas: [BiomarkerIntervalSummary]
        /// The nights with the compound, without it and in neither, for each outcome of `analysis`. Absent without one.
        let nightCounts: [DoseNights.Count]?
        /// How many nights each side of a comparison needs (`ComparedNights`), for the page that says how many are missing.
        struct NightsNeeded: Encodable { let with: Int, without: Int }
        let nightsNeeded = NightsNeeded(with: ComparedNights.neededWith, without: ComparedNights.neededWithout)
        /// `SimilarDays.leftOut` for `analysis.similarDays`. Absent without `analysis`, and with `daysNotLoaded`.
        let similarDaysLeftOut: Int?
        /// `true` when the rest and sick days could not be read, so that `analysis` compares nothing. Left out otherwise.
        let daysNotLoaded: Bool?
        /// `Assumes 75 kg`, beside a level of alcohol. Absent when the weight was given.
        let weightAssumed: String?
    }

    /// Whether a dose came before each night (`DoseNights`). A night that has no value in any of `outcomes` was not scored.
    static func doseTaken(_ doses: [DoseEvent], startDate: PkLocalDate, count: Int, outcomes: [DoseDetailInputs.Outcome],
                          zone: PkZone) -> [Bool?] {
        DoseNights.taken(
            doseDays: doses.map { DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)) },
            window: (0..<count).map { startDate.plusDays(Int64($0)) },
            isScored: { day in
                let k = Int(day.epochDay - startDate.epochDay)
                return outcomes.contains { $0.values.indices.contains(k) && finiteOrNil($0.values[k]) != nil }
            })
    }

    /// What the strap says of each night of `window`. It throws when the nights cannot be read, because a page would call every
    /// one of them a gap. Nil when no strap store is open.
    private static func nightOutcomes(_ window: [PkLocalDate]) async throws -> [DoseDetailInputs.Outcome]? {
        guard let from = window.first, let to = window.last, let reader = ShadowSession.reader else { return nil }
        let rows = try await CoreRead.dailyRowsChecked(from: from.description, to: to.description, reader: reader)
        let byDay = Dictionary(rows.map { ($0.day, $0) }, uniquingKeysWith: { first, _ in first })
        let nights = window.map { byDay[$0.description] }
        return [
            .init(key: "HRV", polarity: .higherIsFavorable, values: nights.map { $0?.avgHrv }),
            .init(key: "RHR", polarity: .lowerIsFavorable, values: nights.map { $0?.restingHr.map(Double.init) }),
            .init(key: "DEEP_SLEEP", polarity: .higherIsFavorable, values: nights.map { $0?.deepMin }),
        ]
    }

    private static func doseDetail(_ args: DoseDetailArgs) async throws -> DoseDetailResponse {
        let now = args.nowEpochSec
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let body = PkBodyContext.resolved(weightKg: args.bodyWeightKg, sex: args.bodySex)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }

        let (customs, overrides, overridesMap, allSpecs) = try await mergedSpecs(store: store)
        let spec = PkCompoundCatalog.spec(args.compoundId, customCompounds: customs, overrides: overrides)
        let canonicalId = spec?.id ?? args.compoundId
        let overrideHL = overridesMap[canonicalId]

        let allDoses = try await store.listAllDoses()
        let matchedDoses = allDoses.filter {
            (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == canonicalId
        }.sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }

        let allNotes = try await store.listAllDoseNotes()
        let notesByDose = Dictionary(grouping: allNotes, by: \.doseId)

        let history = matchedDoses.map { d in
            let rowNotes = (notesByDose[d.id] ?? []).map {
                SessionNoteWire(id: $0.id, recordedAtEpochSec: $0.recordedAtEpochSec, text: $0.text)
            }
            return DoseHistoryRow(
                id: d.id,
                takenAtEpochSec: d.takenAtEpochSec,
                doseAmount: d.doseAmount,
                doseUnit: d.doseUnit,
                doseMg: d.doseMg,
                route: d.recordedRoute,
                formulation: d.formulation,
                fedState: d.fedState,
                doseUnknown: d.doseUnknown,
                note: d.note,
                injectionSite: d.injectionSite,
                programId: d.programId,
                lotId: d.lotId,
                presetId: d.presetId,
                sessionNotes: rowNotes
            )
        }

        let windowSec = Int64(max(1.0, args.curveWindowHours ?? 24.0) * 3_600.0)
        let curveStart = now - windowSec / 2
        let curveEnd = now + windowSec / 2
        let stepSec: Int64 = 900
        // This op evaluates doses over two windows: the curve, and (when the caller asks for the daily exposure) the days
        // it asks for, whose summary runs over every stored dose of the compound. The meal window covers both.
        let doseLookbackSec: Int64
        if let spec {
            doseLookbackSec = try PkSteadyState.recommendedLookbackSec(
                maxHalfLifeHours: max(24.0, spec.halfLifeHours ?? 0.0))
        } else {
            doseLookbackSec = 0
        }
        let nightWindow = args.nightsBack.map { back in
            DoseNights.window(endingOn: args.endDayIso.flatMap(PkLocalDate.init(iso:)) ?? DoseDueSlots.logicalDay(nowSec: now, zone: pkZone),
                              days: min(back, 366))
        }
        let startDayIso = nightWindow?.first?.description ?? args.startDayIso
        let endDayIso = nightWindow?.last?.description ?? args.endDayIso
        let exposureStart = startDayIso.flatMap(PkLocalDate.init(iso:))
            .map { pkZone.epochSec(ofLocalSeconds: $0.epochDay * 86_400) }
        let exposureEnd = endDayIso.flatMap(PkLocalDate.init(iso:))
            .map { pkZone.epochSec(ofLocalSeconds: ($0.epochDay + 1) * 86_400) }
        let allMeals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec,
            lookbackStart: min(curveStart, exposureStart ?? curveStart) &- doseLookbackSec,
            windowEnd: max(curveEnd, exposureEnd ?? curveEnd))

        let taken = try matchedDoses.map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }
        let reach = (min(curveStart, exposureStart ?? curveStart) &- doseLookbackSec)...max(curveEnd, exposureEnd ?? curveEnd)
        let leftOut = spec?.usable(taken.filter { reach.contains($0.takenAtEpochSec) }).leftOut
        let measured = spec?.usable(taken).doses.filter { $0.quantity.amount > 0 } ?? []

        var activeNow: Double?
        var clearBy: Int64?
        var curveFloats = Float32Samples([Float]())

        if let spec, GoosePkSampling.isDrawn(spec) {
            let pkDoses = measured.filter { spec.canSolve($0) && $0.takenAtEpochSec >= curveStart - doseLookbackSec }
            let past = pkDoses.filter { $0.takenAtEpochSec <= now }
            if !past.isEmpty || !taken.contains(where: { $0.takenAtEpochSec >= curveStart - doseLookbackSec && $0.takenAtEpochSec <= now }) {
                activeNow = 0
            }

            if !pkDoses.isEmpty {
                if !past.isEmpty {
                    let nowCurve = try PkEngine.evaluateCurve(
                        compound: spec, doses: past, startEpochSec: now, endEpochSec: now, stepSec: 60, bodyContext: body,
                        mealEpochsSec: allMeals
                    )
                    switch nowCurve {
                    case .systemicMass(let c):
                        activeNow = c.points.first?.centralCanonical ?? 0
                        clearBy = c.clearBelowThresholdEpochSec
                    case .ethanolBac(let c):
                        activeNow = c.points.first?.michaelisMentenGdL ?? 0
                        clearBy = c.clearedByEpochSec
                    case .phaseEnvelope(let c):
                        activeNow = (c.points.first?.centralCanonical ?? 0) * 100.0
                    default:
                        break
                    }
                }
                let spanCurve = try PkEngine.evaluateCurve(
                    compound: spec, doses: pkDoses, startEpochSec: curveStart, endEpochSec: curveEnd,
                    stepSec: stepSec, bodyContext: body, mealEpochsSec: allMeals, clearBelowThresholdCanonical: .none
                )
                switch spanCurve {
                case .systemicMass(let c):
                    curveFloats = Float32Samples(c.points.map { Float($0.centralCanonical) })
                case .ethanolBac(let c):
                    curveFloats = Float32Samples(c.points.map { Float($0.michaelisMentenGdL) })
                case .phaseEnvelope(let c):
                    curveFloats = Float32Samples(c.points.map { Float($0.centralCanonical * 100.0) })
                default:
                    break
                }
            }
        }

        let schedules = try await store.activeSchedules()
        let presets = try await store.listPresets(compoundId: canonicalId)
        let lots = try await store.listInventoryLots(compoundId: canonicalId, activeOnly: true)
        let supplyHistory = try await store.supplyHistory(schedules, nowEpochSec: now, zone: pkZone)
        // The vial this compound would be drawn from, by the rule of a due dose: each open one is asked for the dose its own draw is
        // for. With two that can give it none is named, because the user picks. The only one there is shown, whatever its state.
        let usable = try lots.flatMap { lot -> [DueDoseLot] in
            guard let dose = try LotSupplyEvaluator.supply(lot: lot, presets: presets, schedules: schedules, history: supplyHistory,
                                                           nowEpochSec: now, zone: pkZone).dose else { return [] }
            return DoseDueSlots.usableLots(compoundId: canonicalId, quantity: dose, route: .subcutaneous, lots: [lot], presets: presets,
                                           atSec: now, zone: pkZone)
        }
        let picked = DoseDueSlots.drawLot(among: usable)
        let shownLot = lots.first { $0.id == picked?.lotId } ?? (lots.count == 1 ? lots[0] : nil)
        let activeLotStatus = try shownLot.map {
            try lotStatusWire($0, presets: presets, schedules: schedules, doses: supplyHistory.doses, nowEpochSec: now, zone: pkZone)
        }
        let siteHistory = matchedDoses.compactMap(\.injectionSite)
        let routeForSite = spec?.defaultRoute ?? matchedDoses.compactMap(\.recordedRoute).first ?? .oral
        let recSite = InjectionSiteRotationAdvisor.recommendNextSite(
            route: routeForSite, uses: SiteUse.of(allDoses, zone: pkZone), nowEpochSec: now)?.recommendedSite

        let labMarkers = try await readWhoopLabMarkers(whoopDbPath: args.whoopDbPath)
        let panels = try await store.listBiomarkerPanels()
        let biomarkerDeltas = try BiomarkerBridge.computeIntervalDeltas(
            panels: panels, labMarkers: labMarkers, doses: allDoses, specs: allSpecs, schedules: schedules, zone: pkZone)
            .filter { $0.linkedCompoundId == canonicalId || $0.linkedCompoundId == nil }

        var dailyExposure: [DailyPkExposurePoint] = []
        if let spec, let startIso = startDayIso, let endIso = endDayIso,
           let sDate = PkLocalDate(iso: startIso), let eDate = PkLocalDate(iso: endIso), eDate.epochDay >= sDate.epochDay {
            let days = (sDate.epochDay...eDate.epochDay).map { PkLocalDate(epochDay: $0) }
            dailyExposure = try DailyPkExposurePoint.evaluate(
                compound: spec, doses: taken, days: days, zone: pkZone, mealEpochsSec: allMeals)
        }

        var nights: [DoseNights.Night]?
        let analysis: DoseDetailSnapshot?, nightCounts: [DoseNights.Count]?
        var daysNotLoaded: Bool? = nil, similarDaysLeftOut: Int? = nil
        let outcomes = if let nightWindow { try await nightOutcomes(nightWindow) } else { args.outcomes }
        if let outcomes, !outcomes.isEmpty {
            let endDate = endDayIso.flatMap(PkLocalDate.init(iso:)) ?? PkLocalDate(epochSec: now, zone: pkZone)
            let maxCount = outcomes.map(\.values.count).max() ?? 30
            let startDate = startDayIso.flatMap(PkLocalDate.init(iso:)) ?? endDate.plusDays(Int64(1 - maxCount))
            let doseTaken = Self.doseTaken(matchedDoses, startDate: startDate, count: maxCount, outcomes: outcomes, zone: pkZone)
            var hrvByDay: [String: Double] = [:], rhrByDay: [String: Double] = [:], sleepByDay: [String: Double] = [:], deepByDay: [String: Double] = [:]
            for outcome in outcomes {
                let key = outcome.key.lowercased()
                for k in 0..<min(maxCount, outcome.values.count) {
                    guard let v = outcome.values[k], v.isFinite else { continue }
                    let iso = startDate.plusDays(Int64(k)).description
                    switch key {
                    case "hrv": hrvByDay[iso] = v
                    case "rhr": rhrByDay[iso] = v
                    case "sleep": sleepByDay[iso] = v
                    case "deep_sleep": deepByDay[iso] = v
                    default: break
                    }
                }
            }
            let trendDays = (0..<maxCount).map { k -> TrendsInputs.Day in
                let iso = startDate.plusDays(Int64(k)).description
                return TrendsInputs.Day(dayIso: iso, hrvMs: hrvByDay[iso], restingHrBpm: rhrByDay[iso], sleepMinutes: sleepByDay[iso])
            }
            let gooseDoses = matchedDoses.map { toGooseDose($0, customs: customs, overrides: overridesMap) }
            var inputs = DoseDetailInputs(
                compoundId: canonicalId,
                startDayIso: startDate.description,
                doseTaken: doseTaken,
                outcomes: outcomes,
                behaviours: args.behaviours ?? [],
                sleepCovariateKey: args.sleepCovariateKey,
                customCompounds: customs,
                dailyExposure: dailyExposure,
                biomarkerDeltas: biomarkerDeltas,
                activeLot: activeLotStatus,
                siteHistory: siteHistory
            )
            // Without a store the nights are sample data, and there is nobody to ask.
            if let reader = ShadowSession.reader { await inputs.askDaysLeftOut(reader: reader) }
            if inputs.daysLeftOutUnread { daysNotLoaded = true }
            let similar = SimilarDayMatchSummary.find(
                compoundId: canonicalId, doses: gooseDoses, days: trendDays, zone: pkZone, customCompounds: customs,
                deepMinByDay: deepByDay, maxMatches: PkSimilarDayMatcher.defaultMaxMatches, leavingOut: inputs.leavingOut)
            (inputs.similarDays, similarDaysLeftOut) = (similar.matches, similar.leftOut)
            analysis = try DoseDetailSnapshot.build(inputs)
            nightCounts = inputs.nightCounts
            nights = inputs.nights
        } else {
            analysis = nil
            nightCounts = nil
        }

        return DoseDetailResponse(
            compoundId: canonicalId,
            displayName: try await store.compoundName(canonicalId),
            displayUnitLabel: spec.map(GoosePkSampling.displayUnitLabel) ?? "mg",
            halfLifeHours: spec?.halfLifeHours,
            overrideHalfLifeHours: overrideHL,
            activeNowCanonical: activeNow,
            dosesLeftOut: leftOut,
            clearBelowEpochSec: clearBy,
            curveStartEpochSec: curveStart,
            curveEndEpochSec: curveEnd,
            curveStepSec: stepSec,
            curveSamples: curveFloats,
            nights: nights,
            history: history,
            analysis: analysis,
            activeLot: activeLotStatus,
            siteHistory: siteHistory,
            recommendedSite: recSite,
            biomarkerDeltas: biomarkerDeltas,
            nightCounts: nightCounts,
            similarDaysLeftOut: similarDaysLeftOut,
            daysNotLoaded: daysNotLoaded,
            weightAssumed: spec.flatMap { body.weightAssumed(for: [$0]) }
        )
    }

    // MARK: - biohack.dueGroups

    struct DueGroupsArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct DueGroupsResponse: Encodable {
        struct LotWire: Encodable {
            let compoundId: String
            let lotId: String
            let label: String
            let remainingAmount: Double
            let unitLabel: String
            let remainingDoses: Int?
            let u100UnitsPerDose: Double?
            let isExpired: Bool
            let isLow: Bool
            let isEmpty: Bool
            let depletionDayIso: String?
            /// The dose this vial's draw is for, that draw, and the doses left with what stops them (`VialSupply`).
            let supply: VialSupplyWire
        }

        /// One open slot of the day: its time, whether it is due yet, and its vials. `drawLot` is the vial to show on the card
        /// and to send back in `biohack.takeDue` `lotDecisions`. It is absent when there is no vial, and when there is more
        /// than one: then the wearer picks from `usableLots`.
        struct SlotWire: Encodable {
            let slotKey: String
            let scheduleId: String
            let dueAtEpochSec: Int64
            let phase: DoseSlotPhase
            /// The step it is a dose of. It goes back with a dose logged for it, because a titration counts its doses by step.
            /// `scheduleStates` has the step of today, and a dose of last night can be of the step before.
            let stepIndex: Int
            let drawLot: DueDoseLot?
            let usableLots: [DueDoseLot]
            /// A dose logged by hand that may have been this one. Ask once, and answer with `biohack.answerNearDose`.
            let nearDose: NearDose?
            /// What was logged of this compound by hand and fills no slot, for the card to say before a Take. The same list as in
            /// `biohack.daySlots`.
            let loggedByHand: [NearDose]
            /// When the reminder comes again, for a dose that is due and snoozed (`biohack.snooze`). It is still due.
            let snoozedUntilEpochSec: Int64?
        }

        let dayIso: String
        let dueGroups: [GooseDueGroupSummary]
        /// How many of `slots` are due now, the overdue ones among them. One that is still to come is only in `comingUpCount`.
        let dueCount: Int
        let overdueCount: Int
        let comingUpCount: Int
        /// When a phase or a count next changes on its own. A screen that stays open asks again then, and works no phase out
        /// from the clock.
        let wakeAtEpochSec: Int64?
        let activeLotStatuses: [LotWire]
        let slots: [SlotWire]
        /// The step, phase and cycle day every active schedule is in today, due or not.
        let scheduleStates: [ScheduleState]
        /// The schedules that cannot be read. A dose of theirs may be due and is in none of the lists above, so a page says so.
        let unreadable: [String]
    }

    private static func dueGroups(_ args: DueGroupsArgs) async throws -> DueGroupsResponse {
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let state = try await DoseDueSlots.resolve(store: store, nowSec: args.nowEpochSec, zone: pkZone)
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: true)
        let presets = try await store.listPresets(compoundId: nil)
        let schedules = try await store.activeSchedules()
        let history = try await store.supplyHistory(schedules, nowEpochSec: args.nowEpochSec, zone: pkZone)

        let lotWires = try lots.map { lot -> DueGroupsResponse.LotWire in
            let st = try LotSupplyEvaluator.evaluate(
                lot: lot, presets: presets, schedules: schedules, doses: history.doses, nowEpochSec: args.nowEpochSec, zone: pkZone,
                skippedSlotKeys: history.skippedSlotKeys)
            return DueGroupsResponse.LotWire(
                compoundId: lot.compoundId, lotId: lot.id, label: lot.label,
                remainingAmount: lot.remainingAmount, unitLabel: lot.unitLabel,
                remainingDoses: st.remainingDoses, u100UnitsPerDose: st.u100UnitsPerDose,
                isExpired: st.isExpired, isLow: st.isLow, isEmpty: st.isEmpty, depletionDayIso: st.depletionDayIso,
                supply: VialSupplyWire(lot, try LotSupplyEvaluator.supply(
                    lot: lot, presets: presets, schedules: schedules, history: history, nowEpochSec: args.nowEpochSec, zone: pkZone), note: nil))
        }

        let groupSummaries = GooseDueGroupSummary.from(state: state)

        let slots = state.due.map { dose in
            DueGroupsResponse.SlotWire(
                slotKey: dose.slotKey, scheduleId: dose.scheduleId, dueAtEpochSec: dose.dueAtSec,
                phase: dose.phase(nowSec: args.nowEpochSec), stepIndex: dose.stepIndex, drawLot: dose.drawLot, usableLots: dose.usableLots,
                nearDose: dose.nearDose, loggedByHand: dose.loggedByHand, snoozedUntilEpochSec: dose.snoozedUntilSec)
        }

        let today = DoseDueSlots.logicalDay(nowSec: args.nowEpochSec, zone: pkZone)
        let states = schedules.compactMap { ScheduleProgress(schedule: $0, doses: history.doses, zone: pkZone).state(on: today) }

        let counts = state.counts(nowSec: args.nowEpochSec)
        return DueGroupsResponse(dayIso: state.dayIso, dueGroups: groupSummaries, dueCount: counts.due, overdueCount: counts.overdue,
                                 comingUpCount: counts.comingUp, wakeAtEpochSec: state.wakeAtSec,
                                 activeLotStatuses: lotWires, slots: slots, scheduleStates: states, unreadable: state.unreadable)
    }

    // MARK: - biohack.doorBundle

    struct DoorBundleArgs: Decodable {
        let dbPath: String?
        let whoopDbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let todayIso: String
        let calendarBackDays: Int?
        let calendarAheadDays: Int?
    }

    struct DoorBundleResponse: Encodable {
        let dayIso: String
        let dueGroups: [GooseDueGroupSummary]
        let activeLotAlerts: [LotSupplyAlert]
        let inventoryLots: [InventoryLotStatus]
        let stackRecipes: [GooseStackRecipeSummary]
        let programs: [ProgramSummary]
        let programRollups: [ProgramRollupSnapshot]
        let adherenceSummary: AdherenceCalendarSnapshot
        let siteRecommendations: [String: InjectionSite]
    }

    /// Batched Door 1/2/3 live projection: opens `goose_biohack.sqlite` once (`defer { closeBeforeAnswering(store) }`)
    /// and reads `WhoopStore` via `resolveWhoopStore` without invoking Kotlin `CoreRead.*` under `BiohackFileGate`.
    private static func doorBundle(_ args: DoorBundleArgs) async throws -> DoorBundleResponse {
        let now = args.nowEpochSec
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }

        let (customs, _, overridesMap, allSpecs) = try await mergedSpecs(store: store)
        let allSchedules = try await store.listSchedules()
        let activeSchedules = allSchedules.filter(\.active)
        let dueState = try await DoseDueSlots.resolve(store: store, nowSec: now, zone: pkZone)
        let lots = try await store.listInventoryLots(compoundId: nil, activeOnly: false)
        let presets = try await store.listPresets(compoundId: nil)
        let recipes = try await store.listStackRecipes(activeOnly: true)
        let programs = try await store.listPrograms(activeOnly: false)
        let allDoses = try await store.listAllDoses()
        let recoveries = try await store.recoveries()
        let trials = try await store.listTrials()
        let evidence = try await store.listEvidence()
        let panels = try await store.listBiomarkerPanels()

        let todayDate = PkLocalDate(iso: args.todayIso) ?? DoseDueSlots.logicalDay(nowSec: now, zone: pkZone)
        let backDays = max(0, args.calendarBackDays ?? 83)
        let aheadDays = max(0, args.calendarAheadDays ?? 6)
        let calFromDate = todayDate.plusDays(-Int64(backDays))
        let calToDate = todayDate.plusDays(Int64(aheadDays))
        let calFromIso = calFromDate.description
        let calToIso = calToDate.description

        let calStartEpoch = pkZone.epochSec(ofLocalSeconds: calFromDate.epochDay * 86_400)
        let lookbackHours = resolvedMaxLookbackHours(requested: nil, specs: allSpecs, schedules: activeSchedules)
        let doseLookbackSec = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: lookbackHours)
        let meals = try await mealsForDoseWindow(
            store: store, requested: nil, lookbackStart: calStartEpoch &- doseLookbackSec, windowEnd: now)

        let logged = allDoses.map(ScheduleDose.init)
        let lotStatuses = try lots.map {
            try lotStatusWire($0, presets: presets, schedules: activeSchedules, doses: logged, nowEpochSec: now, zone: pkZone)
        }
        let dueGroups = GooseDueGroupSummary.from(state: dueState, lots: lotStatuses)
        let activeLotAlerts = LotSupplyAlert.from(lotStatuses)
        let stackRecipes = recipes.map(GooseStackRecipeSummary.init)

        // Calendar history includes doses before a pause. DoseDueSlots.placed applies the
        // journal's recorded pause spans, including closed spans after a resume.
        let suppressions = try await store.listFoodSuppressions()
        let adherenceRaw = try AdherenceCalendarEvaluator.evaluate(
            schedules: allSchedules, doses: allDoses, recoveries: recoveries,
            fromDayIso: calFromIso, toDayIso: calToIso, todayIso: todayDate.description,
            nowEpochSec: now, zone: pkZone,
            skippedSlotKeys: DoseDueSlots.skippedSlotKeys(suppressions, schedules: allSchedules, zone: pkZone))
        let adherenceSummary = AdherenceCalendarSnapshot(adherenceRaw, fromDayIso: calFromIso, toDayIso: calToIso)

        var siteRecommendations: [String: InjectionSite] = [:]
        var rotatingSpecs: [String: (PkCompoundSpec, Route)] = [:]
        for sched in activeSchedules {
            if let spec = GoosePkSampling.resolveSpec(sched.compoundId, customCompounds: customs),
               InjectionSiteRotationAdvisor.requiresRotation(route: sched.route) {
                rotatingSpecs[spec.id] = (spec, sched.route)
            }
        }
        for dose in allDoses where dose.injectionSite != nil && dose.takenAtEpochSec <= now {
            if let spec = GoosePkSampling.resolveSpec(dose.compoundId, customCompounds: customs),
               InjectionSiteRotationAdvisor.requiresRotation(route: spec.defaultRoute),
               rotatingSpecs[spec.id] == nil {
                rotatingSpecs[spec.id] = (spec, spec.defaultRoute)
            }
        }
        let siteUses = SiteUse.of(allDoses, zone: pkZone)
        for (compoundId, (_, route)) in rotatingSpecs {
            if let rec = InjectionSiteRotationAdvisor.recommendNextSite(route: route, uses: siteUses, nowEpochSec: now) {
                siteRecommendations[compoundId] = rec.recommendedSite
            }
        }

        let skipped = DoseDueSlots.skippedSlotKeys(suppressions, schedules: activeSchedules, zone: pkZone)
        var rollups: [ProgramRollupSnapshot] = []
        var badgeByProgramId: [String: String] = [:]
        if !programs.isEmpty {
            let baselineStarts = programs.compactMap {
                PkLocalDate(iso: $0.startDayIso)?.plusDays(-Int64(ProgramResponseRollup.defaultBaselineDays + 2)).description
            }
            let queryFrom = baselineStarts.min() ?? todayDate.plusDays(-Int64(ProgramResponseRollup.defaultBaselineDays + 2)).description
            let queryTo = todayDate.description
            let whoopData = try await readWhoopDataForRollup(
                whoopDbPath: args.whoopDbPath, queryFrom: queryFrom, queryTo: queryTo)
            let mergedPanels = BiomarkerBridge.mergeUnitSafe(panels: panels, labMarkers: whoopData.labMarkers)
            let sortedPrograms = programs.sorted {
                $0.startDayIso == $1.startDayIso ? $0.id < $1.id : $0.startDayIso > $1.startDayIso
            }
            for program in sortedPrograms {
                let linkedTrial = program.trialId.flatMap { tid in trials.first { $0.protocolSpec.trialId == tid } }
                guard let summary = try? ProgramResponseRollup.evaluate(
                    program: program, schedules: allSchedules, doses: allDoses, compoundSpecs: allSpecs,
                    metrics: whoopData.metrics, bodyWeights: whoopData.weights, biomarkerPanels: mergedPanels,
                    trial: linkedTrial, evidence: evidence, todayIso: todayDate.description,
                    nowEpochSec: now, zone: pkZone, baselineDays: ProgramResponseRollup.defaultBaselineDays,
                    leavingOut: whoopData.leavingOut, skippedSlotKeys: skipped)
                else { continue }
                if let badge = summary.trialStatusBadge { badgeByProgramId[program.id] = badge }
                let startDate = PkLocalDate(iso: program.startDayIso) ?? todayDate
                let bioStart = startDate.plusDays(-30)
                let bioEnd = todayDate.plusDays(7)
                let relevantPanels = panels.filter {
                    guard let d = PkLocalDate(iso: $0.date) else { return false }
                    return d.epochDay >= bioStart.epochDay && d.epochDay <= bioEnd.epochDay
                }
                let bioInterval = (try? BiomarkerBridge.computeIntervalDeltas(
                    panels: relevantPanels, labMarkers: whoopData.labMarkers, doses: allDoses,
                    specs: allSpecs, schedules: allSchedules, zone: pkZone)) ?? []
                rollups.append(ProgramRollupSnapshot(summary, biomarkerDeltas: bioInterval))
            }
        }

        let programSummaries = programs.map { p in
            ProgramSummary.build(
                program: p, schedules: allSchedules, doses: allDoses, specs: allSpecs,
                customCompounds: customs, compoundOverrides: overridesMap, recoveries: recoveries,
                mealEpochsSec: meals, todayIso: todayDate.description, nowEpochSec: now,
                zone: pkZone, trialStatusBadge: badgeByProgramId[p.id], skippedSlotKeys: skipped)
        }

        return DoorBundleResponse(
            dayIso: dueState.dayIso,
            dueGroups: dueGroups,
            activeLotAlerts: activeLotAlerts,
            inventoryLots: lotStatuses,
            stackRecipes: stackRecipes,
            programs: programSummaries,
            programRollups: rollups,
            adherenceSummary: adherenceSummary,
            siteRecommendations: siteRecommendations
        )
    }

    /// `leavingOut` are the rest and sick days of the same store, nil when they could not be read.
    private static func readWhoopDataForRollup(
        whoopDbPath: String?,
        queryFrom: String,
        queryTo: String
    ) async throws -> (metrics: [WearableDayObservationInput], weights: [BodyWeightDaySample], labMarkers: [LabMarkerBridgeInput],
                       leavingOut: Set<String>?) {
        if let whoop = try await resolveWhoopStore(whoopDbPath: whoopDbPath) {
            let registry = whoop.deviceRegistry
            let registered = try registry.all()
            let registeredIds = registered.map(\.id)
            let wearer = StoreReader(store: whoop, activeDeviceId: try registry.activeDeviceId() ?? ShadowSession.activeDeviceId,
                                     registeredWhoopIds: registered.filter(SourceIdentity.isWhoop).map(\.id))
            let metricCandidates = (wearer.sourceIDs(for: .raw) + wearer.sourceIDs(for: .computed)).map(\.value)
            var byDay: [String: WearableDayObservationInput] = [:]
            for dev in metricCandidates {
                let rows = (try? await whoop.dailyMetrics(deviceId: dev, from: queryFrom, to: queryTo)) ?? []
                for r in rows where byDay[r.day] == nil {
                    byDay[r.day] = WearableDayObservationInput(
                        dayIso: r.day,
                        recoveryPct: r.recovery,
                        restingHrBpm: r.restingHr.map(Double.init),
                        hrvMs: r.avgHrv,
                        deepSleepMin: r.deepMin,
                        remSleepMin: r.remMin,
                        totalSleepMin: r.totalSleepMin
                    )
                }
            }
            let metrics = byDay.keys.sorted().compactMap { byDay[$0] }
            let weightCandidates = Array(Set(
                metricCandidates + registeredIds + [WhoopStore.noopWeightSourceId, WhoopStore.labBookSourceId]
            ).filter { !$0.isEmpty }).sorted()
            var weightSamples: [BodyWeightDaySample] = []
            for dev in weightCandidates {
                if let ws = try? await whoop.bodyWeights(deviceId: dev, from: queryFrom, to: queryTo), !ws.isEmpty {
                    weightSamples += ws.map { BodyWeightDaySample(dayIso: $0.day, weightKg: $0.weightKg) }
                }
            }
            let labMarkers = try await readWhoopLabMarkers(whoopStore: whoop)
            return (metrics, weightSamples, labMarkers,
                    try? await CoreRead.daysLeftOut(from: queryFrom, to: queryTo, reader: wearer))
        } else if let reader = ShadowSession.reader {
            let rows = await CoreRead.dailyRows(from: queryFrom, to: queryTo, reader: reader)
            let metrics = rows.map { r in
                WearableDayObservationInput(
                    dayIso: r.day, recoveryPct: r.recovery, restingHrBpm: r.restingHr.map(Double.init),
                    hrvMs: r.avgHrv, deepSleepMin: r.deepMin, remSleepMin: r.remMin, totalSleepMin: r.totalSleepMin)
            }
            return (metrics, [], [], try? await CoreRead.daysLeftOut(from: queryFrom, to: queryTo, reader: reader))
        }
        return ([], [], [], [])
    }

    // MARK: - biohack.programHorizon

    struct ProgramHorizonArgs: Decodable {
        let dbPath: String?
        let programId: String?
        let scheduleId: String?
        let fromDayIso: String
        let toDayIso: String
        let nowEpochSec: Int64?
        let stepSec: Int64?
        let zone: GooseZoneRecord?
    }

    struct ProgramHorizonResponse: Encodable {
        struct PlannedDoseWire: Encodable {
            let id: String
            let scheduleId: String
            let compoundId: String
            let dayIso: String
            let epochSec: Int64
            let stepIndex: Int
            let stepLabel: String
            let amount: Double
            let unit: DoseUnit
            let route: Route
        }

        struct CurvePointWire: Encodable {
            let epochSec: Int64
            let centralCanonical: Double
            let isProjected: Bool
        }

        struct DayBandWire: Encodable {
            let dayIso: String
            let kind: String
            let stepIndex: Int?
            let stepLabel: String?
            let plannedDoseCanonical: Double
            let peakCanonical: Double?
            let troughCanonical: Double?
        }

        struct ScheduleHorizonWire: Encodable {
            let scheduleId: String
            let compoundId: String
            let displayUnit: DoseUnit
            /// Absent when there is no level in the whole window (`curvePoints` is empty).
            let overallPeakCanonical: Double?
            let overallTroughCanonical: Double?
            /// The doses taken that are in no level here. They count as taken all the same.
            let dosesLeftOut: DosesLeftOut?
            let plannedDoses: [PlannedDoseWire]
            let curvePoints: [CurvePointWire]
            let days: [DayBandWire]
        }

        let programId: String?
        let fromDayIso: String
        let toDayIso: String
        let adherence7dPct: Double?
        let adherence28dPct: Double?
        let programAdherencePct: Double?
        /// What each share is of. With too few doses due there is no share, and a page prints the two counts.
        let scope7d: AdherenceScopeWindow?
        let scope28d: AdherenceScopeWindow?
        let scopeProgram: AdherenceScopeWindow?
        let schedules: [ScheduleHorizonWire]
    }

    private static func programHorizon(_ args: ProgramHorizonArgs) async throws -> ProgramHorizonResponse {
        guard let fromDate = PkLocalDate(iso: args.fromDayIso),
              let toDate = PkLocalDate(iso: args.toDayIso),
              fromDate.epochDay <= toDate.epochDay else {
            throw GooseSnapshotError.invalid("fromDayIso/toDayIso")
        }
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let fromEpoch = DoseDueSlots.logicalDayWindow(fromDate, zone: pkZone).start
        let toEpoch = DoseDueSlots.logicalDayWindow(toDate, zone: pkZone).end - 1
        let asOf = args.nowEpochSec ?? min(toEpoch, fromEpoch + 86_400)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: asOf)
        defer { closeBeforeAnswering(store) }

        let (customs, _, overridesMap, allSpecs) = try await mergedSpecs(store: store)
        let allSchedules = try await store.activeSchedules()
        let filteredSchedules = allSchedules.filter { s in
            if let sid = args.scheduleId { return s.id == sid }
            if let pid = args.programId { return s.programId == pid }
            return true
        }
        let lookbackHours = resolvedMaxLookbackHours(requested: nil, specs: allSpecs, schedules: filteredSchedules)
        let doseLookbackSec = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: lookbackHours)
        let rawDoses = try await store.dosesForWindowWithLookback(
            startEpochSec: fromEpoch, endEpochSec: max(toEpoch, asOf), maxHalfLifeHours: lookbackHours)
        // The planned doses `PkHorizonEngine` projects all fall at or before `toEpoch`, so this window holds them too.
        let meals = try await mealsForDoseWindow(
            store: store, requested: nil,
            lookbackStart: fromEpoch &- doseLookbackSec, windowEnd: max(toEpoch, asOf))
        let recoveries = try await store.recoveries()
        let todayIso = DoseDueSlots.logicalDay(nowSec: asOf, zone: pkZone).description

        let skipped = DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: allSchedules, zone: pkZone)
        let adherence = try AdherenceCalendarEvaluator.evaluate(
            schedules: allSchedules,
            doses: try await store.slotDoses(allSchedules, from: fromDate, to: toDate, nowSec: args.nowEpochSec ?? .max, zone: pkZone),
            recoveries: recoveries, fromDayIso: args.fromDayIso, toDayIso: args.toDayIso, todayIso: todayIso,
            nowEpochSec: args.nowEpochSec, zone: pkZone, skippedSlotKeys: skipped,
            only: Set(filteredSchedules.map(\.id)))

        let stepSec = max(900, args.stepSec ?? 3_600)
        var scheduleWires: [ProgramHorizonResponse.ScheduleHorizonWire] = []
        for sched in filteredSchedules {
            guard let spec = allSpecs.first(where: { $0.id.caseInsensitiveCompare(sched.compoundId) == .orderedSame })
                ?? GoosePkSampling.resolveSpec(sched.compoundId, customCompounds: customs) else { continue }
            let confirmed = try rawDoses.filter {
                GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id == spec.id
            }.map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }

            guard let eval = try PkHorizonEngine.evaluateHorizon(
                compound: spec, confirmedDoses: confirmed, schedule: sched, running: allSchedules, skippedSlotKeys: skipped,
                startEpochSec: fromEpoch, endEpochSec: toEpoch, asOfEpochSec: asOf,
                stepSec: stepSec, mealEpochsSec: meals, zone: pkZone) else { continue }

            scheduleWires.append(ProgramHorizonResponse.ScheduleHorizonWire(
                scheduleId: sched.id,
                compoundId: eval.compoundId,
                displayUnit: eval.displayUnit,
                overallPeakCanonical: eval.points.isEmpty ? nil : eval.overallPeakCanonical,
                overallTroughCanonical: eval.points.isEmpty ? nil : eval.overallTroughCanonical,
                dosesLeftOut: eval.dosesLeftOut,
                plannedDoses: eval.plannedDoses.map {
                    ProgramHorizonResponse.PlannedDoseWire(
                        id: $0.id, scheduleId: $0.scheduleId, compoundId: $0.compoundId,
                        dayIso: $0.dayIso, epochSec: $0.epochSec, stepIndex: $0.stepIndex,
                        stepLabel: $0.stepLabel, amount: $0.quantity.amount, unit: $0.quantity.unit, route: $0.route)
                },
                curvePoints: eval.points.map {
                    ProgramHorizonResponse.CurvePointWire(epochSec: $0.epochSec, centralCanonical: $0.centralCanonical, isProjected: $0.isProjected)
                },
                days: eval.days.map {
                    ProgramHorizonResponse.DayBandWire(
                        dayIso: $0.dayIso, kind: $0.kind.rawValue, stepIndex: $0.stepIndex, stepLabel: $0.stepLabel,
                        plannedDoseCanonical: $0.plannedDoseCanonical, peakCanonical: $0.peakCanonical, troughCanonical: $0.troughCanonical)
                }
            ))
        }

        return ProgramHorizonResponse(
            programId: args.programId,
            fromDayIso: args.fromDayIso,
            toDayIso: args.toDayIso,
            adherence7dPct: adherence.adherence7dPct,
            adherence28dPct: adherence.adherence28dPct,
            programAdherencePct: adherence.programAdherencePct,
            scope7d: adherence.scope7d,
            scope28d: adherence.scope28d,
            scopeProgram: adherence.scopeProgram,
            schedules: scheduleWires
        )
    }

    // MARK: - biohack.programResponseRollup

    struct ProgramResponseRollupArgs: Decodable {
        let dbPath: String?
        let biohackDbPath: String?
        let whoopDbPath: String?
        let programId: String
        let todayIso: String?
        let nowEpochSec: Int64
        let zone: GooseZoneRecord?
        let baselineDays: Int?
    }

    struct ProgramResponseRollupWire: Encodable {
        struct DeltaWire: Encodable {
            let baselineMean: Double?
            let baselineMedian: Double?
            let baselineIqr: Double?
            let onProgramMean: Double?
            let onProgramMedian: Double?
            let onProgramIqr: Double?
            let deltaMean: Double?
            let baselineSampleCount: Int
            let onProgramSampleCount: Int
            /// The fewest readings of each side. A side with fewer has its count and no number.
            let baselineNeeded: Int, onProgramNeeded: Int
            let isAbstained: Bool

            init(_ m: MetricDeltaSummary) {
                baselineMean = m.baselineMean
                baselineMedian = m.baselineMedian
                baselineIqr = m.baselineIqr
                onProgramMean = m.onProgramMean
                onProgramMedian = m.onProgramMedian
                onProgramIqr = m.onProgramIqr
                deltaMean = m.deltaMean
                baselineSampleCount = m.baselineSampleCount
                onProgramSampleCount = m.onProgramSampleCount
                baselineNeeded = m.baselineNeeded
                onProgramNeeded = m.onProgramNeeded
                isAbstained = m.isAbstained
            }
        }

        struct StepWire: Encodable {
            let stepIndex: Int
            let stepLabel: String
            let daysInPhase: Int
            let dosesTaken: Int
            let dosesPlanned: Int
            let adherencePct: Double?
            let meanActualDoseCanonical: Double?
            let meanPeakExposure: Double?
            let meanTroughExposure: Double?
            let rhrDelta: DeltaWire
            let hrvDelta: DeltaWire
            let recoveryDelta: DeltaWire
            let deepDelta: DeltaWire
            let remDelta: DeltaWire
            let bodyWeightKgDelta: DeltaWire
        }

        let programId: String
        let title: String
        let startDayIso: String
        let endDayIso: String?
        let preProgramBaselineDays: Int
        let onProgramMetricDays: Int
        let progressBanner: String?
        let dosesTaken: Int
        let dosesPlanned: Int
        let adherencePct: Double?
        let overallRhrDelta: DeltaWire
        let overallHrvDelta: DeltaWire
        let overallRecoveryDelta: DeltaWire
        let overallDeepDelta: DeltaWire
        let overallRemDelta: DeltaWire
        let overallStressDelta: DeltaWire
        let bodyWeightKgDelta: DeltaWire
        let stepRollups: [StepWire]
        let biomarkerDeltas: [BiomarkerIntervalSummary]
        let trialStatusBadge: String?
        let trialState: String?
        /// The doses of the program's compound that are in none of its levels and means. They count as taken all the same.
        let dosesLeftOut: DosesLeftOut?
    }

    private static func programResponseRollup(_ args: ProgramResponseRollupArgs) async throws -> ProgramResponseRollupWire {
        let now = args.nowEpochSec
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let storePath = args.biohackDbPath ?? args.dbPath
        let store = try openReadOnlyStore(dbPath: storePath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }
        guard let program = try await store.getProgram(args.programId) else {
            throw GooseSnapshotError.invalid("programId not found: \(args.programId)")
        }

        let (_, _, _, allSpecs) = try await mergedSpecs(store: store)
        let schedules = try await store.listSchedules()
        let doses = try await store.listAllDoses()
        let trials = try await store.listTrials()
        let linkedTrial = program.trialId.flatMap { tid in trials.first { $0.protocolSpec.trialId == tid } }
        let evidence = try await store.listEvidence()
        let todayIso = args.todayIso ?? DoseDueSlots.logicalDay(nowSec: now, zone: pkZone).description

        let startDate = PkLocalDate(iso: program.startDayIso) ?? PkLocalDate(epochSec: now, zone: pkZone)
        let baselineDays = max(1, args.baselineDays ?? ProgramResponseRollup.defaultBaselineDays)
        let queryFrom = startDate.plusDays(-Int64(baselineDays + 2)).description
        let queryTo = todayIso

        let (metricInputs, weightSamples, labMarkers, leavingOut) = try await readWhoopDataForRollup(
            whoopDbPath: args.whoopDbPath, queryFrom: queryFrom, queryTo: queryTo)

        let panels = try await store.listBiomarkerPanels()
        let mergedPanels = BiomarkerBridge.mergeUnitSafe(panels: panels, labMarkers: labMarkers)
        let summary = try ProgramResponseRollup.evaluate(
            program: program, schedules: schedules, doses: doses, compoundSpecs: allSpecs,
            metrics: metricInputs, bodyWeights: weightSamples, biomarkerPanels: mergedPanels,
            trial: linkedTrial, evidence: evidence, todayIso: todayIso, nowEpochSec: now, zone: pkZone,
            baselineDays: baselineDays, leavingOut: leavingOut,
            skippedSlotKeys: DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: schedules, zone: pkZone))

        let bioStart = startDate.plusDays(-30)
        let bioEnd = (PkLocalDate(iso: todayIso) ?? startDate).plusDays(7)
        let relevantPanels = panels.filter {
            guard let d = PkLocalDate(iso: $0.date) else { return false }
            return d.epochDay >= bioStart.epochDay && d.epochDay <= bioEnd.epochDay
        }
        let bioInterval = try BiomarkerBridge.computeIntervalDeltas(
            panels: relevantPanels, labMarkers: labMarkers, doses: doses, specs: allSpecs, schedules: schedules, zone: pkZone)

        return ProgramResponseRollupWire(
            programId: summary.programId,
            title: summary.title,
            startDayIso: summary.startDayIso,
            endDayIso: summary.endDayIso,
            preProgramBaselineDays: summary.preProgramBaselineDays,
            onProgramMetricDays: summary.onProgramMetricDays,
            progressBanner: summary.progressBanner,
            dosesTaken: summary.dosesTaken,
            dosesPlanned: summary.dosesPlanned,
            adherencePct: summary.adherencePct,
            overallRhrDelta: .init(summary.overallRhrDelta),
            overallHrvDelta: .init(summary.overallHrvDelta),
            overallRecoveryDelta: .init(summary.overallRecoveryDelta),
            overallDeepDelta: .init(summary.overallDeepDelta),
            overallRemDelta: .init(summary.overallRemDelta),
            overallStressDelta: .init(summary.overallStressDelta),
            bodyWeightKgDelta: .init(summary.bodyWeightKgDelta),
            stepRollups: summary.stepRollups.map { s in
                ProgramResponseRollupWire.StepWire(
                    stepIndex: s.stepIndex, stepLabel: s.stepLabel, daysInPhase: s.daysInPhase,
                    dosesTaken: s.dosesTaken, dosesPlanned: s.dosesPlanned, adherencePct: s.adherencePct,
                    meanActualDoseCanonical: s.meanActualDoseCanonical, meanPeakExposure: s.meanPeakExposure,
                    meanTroughExposure: s.meanTroughExposure, rhrDelta: .init(s.rhrDelta), hrvDelta: .init(s.hrvDelta),
                    recoveryDelta: .init(s.recoveryDelta), deepDelta: .init(s.deepDelta), remDelta: .init(s.remDelta),
                    bodyWeightKgDelta: .init(s.bodyWeightKgDelta))
            },
            biomarkerDeltas: bioInterval,
            trialStatusBadge: summary.trialStatusBadge,
            trialState: summary.trialState?.rawValue,
            dosesLeftOut: summary.dosesLeftOut
        )
    }

    // MARK: - biohack.adherenceCalendar

    struct AdherenceCalendarArgs: Decodable {
        let dbPath: String?
        let programId: String?
        let scheduleId: String?
        let fromDayIso: String
        let toDayIso: String
        let todayIso: String?
        let nowEpochSec: Int64
        let zone: GooseZoneRecord?
    }

    struct AdherenceCalendarResponse: Encodable {
        struct DayWire: Encodable {
            let dayIso: String
            let stateCode: String
            let dueCount: Int
            let takenCount: Int
            /// Of the taken ones. Then those that were skipped, and those that can still be taken. The rest were missed.
            let lateCount: Int
            let skippedCount: Int
            let openCount: Int
            let unscheduledCount: Int
            /// What was logged by hand beside the day's due doses and fills none of them, each once.
            let loggedByHand: [NearDose]
            let meanTimingDeltaMinutes: Double?
            let sitesUsed: [InjectionSite]
            let titrationStepUpLabel: String?
        }

        let fromDayIso: String
        let toDayIso: String
        let adherence7dPct: Double?
        let adherence28dPct: Double?
        let adherence90dPct: Double?
        let programAdherencePct: Double?
        let scope7d: AdherenceScopeWindow?
        let scope28d: AdherenceScopeWindow?
        let scope90d: AdherenceScopeWindow?
        let scopeProgram: AdherenceScopeWindow?
        let totalDueItems: Int
        let totalTakenItems: Int
        let completeDays: Int
        let partialDays: Int
        let missedDays: Int
        let cycleOffDays: Int
        let washoutDays: Int
        let meanAbsTimingDeltaMinutes: Double?
        /// How many doses that mean is of.
        let timedDoseCount: Int
        let days: [DayWire]
    }

    private static func adherenceCalendar(_ args: AdherenceCalendarArgs) async throws -> AdherenceCalendarResponse {
        let now = args.nowEpochSec
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }
        let allSchedules = try await store.listSchedules()
        let filtered = allSchedules.filter { s in
            if let sid = args.scheduleId { return s.id == sid }
            if let pid = args.programId { return s.programId == pid }
            return true
        }
        guard let fromDate = PkLocalDate(iso: args.fromDayIso), let toDate = PkLocalDate(iso: args.toDayIso), fromDate <= toDate else {
            throw GooseSnapshotError.invalid("fromDayIso/toDayIso")
        }
        let doses = try await store.slotDoses(allSchedules, from: fromDate, to: toDate, nowSec: now, zone: pkZone)
        let recoveries = try await store.recoveries()
        let todayIso = args.todayIso ?? DoseDueSlots.logicalDay(nowSec: now, zone: pkZone).description

        let summary = try AdherenceCalendarEvaluator.evaluate(
            schedules: allSchedules, doses: doses, recoveries: recoveries,
            fromDayIso: args.fromDayIso, toDayIso: args.toDayIso, todayIso: todayIso, nowEpochSec: now, zone: pkZone,
            skippedSlotKeys: DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: allSchedules, zone: pkZone),
            only: Set(filtered.map(\.id)))

        return AdherenceCalendarResponse(
            fromDayIso: args.fromDayIso, toDayIso: args.toDayIso,
            adherence7dPct: summary.adherence7dPct, adherence28dPct: summary.adherence28dPct,
            adherence90dPct: summary.adherence90dPct,
            programAdherencePct: summary.programAdherencePct,
            scope7d: summary.scope7d, scope28d: summary.scope28d,
            scope90d: summary.scope90d, scopeProgram: summary.scopeProgram,
            totalDueItems: summary.totalDueItems,
            totalTakenItems: summary.totalTakenItems, completeDays: summary.completeDays,
            partialDays: summary.partialDays, missedDays: summary.missedDays,
            cycleOffDays: summary.cycleOffDays, washoutDays: summary.washoutDays,
            meanAbsTimingDeltaMinutes: summary.meanAbsTimingDeltaMinutes, timedDoseCount: summary.timedDoseCount,
            days: summary.days.map { d in
                AdherenceCalendarResponse.DayWire(
                    dayIso: d.dayIso, stateCode: d.state.code, dueCount: d.dueCount,
                    takenCount: d.takenCount, lateCount: d.lateCount, skippedCount: d.skippedCount, openCount: d.openCount,
                    unscheduledCount: d.unscheduledCount, loggedByHand: d.loggedByHand,
                    meanTimingDeltaMinutes: d.meanTimingDeltaMinutes, sitesUsed: d.sitesUsed,
                    titrationStepUpLabel: d.titrationStepUpLabel)
            }
        )
    }

    // MARK: - biohack.vialLots & biohack.reconstituteVial

    struct VialLotsArgs: Decodable {
        let dbPath: String?
        let compoundId: String?
        let activeOnly: Bool?
        let nowEpochSec: Int64
        let zone: GooseZoneRecord?
    }

    struct VialLotsResponse: Encodable {
        let lots: [InventoryLotStatus]
        /// By place, one for each of `lots`.
        let supplies: [VialSupplyWire]
        /// The vials that a dose can still come out of, the one to use first on top (`VialRule.inUse`).
        let openLotIds: [String]
        /// The vial in use: the only one of those. Left out with none, and with two or more.
        let lotInUseId: String?
    }

    /// `VialSupply` for Android. A vial's draw always comes with the dose it is for: "0.25 mg is 5 units, 0.05 mL on U-100, at
    /// 5 mg/mL". Without a dose there is no draw to show, and no other dose stands in.
    struct VialSupplyWire: Encodable {
        let lotId: String
        /// The vial's strength with its unit, also without a dose. Left out until water is in it.
        let strength: VialStrength?
        let doseAmount: Double?
        let doseUnit: DoseUnit?
        let draw: SyringeDrawContract?
        let dosesLeft: DosesLeft?
        /// Every running program that draws on it, when there are two or more with different doses. The first is the one that `doseAmount`
        /// and `draw` are for. A page then shows each with its dose.
        let programs: [Program]?
        /// What to say beside what is left, where Goose cannot be sure of it (`SupplyNote`). Absent when it can.
        let note: SupplyNote?

        struct Program: Encodable {
            let scheduleId: String
            let programId: String?
            let doseAmount: Double
            let doseUnit: DoseUnit
            let draw: SyringeDrawContract?
        }

        init(_ lot: InventoryLot, _ supply: VialSupply, note: SupplyNote?) {
            self.note = note
            lotId = lot.id
            strength = lot.strength
            doseAmount = supply.dose?.amount
            doseUnit = supply.dose?.unit
            draw = supply.draw.map(SyringeDrawContract.init)
            dosesLeft = supply.dosesLeft
            programs = supply.isOneDose ? nil : supply.programs.map {
                Program(scheduleId: $0.scheduleId, programId: $0.programId, doseAmount: $0.dose.amount, doseUnit: $0.dose.unit,
                        draw: $0.draw.map(SyringeDrawContract.init))
            }
        }
    }

    private static func vialLots(_ args: VialLotsArgs) async throws -> VialLotsResponse {
        let now = args.nowEpochSec
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }
        let lots = try await store.listInventoryLots(compoundId: args.compoundId, activeOnly: args.activeOnly ?? false)
        let presets = try await store.listPresets(compoundId: nil)
        let schedules = try await store.activeSchedules()
        let history = try await store.supplyHistory(schedules, nowEpochSec: now, zone: pkZone)
        let statuses = try lots.map {
            try lotStatusWire($0, presets: presets, schedules: schedules, doses: history.doses, nowEpochSec: now, zone: pkZone)
        }
        let notes = try await store.supplyNotes()
        let supplies = try lots.map {
            VialSupplyWire($0, try LotSupplyEvaluator.supply(lot: $0, presets: presets, schedules: schedules, history: history,
                                                             nowEpochSec: now, zone: pkZone), note: notes.vials[$0.id])
        }
        let inUse = VialRule.inUse(lots, atSec: now, zone: pkZone)
        return VialLotsResponse(lots: statuses, supplies: supplies, openLotIds: inUse.open.map(\.id), lotInUseId: inUse.vial?.id)
    }

    /// `biohack.programOverview`: nothing but the clock, because the answer is of every program at once.
    struct ProgramOverviewArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    /// How every program stands, and every schedule that belongs to none. It writes nothing (`CoreCall.pureReadOps`).
    private static func programOverview(_ args: ProgramOverviewArgs) async throws -> [ProgramOverview] {
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return try await store.programOverview(nowEpochSec: args.nowEpochSec, zone: pkZone)
    }

    /// `biohack.vialDraft` and `biohack.saveVial`: the vial form's own draft, every field as far as it is typed.
    struct VialDraftArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let draft: VialDraft
        // Older clients do not send a preview. The native form supplies both fields together.
        let confirmation: VialConfirmation?
    }

    /// What `biohack.saveVial` answers: the vial as it is stored.
    struct SavedVialResponse: Encodable {
        let lotId: String
        let compoundId: String
        let name: String
        let amount: Double
        let left: Double
        let unit: DoseUnit
        let diluentMl: Double?
        let strengthPerMl: Double?
        let mixedAtEpochSec: Int64?
        let lastDayIso: String?
        let isActiveDraw: Bool
    }

    /// The answer for a vial that is being typed. It writes nothing, so it is a pure read (`CoreCall.pureReadOps`).
    private static func vialDraft(_ args: VialDraftArgs) async throws -> VialDraftAnswer {
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return try await store.vialDraft(args.draft, nowEpochSec: args.nowEpochSec, zone: pkZone)
    }

    /// The vial and the dose it draws, written in one operation (one Undo).
    private static func saveVial(_ args: VialDraftArgs) async throws -> SavedVialResponse {
        let pkZone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let lot = try await store.saveVial(args.draft, nowEpochSec: args.nowEpochSec, zone: pkZone,
                                           confirmation: args.confirmation)
        return SavedVialResponse(
            lotId: lot.id, compoundId: lot.compoundId, name: lot.label, amount: lot.initialAmount, left: lot.remainingAmount,
            unit: DoseUnit(code: lot.unitLabel) ?? .mg, diluentMl: lot.diluentMl, strengthPerMl: lot.strength?.perMl,
            mixedAtEpochSec: lot.reconstitutedAtEpochSec, lastDayIso: lot.lastDayIso, isActiveDraw: lot.isActiveDraw)
    }

    struct ReconstituteVialArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let compoundId: String
        let label: String
        /// A vial in mg. For any other, `vialAmount` with `vialUnit`, one of the units of its compound (`biohack.doseUnits`).
        let vialMg: Double?
        let vialAmount: Double?
        let vialUnit: DoseUnit?
        let diluentMl: Double
        let targetDoseAmount: Double
        let targetDoseUnit: DoseUnit?
        let lowThresholdDoses: Int?
        let shelfLifeDays: Int?
        let route: Route?
        let formulation: Formulation?
        /// When it was mixed. The form shows it and lets it be changed: a vial that was mixed two days ago is two days nearer its last day,
        /// and gave yesterday's dose.
        let reconstitutedAtEpochSec: Int64
        let deactivatePreviousLots: Bool?
        /// Now, for the 15 minutes of Undo. Without it they are counted from the mixing, so a vial that was mixed yesterday has
        /// none.
        let nowEpochSec: Int64?
    }

    struct ReconstituteVialResponse: Encodable {
        let presetId: String
        let lotId: String
        let compoundId: String
        let label: String
        /// Both left out for a vial in IU, which has `strength` instead and no mg.
        let concentrationMgPerMl: Double?
        let drawMl: Double
        let u100SyringeUnits: Double
        let wholeDosesPerVial: Int
        let remainingAmountMg: Double?
        let expiresAtEpochSec: Int64?
        var strength: VialStrength? = nil
        /// When it was mixed, as it was stored, and the last day it can be used, counted from there: for the page to say after the save.
        var mixedAtEpochSec: Int64? = nil
        var lastDayIso: String? = nil
    }

    private static func reconstituteVial(_ args: ReconstituteVialArgs) async throws -> ReconstituteVialResponse {
        let pkZone = try known(args.zone).pkZone
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec ?? args.reconstitutedAtEpochSec)
        defer { closeBeforeAnswering(store) }
        // An amount without its unit is not a dose. Reading it as mg would make 250 mcg into 250 mg.
        guard let targetDoseUnit = args.targetDoseUnit else { throw GooseSnapshotError.invalid("targetDoseUnit") }
        guard let route = args.route else { throw GooseSnapshotError.invalid("route") }
        guard let shelfLifeDays = args.shelfLifeDays else { throw GooseSnapshotError.invalid("shelfLifeDays") }
        let vialAmount: DoseQuantity
        switch (args.vialMg, args.vialAmount, args.vialUnit) {
        case (nil, let amount?, let unit?): vialAmount = DoseQuantity(amount, unit)
        case (let mg?, nil, nil): vialAmount = DoseQuantity(mg, .mg)
        default: throw GooseSnapshotError.invalid("one of vialMg, or vialAmount with vialUnit")
        }
        let input = try ReconstituteVialInput(
            compoundId: args.compoundId, label: args.label, amount: vialAmount, diluentMl: args.diluentMl,
            targetDoseAmount: args.targetDoseAmount, targetDoseUnit: targetDoseUnit,
            lowThresholdDoses: args.lowThresholdDoses ?? 3, shelfLifeDays: shelfLifeDays,
            route: route, formulation: args.formulation ?? .immediateRelease,
            reconstitutedAtEpochSec: args.reconstitutedAtEpochSec,
            deactivatePreviousLots: args.deactivatePreviousLots ?? false)
        let res = try await store.reconstituteAndActivateVial(input)
        let isMass = res.math.strength.unit == .mg
        return ReconstituteVialResponse(
            presetId: res.preset.id, lotId: res.lot.id, compoundId: res.lot.compoundId, label: res.lot.label,
            concentrationMgPerMl: res.math.strength.mgPerMl, drawMl: res.math.drawMl,
            u100SyringeUnits: res.math.u100SyringeUnits, wholeDosesPerVial: res.math.wholeDosesPerVial,
            remainingAmountMg: isMass ? res.lot.remainingAmount : nil, expiresAtEpochSec: res.lot.expiresAtEpochSec,
            strength: isMass ? nil : res.math.strength, mixedAtEpochSec: res.lot.reconstitutedAtEpochSec, lastDayIso: res.lot.lastDayIso)
    }

    // MARK: - biohack.stackRecipes, biohack.undoStackBatch

    struct StackRecipesArgs: Decodable {
        let dbPath: String?
        let activeOnly: Bool?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
    }

    struct StackRecipesResponse: Encodable {
        struct RecipeWire: Encodable {
            let id: String
            let name: String
            let signature: String
            let timingLabel: String
            let defaultHourMin: Int?
            let active: Bool
            let pinned: Bool
            let items: [StackRecipeItem]
            /// The compounds of this recipe that the wearer deleted, or that nothing here has a name for (`RecipeProblem.compoundGone`).
            /// Its items stand as they are; these cannot be logged until the compound is back.
            let goneCompoundIds: [String]
            /// What each compound is called now, by its id. A gone one is in neither.
            let compoundNames: [String: String]
        }
        let recipes: [RecipeWire]
    }

    private static func stackRecipes(_ args: StackRecipesArgs) async throws -> StackRecipesResponse {
        let now = args.nowEpochSec
        let pkZone = args.zone?.pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: now)
        defer { closeBeforeAnswering(store) }
        let recs = try await store.listStackRecipes(activeOnly: args.activeOnly ?? false)
        // Which compound of a recipe is gone, by the one rule the Log sheet uses (`RecipeDoses.look`).
        let customs = try await store.listCustomCompounds(), deleted = try await store.deletedCompoundIds()
        var names: [String: String] = [:], gone = Set<String>()
        for id in Set(recs.flatMap { $0.items.map(\.compoundId) }) {
            let resolved = PkCompoundCatalog.spec(id, customCompounds: customs)?.id ?? id
            let name = try await store.compoundName(id)
            if deleted.contains(resolved) || name == CompoundName.unknown { gone.insert(id) } else { names[id] = name }
        }
        return StackRecipesResponse(recipes: recs.map { recipe in
            StackRecipesResponse.RecipeWire(
                id: recipe.id, name: recipe.name, signature: recipe.signature, timingLabel: recipe.timingLabel,
                defaultHourMin: recipe.defaultHourMin, active: recipe.active, pinned: recipe.pinned, items: recipe.items,
                goneCompoundIds: recipe.items.map(\.compoundId).filter(gone.contains),
                compoundNames: names.filter { key, _ in recipe.items.contains { $0.compoundId == key } })
        })
    }

    /// `biohack.saveStackRecipe`: a recipe as the form writes it. What it does not send stays as it is stored.
    struct SaveStackRecipeArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let id: String
        let name: String
        let items: [StackRecipeItem]
    }

    struct DeleteStackRecipeArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let id: String
    }

    /// What a write of a recipe answers: whether a row changed.
    struct RecipeWriteResponse: Encodable { let changed: Bool }

    private static func saveStackRecipe(_ args: SaveStackRecipeArgs) async throws -> RecipeWriteResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return RecipeWriteResponse(changed: try await store.saveRecipe(id: args.id, name: args.name, items: args.items,
                                                                       nowEpochSec: args.nowEpochSec))
    }

    private static func deleteStackRecipe(_ args: DeleteStackRecipeArgs) async throws -> RecipeWriteResponse {
        let store = try openStore(dbPath: args.dbPath, zone: args.zone?.pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        return RecipeWriteResponse(changed: try await store.deleteStackRecipe(args.id))
    }

    struct ConfirmStackResponse: Encodable {
        let status: String
        let receipt: IntakeGroupUndoReceipt?

        init(_ outcome: IntakeGroupCommitResult) {
            switch outcome {
            case .committed(let receipt):
                self.status = "COMMITTED"
                self.receipt = receipt
            case .alreadyLogged:
                self.status = "ALREADY_LOGGED"
                self.receipt = nil
            case .notTakeable:
                self.status = "NOT_TAKEABLE"
                self.receipt = nil
            }
        }
    }

    /// The wire decisions, by schedule id, as the core's. An unknown site or provenance is refused, never dropped.
    static func intakeSiteDecisions(_ wire: [String: SiteDecision]?) throws -> [String: IntakeSiteDecision] {
        try (wire ?? [:]).mapValues { decision -> IntakeSiteDecision in
            guard case .confirmed(let code, let src) = decision else { return .notRecorded }
            guard let parsed = InjectionSite.fromCode(code) else {
                throw GooseSnapshotError.invalid("Unknown injectionSite '\(code)'")
            }
            guard let prov = InjectionSiteProvenance(rawValue: src.rawValue) else {
                throw GooseSnapshotError.invalid("Unknown injectionSiteSource '\(src.rawValue)'")
            }
            return .confirmed(parsed, source: prov)
        }
    }

    static func intakeLotDecisions(_ wire: [String: LotDecision]?) throws -> [String: IntakeLotDecision] {
        try (wire ?? [:]).mapValues { decision -> IntakeLotDecision in
            guard case .confirmed(let lid, let pid, let src) = decision else { return .notRecorded }
            guard let prov = InjectionSiteProvenance(rawValue: src.rawValue) else {
                throw GooseSnapshotError.invalid("Unknown lot provenance '\(src.rawValue)'")
            }
            return .confirmed(lotId: lid, presetId: pid, source: prov)
        }
    }

    struct UndoStackBatchArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let stackCaptureId: String
        let operationId: String?
        let committedAtMs: Int64?
        let expectedGeneration: Int64?
        let nowMs: Int64
    }

    struct UndoStackBatchResponse: Encodable {
        let status: String
        let removedCount: Int
        let removedDoseIds: [String]
        /// With `CHANGED_SINCE`: what is in the way, and when, as `biohack.undo` says it. Nothing was taken back. Absent otherwise.
        let kind: String?
        let name: String?
        let atMs: Int64?
    }

    private static func undoStackBatch(_ args: UndoStackBatchArgs) async throws -> UndoStackBatchResponse {
        let pkZone = args.zone?.pkZone
        let nowSec = floorDivSec(args.nowMs)
        let store = try openStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: nowSec)
        defer { closeBeforeAnswering(store) }
        let opId = args.operationId ?? "undo:\(args.stackCaptureId)"
        let outcome = try await store.deleteStackForUndoMs(
            stackCaptureId: args.stackCaptureId,
            operationId: opId,
            nowUtcMs: args.nowMs,
            expectedGeneration: args.expectedGeneration
        )
        let inTheWay = outcome.inTheWay.map(words)
        return UndoStackBatchResponse(
            status: outcome.status.rawValue,
            removedCount: outcome.removedCount,
            removedDoseIds: outcome.removedDoseIds,
            kind: inTheWay?.kind, name: inTheWay?.name, atMs: inTheWay?.atMs
        )
    }

    // MARK: - PK answers Android computed in Kotlin (spec §2): caffeine, meal timing, preview, steady state, advice

    /// A dose the caller has not saved yet (a draft being confirmed), as the event the store would hold. Its
    /// `halfLifeHours` is 0, so `assessCaffeineAtBedtimeBateman` reads no implied override from it.
    private static func unsavedDoseEvent(_ record: GooseDoseRecord) throws -> DoseEvent {
        let quantity = DoseQuantity(record.amount, record.unit)
        let origin: DoseRouteOrigin = record.routeUnrecorded == true ? .omitted : .recorded(record.route ?? .oral)
        return try DoseEvent(record.id, record.compoundId, record.compoundId,
                             quantity.family == .mass ? quantity.toCanonical() : 0.0, record.takenAtEpochSec, 0.0,
                             doseAmount: record.amount, doseUnit: record.unit, route: origin.recordedRoute ?? .oral,
                             formulation: record.formulation ?? .immediateRelease, fedState: record.fedState ?? .auto,
                             scheduleId: record.scheduleId, doseUnknown: record.doseUnknown ?? false,
                             overrideHalfLifeHours: record.overrideHalfLifeHours, routeOrigin: origin)
    }

    // MARK: biohack.caffeineAtBedtime

    struct CaffeineAtBedtimeArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let bedtimeEpochSec: Int64
        let mealEpochsSec: [Int64]?
        /// The wearer's caffeine half-life; absent, the stored caffeine override (if any) applies.
        let overrideHalfLifeHours: Double?
        /// Doses not yet saved (a draft being confirmed), run through the same model as the stored ones.
        let extraDoses: [GooseDoseRecord]?
    }

    /// `CaffeineBatemanAssessment`, flat and unfiltered. `totalDailyMg` is the caffeine logged in the biological day that
    /// `bedtimeEpochSec` falls in (local 04:00 to bedtime), as `PkSnapshotLoader` sets it; `nowEpochSec` only opens the
    /// store. A dose that cannot be used is in no amount here, and `dosesLeftOut` has it. Whether the line is worth showing is the
    /// caller's decision: Android's rule is `todayDoseCount > 0 || residualMgAtBedtime >= 0.5` (`PkSnapshotLoader.kt:871`).
    struct CaffeineAtBedtimeResponse: Encodable {
        /// This, the risk and the two amounts below are absent when caffeine was taken and no dose of it can be used. `summary` says
        /// that then.
        let residualMgAtBedtime: Double?
        /// Absent when caffeine was taken on the day and no dose of that day can be used.
        let totalDailyMg: Double?
        let riskTier: String?
        let hoursSinceLastDose: Double?
        let summary: String
        let depotMgAtBedtime: Double?
        let totalBodyMgAtBedtime: Double?
        let clearBelowCautionEpochSec: Int64?
        let hasUnknownDose: Bool
        let provenanceTier: String
        /// Caffeine doses taken from the biological day's 04:00 through bedtime, usable or not.
        let todayDoseCount: Int
        /// The doses of the 72 h before bedtime that are in none of the amounts here.
        let dosesLeftOut: DosesLeftOut?
    }

    /// Port of the caffeine block of `PkSnapshotLoader.load24hSnapshot` (`PkSnapshotLoader.kt:839-877`) without its
    /// visibility floor: the carry-over doses of the 72 h before bedtime (`GoosePkSampling.caffeineLookbackSec`, the
    /// window the printed mg at bed is read over), resolved to caffeine, assessed by
    /// `Pharmacokinetics.assessCaffeineAtBedtimeBateman`.
    private static func caffeineAtBedtime(_ args: CaffeineAtBedtimeArgs) async throws -> CaffeineAtBedtimeResponse {
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let (customs, _, overridesMap, _) = try await mergedSpecs(store: store)
        let bedtime = args.bedtimeEpochSec
        // "Today" is the biological day the bedtime closes (Kotlin passes that day explicitly, `PkSnapshotLoader.kt:757`),
        // not the day of `nowEpochSec`: a caller paging back to a past night still gets that night's doses and total.
        let window = TodaySnapshot.window(nowEpochSec: bedtime, zone: pkZone)
        let windowLast = window.end - 1
        let caffeineId = PkCompoundCatalog.caffeine.id

        let caffeineOverride = args.overrideHalfLifeHours ?? overridesMap[caffeineId]
        // One carry-over window, so the tier and the printed number are computed over one dose set. The mg at bed comes
        // from `GoosePkSampling.caffeineMg`, which reads the 72 h before the instant it is asked about, and this
        // assessment now reads the same 72 h before bedtime. It used to start `6 × t½` before the biological day
        // opened, which with the 04:00 day start and an evening bedtime reached about 52 h back: a dose 52 to 72 h
        // before bedtime counted for the number and not for the sentence beside it. It is not only a widening: a
        // wearer whose caffeine half-life override is longer than about 8.8 h had a reach past 72 h and now has 72,
        // which is what the printed number has always used, override or not.
        let carryoverStart = bedtime &- GoosePkSampling.caffeineLookbackSec

        // The stored doses `PkSnapshotLoader` reads end with the day window; an unsaved draft is kept to bedtime.
        let storedEnd = min(bedtime, windowLast)
        var stored: [DoseEvent] = []
        if carryoverStart <= storedEnd {
            stored = try await store.dosesForWindow(startEpochSec: carryoverStart, endEpochSec: storedEnd)
        }
        let extra = try (args.extraDoses ?? []).map(unsavedDoseEvent)
        let carryover = (stored + extra)
            .filter { $0.takenAtEpochSec >= carryoverStart && $0.takenAtEpochSec <= bedtime }
            .filter { GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id == caffeineId }
            .map { event -> DoseEvent in
                var normalised = event
                normalised.compoundId = caffeineId
                return normalised
            }
        let today = carryover.filter { $0.takenAtEpochSec >= window.start && $0.takenAtEpochSec <= bedtime }
        let (usableToday, leftOutToday) = PkCompoundCatalog.caffeine.usable(try today.map { try $0.toPkDoseInput() })
        let todayTotalMg: Double? = usableToday.isEmpty && leftOutToday != nil ? nil : usableToday.reduce(0.0) { $0 + $1.quantity.toCanonical() }
        // The doses this op assesses are the carry-over window's: `[carryoverStart, bedtime]`.
        let meals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec, lookbackStart: carryoverStart, windowEnd: bedtime)

        let assessed = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(
            carryover, bedtimeEpochSec: bedtime, mealEpochsSec: meals, overrideHalfLifeHours: caffeineOverride)
        return CaffeineAtBedtimeResponse(
            residualMgAtBedtime: assessed.base?.residualMgAtBedtime,
            totalDailyMg: todayTotalMg,
            riskTier: assessed.base?.riskTier.rawValue,
            hoursSinceLastDose: carryover.map(\.takenAtEpochSec).max().map { Double(bedtime - $0) / 3_600.0 },
            summary: assessed.base?.summary ?? assessed.dosesLeftOut?.text ?? "",
            depotMgAtBedtime: assessed.depotMgAtBedtime,
            totalBodyMgAtBedtime: assessed.totalBodyMgAtBedtime,
            clearBelowCautionEpochSec: assessed.clearBelowCautionEpochSec,
            hasUnknownDose: assessed.hasUnknownDose,
            provenanceTier: assessed.provenanceTier.rawValue,
            todayDoseCount: today.count,
            dosesLeftOut: assessed.dosesLeftOut
        )
    }

    // MARK: biohack.caffeineOnBoard

    struct CaffeineOnBoardArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        /// The instant to read; absent, `nowEpochSec`.
        let atEpochSec: Int64?
        let mealEpochsSec: [Int64]?
    }

    struct CaffeineOnBoardResponse: Encodable {
        let activeMg: Double
        let specId: String
        let halfLifeHours: Double?
    }

    /// `GoosePkSampling.caffeineMg` (Kotlin `PkCaffeineOnBoard.atEpochMg`): caffeine on board at an instant from the
    /// doses of the 72 h before it, with the wearer's own caffeine spec (custom compound and half-life override).
    private static func caffeineOnBoard(_ args: CaffeineOnBoardArgs) async throws -> CaffeineOnBoardResponse {
        let pkZone = try known(args.zone).pkZone
        let at = args.atEpochSec ?? args.nowEpochSec
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let (customs, rawOverrides, overridesMap, _) = try await mergedSpecs(store: store)
        let spec = GoosePkSampling.resolveSpec(PkCompoundCatalog.caffeine.id, customCompounds: customs,
                                               compoundOverrides: rawOverrides) ?? PkCompoundCatalog.caffeine
        let events = try await store.dosesForWindow(startEpochSec: at - GoosePkSampling.caffeineLookbackSec, endEpochSec: at)
        let doses = try events.map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }
        let meals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec,
            lookbackStart: at &- GoosePkSampling.caffeineLookbackSec, windowEnd: at)
        let mg = try GoosePkSampling.caffeineMg(at: at, doses: doses, meals: meals, spec: spec)
        return CaffeineOnBoardResponse(activeMg: mg, specId: spec.id, halfLifeHours: spec.halfLifeHours)
    }

    // MARK: biohack.mealTiming

    struct MealTimingArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        let dayIso: String
        /// Sleep onset when the caller has one; absent, the day's metabolic-log bedtime, else local 23:00 on `dayIso`.
        let bedtimeEpochSec: Int64?
        /// The computed nocturnal nadir offset; absent, the day's metabolic-log value.
        let rhrNadirOffsetHours: Double?
        /// The latest food-log meal of the day.
        let foodLogLastMealEpochSec: Int64?
        /// A manual last-meal time; absent, the day's metabolic-log `lastMealEpochSec`.
        let manualOverrideEpochSec: Int64?
    }

    struct MealTimingResponse: Encodable {
        struct AssessmentWire: Encodable {
            let lastMealToBedtimeHours: Double
            let classification: String
            let countsAsConfounder: Bool
            let rhrNadirOffsetHours: Double?
            let nadirDelayed: Bool?
            let summary: String
        }

        /// All three are absent when neither a food-log meal nor a manual time exists for the day.
        let lastMealEpochSec: Int64?
        let source: String?
        let assessment: AssessmentWire?
        /// `23:00 assumed`, beside the hours before bed. Absent when the caller or the day's log has a bedtime.
        var bedtimeAssumed: String? = nil
    }

    /// `Pharmacokinetics.resolveMealTiming` with the fallbacks `PkSnapshotLoader.kt:879-897` reads from the store:
    /// the day's metabolic log supplies the manual meal, the nadir and the bedtime the caller did not pass.
    private static func mealTiming(_ args: MealTimingArgs) async throws -> MealTimingResponse {
        guard let day = PkLocalDate(iso: args.dayIso) else { throw GooseSnapshotError.invalid("dayIso") }
        let pkZone = try known(args.zone).pkZone
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let metabolic = try await store.metabolicLog(day.description)
        let bedtime: Int64, bedtimeAssumed: String?
        if let logged = args.bedtimeEpochSec ?? metabolic?.bedtimeEpochSec {
            (bedtime, bedtimeAssumed) = (logged, nil)
        } else {
            let window = DoseDueSlots.logicalDayWindow(day, zone: pkZone)
            (bedtime, bedtimeAssumed) = TodaySnapshot.bedtime(windowStart: window.start, windowEnd: window.end, zone: pkZone, planned: nil)
        }
        guard let resolved = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec: args.foodLogLastMealEpochSec,
            manualOverrideEpochSec: args.manualOverrideEpochSec ?? metabolic?.lastMealEpochSec,
            bedtimeEpochSec: bedtime,
            rhrNadirOffsetHours: args.rhrNadirOffsetHours ?? metabolic?.rhrNadirOffsetHours
        ) else {
            return MealTimingResponse(lastMealEpochSec: nil, source: nil, assessment: nil)
        }
        let a = resolved.assessment
        return MealTimingResponse(
            lastMealEpochSec: resolved.lastMealEpochSec,
            source: resolved.source.rawValue,
            assessment: MealTimingResponse.AssessmentWire(
                lastMealToBedtimeHours: a.lastMealToBedtimeHours, classification: a.classification.rawValue,
                countsAsConfounder: a.countsAsConfounder, rhrNadirOffsetHours: a.rhrNadirOffsetHours,
                nadirDelayed: a.nadirDelayed, summary: a.summary),
            bedtimeAssumed: bedtimeAssumed
        )
    }

    // MARK: biohack.dosePreview

    struct DosePreviewArgs: Decodable {
        let dbPath: String?
        let zone: GooseZoneRecord?
        let nowEpochSec: Int64
        /// The dose about to be logged: compound, amount, unit, route, formulation, fed state, taken-at.
        let draft: GooseDoseRecord
        let mealEpochsSec: [Int64]?
        /// The planner's bedtime for the draft's biological day. Absent, `TodaySnapshot.bedtime` assumes one and the answer says so.
        let bedtimeEpochSec: Int64?
        /// The unit the two series are in; absent, the compound's default dose unit.
        let displayUnit: DoseUnit?
        let steps: Int?
        let bodyWeightKg: Double?
        let bodySex: String?
    }

    struct DosePreviewResponse: Encodable {
        let compoundId: String
        let startEpochSec: Int64
        let horizonSec: Int64
        let bedtimeEpochSec: Int64
        let displayUnit: DoseUnit
        let isKinetic: Bool
        let baseline: [Double]
        let projected: [Double]
        let bedtimeFraction: Double?
        let bedtimeBaselineDisplay: Double?
        let bedtimeTotalDisplay: Double?
        let bedtimeDeltaDisplay: Double?
        let bedtimeTotalCanonicalMg: Double?
        /// The peak of stored doses plus the draft over the horizon, in `displayUnitLabel` (canonical mass, g/dL or %).
        let peakCanonical: Double
        let displayUnitLabel: String
        /// When that curve falls below the compound's clearance threshold (ethanol: Michaelis-Menten "cleared by").
        let clearBelowEpochSec: Int64?
        /// `23:00 assumed`, beside what is left at bedtime, and `Assumes 75 kg`, beside a level of alcohol. Each absent when nothing is assumed.
        var bedtimeAssumed: String? = nil
        var weightAssumed: String? = nil
        /// The doses that are in none of these figures, the draft among them. Absent when there are none.
        var dosesLeftOut: DosesLeftOut? = nil
    }

    /// `GooseDosePreviewEngine.evaluate` (the iOS capture sheet's preview) over the wearer's stored doses of the
    /// compound, plus the combined curve's peak and clear-below time from `PkEngine.evaluateCurve`.
    private static func dosePreview(_ args: DosePreviewArgs) async throws -> DosePreviewResponse {
        let zoneRecord = try known(args.zone)
        let pkZone = zoneRecord.pkZone
        let body = PkBodyContext.resolved(weightKg: args.bodyWeightKg, sex: args.bodySex)
        let store = try openReadOnlyStore(dbPath: args.dbPath, zone: pkZone, nowEpochSec: args.nowEpochSec)
        defer { closeBeforeAnswering(store) }
        let (customs, rawOverrides, overridesMap, _) = try await mergedSpecs(store: store)
        guard let spec = GoosePkSampling.resolveSpec(args.draft.compoundId, customCompounds: customs,
                                                     compoundOverrides: rawOverrides) else {
            throw GooseSnapshotError.invalid("draft.compoundId")
        }
        let start = args.draft.takenAtEpochSec
        let bedtime: Int64, bedtimeAssumed: String?
        if let planned = args.bedtimeEpochSec {
            (bedtime, bedtimeAssumed) = (planned, nil)
        } else {
            let window = TodaySnapshot.window(nowEpochSec: start, zone: pkZone)
            (bedtime, bedtimeAssumed) = TodaySnapshot.bedtime(windowStart: window.start, windowEnd: window.end, zone: pkZone, planned: nil)
        }
        let horizon = GooseDosePreviewEngine.horizonSec(startEpochSec: start, bedtimeEpochSec: bedtime)
        let displayUnit = args.displayUnit ?? spec.defaultDose.unit

        let doseLookbackSec = try PkSteadyState.recommendedLookbackSec(
            maxHalfLifeHours: max(24.0, spec.halfLifeHours ?? 0.0))
        let stored = try await store.dosesForWindowWithLookback(
            startEpochSec: start, endEpochSec: start + horizon, maxHalfLifeHours: max(24.0, spec.halfLifeHours ?? 0.0))
        let existing = try stored
            .filter { $0.id != args.draft.id }
            .filter { (GoosePkSampling.resolveSpec($0.compoundId, customCompounds: customs)?.id ?? $0.compoundId) == spec.id }
            .map { try toGooseDose($0, customs: customs, overrides: overridesMap).pkInput() }
        var draft = args.draft
        draft.compoundId = spec.id
        let proposed = try draft.pkInput()
        let meals = try await mealsForDoseWindow(
            store: store, requested: args.mealEpochsSec,
            lookbackStart: start &- doseLookbackSec, windowEnd: start &+ horizon)

        let preview = GooseDosePreviewEngine.evaluate(
            spec: spec, existingDoses: existing, proposedDose: proposed, mealEpochsSec: meals, startEpochSec: start,
            bedtimeEpochSec: bedtime, displayUnit: displayUnit, steps: args.steps ?? 48)

        let combined = (existing + [proposed]).compactMap { $0.doseUnknown ? nil : $0.measured(for: spec) }
            .filter { $0.quantity.amount > 0 }
        var peak = 0.0
        var clearBelow: Int64?
        if !combined.isEmpty {
            switch try PkEngine.evaluateCurve(compound: spec, doses: combined, startEpochSec: start,
                                              endEpochSec: start + horizon, stepSec: 900, bodyContext: body,
                                              mealEpochsSec: meals) {
            case .systemicMass(let c):
                peak = c.peakCanonical
                clearBelow = c.clearBelowThresholdEpochSec
            case .ethanolBac(let c):
                peak = c.peakMichaelisMentenBacGdL
                clearBelow = c.clearedByEpochSec
            case .phaseEnvelope(let c):
                peak = c.peakIntensity * 100.0
            default:
                break
            }
        }

        return DosePreviewResponse(
            compoundId: spec.id, startEpochSec: start, horizonSec: preview.horizonSec, bedtimeEpochSec: bedtime,
            displayUnit: preview.displayUnit, isKinetic: preview.isKinetic, baseline: preview.baseline,
            projected: preview.projected, bedtimeFraction: preview.bedtimeFraction,
            bedtimeBaselineDisplay: preview.bedtimeBaselineDisplay, bedtimeTotalDisplay: preview.bedtimeTotalDisplay,
            bedtimeDeltaDisplay: preview.bedtimeDeltaDisplay, bedtimeTotalCanonicalMg: preview.bedtimeTotalCanonicalMg,
            peakCanonical: peak, displayUnitLabel: GoosePkSampling.displayUnitLabel(spec), clearBelowEpochSec: clearBelow,
            bedtimeAssumed: bedtimeAssumed, weightAssumed: body.weightAssumed(for: [spec]), dosesLeftOut: preview.dosesLeftOut)
    }

    // MARK: biohack.steadyState

    struct SteadyStateArgs: Decodable {
        /// Echoed back; the projection itself reads only the numbers below.
        let compoundId: String?
        let doseCanonical: Double
        let bioavailability: Double
        let halfLifeHours: Double
        let timeToPeakHours: Double
        let intervalHours: Double
        let currentCentralCanonical: Double?
    }

    /// `SteadyStateSummary`, field for field.
    struct SteadyStateResponse: Encodable {
        let compoundId: String?
        let intervalHours: Double
        let accumulationRatio: Double
        let steadyStateTmaxHours: Double
        let steadyStateTroughCanonical: Double
        let steadyStatePeakCanonical: Double
        let hoursTo90Pct: Double
        let hoursTo95Pct: Double
        let hoursTo97Pct: Double
        let exactWashoutHoursTo3Pct: Double
        let currentFractionOfSteadyStatePeak: Double?
    }

    private static func steadyState(_ args: SteadyStateArgs) throws -> SteadyStateResponse {
        let s = try PkSteadyStateView.evaluate(
            doseCanonical: args.doseCanonical, bioavailability: args.bioavailability, halfLifeHours: args.halfLifeHours,
            timeToPeakHours: args.timeToPeakHours, intervalHours: args.intervalHours,
            currentCentralCanonical: args.currentCentralCanonical)
        return SteadyStateResponse(
            compoundId: args.compoundId, intervalHours: s.intervalHours, accumulationRatio: s.accumulationRatio,
            steadyStateTmaxHours: s.steadyStateTmaxHours, steadyStateTroughCanonical: s.steadyStateTroughCanonical,
            steadyStatePeakCanonical: s.steadyStatePeakCanonical, hoursTo90Pct: s.hoursTo90Pct,
            hoursTo95Pct: s.hoursTo95Pct, hoursTo97Pct: s.hoursTo97Pct, exactWashoutHoursTo3Pct: s.exactWashoutHoursTo3Pct,
            currentFractionOfSteadyStatePeak: s.currentFractionOfSteadyStatePeak)
    }

    // MARK: biohack.trialProtocolAdvice

    struct TrialProtocolAdviceArgs: Decodable {
        let compoundId: String
        let customSpec: PkCompoundSpec?
        let overrideHalfLifeHours: Double?
        /// Absent, 7 (the engine's default).
        let defaultWashoutDays: Int?
    }

    /// `PkTrialAdvice`, field for field.
    struct TrialProtocolAdviceResponse: Encodable {
        let compoundId: String
        let recommendedWashoutDays: Int
        let exactWashoutHours: Double?
        let steadyStateRampDays: Int?
        let isTissueStored: Bool
        let isNonKinetic: Bool
        let rationale: String
    }

    private static func trialProtocolAdvice(_ args: TrialProtocolAdviceArgs) throws -> TrialProtocolAdviceResponse {
        let a = try PkTrialProtocolAdvice.advise(compoundId: args.compoundId, customSpec: args.customSpec,
                                                 overrideHalfLifeHours: args.overrideHalfLifeHours,
                                                 defaultWashoutDays: args.defaultWashoutDays ?? 7)
        return TrialProtocolAdviceResponse(
            compoundId: a.compoundId, recommendedWashoutDays: a.recommendedWashoutDays,
            exactWashoutHours: a.exactWashoutHours, steadyStateRampDays: a.steadyStateRampDays,
            isTissueStored: a.isTissueStored, isNonKinetic: a.isNonKinetic, rationale: a.rationale)
    }

    // MARK: biohack.regimeShifts

    struct RegimeShiftsArgs: Decodable {
        /// One value per day; `null` (or a missing day) is left out of the segmentation and keeps its day position.
        let values: [Double?]
        /// The day of the first value. With it the rest and sick days are left out, on both sides of a shift.
        let startDayIso: String?
        /// Absent, 7 (`TrendsRegimeShifts.MIN_SEGMENT_DAYS`). `PeltDetector` raises anything below 5 to 5.
        let minSegmentLength: Int?
        /// Absent, 1 for 30 values or fewer, else 2 (`TrendsRegimeShifts.detectForSeries`).
        let maxShifts: Int?
    }

    struct RegimeShiftsResponse: Encodable {
        /// A PELT segment. `start` / `end` index the finite values (half-open); the day indices are inclusive.
        struct SegmentWire: Encodable {
            let start: Int
            let end: Int
            let firstDayIndex: Int
            let lastDayIndex: Int
            let mean: Double
            let stdDev: Double
        }

        struct ShiftWire: Encodable {
            /// The first day of the new regime, counting the `null` days.
            let dayIndex: Int
            let preMean: Double
            let postMean: Double
            let delta: Double
            let pooledSd: Double
            let snr: Double
        }

        let segments: [SegmentWire]
        /// Significant shifts, highest SNR first (ties: earliest day), at most `maxShifts`.
        let shifts: [ShiftWire]
        /// True when the rest and sick days could not be read, so that no shift was looked for. Else left out.
        var daysNotLoaded: Bool? = nil
    }

    /// `PeltDetector` with `PeltShiftSignificance.shifts` (Kotlin `PeltChangePoints.kt:250-271`): a shift counts when
    /// the jump exceeds `max(2 × pooled SD, 1e-6)`, pooled SD `= √((sd₁² + sd₂²) / 2)`. `RegimeShifts.detect` runs the
    /// same rule over `Float` values with a fixed segment length; this keeps the caller's `Double`s.
    private static func regimeShifts(_ args: RegimeShiftsArgs) async -> RegimeShiftsResponse {
        let maxShifts = args.maxShifts ?? (args.values.count <= 30 ? 1 : 2)
        var leftOut: Set<String> = []
        let start = args.startDayIso.flatMap { PkLocalDate(iso: $0) }
        if let start, let reader = ShadowSession.reader {
            guard let days = try? await CoreRead.daysLeftOut(
                from: start.description, to: start.plusDays(Int64(max(0, args.values.count - 1))).description, reader: reader)
            else { return RegimeShiftsResponse(segments: [], shifts: [], daysNotLoaded: true) }
            leftOut = days
        }
        guard maxShifts > 0, !args.values.isEmpty else { return RegimeShiftsResponse(segments: [], shifts: []) }
        var finite: [Double] = []
        var dayIndices: [Int] = []
        for (index, value) in args.values.enumerated() {
            if let start, leftOut.contains(start.plusDays(Int64(index)).description) { continue }
            if let value, value.isFinite {
                finite.append(value)
                dayIndices.append(index)
            }
        }
        let segments = PeltDetector.detect(finite, minSegmentLength: args.minSegmentLength ?? 7).segments
        var shifts: [RegimeShiftsResponse.ShiftWire] = []
        for (previous, next) in zip(segments, segments.dropFirst()) {
            let delta = next.mean - previous.mean
            let jump = abs(delta)
            let variance = (previous.stdDev * previous.stdDev + next.stdDev * next.stdDev) * 0.5
            let pooledSd = variance.isFinite && variance > 0.0 ? variance.squareRoot() : 0.0
            guard jump > max(2.0 * pooledSd, 1e-6) else { continue }
            let snr = pooledSd > 1e-6 ? jump / pooledSd : Double.greatestFiniteMagnitude
            shifts.append(RegimeShiftsResponse.ShiftWire(
                dayIndex: dayIndices[next.start], preMean: previous.mean, postMean: next.mean, delta: delta,
                pooledSd: pooledSd, snr: snr))
        }
        shifts.sort { $0.snr == $1.snr ? $0.dayIndex < $1.dayIndex : $0.snr > $1.snr }
        return RegimeShiftsResponse(
            segments: segments.map {
                RegimeShiftsResponse.SegmentWire(start: $0.start, end: $0.end, firstDayIndex: dayIndices[$0.start],
                                                 lastDayIndex: dayIndices[$0.end - 1], mean: $0.mean, stdDev: $0.stdDev)
            },
            shifts: Array(shifts.prefix(maxShifts)))
    }

    // MARK: biohack.spo2Deviation

    struct Spo2DeviationArgs: Decodable {
        /// The trailing nights' SpO2, percent (Android: the 28 days before tonight, Health Connect nights only).
        let recentPct: [Double]?
        /// Tonight's SpO2, percent.
        let valuePct: Double
    }

    struct Spo2DeviationResponse: Encodable {
        /// `nil` below `Spo2DeviationRule.minimumNights` nights.
        let personalMedian: Double?
        let zScore: Double
    }

    private static func spo2Deviation(_ args: Spo2DeviationArgs) -> Spo2DeviationResponse {
        let median = Spo2DeviationRule.personalMedian(args.recentPct ?? [])
        return Spo2DeviationResponse(personalMedian: median,
                                     zScore: Spo2DeviationRule.zScore(args.valuePct, personalMedian: median))
    }

    // MARK: - Private Utilities

    static func readWhoopLabMarkers(whoopDbPath: String?) async throws -> [LabMarkerBridgeInput] {
        guard let store = try await resolveWhoopStore(whoopDbPath: whoopDbPath) else { return [] }
        return try await readWhoopLabMarkers(whoopStore: store)
    }

    private static func readWhoopLabMarkers(whoopStore: WhoopStore) async throws -> [LabMarkerBridgeInput] {
        let active = (try? whoopStore.deviceRegistry.activeDeviceId()) ?? ""
        let devices = Array(Set([WhoopStore.labBookSourceId, active].filter { !$0.isEmpty })).sorted()
        var seen = Set<String>()
        var out: [LabMarkerBridgeInput] = []
        for dev in devices {
            let keys = ((try? await whoopStore.markerKeysPresent(deviceId: dev)) ?? []).sorted()
            for key in keys {
                let rows = (try? await whoopStore.labMarkers(deviceId: dev, markerKey: key)) ?? []
                for row in rows where row.value != nil {
                    guard seen.insert(row.id).inserted, let v = row.value else { continue }
                    out.append(LabMarkerBridgeInput(
                        id: row.id, markerKey: row.markerKey, category: row.category,
                        dayIso: row.day, takenAtEpochSec: Int64(row.takenAt), value: v,
                        unit: row.unit, source: row.source, note: row.note ?? "", valueText: row.valueText))
                }
            }
        }
        return out
    }

    static func finiteOrNil(_ v: Double?) -> Double? {
        guard let v, v.isFinite else { return nil }
        return v
    }

    static func floorDivSec(_ ms: Int64) -> Int64 {
        ms >= 0 ? (ms / 1_000) : ((ms - 999) / 1_000)
    }
}
