import Foundation
import GRDB

/// Synchronous GRDB access to the device registry + day-ownership tables. Kept synchronous (its own
/// queue) to mirror the existing store helpers; the app wraps it behind the WhoopStore actor / a
/// @MainActor cache. Enforces invariant I1 (at most one .active) inside setActive's transaction.
///
/// `Sendable`: the only stored property is a GRDB `DatabaseWriter` (a `DatabasePool` in production;
/// the protocol refines `Sendable` and manages its own concurrency), so this thin synchronous wrapper
/// is safe to hand across actor boundaries, e.g. the off-main `IntelligenceEngine.analyzeRecent` scan
/// loop (FIX 1). A cross-module `public` struct doesn't auto-infer `Sendable`, so it's declared here.
///
/// Takes `any DatabaseWriter` (not the concrete `DatabaseQueue`) so it works with the store's
/// `DatabasePool` (#755) AND a plain `DatabaseQueue` (in-memory tests) unchanged: both expose the
/// same synchronous `.read`/`.write` API used below.
public struct DeviceRegistryStore: Sendable {
    let dbQueue: any DatabaseWriter
    private let admissionCheck: (@Sendable () throws -> Void)?

    package init(dbQueue: any DatabaseWriter) {
        self.dbQueue = dbQueue
        self.admissionCheck = nil
    }

    public init(store: WhoopStore) {
        self.dbQueue = store.dbWriter
        self.admissionCheck = { try store.checkAdmissible() }
    }

    @inline(__always)
    private func checkAdmissible() throws {
        try admissionCheck?()
    }

    @inline(__always)
    private func syncRead<T>(_ block: (Database) throws -> T) throws -> T {
        try checkAdmissible()
        return try dbQueue.read(block)
    }

    @inline(__always)
    private func syncWrite<T>(_ block: (Database) throws -> T) throws -> T {
        try checkAdmissible()
        return try dbQueue.write(block)
    }

    @inline(__always)
    private func asyncWrite<T: Sendable>(_ block: @escaping @Sendable (Database) throws -> T) async throws -> T {
        try checkAdmissible()
        return try await dbQueue.write(block)
    }

    public func all() throws -> [PairedDevice] {
        try syncRead { db in try Self.devices(db) }
    }

    /// A pending plain HR batch can outlive the pairing. A new recording after
    /// erasure may have the same or an earlier timestamp, so compare identities.
    private static let recordingGeneration = "device.recordingGeneration.v1:"

    public func liveRegistry() throws -> (devices: [PairedDevice], generations: [String: String]) {
        try syncRead { db in
            let devices = try Self.devices(db)
            var generations: [String: String] = [:]
            for device in devices where !SourceIdentity.isWhoop(device) {
                generations[device.id] = try WhoopStore.get(db: db, key: Self.recordingGeneration + device.id)
            }
            return (devices, generations)
        }
    }

    /// The device list inside a read the caller already holds. One decode path, so a reader that needs
    /// the rows mid-transaction (`WhoopRowFold.offer`) cannot see them differently from `all()`.
    static func devices(_ db: Database) throws -> [PairedDevice] {
        try Row.fetchAll(db, sql: "SELECT * FROM pairedDevice ORDER BY addedAt ASC").map(Self.decode)
    }

    /// Whether extra WHOOP entries can be folded into the one WHOOP entry, and which strap would stay
    /// connected (`WhoopRowFold.offer`).
    package func whoopFoldOffer() throws -> WhoopRowFold.Offer {
        try syncRead { db in try WhoopRowFold.offer(in: db) }
    }

    /// One WHOOP entry at pairing (`WhoopRowFold.takeOver`): the strap that replaces the previous one
    /// takes over the canonical row.
    @discardableResult
    package func takeOverWhoopEntry(peripheralId: String, model: String, nickname: String?,
                                    makeActive: Bool) throws -> WhoopRowFold.TakeOver {
        try checkAdmissible()
        return try WhoopRowFold.takeOver(writer: dbQueue, peripheralId: peripheralId, model: model,
                                         nickname: nickname, makeActive: makeActive)
    }

    /// The entry of a strap that the user pairs. It is the one in use afterwards.
    ///
    /// An entry that names this strap is its own, also one that was forgotten (`archive`): its days stand there. Otherwise the strap takes
    /// over the one WHOOP entry (`WhoopRowFold.takeOver`), so that the days of both stand together. It gets an entry of its own when there is
    /// none to take over, and with `replaces` false, as for a second person.
    @discardableResult
    public func pairWhoop(peripheralId: String, model: String, nickname: String?, replaces: Bool = true, at now: Int) throws -> String {
        let named = try all().filter {
            SourceIdentity.isWhoop($0) && $0.peripheralId?.caseInsensitiveCompare(peripheralId) == .orderedSame
        }
        if let own = named.first(where: { $0.status != .archived }) ?? named.last {
            try setActive(own.id)
            return own.id
        }
        if replaces, try takeOverWhoopEntry(peripheralId: peripheralId, model: model, nickname: nickname, makeActive: true).took {
            return WhoopRowFold.canonicalId
        }
        let id = "\(WhoopSerialIdentity.idPrefix)-\(peripheralId)", name = nickname?.trimmingCharacters(in: .whitespacesAndNewlines)
        try add(PairedDevice(id: id, brand: "WHOOP", model: model, nickname: name?.isEmpty == false ? name : nil, peripheralId: peripheralId,
                             sourceKind: .liveBLE, capabilities: WhoopLiveCapabilities.metrics(forModel: model), status: .paired,
                             addedAt: now, lastSeenAt: now))
        try setActive(id)
        return id
    }

    /// The one query that answers "which strap is active".
    ///
    /// Shared rather than retyped because the answer is load-bearing beyond this accessor: the WHOOP 5
    /// R-R policy resolves a legacy `my-whoop` alias through it, so this decides whose unit rules a
    /// wearer's older history is judged by. Two copies of that could drift into disagreeing about which
    /// strap a night belongs to, and the Android twin already keeps it in exactly one place
    /// (`DeviceRegistryDao`).
    ///
    /// The order `keepOneActive` keeps a row by, and the order this query reads one in - the same text,
    /// used in both places, so the row every reader sees is the row the repair would keep: a real
    /// pairing before the seeded `my-whoop` alias, one that has adopted a strap before one that has not,
    /// then the one seen last, then the older pairing, then by id so the answer is never arbitrary.
    static let activePreferenceOrder =
        "ORDER BY (id = 'my-whoop'), (COALESCE(peripheralId, '') = ''), lastSeenAt DESC, addedAt DESC, id"

    /// `LIMIT 1` used to carry no `ORDER BY`, on the grounds that single-active is an invariant the
    /// writers maintain (demote every active row, then promote one, in that order). The field has now
    /// broken that invariant twice - an Android backup converted on top of the seeded `my-whoop` (#42),
    /// and an upstream backup imported beside a strap this phone had already adopted (#53, finding 3) -
    /// and each time the arbitrary pick was the damage: the link banked under one strap while the
    /// screens read the other, and the one the reader happened to get held no days, so Today said "No
    /// data" beside a strap that was syncing. An invariant that has been broken is not what should make
    /// a read total. Ordered, two active rows cost a stale row in the list and nothing else, and every
    /// reader at least agrees which strap it is.
    package static let activeDeviceIdSQL =
        "SELECT id FROM pairedDevice WHERE status = 'active' \(activePreferenceOrder) LIMIT 1"

    public func activeDeviceId() throws -> String? {
        try syncRead { db in
            try String.fetchOne(db, sql: Self.activeDeviceIdSQL)
        }
    }

    /// Restores the single-active invariant where a store broke it, and returns the id left active.
    ///
    /// A new store seeds an active `my-whoop`, and an Android backup converted into one (`RoomStoreAdoption`) then
    /// brings its own active strap beside it: two active rows, so `activeDeviceIdSQL` picked either, the link banked
    /// under one strap while screens read the other, and the Devices list showed a WHOOP nobody had paired. The row
    /// kept is `preferring` when it is active, else a real pairing before the seeded alias, one that has adopted a
    /// strap before one that has not, then the one seen last. The rest become paired, never removed with their data.
    /// Only the seeded alias goes, and only while another WHOOP is registered and it never adopted a strap, never
    /// learned its model and holds no data: it has nothing to show and is not a strap anyone paired.
    @discardableResult
    package static func keepOneActive(_ db: Database, preferring: String? = nil) throws -> String? {
        let active = try String.fetchAll(db, sql: """
            SELECT id FROM pairedDevice WHERE status = 'active' \(activePreferenceOrder)
            """)
        let kept = active.first { $0 == preferring } ?? active.first
        for id in active where id != kept {
            try db.execute(sql: "UPDATE pairedDevice SET status = 'paired' WHERE id = ?", arguments: [id])
        }
        let emptySeed = try Bool.fetchOne(db, sql: """
            SELECT 1 FROM pairedDevice
            WHERE id = 'my-whoop' AND status != 'active' AND COALESCE(peripheralId, '') = '' AND model = 'WHOOP'
              AND EXISTS (SELECT 1 FROM pairedDevice WHERE id != 'my-whoop' AND brand = 'WHOOP' COLLATE NOCASE)
            """) ?? false
        if emptySeed, try !holdsData(db, deviceId: "my-whoop") {
            try db.execute(sql: "DELETE FROM pairedDevice WHERE id = 'my-whoop'")
            try db.execute(sql: "DELETE FROM device WHERE id = 'my-whoop'")
        }
        return kept
    }

    /// Whether any device-scoped table has a row under `deviceId` itself; its computed sibling does not count, the
    /// engine writes that under the canonical id whichever strap is active.
    static func holdsData(_ db: Database, deviceId: String) throws -> Bool {
        for table in deviceScopedTables where table != "streamPruneDebt" {
            guard try db.tableExists(table) else { continue }
            if try Bool.fetchOne(db, sql: "SELECT 1 FROM \(table) WHERE deviceId = ? LIMIT 1", arguments: [deviceId]) ?? false {
                return true
            }
        }
        return false
    }

    /// Sample admission must check every partition before rollback can clear recordings.
    /// A source can have provenance, undo copies or readings even without a pairing.
    package func hasRecordingState() throws -> Bool {
        try syncRead { db in
            for table in Self.deviceScopedTables + ["device", "undoCopy", "hostInputOwnership"] {
                guard try db.tableExists(table) else { continue }
                if try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM \(table))") == true { return true }
            }
            return false
        }
    }

    /// Sample admission excluded device provenance. Restore the original pairing and
    /// remove the sample's provenance together, even if the sample failed during setup.
    package func restoreSampleDevice(_ id: String, original: PairedDevice?) throws {
        try syncWrite { db in
            if let original {
                try Self.upsert(db, original)
            } else {
                _ = try Self.removePairing(db, id: id)
            }
            try db.execute(sql: "DELETE FROM device WHERE id = ?", arguments: [id])
        }
    }

    public func add(_ d: PairedDevice) throws {
        try syncWrite { db in try Self.upsert(db, d) }
    }

    /// I1: promoting one device demotes whatever was active, atomically (single write transaction).
    public func setActive(_ id: String) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET status = 'paired' WHERE status = 'active'")
            try db.execute(sql: "UPDATE pairedDevice SET status = 'active', lastSeenAt = ? WHERE id = ?",
                           arguments: [Int(Date().timeIntervalSince1970), id])
        }
    }

    /// The user forgets a device. Its days stay, and so does the name of its strap, by which a reading that still comes is filed and the
    /// strap finds its entry when it is paired again (`pairWhoop`).
    public func archive(_ id: String) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET status = 'archived' WHERE id = ?", arguments: [id])
        }
    }

    /// Permanently remove a device's REGISTRY entry — both the `pairedDevice` row the Devices screen
    /// lists and its `device` provenance row — so a duplicate/stale strap can be purged entirely
    /// instead of lingering in the archived "Removed" list forever (issue #1193: today the only
    /// removal is the soft `archive`, and `deleteAllData` empties recordings but leaves the row). The
    /// device's recorded SAMPLES are NOT touched here — the caller wipes those first via
    /// `deleteAllData(deviceId:)` (registry entry vs. recordings are separate ops, exactly as
    /// `adoptSerialIdentity` treats them). Idempotent: removing an absent id is a no-op.
    public func remove(_ id: String) throws {
        try syncWrite { db in
            _ = try Self.removePairing(db, id: id)
            try db.execute(sql: "DELETE FROM device WHERE id = ?", arguments: [id])
        }
    }

    /// Drop the reconnectable pairing, not the device's provenance or any recording.
    public func unpair(_ id: String) async throws -> Bool {
        try await asyncWrite { db in try Self.removePairing(db, id: id) }
    }

    private static func removePairing(_ db: Database, id: String) throws -> Bool {
        try db.execute(sql: "DELETE FROM pairedDevice WHERE id = ?", arguments: [id])
        return db.changesCount > 0
    }

    public func rename(_ id: String, nickname: String?) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET nickname = ? WHERE id = ?", arguments: [nickname, id])
        }
    }

    /// Update the model label for an existing device (e.g. seeded "WHOOP" → "WHOOP 4.0" once the
    /// strap's service family is known from a live BLE connect).
    public func setModel(_ id: String, model: String) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET model = ? WHERE id = ?", arguments: [model, id])
        }
    }

    /// Stamp a row as seen right now. Called when a strap actually connects or drops, because nothing
    /// else in the BLE path writes `lastSeenAt` — before #1527 it was only ever set when the row was
    /// created or promoted to active, so the Devices card reported time-since-ADDED and a strap syncing
    /// every day could read "Last seen 45 d ago".
    ///
    /// Archived rows are excluded: "Removed - data kept" is a deliberate resting state, and a stray
    /// connect must not quietly resurrect one into looking live.
    public func touchLastSeen(_ id: String, at ts: Int) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET lastSeenAt = ? WHERE id = ? AND status != 'archived'",
                           arguments: [ts, id])
        }
    }

    /// Adopt (or clear) the stable BLE identity for a registry row. `peripheralId` is the
    /// CBPeripheral.identifier.uuidString on iOS/Mac; passing nil un-adopts it.
    public func setPeripheralId(_ id: String, peripheralId: String?) throws {
        try syncWrite { db in
            try db.execute(sql: "UPDATE pairedDevice SET peripheralId = ? WHERE id = ?",
                           arguments: [peripheralId, id])
        }
    }

    /// Find the registry row that has adopted a given BLE peripheral, if any. Used to map a
    /// connected CBPeripheral back to its `PairedDevice` so multiple straps stay distinct.
    public func device(forPeripheralId peripheralId: String) throws -> PairedDevice? {
        try syncRead { db in
            try Row.fetchOne(db, sql: "SELECT * FROM pairedDevice WHERE peripheralId = ? LIMIT 1",
                             arguments: [peripheralId]).map(Self.decode)
        }
    }

    /// Suffix of the COMPUTED sibling every device id owns — the engine writes its derived days, detected
    /// workouts and metric series under `<deviceId>-noop`. Spelled here so the adoption can carry it with
    /// the pairing; the Kotlin twin is `WhoopRepository.computedDeviceId`.
    public static let computedSuffix = "-noop"

    /// Every table whose rows are keyed by `deviceId` (the per-device sample/derived tables). This is
    /// the authoritative list `deleteAllData` clears — kept in sync with the `deviceId`-keyed tables in
    /// `Database.swift`. The `pairedDevice` registry row itself is NOT here (a delete-data operation
    /// empties the device's recordings; archiving/removing the registry entry is a separate op).
    static let deviceScopedTables = [
        "hrSample", "hrSampleAlt", "rrInterval", "spo2Sample", "skinTempSample", "respSample", "gravitySample",
        "stepSample", "ppgHrSample", "event", "battery", "dailyMetric", "sleepSession",
        "journal", "workout", "appleDaily", "metricSeries", "dayOwnership",
        "scoreInputProvenance", "whoopDailyEnergy", "whoopEnergyHourly", "whoopEnergyBucket",
        "energyCalibrationModel",
        // v72: where a workout's energy came from; keyed like `workout`, so it goes with it.
        "workoutEnergySource",
        // v73: heart rate NOOP filled into a workout; keyed like `workout`, so it goes with it.
        "workoutHeartRateFill",
        // Added: device-keyed tables introduced by later migrations that the list previously missed, so a
        // "delete all of this device's data" left raw captures (rawBatch), user-entered lab/blood markers
        // (labMarker), banked band sleep-state (sleepStateSample) and live coaching sessions
        // (liveSession) behind — a privacy defect for a delete-means-gone app. `DeviceRegistryStoreTests`
        // asserts this list covers every deviceId-keyed table in Database.swift so future migrations
        // can't reintroduce the gap.
        "rawBatch", "labMarker", "sleepStateSample", "liveSession",
        // v75: the live recording evidence of a workout; keyed like `workout`, so it goes with it.
        "workoutRecording",
        // v78: the height a workout climbed; keyed like `workout`, so it goes with it.
        "workoutElevation",
        // v83: activity-detection suggestions found in this strap's streams; they go with the streams.
        "activityCandidate",
        // v84: Android's tombstones for this strap's deleted nights and dismissed bouts.
        "dismissedSleep", "dismissedWorkout",
        // v25-oura-raw: the opt-in Oura cloud-import raw archive is deviceId-keyed too, so "delete this
        // device's data" must clear it — else an imported Oura source's payloads would survive deletion.
        "ouraRaw",
        // v27-ppg-waveform (issue #156 follow-up): the durable raw v26 optical PPG waveform is
        // deviceId-keyed exactly like every other per-second stream above — must be cleared too, or a
        // "delete all of this device's data" leaves the raw waveform behind (the same privacy defect
        // this list exists to close).
        "ppgWaveformSample",
        // v48-ecg-waveform (#2847): the banked MG ECG records are deviceId-keyed per-second rows like
        // every stream above, and they are the most personal of them, so "delete all of this device's
        // data" must clear them or a user's ECG readings survive the delete.
        "ecgWaveformSample",
        // v28-raw-imu (#423): the opt-in 5/MG raw-IMU offload capture is deviceId-keyed too — "delete all
        // of this device's data" must clear it, or the raw inertial samples survive deletion (same defect).
        // v31-deep-capture-channels: the banked 5/MG v18 auxiliary fields are deviceId-keyed per-second
        // rows like every stream above, so a "delete all of this device's data" must clear them too.
        "v18AuxSample", "streamPruneDebt",
        // v38-day-scan-fingerprint: the analyze scan's per-day skip records. These MUST go with the data
        // they describe — a fingerprint that outlives its raw rows says "this day is unchanged" about a
        // day whose inputs were just deleted, and the next pass would skip re-deriving it. Deleting them
        // is free: absence means "scan it".
        "dayScanFingerprint",
        // v40-analysis-input-revision: cache-invalidation metadata is device data too. A delete must not
        // leave revisions behind that describe raw rows which no longer exist.
        "analysisInputRevision", "analysisDeviceRevision",
        // v41-apple-step-hour (upstream v38): the hourly Apple Health step buckets are deviceId-keyed ("apple-health"),
        // so forgetting that source must clear them — otherwise an imported phone's hour-by-hour step
        // history survives the delete (the same privacy defect this list exists to close).
        "appleStepHour",
        // v42-body-weight: weigh-ins the user typed into NOOP are deviceId-keyed like `labMarker`
        // above, and are exactly the kind of personal record a "forget this source" must remove.
        // They are stored under the FIXED `noop-weight` id (not a strap's) — they are the person's own
        // records, not any device's recordings — which is also the id their daily `metricSeries`
        // projection uses. So one `deleteAllData(deviceId: "noop-weight")` clears the book and its
        // projection together, and forgetting a strap correctly leaves them alone.
        "bodyWeightEntry",
        // v45: locally aggregated Apple Health calibration evidence must disappear when the Apple
        // Health source is forgotten; otherwise a later reconnect could train on supposedly deleted data.
        "healthEnergyBucket",
        // v46-lift-log: every table in the strength log is deviceId-keyed, including the child rows
        // (liftProgramItem, liftSet). They are joined to their parents by id, not by a foreign key, so
        // if the children were left off this list a "delete all of this device's data" would strip the
        // programs and sessions and leave every exercise line and every logged set behind — the exact
        // privacy defect this list exists to close, and one the deviceId-column guard test could not
        // catch for a child table keyed only by its parent.
        "liftExercise", "liftProgram", "liftProgramItem", "liftSession", "liftSet",
        // v77-ecg-reading: saved MG ECG readings. Their packet rows cascade with the reading.
        "ecgReading",
        // v93-cold-tier-and-indexes: lossless >14d hourly biometric archives are deviceId-keyed like
        // the six hot biometric tables they compact from, so delete/rekey must clear/move them too.
        "coldHourBlock",
        "metrologyEpoch",
    ]

    /// Permanently delete every recorded sample/derived row belonging to one device, across all
    /// `deviceId`-keyed tables, in a single transaction (all-or-nothing). The `pairedDevice` registry
    /// row is left intact — the caller archives/removes that separately. Tables are deleted defensively
    /// with `DELETE FROM <table> WHERE deviceId = ?`; a missing table would throw, but every table here
    /// is created unconditionally by the migrator, so the set is stable.
    public func deleteAllData(deviceId: String) throws {
        let touchedCold = try syncWrite { db in
            let erased = try Self.eraseRecordings(db, deviceId: deviceId)
            if erased.changed { try WhoopStore.markAnalysisDeviceChanged(db, deviceId: deviceId) }
            return erased.touchedCold
        }
        if touchedCold { WhoopStore.invalidateColdSummaryCache() }
    }

    /// What the wearer put in, stored under the id of the strap that was active at the time: a typed or confirmed
    /// workout, an added nap, a journal answer, a measurement. No device recorded these, so deleting what a device
    /// recorded leaves them. Each condition names the wearer's rows of its table. The tables beside `workout` come
    /// after it in `deviceScopedTables`, so when their turn comes only the kept workouts are there to join.
    private static let wearerRows: [String: String] = {
        func holdsStages(_ json: String) -> String {
            ["light", "deep", "rem"].map { "COALESCE(\(json), '') LIKE '%\"\($0)\"%'" }.joined(separator: " OR ")
        }
        // A sleep that the wearer added, as `SleepEditBase.isAddedByHand` says it (StrandCore): it was theirs before any edit, and holds no
        // stages that only the app can find. Once it was edited, the kept original is what tells. One that cannot be read is not deleted.
        let original = "SELECT value FROM coreHostState WHERE key = '\(editBase)' || sleepSession.deviceId || ':' || sleepSession.startTs"
        var rows = [
            "workout": "LOWER(source) IN ('manual', 'detected-confirmed')",
            "sleepSession": """
                userEdited = 1 AND CASE
                    WHEN NOT EXISTS (\(original)) THEN startTsAdjusted IS NULL AND NOT (\(holdsStages("stagesJSON")))
                    WHEN NOT json_valid((\(original))) THEN 1
                    ELSE json_extract((\(original)), '$.edited') = 1 AND json_extract((\(original)), '$.start') = startTs
                        AND NOT (\(holdsStages("json_extract((\(original)), '$.stages')")))
                END
                """,
            "journal": "1",
            "labMarker": "source IN ('manual', 'profile')",
        ]
        for table in ["workoutEnergySource", "workoutHeartRateFill", "workoutRecording", "workoutElevation"] {
            rows[table] = """
                EXISTS (SELECT 1 FROM workout w WHERE w.deviceId = \(table).deviceId
                    AND w.startTs = \(table).startTs AND w.sport = \(table).sport)
                """
        }
        return rows
    }()

    /// Before `<id>:<start>` in the key of what an edited night was before (`SleepEditBase`, StrandCore).
    static let editBase = "sleep.editBase.v1:"

    /// The id every reader asks as well as the active strap's.
    private static let canonicalId = "my-whoop"

    /// Erase what a device recorded, and what was computed from it, without changing the pairing or provenance row.
    /// The wearer's own rows stay (`wearerRows`).
    public func clearRecordings(_ id: String) async throws -> Bool {
        try await eraseDevice(id, removePairing: false)
    }

    /// Forget a pairing and erase its exact physical and computed namespaces together. The wearer's own rows move to
    /// the canonical id, because nobody reads a forgotten one. What still waits somewhere under this id or an older one of
    /// the same strap is not stored any more (`idNow`).
    public func forgetDevice(_ id: String) async throws -> Bool {
        try await eraseDevice(id, removePairing: true)
    }

    private func eraseDevice(_ id: String, removePairing: Bool) async throws -> Bool {
        let (changed, touchedCold) = try await asyncWrite { db in
            if let device = try Self.devices(db).first(where: { $0.id == id }),
               !SourceIdentity.isWhoop(device), !device.isImportSource, device.sourceKind != .liveAppleWatch {
                try WhoopStore.set(db: db, key: Self.recordingGeneration + id, value: UUID().uuidString)
            }
            let computed = id + Self.computedSuffix
            let physicalData = try Self.eraseRecordings(db, deviceId: id, preserveDeviceRevision: true,
                                                        keepWearerRows: true)
            let computedData = try Self.eraseRecordings(db, deviceId: computed, keepWearerRows: true)
            var changed = physicalData.changed || computedData.changed
            if removePairing {
                let beforeMove = db.totalChangesCount
                if id != Self.canonicalId {
                    try Self.moveWearerRows(db, from: id, to: Self.canonicalId)
                    try Self.moveWearerRows(db, from: computed, to: Self.canonicalId + Self.computedSuffix)
                }
                changed = changed || db.totalChangesCount != beforeMove
                let removedPairing = try Self.removePairing(db, id: id)
                try db.execute(sql: "DELETE FROM device WHERE id IN (?, ?)", arguments: [id, computed])
                changed = changed || removedPairing || db.changesCount > 0
                try Self.noteDeletion(db, of: id)
            }
            if changed { try WhoopStore.markAnalysisDeviceChanged(db, deviceId: id) }
            return (changed, physicalData.touchedCold || computedData.touchedCold)
        }
        if touchedCold { WhoopStore.invalidateColdSummaryCache() }
        return changed
    }

    /// Only rows that `eraseRecordings` kept are left under `from`. One that clashes with a row already there stays
    /// where it is: it is not read, but it is not lost either.
    private static func moveWearerRows(_ db: Database, from: String, to: String) throws {
        // `workoutRecording` points at its workout by the same id, and moves after it.
        try db.execute(sql: "PRAGMA defer_foreign_keys = ON")
        for table in deviceScopedTables where wearerRows[table] != nil {
            if table == "sleepSession" { try moveEditBases(db, from: from, to: to) }
            try db.execute(sql: "UPDATE OR IGNORE \(table) SET deviceId = ? WHERE deviceId = ?", arguments: [to, from])
        }
        try followMovedWorkouts(db, from: from, to: to)
    }

    /// Before the nights move: what each was before its edit goes with it. One whose start is taken there stays, and so does its night.
    private static func moveEditBases(_ db: Database, from: String, to: String) throws {
        guard try db.tableExists("coreHostState") else { return }
        try db.execute(sql: """
            UPDATE OR IGNORE coreHostState SET key = :base || :to || substr(key, length(:base || :from) + 1)
            WHERE key IN (SELECT :base || :from || ':' || startTs FROM sleepSession WHERE deviceId = :from
                AND startTs NOT IN (SELECT startTs FROM sleepSession WHERE deviceId = :to))
            """, arguments: ["base": editBase, "from": from, "to": to])
    }

    /// An answered suggestion names its workout by id, and Undo looks it up there. Call it once the workouts have moved.
    static func followMovedWorkouts(_ db: Database, from: String, to: String) throws {
        try db.execute(sql: """
            UPDATE activitySuggestionAnswer SET workoutDeviceId = ? WHERE workoutDeviceId = ? AND NOT EXISTS (
                SELECT 1 FROM workout w WHERE w.deviceId = activitySuggestionAnswer.workoutDeviceId
                    AND w.startTs = activitySuggestionAnswer.workoutStartTs AND w.sport = activitySuggestionAnswer.workoutSport)
            """, arguments: [to, from])
    }

    /// Moves the recordings of workouts that move to another id in the same transaction, all of them or those of the
    /// workouts with `rowids`. Call it before the workouts move. A recording points at its workout by that id, so the
    /// store looks at the pair only once both have moved. A workout that is there already is deleted under its old id,
    /// and that would delete the recording as well, if it still stood there.
    static func moveRecordings(_ db: Database, from: String, to: String, ofWorkouts rowids: String? = nil) throws {
        try db.execute(sql: "PRAGMA defer_foreign_keys = ON")
        let those = rowids.map { " AND (startTs, sport) IN (SELECT startTs, sport FROM workout WHERE rowid IN (\($0)))" } ?? ""
        try db.execute(sql: "UPDATE OR IGNORE workoutRecording SET deviceId = ? WHERE deviceId = ?\(those)", arguments: [to, from])
    }

    private static func eraseRecordings(_ db: Database, deviceId: String, preserveDeviceRevision: Bool = false,
                                        keepWearerRows: Bool = false)
        throws -> (changed: Bool, touchedCold: Bool) {
        if keepWearerRows { try WhoopStore.makeHostState(db) } // `wearerRows` asks it
        let before = db.totalChangesCount
        // An Undo can be the last remaining copy. Count its removal, and inspect provenance before deleting it.
        let hostIDs = [deviceId, deviceId + Self.computedSuffix]
        try UndoCopies.forgetDevice(db, deviceId: deviceId, hostIDs: hostIDs)
        var touchedCold = false
        for table in Self.deviceScopedTables where !preserveDeviceRevision || table != "analysisDeviceRevision" {
            let kept = keepWearerRows ? wearerRows[table].map { " AND NOT (\($0))" } ?? "" : ""
            try db.execute(sql: "DELETE FROM \(table) WHERE deviceId = ?\(kept)", arguments: [deviceId])
            if table == "coldHourBlock", db.changesCount > 0 { touchedCold = true }
        }
        let hasState = try db.tableExists("coreHostState")
        for id in hostIDs {
            guard let scope = SleepOverrideDevice(id) else { continue }
            try db.execute(sql: "DELETE FROM hostInputOwnership WHERE key = ?", arguments: [scope.restModeMarker])
            if hasState {
                // The kept original of each hand-edited night (window and stages) goes with the night.
                let prefix = Data("\(editBase)\(id):".utf8)
                try db.execute(sql: """
                    DELETE FROM coreHostState WHERE substr(CAST(key AS BLOB), 1, ?) = ?
                        AND instr(substr(CAST(key AS BLOB), ?), X'3A') = 0
                        AND key NOT IN (SELECT ? || deviceId || ':' || startTs FROM sleepSession WHERE deviceId = ?)
                    """, arguments: [prefix.count, prefix, prefix.count + 1, editBase, id])
                for kind in SleepOverrideDevice.Kind.allCases {
                    let prefix = Data(scope.prefix(kind).utf8)
                    try db.execute(sql: "DELETE FROM coreHostState WHERE substr(CAST(key AS BLOB), 1, ?) = ?",
                                   arguments: [prefix.count, prefix])
                }
            }
        }
        // What was worked out from its readings while another strap was in use stands under that one, and goes too. No scoring
        // pass takes it away: a pass keeps a day that it has no readings for.
        try db.execute(sql: """
            DELETE FROM dailyMetric WHERE (deviceId, day) IN (
                SELECT deviceId, day FROM scoreInputProvenance WHERE sourceId = ? AND key IN ('recovery', 'strain'))
            """, arguments: [deviceId])
        // Provenance also references the physical/import source separately from its computed namespace.
        try db.execute(sql: "DELETE FROM scoreInputProvenance WHERE sourceId = ?", arguments: [deviceId])
        let changed = db.totalChangesCount != before
        // An older id of this strap is from before the deletion, and so is what waits under it.
        for old in try olderIds(db, of: deviceId) { try noteDeletion(db, of: old) }
        return (changed, touchedCold)
    }

    /// #771: re-point the ACTIVE Oura device from its CoreBluetooth-UUID id (`activeId`, e.g.
    /// "oura-4DD70E24-…") onto its STABLE serial id (`serialId`, e.g. "oura-2H3B2405003655"), so a re-pair —
    /// which mints a fresh CB UUID — never orphans the ring's history again. The serial is read from the ring
    /// on connect, so it is the one identity that survives a factory-reset-and-adopt.
    ///
    /// SCOPE (agreed with the user): moves ONLY `activeId`'s data + registry row onto `serialId` — a plain
    /// rename when `serialId` is new, a merge (`UPDATE OR IGNORE`, canonical wins a PK clash) when it already
    /// exists from a prior pairing. Any OTHER `oura-*` rows (older pairings) are DELIBERATELY left untouched;
    /// consolidating those is a separate, explicit operation. One all-or-nothing transaction; idempotent
    /// (no-op when `activeId == serialId` or `activeId` is absent). Returns true when a re-point happened; the
    /// caller then `setActive(serialId)` so the read/write spine follows onto the serial id.
    @discardableResult
    public func adoptSerialIdentity(from activeId: String, to serialId: String) throws -> Bool {
        guard activeId != serialId else { return false }
        let (adopted, movedCold) = try syncWrite { db in
            try Self.adoptSerial(db, from: activeId, to: serialId, verifiedPeripheralId: nil)
        }
        if movedCold { WhoopStore.invalidateColdSummaryCache() }
        return adopted
    }

    public enum SerialAdoptionError: Error, Equatable, Sendable {
        case pairingMismatch
        case conflictingTarget
        /// Target already holds a distinct user entry (wearer workout, workout recording, edited sleep, or journal
        /// answer/note) on an occupied natural key. Refused atomically before advancing pairing, alias, or Undo.
        case conflictingUserEntries
    }

    /// Bind a serial read to the pairing that produced it; never repoint a different live pairing.
    public func adoptVerifiedSerial(from activeId: String, to serialId: String,
                                    peripheralId: String) async throws -> Bool {
        guard activeId != serialId else { return false }
        let (adopted, movedCold) = try await asyncWrite { db in
            try Self.adoptSerial(db, from: activeId, to: serialId, verifiedPeripheralId: peripheralId)
        }
        if movedCold { WhoopStore.invalidateColdSummaryCache() }
        return adopted
    }

    private static func adoptSerial(_ db: Database, from activeId: String, to serialId: String,
                                    verifiedPeripheralId: String?) throws -> (Bool, Bool) {
        let sql = "SELECT * FROM pairedDevice WHERE id = ?"
        guard let source = try Row.fetchOne(db, sql: sql, arguments: [activeId]).map(decode)
        else { return (false, false) }
        let target = try Row.fetchOne(db, sql: sql, arguments: [serialId]).map(decode)
        if let peripheralId = verifiedPeripheralId {
            guard !source.isImportSource, source.status != .archived, source.peripheralId == peripheralId else {
                throw SerialAdoptionError.pairingMismatch
            }
            if let target {
                guard target.brand == source.brand, target.sourceKind == source.sourceKind,
                      target.status == .archived || target.peripheralId == nil || target.peripheralId == peripheralId else {
                    throw SerialAdoptionError.conflictingTarget
                }
            }
        }
        let pairs = [(activeId, serialId), (activeId + Self.computedSuffix, serialId + Self.computedSuffix)]
        var plans: [(from: String, to: String, overrides: SleepOverrideTransferPlan)] = []
        plans.reserveCapacity(pairs.count)
        for (from, to) in pairs {
            try Self.verifyNoDistinctUserEntryCollisions(db, from: from, to: to)
            let overridePlan = try Self.planSleepOverrideTransfer(db, from: from, to: to)
            plans.append((from, to, overridePlan))
        }
        if let target {
            let status: DeviceStatus = verifiedPeripheralId == nil || source.status == .active || target.status == .active
                ? .active : .paired
            // The entry of the last pairing goes. A name that the wearer gave it since stays with the strap.
            let given = SourceIdentity.isWhoop(source) ? WhoopSerialIdentity.givenName(source.nickname) : nil
            try db.execute(sql: """
                UPDATE pairedDevice SET peripheralId = ?, model = ?, nickname = COALESCE(?, nickname, ?), status = ?, lastSeenAt = ? WHERE id = ?
                """, arguments: [source.peripheralId, source.model, given, source.nickname, status.rawValue, source.lastSeenAt, serialId])
        } else {
            try db.execute(sql: """
                INSERT INTO pairedDevice (id, brand, model, nickname, peripheralId, sourceKind, capabilities, status, addedAt, lastSeenAt)
                SELECT ?, brand, model, nickname, peripheralId, sourceKind, capabilities, status, addedAt, lastSeenAt
                FROM pairedDevice WHERE id = ?
                """, arguments: [serialId, activeId])
        }
        // Exact namespaces only: the physical pairing and its computed sibling.
        var movedCold = false
        for entry in plans {
            if try Self.moveDeviceRows(db, from: entry.from, to: entry.to, overridePlan: entry.overrides) {
                movedCold = true
            }
        }
        _ = try removePairing(db, id: activeId)
        if verifiedPeripheralId != nil {
            try db.execute(sql: "UPDATE OR IGNORE device SET id = ? WHERE id = ?", arguments: [serialId, activeId])
        }
        try db.execute(sql: "DELETE FROM device WHERE id = ?", arguments: [activeId])
        try noteNewId(db, of: activeId, is: serialId)
        try WhoopStore.markAnalysisDeviceChanged(db, deviceId: serialId)
        return (true, movedCold)
    }

    // MARK: what a reading that comes late finds

    /// Beside the entries the store keeps two notes about an id that is none any more: the id that its rows stand under now, and
    /// when the user deleted it, in unix seconds.
    private static let newIdNote = "device.idGiven.v1:", deletedNote = "device.idDeleted.v1:"

    /// The rows of `old` stand under `new` from now on: the strap got the id of its serial (`adoptSerial`), or its entry was
    /// merged into another (`WhoopRowFold.retire`). Ids that led to `old` lead on to `new`.
    static func noteNewId(_ db: Database, of old: String, is new: String) throws {
        for id in try olderIds(db, of: old) + [old] where id != new {
            try WhoopStore.set(db: db, key: newIdNote + id, value: new)
            _ = try WhoopStore.delete(db: db, key: deletedNote + id)
        }
    }

    private static func noteDeletion(_ db: Database, of id: String) throws {
        _ = try WhoopStore.delete(db: db, key: newIdNote + id)
        try WhoopStore.set(db: db, key: deletedNote + id, value: String(Int(Date().timeIntervalSince1970)))
    }

    /// The ids that `id` had before.
    private static func olderIds(_ db: Database, of id: String) throws -> [String] {
        guard try db.tableExists("coreHostState") else { return [] }
        return try String.fetchAll(db, sql: "SELECT substr(key, ?) FROM coreHostState WHERE key GLOB ? AND value = ?",
                                   arguments: [newIdNote.count + 1, newIdNote + "*", id])
    }

    /// The id under which rows that say `id` belong now. A reading or a block that was on its way while the strap got another
    /// id still says the old one, and nobody reads that any more. An id that is paired is itself, also when it was replaced or
    /// deleted once.
    ///
    /// Nil when the user deleted that strap, and `newest`, the last second of the rows, is not after that: then they must not
    /// come back. Rows from after it are nobody's to refuse, and stay under `id`.
    static func idNow(_ db: Database, of id: String, newest: @autoclosure () -> Int?) throws -> String? {
        guard try db.tableExists("coreHostState"),
              try Int.fetchOne(db, sql: "SELECT 1 FROM pairedDevice WHERE id = ?", arguments: [id]) == nil else { return id }
        if let new = try String.fetchOne(db, sql: """
            SELECT value FROM coreHostState WHERE key = ? AND value IN (SELECT id FROM pairedDevice)
            """, arguments: [newIdNote + id]) { return new }
        guard let deleted = try WhoopStore.get(db: db, key: deletedNote + id).flatMap({ Int($0) }), let last = newest(),
              last <= deleted else { return id }
        return nil
    }

    /// Android parity (plan 1.3): the same data move as `adoptSerialIdentity` when the host keeps the registry
    /// itself. Both id shapes move, canonical sensor/computed duplicates win a clash while distinct user entries
    /// refuse atomically, and the new owner is marked for analysis.
    public func reKeyDeviceData(from: String, to: String) throws {
        guard from != to else { return }
        let movedCold = try syncWrite { db -> Bool in
            let pairs = [(from, to), (from + Self.computedSuffix, to + Self.computedSuffix)]
            var plans: [(from: String, to: String, overrides: SleepOverrideTransferPlan)] = []
            plans.reserveCapacity(pairs.count)
            for (a, b) in pairs {
                try Self.verifyNoDistinctUserEntryCollisions(db, from: a, to: b)
                let overridePlan = try Self.planSleepOverrideTransfer(db, from: a, to: b)
                plans.append((a, b, overridePlan))
            }
            var movedCold = false
            for entry in plans {
                if try Self.moveDeviceRows(db, from: entry.from, to: entry.to, overridePlan: entry.overrides) {
                    movedCold = true
                }
            }
            try WhoopStore.markAnalysisDeviceChanged(db, deviceId: to)
            return movedCold
        }
        if movedCold {
            WhoopStore.invalidateColdSummaryCache()
        }
    }

    /// Rejects a namespace fold when `from` and `to` hold distinct user-authored content on an occupied primary key:
    /// wearer-entered/annotated workouts, live workout recordings, `userEdited != 0` sleep sessions, or journal entries.
    /// Exact duplicates and sensor/computed PK clashes remain allowed so canonical sensor rows still win.
    private static func verifyNoDistinctUserEntryCollisions(_ db: Database, from: String, to: String) throws {
        let args: StatementArguments = ["from": from, "to": to]

        let hasWorkoutCollision = try Bool.fetchOne(
            db,
            sql: """
                SELECT EXISTS (
                    SELECT 1
                    FROM workout src
                    JOIN workout dst
                      ON dst.deviceId = :to AND dst.startTs = src.startTs AND dst.sport = src.sport
                    LEFT JOIN workoutEnergySource srcE
                      ON srcE.deviceId = src.deviceId AND srcE.startTs = src.startTs AND srcE.sport = src.sport
                    LEFT JOIN workoutEnergySource dstE
                      ON dstE.deviceId = dst.deviceId AND dstE.startTs = dst.startTs AND dstE.sport = dst.sport
                    WHERE src.deviceId = :from
                      AND (
                          LOWER(TRIM(src.source)) IN ('manual', 'detected-confirmed')
                          OR LOWER(TRIM(src.source)) LIKE 'native-training%'
                          OR (src.notes IS NOT NULL AND TRIM(src.notes) != '')
                          OR srcE.kind = 'entered'
                      )
                      AND (
                          src.endTs IS NOT dst.endTs
                          OR LOWER(TRIM(src.source)) IS NOT LOWER(TRIM(dst.source))
                          OR src.durationS IS NOT dst.durationS
                          OR src.energyKcal IS NOT dst.energyKcal
                          OR src.distanceM IS NOT dst.distanceM
                          OR src.notes IS NOT dst.notes
                          OR src.routePolyline IS NOT dst.routePolyline
                          OR src.steps IS NOT dst.steps
                          OR (srcE.kind = 'entered' AND COALESCE(dstE.kind, '') != 'entered')
                      )
                )
                """,
            arguments: args
        ) ?? false
        if hasWorkoutCollision {
            throw SerialAdoptionError.conflictingUserEntries
        }

        let hasRecordingCollision = try Bool.fetchOne(
            db,
            sql: """
                SELECT EXISTS (
                    SELECT 1
                    FROM workoutRecording srcR
                    JOIN workout srcW
                      ON srcW.deviceId = srcR.deviceId AND srcW.startTs = srcR.startTs AND srcW.sport = srcR.sport
                    JOIN workout dstW
                      ON dstW.deviceId = :to AND dstW.startTs = srcR.startTs AND dstW.sport = srcR.sport
                    LEFT JOIN workoutRecording dstR
                      ON dstR.deviceId = :to AND dstR.startTs = srcR.startTs AND dstR.sport = srcR.sport
                    WHERE srcR.deviceId = :from
                      AND (
                          (dstR.payloadJSON IS NOT NULL AND dstR.payloadJSON IS NOT srcR.payloadJSON)
                          OR (dstR.payloadJSON IS NULL AND srcW.endTs IS NOT dstW.endTs)
                      )
                )
                """,
            arguments: args
        ) ?? false
        if hasRecordingCollision {
            throw SerialAdoptionError.conflictingUserEntries
        }

        let hasEditedSleepCollision = try Bool.fetchOne(
            db,
            sql: """
                SELECT EXISTS (
                    SELECT 1
                    FROM sleepSession src
                    JOIN sleepSession dst
                      ON dst.deviceId = :to AND dst.startTs = src.startTs
                    WHERE src.deviceId = :from
                      AND src.userEdited != 0
                      AND (
                          dst.userEdited = 0
                          OR src.endTs IS NOT dst.endTs
                          OR src.startTsAdjusted IS NOT dst.startTsAdjusted
                          OR src.stagesJSON IS NOT dst.stagesJSON
                          OR src.efficiency IS NOT dst.efficiency
                      )
                )
                """,
            arguments: args
        ) ?? false
        if hasEditedSleepCollision {
            throw SerialAdoptionError.conflictingUserEntries
        }

        let hasJournalCollision = try Bool.fetchOne(
            db,
            sql: """
                SELECT EXISTS (
                    SELECT 1
                    FROM journal src
                    JOIN journal dst
                      ON dst.deviceId = :to AND dst.day = src.day AND dst.question = src.question
                    WHERE src.deviceId = :from
                      AND (
                          src.answeredYes IS NOT dst.answeredYes
                          OR src.notes IS NOT dst.notes
                          OR src.numericValue IS NOT dst.numericValue
                      )
                )
                """,
            arguments: args
        ) ?? false
        if hasJournalCollision {
            throw SerialAdoptionError.conflictingUserEntries
        }
    }

    private struct SleepSessionEquivalenceImage: Equatable {
        let endTs: Int
        let efficiency: Double?
        let restingHr: Int?
        let avgHrv: Double?
        let stagesCanonical: String?
        let userEdited: Bool
        let startTsAdjusted: Int?
        let motionCanonical: String?
        let sleepStateCanonical: String?
        let stagingSparse: Bool?
    }

    private struct SleepOverrideTransferPlan {
        var upserts: [(key: String, value: String)] = []
        var deleteSourceRowIDs: [Int64] = []
    }

    private static func canonicalSleepJSONText(_ raw: String?) -> String? {
        guard let raw else { return nil }
        guard let data = raw.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data),
              JSONSerialization.isValidJSONObject(object),
              let canonical = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]) else {
            return raw
        }
        return String(decoding: canonical, as: UTF8.self)
    }

    private static func fetchSleepSessionEquivalenceImage(
        _ db: Database,
        deviceId: String,
        startTs: Int
    ) throws -> SleepSessionEquivalenceImage? {
        guard let row = try Row.fetchOne(
            db,
            sql: """
                SELECT endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited,
                       startTsAdjusted, motionJSON, sleepStateJSON, stagingSparse
                FROM sleepSession
                WHERE deviceId = ? AND startTs = ?
                """,
            arguments: [deviceId, startTs]
        ) else {
            return nil
        }
        return SleepSessionEquivalenceImage(
            endTs: row["endTs"],
            efficiency: row["efficiency"],
            restingHr: row["restingHr"],
            avgHrv: row["avgHrv"],
            stagesCanonical: canonicalSleepJSONText(row["stagesJSON"]),
            userEdited: ((row["userEdited"] as Int?) ?? 0) != 0,
            startTsAdjusted: row["startTsAdjusted"],
            motionCanonical: canonicalSleepJSONText(row["motionJSON"]),
            sleepStateCanonical: canonicalSleepJSONText(row["sleepStateJSON"]),
            stagingSparse: (row["stagingSparse"] as Int?).map { $0 != 0 }
        )
    }

    /// Plans and validates all `SleepOverrideDevice` (`wakeConfirm`, `splitMerge`, `restMode`) transfers from `from`
    /// to `to` before any `pairedDevice`, `sleepSession`, alias, or `UndoCopies` rows mutate.
    ///
    /// CONTRACT: planSleepOverrideTransfer(_:from:to:)
    ///   Requires: runs inside the caller's write transaction prior to mutating `sleepSession` or `coreHostState`.
    ///   Ensures:
    ///     - `.restMode` windows validate through `reboundRestWindow` (throwing `PolicyError.corruptRestWindow` on
    ///       corruption) and rebind `deviceToken` onto `to`;
    ///     - missing source `sleepSession` rows are never substituted by a matching `startTs` on `to` — orphaned
    ///       source sleep overrides are scheduled for deletion without transferring;
    ///     - when all referenced source `sleepSession` rows exist on `from`, `SleepOverrideDevice(to)` must be
    ///       representable (e.g. a 252-byte target becomes 257 bytes with `-noop`, exceeding the 256-byte limit) and
    ///       each colliding `(to, startTs)` row must be equivalent across all non-key columns, or
    ///       `SerialAdoptionError.conflictingUserEntries` is thrown before any deletion or row move;
    ///     - if `to` has no override on `nightDate`, the source decision is rebound to `to` preserving exact payload
    ///       and timestamps (`confirmedEndEpochMs`, `confirmedAtEpochMs`, `starts`, `createdAtEpochMs`);
    ///     - if `to` already holds an identical decision on `nightDate`, `to`'s record is retained and `from`'s
    ///       duplicate is deleted; if `to` holds a distinct decision, `SerialAdoptionError.conflictingUserEntries`
    ///       is thrown atomically (and corrupt destination rows throw `PolicyError`).
    private static func planSleepOverrideTransfer(
        _ db: Database,
        from: String,
        to: String
    ) throws -> SleepOverrideTransferPlan {
        var plan = SleepOverrideTransferPlan()
        guard try db.tableExists("coreHostState"), let source = SleepOverrideDevice(from) else {
            return plan
        }
        let destination = SleepOverrideDevice(to)

        for row in try source.rows(in: db, kind: .restMode) {
            if let rebound = try source.reboundRestWindow(row, to: destination) {
                plan.upserts.append(rebound)
            }
            plan.deleteSourceRowIDs.append(row["rowid"])
        }

        for kind in [SleepOverrideDevice.Kind.wakeConfirm, .splitMerge] {
            for row in try source.rows(in: db, kind: kind) {
                let rowID: Int64 = row["rowid"]
                let decision = try source.decodeSourceSleepDecision(row, kind: kind)
                switch decision {
                case .discard:
                    plan.deleteSourceRowIDs.append(rowID)
                case let .wake(day, wake):
                    guard let srcSession = try fetchSleepSessionEquivalenceImage(
                        db,
                        deviceId: from,
                        startTs: wake.startTs
                    ), srcSession.endTs > wake.startTs else {
                        // Missing source session: never substitute a matching start on destination.
                        plan.deleteSourceRowIDs.append(rowID)
                        continue
                    }
                    guard let destination else {
                        throw SerialAdoptionError.conflictingUserEntries
                    }
                    if let dstSession = try fetchSleepSessionEquivalenceImage(db, deviceId: to, startTs: wake.startTs),
                       dstSession != srcSession {
                        throw SerialAdoptionError.conflictingUserEntries
                    }
                    if let dstWake = try destination.existingWake(in: db, nightDate: day) {
                        guard dstWake.nightDate == wake.nightDate,
                              dstWake.startTs == wake.startTs,
                              dstWake.confirmedEndEpochMs == wake.confirmedEndEpochMs else {
                            throw SerialAdoptionError.conflictingUserEntries
                        }
                    } else {
                        plan.upserts.append(try source.rebindWake(wake, to: destination))
                    }
                    plan.deleteSourceRowIDs.append(rowID)
                case let .split(day, split):
                    var sourceMembers: [(startTs: Int, image: SleepSessionEquivalenceImage)] = []
                    sourceMembers.reserveCapacity(split.starts.count)
                    var missingSourceMember = false
                    for startTs in split.starts {
                        guard let srcSession = try fetchSleepSessionEquivalenceImage(
                            db,
                            deviceId: from,
                            startTs: startTs
                        ), srcSession.endTs > startTs else {
                            missingSourceMember = true
                            break
                        }
                        sourceMembers.append((startTs, srcSession))
                    }
                    if missingSourceMember {
                        // At least one split member is missing on source: never substitute destination rows.
                        plan.deleteSourceRowIDs.append(rowID)
                        continue
                    }
                    guard let destination else {
                        throw SerialAdoptionError.conflictingUserEntries
                    }
                    for member in sourceMembers {
                        if let dstSession = try fetchSleepSessionEquivalenceImage(
                            db,
                            deviceId: to,
                            startTs: member.startTs
                        ), dstSession != member.image {
                            throw SerialAdoptionError.conflictingUserEntries
                        }
                    }
                    if let dstSplit = try destination.existingSplit(in: db, nightDate: day) {
                        guard dstSplit.nightDate == split.nightDate,
                              dstSplit.starts == split.starts else {
                            throw SerialAdoptionError.conflictingUserEntries
                        }
                    } else {
                        plan.upserts.append(try source.rebindSplit(split, to: destination))
                    }
                    plan.deleteSourceRowIDs.append(rowID)
                }
            }
        }
        return plan
    }

    private static func applySleepOverrideTransfer(
        _ db: Database,
        plan: SleepOverrideTransferPlan
    ) throws {
        for rowID in plan.deleteSourceRowIDs {
            try db.execute(sql: "DELETE FROM coreHostState WHERE rowid = ?", arguments: [rowID])
        }
        for item in plan.upserts {
            try db.execute(
                sql: "INSERT INTO coreHostState(key, value) VALUES (?, ?) ON CONFLICT(key) DO NOTHING",
                arguments: [item.key, item.value]
            )
        }
    }

    @discardableResult
    private static func moveDeviceRows(
        _ db: Database,
        from: String,
        to: String,
        overridePlan: SleepOverrideTransferPlan? = nil
    ) throws -> Bool {
        try verifyNoDistinctUserEntryCollisions(db, from: from, to: to)
        let resolvedOverridePlan = try overridePlan ?? planSleepOverrideTransfer(db, from: from, to: to)
        var movedCold = false
        if let source = SleepOverrideDevice(from) {
            if let destination = SleepOverrideDevice(to) {
                try db.execute(sql: "INSERT OR IGNORE INTO hostInputOwnership(key) SELECT ? FROM hostInputOwnership WHERE key = ?",
                               arguments: [destination.restModeMarker, source.restModeMarker])
            }
            try db.execute(sql: "DELETE FROM hostInputOwnership WHERE key = ?", arguments: [source.restModeMarker])
        }
        try StrapClockRows.move(db, from: from, to: to)
        try moveRecordings(db, from: from, to: to)
        for table in deviceScopedTables {
            if table == "streamPruneDebt" {
                try db.execute(sql: """
                    INSERT INTO streamPruneDebt(deviceId, stream, changedRows, threshold, retention)
                    SELECT ?, stream, changedRows, threshold, retention FROM streamPruneDebt WHERE deviceId = ?
                    ON CONFLICT(deviceId, stream) DO UPDATE SET changedRows = changedRows + excluded.changedRows
                    """, arguments: [to, from])
                try db.execute(sql: "DELETE FROM streamPruneDebt WHERE deviceId = ?", arguments: [from])
                continue
            }
            if table == "coldHourBlock" {
                // Losslessly merge colliding `(to, hourTs)` blocks instead of dropping source hours.
                if try WhoopStore.moveColdHourBlocks(db, from: from, to: to) > 0 { movedCold = true }
                continue
            }
            let update = "UPDATE OR IGNORE \(table) SET deviceId = ? WHERE deviceId = ?"
            if table == "sleepSession", try db.tableExists("coreHostState") {
                let moved = try Int.fetchSet(db, sql: update + " RETURNING startTs", arguments: [to, from])
                try applySleepOverrideTransfer(db, plan: resolvedOverridePlan)
                for start in moved {
                    try db.execute(sql: "UPDATE OR IGNORE coreHostState SET key = ? WHERE key = ?",
                                   arguments: ["\(editBase)\(to):\(start)", "\(editBase)\(from):\(start)"])
                }
                let editPrefix = Data("\(editBase)\(from):".utf8)
                try db.execute(
                    sql: """
                        UPDATE OR IGNORE coreHostState
                        SET key = :base || :to || substr(key, length(:base || :from) + 1)
                        WHERE substr(CAST(key AS BLOB), 1, :prefixLen) = :prefix
                        """,
                    arguments: ["base": editBase, "from": from, "to": to, "prefixLen": editPrefix.count, "prefix": editPrefix]
                )
                try db.execute(
                    sql: "DELETE FROM coreHostState WHERE substr(CAST(key AS BLOB), 1, ?) = ?",
                    arguments: [editPrefix.count, editPrefix]
                )
            } else {
                try db.execute(sql: update, arguments: [to, from])
            }
            try db.execute(sql: "DELETE FROM \(table) WHERE deviceId = ?", arguments: [from])
        }
        try followMovedWorkouts(db, from: from, to: to)
        try UndoCopies.rekeyOrForgetDevice(db, from: from, to: to)
        return movedCold
    }

    // MARK: day ownership
    public struct DayOwner: Equatable { public let deviceId: String; public let locked: Bool }

    public func setDayOwner(day: String, deviceId: String, locked: Bool) throws {
        try syncWrite { db in
            try db.execute(sql: """
                INSERT INTO dayOwnership (day, deviceId, locked) VALUES (?, ?, ?)
                ON CONFLICT(day) DO UPDATE SET deviceId = excluded.deviceId, locked = excluded.locked
            """, arguments: [day, deviceId, locked ? 1 : 0])
        }
    }

    public func dayOwner(_ day: String) throws -> DayOwner? {
        try syncRead { db in
            guard let row = try Row.fetchOne(db, sql: "SELECT deviceId, locked FROM dayOwnership WHERE day = ?", arguments: [day])
            else { return nil }
            return DayOwner(deviceId: row["deviceId"], locked: (row["locked"] as Int) == 1)
        }
    }

    // MARK: mapping
    private static func upsert(_ db: Database, _ d: PairedDevice) throws {
        try db.execute(sql: """
            INSERT INTO pairedDevice (id, brand, model, nickname, peripheralId, sourceKind, capabilities, status, addedAt, lastSeenAt)
            VALUES (?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET brand=excluded.brand, model=excluded.model, nickname=excluded.nickname,
                peripheralId=excluded.peripheralId, sourceKind=excluded.sourceKind, capabilities=excluded.capabilities,
                status=excluded.status, lastSeenAt=excluded.lastSeenAt
        """, arguments: [d.id, d.brand, d.model, d.nickname, d.peripheralId, d.sourceKind.rawValue,
                         d.capabilities.map(\.rawValue).sorted().joined(separator: ","),
                         d.status.rawValue, d.addedAt, d.lastSeenAt])
    }

    private static func decode(_ row: Row) -> PairedDevice {
        // #1518: TRIM before matching. `Metric(rawValue:)` is exact, so a stored `"hr, hrv"` decoded to
        // `{hr}` — the whitespace-bearing token simply failed to parse and `compactMap` dropped it, losing
        // a real capability with nothing reporting it. Writes here are always canonical
        // (`map(\.rawValue).sorted().joined`), so a spaced token can only arrive from history: rows the
        // v36 migration rewrote before #1495 taught it to trim, or a restored backup.
        //
        // Fixing it on READ rather than with another migration is deliberate. A migration repairs the rows
        // that exist when it runs, once; trimming here self-heals every row every time it is read, including
        // any that arrive later from a restore. Kotlin never needed this — it keeps `capabilities` as a
        // String and normalises it at the registry layer, so it has no typed decode to lose anything in.
        var caps = Set(
            (row["capabilities"] as String)
                .split(separator: ",")
                .compactMap { Metric(rawValue: $0.trimmingCharacters(in: .whitespacesAndNewlines)) }
        )
        // #548: calibrated SpO₂ % is never produced from a live WHOOP path — drop a stale registry bit
        // so Devices / day-owner UI never advertise a capability AnalyticsEngine will not fill.
        let brand = row["brand"] as String
        let id = row["id"] as String
        if brand.caseInsensitiveCompare("WHOOP") == .orderedSame
            || id == "my-whoop"
            || id.hasPrefix("whoop-") {
            caps = WhoopLiveCapabilities.withoutCalibratedSpo2(caps)
        }
        return PairedDevice(id: id, brand: brand, model: row["model"], nickname: row["nickname"],
                            peripheralId: row["peripheralId"],
                            sourceKind: SourceKind(rawValue: row["sourceKind"]) ?? .liveBLE,
                            capabilities: caps, status: DeviceStatus(rawValue: row["status"]) ?? .paired,
                            addedAt: row["addedAt"], lastSeenAt: row["lastSeenAt"])
    }
}
