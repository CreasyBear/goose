import Foundation
import GRDB

// MARK: - Narrow Typed StorePort Write Transactions (Durable Registry/Dismissal + Host Mirror Mutations)

extension WhoopStore {

    private static let storePortScoringMetrics: Set<String> = [
        "vo2max", "weight", "body_fat", "body_fat_pct", "lean_mass", "lean_mass_kg", "stress",
        "rhr", "resting_hr", "rhr_primary_session", "hrv", "sleep_total_min", "sleep_performance",
        "sleep_need_min", "sleep_consistency", "steps", "active_kcal", "basal_kcal", "spo2",
        "resp_rate", "skin_temp", "workout_peak_hr", "rhythm_age_hours",
    ]

    private static func validateStorePortIdentifier(_ value: String) throws {
        guard !value.isEmpty,
              !value.utf8.contains(0),
              value == value.trimmingCharacters(in: .whitespacesAndNewlines) else {
            throw CoreStoreError.invalidArgument("Invalid identifier")
        }
    }

    // MARK: - Value Payloads

    package struct StorePortPairedDeviceRecord: Equatable, Sendable {
        package let id: String
        package let brand: String
        package let model: String
        package let nickname: String?
        package let peripheralId: String?
        package let sourceKind: String
        package let capabilities: String
        package let status: String
        package let addedAt: Int
        package let lastSeenAt: Int

        package init(
            id: String,
            brand: String,
            model: String,
            nickname: String?,
            peripheralId: String?,
            sourceKind: String,
            capabilities: String,
            status: String,
            addedAt: Int,
            lastSeenAt: Int
        ) {
            self.id = id
            self.brand = brand
            self.model = model
            self.nickname = nickname
            self.peripheralId = peripheralId
            self.sourceKind = sourceKind
            self.capabilities = capabilities
            self.status = status
            self.addedAt = addedAt
            self.lastSeenAt = lastSeenAt
        }
    }

    package enum PairedDeviceRegistryMutation: Equatable, Sendable {
        case upsert(StorePortPairedDeviceRecord)
        case touch(id: String, now: Int)
        case archive(id: String)
        case rename(id: String, nickname: String?)
        case model(id: String, model: String)
        case peripheral(id: String, pin: String?)
        case bind(id: String, pin: String)
    }

    package struct StorePortDailyMetricWrite: Equatable, Sendable {
        package let deviceId: String
        package let dayIso: String
        package let utcMidnightEpochSeconds: Int
        package let totalSleepMin: Double?
        package let efficiency: Double?
        package let deepMin: Double?
        package let remMin: Double?
        package let lightMin: Double?
        package let disturbances: Int?
        package let restingHr: Int?
        package let avgHrv: Double?
        package let recovery: Double?
        package let strain: Double?
        package let exerciseCount: Int?
        package let spo2Pct: Double?
        package let skinTempDevC: Double?
        package let respRateBpm: Double?
        package let steps: Int?
        package let activeKcalEst: Double?
        package let spo2Red: Int?
        package let spo2Ir: Int?
        package let avgSdnn: Double?
        package let skinTempC: Double?
        package let sleepHrOnly: Bool?

        package init(
            deviceId: String,
            dayIso: String,
            utcMidnightEpochSeconds: Int,
            totalSleepMin: Double?,
            efficiency: Double?,
            deepMin: Double?,
            remMin: Double?,
            lightMin: Double?,
            disturbances: Int?,
            restingHr: Int?,
            avgHrv: Double?,
            recovery: Double?,
            strain: Double?,
            exerciseCount: Int?,
            spo2Pct: Double?,
            skinTempDevC: Double?,
            respRateBpm: Double?,
            steps: Int?,
            activeKcalEst: Double?,
            spo2Red: Int?,
            spo2Ir: Int?,
            avgSdnn: Double?,
            skinTempC: Double?,
            sleepHrOnly: Bool?
        ) {
            self.deviceId = deviceId
            self.dayIso = dayIso
            self.utcMidnightEpochSeconds = utcMidnightEpochSeconds
            self.totalSleepMin = totalSleepMin
            self.efficiency = efficiency
            self.deepMin = deepMin
            self.remMin = remMin
            self.lightMin = lightMin
            self.disturbances = disturbances
            self.restingHr = restingHr
            self.avgHrv = avgHrv
            self.recovery = recovery
            self.strain = strain
            self.exerciseCount = exerciseCount
            self.spo2Pct = spo2Pct
            self.skinTempDevC = skinTempDevC
            self.respRateBpm = respRateBpm
            self.steps = steps
            self.activeKcalEst = activeKcalEst
            self.spo2Red = spo2Red
            self.spo2Ir = spo2Ir
            self.avgSdnn = avgSdnn
            self.skinTempC = skinTempC
            self.sleepHrOnly = sleepHrOnly
        }
    }

    package struct StorePortAppleDailyWrite: Equatable, Sendable {
        package let deviceId: String
        package let dayIso: String
        package let utcMidnightEpochSeconds: Int
        package let steps: Int?
        package let activeKcal: Double?
        package let basalKcal: Double?
        package let vo2max: Double?
        package let avgHr: Int?
        package let maxHr: Int?
        package let walkingHr: Int?
        package let weightKg: Double?

        package init(
            deviceId: String,
            dayIso: String,
            utcMidnightEpochSeconds: Int,
            steps: Int?,
            activeKcal: Double?,
            basalKcal: Double?,
            vo2max: Double?,
            avgHr: Int?,
            maxHr: Int?,
            walkingHr: Int?,
            weightKg: Double?
        ) {
            self.deviceId = deviceId
            self.dayIso = dayIso
            self.utcMidnightEpochSeconds = utcMidnightEpochSeconds
            self.steps = steps
            self.activeKcal = activeKcal
            self.basalKcal = basalKcal
            self.vo2max = vo2max
            self.avgHr = avgHr
            self.maxHr = maxHr
            self.walkingHr = walkingHr
            self.weightKg = weightKg
        }
    }

    package struct StorePortWorkoutWrite: Equatable, Sendable, Decodable, FetchableRecord {
        package let deviceId: String
        package let startTs: Int
        package let endTs: Int
        package let sport: String
        package let source: String
        package let durationS: Double?
        package let energyKcal: Double?
        package let avgHr: Int?
        package let maxHr: Int?
        package let strain: Double?
        package let distanceM: Double?
        package let zonesJSON: String?
        package let notes: String?
        package let routePolyline: String?
        package let steps: Int?

        package init(
            deviceId: String,
            startTs: Int,
            endTs: Int,
            sport: String,
            source: String,
            durationS: Double?,
            energyKcal: Double?,
            avgHr: Int?,
            maxHr: Int?,
            strain: Double?,
            distanceM: Double?,
            zonesJSON: String?,
            notes: String?,
            routePolyline: String?,
            steps: Int?
        ) {
            self.deviceId = deviceId
            self.startTs = startTs
            self.endTs = endTs
            self.sport = sport
            self.source = source
            self.durationS = durationS
            self.energyKcal = energyKcal
            self.avgHr = avgHr
            self.maxHr = maxHr
            self.strain = strain
            self.distanceM = distanceM
            self.zonesJSON = zonesJSON
            self.notes = notes
            self.routePolyline = routePolyline
            self.steps = steps
        }

        /// Only for a verified correction of this session's sport. Keep an incoming
        /// heart-rate pair together and reuse only the route already saved locally.
        fileprivate func fillingMissingDetails(from saved: Self) -> Self {
            let missingHR = avgHr == nil && maxHr == nil
            return Self(
                deviceId: deviceId, startTs: startTs, endTs: endTs, sport: sport, source: source,
                durationS: durationS ?? saved.durationS, energyKcal: energyKcal ?? saved.energyKcal,
                avgHr: missingHR ? saved.avgHr : avgHr, maxHr: missingHR ? saved.maxHr : maxHr,
                strain: strain ?? saved.strain, distanceM: distanceM ?? saved.distanceM,
                zonesJSON: zonesJSON ?? saved.zonesJSON, notes: notes,
                routePolyline: routePolyline ?? saved.routePolyline, steps: steps ?? saved.steps
            )
        }
    }

    package struct StorePortScoreProvenanceWrite: Equatable, Sendable {
        package let deviceId: String
        package let dayIso: String
        package let key: String
        package let sourceId: String

        package init(deviceId: String, dayIso: String, key: String, sourceId: String) {
            self.deviceId = deviceId
            self.dayIso = dayIso
            self.key = key
            self.sourceId = sourceId
        }
    }

    package struct StorePortMetricSeriesWrite: Equatable, Sendable {
        package let deviceId: String
        package let dayIso: String
        package let key: String
        package let value: Double

        package init(deviceId: String, dayIso: String, key: String, value: Double) {
            self.deviceId = deviceId
            self.dayIso = dayIso
            self.key = key
            self.value = value
        }
    }

    package struct StorePortCoachMessageWrite: Equatable, Sendable {
        package let id: String
        package let role: String
        package let text: String
        package let provider: String
        package let createdAt: Int
        package let orderIndex: Int

        package init(id: String, role: String, text: String, provider: String, createdAt: Int, orderIndex: Int) {
            self.id = id
            self.role = role
            self.text = text
            self.provider = provider
            self.createdAt = createdAt
            self.orderIndex = orderIndex
        }
    }

    package struct StorePortLabMarkerWrite: Equatable, Sendable {
        package let id: String
        package let deviceId: String
        package let markerKey: String
        package let category: String
        package let dayIso: String
        package let takenAt: Int
        package let value: Double?
        package let valueText: String?
        package let unit: String
        package let source: String
        package let note: String?
        package let referenceText: String?

        package init(
            id: String,
            deviceId: String,
            markerKey: String,
            category: String,
            dayIso: String,
            takenAt: Int,
            value: Double?,
            valueText: String?,
            unit: String,
            source: String,
            note: String?,
            referenceText: String?
        ) {
            self.id = id
            self.deviceId = deviceId
            self.markerKey = markerKey
            self.category = category
            self.dayIso = dayIso
            self.takenAt = takenAt
            self.value = value
            self.valueText = valueText
            self.unit = unit
            self.source = source
            self.note = note
            self.referenceText = referenceText
        }
    }

    package struct StorePortSleepSessionWrite: Equatable, Sendable {
        package let deviceId: String
        package let startTs: Int
        package let endTs: Int
        package let efficiency: Double?
        package let restingHr: Int?
        package let avgHrv: Double?
        package let stagesJSON: String?
        package let userEdited: Bool
        package let startTsAdjusted: Int?
        package let motionJSON: String?
        package let sleepStateJSON: String?
        package let stagingSparse: Bool?

        package init(
            deviceId: String,
            startTs: Int,
            endTs: Int,
            efficiency: Double?,
            restingHr: Int?,
            avgHrv: Double?,
            stagesJSON: String?,
            userEdited: Bool,
            startTsAdjusted: Int?,
            motionJSON: String?,
            sleepStateJSON: String?,
            stagingSparse: Bool?
        ) {
            self.deviceId = deviceId
            self.startTs = startTs
            self.endTs = endTs
            self.efficiency = efficiency
            self.restingHr = restingHr
            self.avgHrv = avgHrv
            self.stagesJSON = stagesJSON
            self.userEdited = userEdited
            self.startTsAdjusted = startTsAdjusted
            self.motionJSON = motionJSON
            self.sleepStateJSON = sleepStateJSON
            self.stagingSparse = stagingSparse
        }
    }

    // MARK: - Durable Transactions (Registry Mutations, Pin-Verified Promotion & Detected Workout Dismissal)

    /// Durably applies one `pairedDevice` registry mutation, enforcing status validation before any active-device
    /// demotion and returning `true` iff at least one row changed.
    ///
    /// CONTRACT: applyPairedDeviceRegistryChangeDurably(_:)
    ///   Requires: writer admissible, store writable, valid device identifier and status (`active`/`paired`/`archived`).
    ///   Ensures:  executes under `durableWrite` (`fullfsync = ON`, `synchronous = FULL`), demotes prior active row
    ///             only when upserting `status == "active"`, and reports exact no-op `false` when values match.
    ///   On violation: rolls back demotion and mutation, throwing `CoreStoreError` (or `CancellationError`).
    package func applyPairedDeviceRegistryChangeDurably(_ change: PairedDeviceRegistryMutation) throws -> Bool {
        try syncWriteResult(durably: true) { db -> Bool in
            try Task.checkCancellation()
            let before = db.totalChangesCount
            switch change {
            case .upsert(let row):
                try Self.validateStorePortIdentifier(row.id)
                guard ["active", "paired", "archived"].contains(row.status) else {
                    throw CoreStoreError.invalidArgument("Invalid device status")
                }
                if row.status == "active" {
                    try db.execute(
                        sql: "UPDATE pairedDevice SET status = 'paired' WHERE status = 'active' AND id <> ?",
                        arguments: [row.id]
                    )
                }
                try db.execute(
                    sql: """
                        INSERT INTO pairedDevice
                            (id, brand, model, nickname, peripheralId, sourceKind, capabilities, status, addedAt, lastSeenAt)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(id) DO UPDATE SET
                            brand = excluded.brand, model = excluded.model,
                            nickname = excluded.nickname, peripheralId = excluded.peripheralId,
                            sourceKind = excluded.sourceKind, capabilities = excluded.capabilities,
                            status = excluded.status, addedAt = excluded.addedAt, lastSeenAt = excluded.lastSeenAt
                        WHERE (brand, model, nickname, peripheralId, sourceKind, capabilities, status, addedAt, lastSeenAt)
                           IS NOT (excluded.brand, excluded.model, excluded.nickname, excluded.peripheralId,
                                   excluded.sourceKind, excluded.capabilities, excluded.status,
                                   excluded.addedAt, excluded.lastSeenAt)
                        """,
                    arguments: [
                        row.id, row.brand, row.model, row.nickname, row.peripheralId,
                        row.sourceKind, row.capabilities, row.status, row.addedAt, row.lastSeenAt,
                    ]
                )
            case let .touch(id, now):
                try Self.validateStorePortIdentifier(id)
                try db.execute(
                    sql: "UPDATE pairedDevice SET lastSeenAt = ? WHERE id = ? AND status != 'archived' AND lastSeenAt < ?",
                    arguments: [now, id, now]
                )
            case .archive(let id):
                try Self.validateStorePortIdentifier(id)
                try db.execute(
                    sql: "UPDATE pairedDevice SET status = 'archived' WHERE id = ? AND status != 'archived'",
                    arguments: [id]
                )
            case let .rename(id, name):
                try Self.validateStorePortIdentifier(id)
                try db.execute(
                    sql: "UPDATE pairedDevice SET nickname = ? WHERE id = ? AND nickname IS NOT ?",
                    arguments: [name, id, name]
                )
            case let .model(id, model):
                try Self.validateStorePortIdentifier(id)
                try db.execute(
                    sql: "UPDATE pairedDevice SET model = ? WHERE id = ? AND model IS NOT ?",
                    arguments: [model, id, model]
                )
            case let .peripheral(id, pin):
                try Self.validateStorePortIdentifier(id)
                try db.execute(
                    sql: "UPDATE pairedDevice SET peripheralId = ? WHERE id = ? AND peripheralId IS NOT ?",
                    arguments: [pin, id, pin]
                )
            case let .bind(id, pin):
                try Self.validateStorePortIdentifier(id)
                try Self.validateStorePortIdentifier(pin)
                try db.execute(
                    sql: "UPDATE pairedDevice SET peripheralId = ? WHERE id = ? AND status = 'active' AND peripheralId IS NULL",
                    arguments: [pin, id]
                )
            }
            try Task.checkCancellation()
            return db.totalChangesCount != before
        }.get()
    }

    /// Validates `(id, pin)` (`COLLATE NOCASE`) before demoting any active pairing, promotes `id` when matched,
    /// and reads the resulting `activeDeviceId` inside the same durable transaction.
    package func promotePairedDeviceDurably(
        id: String,
        pin: String?,
        commitEpochSeconds: Int
    ) throws -> (promoted: Bool, activeDeviceId: String?) {
        try syncWriteResult(durably: true) { db in
            try Task.checkCancellation()
            try Self.validateStorePortIdentifier(id)
            if let pin {
                try Self.validateStorePortIdentifier(pin)
            }
            let matches = try Bool.fetchOne(
                db,
                sql: """
                    SELECT EXISTS(
                        SELECT 1 FROM pairedDevice
                        WHERE id = ? AND (? IS NULL OR peripheralId = ? COLLATE NOCASE)
                    )
                    """,
                arguments: [id, pin, pin]
            ) == true
            if matches {
                try db.execute(
                    sql: "UPDATE pairedDevice SET status = 'paired' WHERE status = 'active' AND id <> ?",
                    arguments: [id]
                )
                try db.execute(
                    sql: "UPDATE pairedDevice SET status = 'active', lastSeenAt = ? WHERE id = ?",
                    arguments: [commitEpochSeconds, id]
                )
            }
            let active = try String.fetchOne(db, sql: DeviceRegistryStore.activeDeviceIdSQL)
            try Task.checkCancellation()
            return (promoted: matches, activeDeviceId: active)
        }.get()
    }

    /// Durably dismisses a `-noop` detected workout, recording its `dismissedWorkout` tombstone, `UndoCopies`
    /// snapshot, child-row cascade deletion, and `markHostWrite` in one atomic durable commit, while reporting
    /// transaction-scoped replay receipts when already dismissed.
    package func dismissDetectedWorkoutDurably(
        key: WorkoutKey,
        dismissedAt: Int,
        dayKey: String
    ) throws -> (changed: Bool, dismissed: Bool) {
        try Self.validateStorePortIdentifier(key.deviceId)
        try Self.validateStorePortIdentifier(key.sport)
        guard (0...253_402_300_799).contains(key.startTs),
              (0...253_402_300_799).contains(dismissedAt) else {
            throw CoreStoreError.invalidArgument("Invalid dismissal time")
        }
        return try syncWriteResult(durably: true) { db in
            try Task.checkCancellation()
            let markedEnd = try Int.fetchOne(
                db,
                sql: "SELECT endTs FROM dismissedWorkout WHERE deviceId = ? AND startTs = ?",
                arguments: [key.deviceId, key.startTs]
            )
            guard let row = try Self.workout(db, for: key) else {
                let identity = UndoCopies.key([
                    "deviceId": key.deviceId.databaseValue,
                    "startTs": key.startTs.databaseValue,
                    "sport": key.sport.databaseValue,
                ])
                let previous = try UndoCopies.whoTookAway(db, "workout", identity)
                return (changed: false, dismissed: markedEnd != nil && !previous.isEmpty)
            }
            guard row.source.lowercased().hasSuffix(DeviceRegistryStore.computedSuffix) else {
                return (changed: false, dismissed: false)
            }
            guard row.endTs > key.startTs,
                  row.endTs <= dismissedAt,
                  markedEnd == nil || markedEnd == row.endTs else {
                throw CoreStoreError.incompatible("Workout changed")
            }
            let tap = UndoTap(
                .workout,
                .deleted,
                name: key.sport,
                moment: key.startTs,
                day: dayKey,
                nowMs: clockNowMs()
            )
            guard try Self.deleteWorkout(db, key, tap) else {
                throw CoreStoreError.incompatible("Workout changed")
            }
            try Self.markHostWrite(db)
            try Task.checkCancellation()
            return (changed: true, dismissed: true)
        }.get()
    }

    // MARK: - Narrow WAL StorePort Write Transactions

    private func runStorePortWrite<T>(_ body: (Database) throws -> T) throws -> T {
        try syncWriteResult { db in
            try Task.checkCancellation()
            let result = try body(db)
            try Task.checkCancellation()
            return result
        }.get()
    }

    package func clearCoachMessagesTransaction() throws -> Bool {
        try runStorePortWrite { db in
            try db.execute(sql: "DELETE FROM coachMessage")
            return db.changesCount > 0
        }
    }

    package func deleteDailyMetricsInRangeTransaction(
        deviceId: String,
        fromDayIso: String,
        toDayIso: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: "DELETE FROM dailyMetric WHERE deviceId = ? AND day >= ? AND day <= ?",
                arguments: [deviceId, fromDayIso, toDayIso]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func deleteDismissedSleepTransaction(deviceId: String, startTs: Int) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: "DELETE FROM dismissedSleep WHERE deviceId = ? AND startTs = ?",
                arguments: [deviceId, startTs]
            )
            return db.changesCount > 0
        }
    }

    package func deleteLabMarkerRawTransaction(id: String) throws -> Bool {
        try runStorePortWrite { db in
            try db.execute(sql: "DELETE FROM labMarker WHERE id = ?", arguments: [id])
            return db.changesCount > 0
        }
    }

    package func deleteMetricSeriesTransaction(deviceId: String, key: String) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try Self.validateStorePortIdentifier(key)
            try db.execute(
                sql: "DELETE FROM metricSeries WHERE deviceId = ? AND key = ?",
                arguments: [deviceId, key]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func deleteMetricSeriesKeyInRangeTransaction(
        deviceId: String,
        fromDayIso: String,
        toDayIso: String,
        key: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try Self.validateStorePortIdentifier(key)
            try db.execute(
                sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day >= ? AND day <= ? AND key = ?",
                arguments: [deviceId, fromDayIso, toDayIso, key]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func deleteMetricSeriesPointTransaction(
        deviceId: String,
        dayIso: String,
        key: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try Self.validateStorePortIdentifier(key)
            try db.execute(
                sql: "DELETE FROM metricSeries WHERE deviceId = ? AND day = ? AND key = ?",
                arguments: [deviceId, dayIso, key]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func deleteScoreInputProvenanceInRangeTransaction(
        deviceId: String,
        fromDayIso: String,
        toDayIso: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: """
                    DELETE FROM scoreInputProvenance
                    WHERE deviceId = ? AND day >= ? AND day <= ? AND key != 'vo2max_est'
                    """,
                arguments: [deviceId, fromDayIso, toDayIso]
            )
            return db.changesCount > 0
        }
    }

    package func deleteSleepSessionRawTransaction(deviceId: String, startTs: Int) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: "DELETE FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [deviceId, startTs]
            )
            return db.changesCount > 0
        }
    }

    package func deleteWorkoutByKeyRawTransaction(
        deviceId: String,
        startTs: Int,
        sport: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: "DELETE FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                arguments: [deviceId, startTs, sport]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func hideDismissedSleepFromManagementTransaction(deviceId: String, startTs: Int) throws -> Int {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: """
                    UPDATE dismissedSleep
                    SET managementVisible = 0
                    WHERE deviceId = ? AND startTs = ? AND managementVisible = 1
                    """,
                arguments: [deviceId, startTs]
            )
            return db.changesCount
        }
    }

    package func reassignAppleDailyTransaction(from: String, to: String) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(from)
            try Self.validateStorePortIdentifier(to)
            guard from != to else { return false }
            try db.execute(
                sql: "UPDATE appleDaily SET deviceId = ? WHERE deviceId = ?",
                arguments: [to, from]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func reassignWorkoutsBySourceTransaction(
        from: String,
        to: String,
        source: String
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(from)
            try Self.validateStorePortIdentifier(to)
            guard from != to else { return false }
            try db.execute(
                sql: "UPDATE workout SET deviceId = ? WHERE deviceId = ? AND source = ?",
                arguments: [to, from, source]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func upsertStorePortDeviceTransaction(
        id: String,
        mac: String?,
        name: String?,
        firstSeen: Int?,
        lastSeen: Int?
    ) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(id)
            try db.execute(
                sql: """
                    INSERT INTO device (id, mac, name, firstSeen, lastSeen)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        mac = excluded.mac, name = excluded.name,
                        firstSeen = excluded.firstSeen, lastSeen = excluded.lastSeen
                    WHERE (mac, name, firstSeen, lastSeen)
                       IS NOT (excluded.mac, excluded.name, excluded.firstSeen, excluded.lastSeen)
                    """,
                arguments: [id, mac, name, firstSeen, lastSeen]
            )
            return db.changesCount > 0
        }
    }

    package func upsertStorePortDailyMetricsTransaction(_ rows: [StorePortDailyMetricWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO dailyMetric (
                    deviceId, day, totalSleepMin, efficiency, deepMin, remMin, lightMin, disturbances, restingHr,
                    avgHrv, recovery, strain, exerciseCount, spo2Pct, skinTempDevC, respRateBpm, steps, activeKcalEst,
                    spo2Red, spo2Ir, avgSdnn, skinTempC, sleepHrOnly
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, day) DO UPDATE SET
                    totalSleepMin = excluded.totalSleepMin, efficiency = excluded.efficiency,
                    deepMin = excluded.deepMin, remMin = excluded.remMin, lightMin = excluded.lightMin,
                    disturbances = excluded.disturbances, restingHr = excluded.restingHr, avgHrv = excluded.avgHrv,
                    recovery = excluded.recovery, strain = excluded.strain, exerciseCount = excluded.exerciseCount,
                    spo2Pct = excluded.spo2Pct, skinTempDevC = excluded.skinTempDevC,
                    respRateBpm = excluded.respRateBpm, steps = excluded.steps, activeKcalEst = excluded.activeKcalEst,
                    spo2Red = excluded.spo2Red, spo2Ir = excluded.spo2Ir, avgSdnn = excluded.avgSdnn,
                    skinTempC = excluded.skinTempC, sleepHrOnly = excluded.sleepHrOnly
                WHERE (
                    totalSleepMin, efficiency, deepMin, remMin, lightMin, disturbances, restingHr, avgHrv, recovery,
                    strain, exerciseCount, spo2Pct, skinTempDevC, respRateBpm, steps, activeKcalEst, spo2Red, spo2Ir,
                    avgSdnn, skinTempC, sleepHrOnly
                ) IS NOT (
                    excluded.totalSleepMin, excluded.efficiency, excluded.deepMin, excluded.remMin, excluded.lightMin,
                    excluded.disturbances, excluded.restingHr, excluded.avgHrv, excluded.recovery, excluded.strain,
                    excluded.exerciseCount, excluded.spo2Pct, excluded.skinTempDevC, excluded.respRateBpm,
                    excluded.steps, excluded.activeKcalEst, excluded.spo2Red, excluded.spo2Ir, excluded.avgSdnn,
                    excluded.skinTempC, excluded.sleepHrOnly
                )
                """)
            var days: [String: Set<Int>] = [:]
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                try statement.execute(arguments: [
                    row.deviceId, row.dayIso, row.totalSleepMin, row.efficiency, row.deepMin, row.remMin,
                    row.lightMin, row.disturbances, row.restingHr, row.avgHrv, row.recovery, row.strain,
                    row.exerciseCount, row.spo2Pct, row.skinTempDevC, row.respRateBpm, row.steps,
                    row.activeKcalEst, row.spo2Red, row.spo2Ir, row.avgSdnn, row.skinTempC, row.sleepHrOnly,
                ])
                if db.changesCount > 0 {
                    changed = true
                    days[row.deviceId, default: []].insert(row.utcMidnightEpochSeconds)
                }
            }
            for (device, timestamps) in days {
                try Self.markAnalysisInputsChanged(db, deviceId: device, timestamps: timestamps)
            }
            return changed
        }
    }

    package func upsertStorePortAppleDailyTransaction(_ rows: [StorePortAppleDailyWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO appleDaily
                    (deviceId, day, steps, activeKcal, basalKcal, vo2max, avgHr, maxHr, walkingHr, weightKg)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, day) DO UPDATE SET
                    steps = excluded.steps, activeKcal = excluded.activeKcal, basalKcal = excluded.basalKcal,
                    vo2max = excluded.vo2max, avgHr = excluded.avgHr, maxHr = excluded.maxHr,
                    walkingHr = excluded.walkingHr, weightKg = excluded.weightKg
                WHERE (steps, activeKcal, basalKcal, vo2max, avgHr, maxHr, walkingHr, weightKg)
                   IS NOT (excluded.steps, excluded.activeKcal, excluded.basalKcal, excluded.vo2max,
                           excluded.avgHr, excluded.maxHr, excluded.walkingHr, excluded.weightKg)
                """)
            var days: [String: Set<Int>] = [:]
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                try statement.execute(arguments: [
                    row.deviceId, row.dayIso, row.steps, row.activeKcal, row.basalKcal,
                    row.vo2max, row.avgHr, row.maxHr, row.walkingHr, row.weightKg,
                ])
                if db.changesCount > 0 {
                    changed = true
                    days[row.deviceId, default: []].insert(row.utcMidnightEpochSeconds)
                }
            }
            for (device, timestamps) in days {
                try Self.markAnalysisInputsChanged(db, deviceId: device, timestamps: timestamps)
            }
            return changed
        }
    }

    /// Upserts a batch of `StorePort` workouts atomically, reporting `false` on no-op replays and protecting
    /// existing wearer-logged workouts (`manual`, `detected-confirmed`, `native-training*`) and `dismissedWorkout`
    /// tombstones whenever an incoming row is non-wearer-logged (`DATA-012`).
    package func upsertStorePortWorkoutsTransaction(
        _ rows: [StorePortWorkoutWrite],
        replacingHealthConnectTitles titles: [StorePortWorkoutWrite] = []
    ) throws -> Bool {
        try runStorePortWrite { db in
            var batch = rows
            let corrections = try Self.prepareHealthConnectTitles(db, titles, incoming: &batch)
            let statement = try db.cachedStatement(sql: """
                INSERT INTO workout (
                    deviceId, startTs, endTs, sport, source, durationS, energyKcal, avgHr, maxHr, strain, distanceM,
                    zonesJSON, notes, routePolyline, steps
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, startTs, sport) DO UPDATE SET
                    endTs = excluded.endTs, source = excluded.source, durationS = excluded.durationS,
                    energyKcal = excluded.energyKcal, avgHr = excluded.avgHr, maxHr = excluded.maxHr,
                    strain = excluded.strain, distanceM = excluded.distanceM, zonesJSON = excluded.zonesJSON,
                    notes = excluded.notes, routePolyline = excluded.routePolyline, steps = excluded.steps
                WHERE (
                    (LOWER(TRIM(excluded.source)) IN ('manual', 'detected-confirmed')
                        OR LOWER(TRIM(excluded.source)) LIKE 'native-training%')
                    OR NOT (LOWER(TRIM(workout.source)) IN ('manual', 'detected-confirmed')
                        OR LOWER(TRIM(workout.source)) LIKE 'native-training%')
                ) AND (
                    endTs, source, durationS, energyKcal, avgHr, maxHr, strain, distanceM, zonesJSON, notes,
                    routePolyline, steps
                ) IS NOT (
                    excluded.endTs, excluded.source, excluded.durationS, excluded.energyKcal, excluded.avgHr,
                    excluded.maxHr, excluded.strain, excluded.distanceM, excluded.zonesJSON, excluded.notes,
                    excluded.routePolyline, excluded.steps
                )
                """)
            var changed = false
            for row in batch {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                    throw CoreStoreError.invalidArgument("Invalid interval")
                }
                try Self.validateStorePortIdentifier(row.sport)
                try Self.validateStorePortIdentifier(row.source)
                if !Self.isWearerLoggedWorkoutSource(row.source),
                   try Self.isWorkoutSuppressedByDismissal(
                       db,
                       deviceId: row.deviceId,
                       startTs: row.startTs,
                       endTs: row.endTs
                   ) {
                    continue
                }
                try statement.execute(arguments: [
                    row.deviceId, row.startTs, row.endTs, row.sport, row.source, row.durationS,
                    row.energyKcal, row.avgHr, row.maxHr, row.strain, row.distanceM, row.zonesJSON,
                    row.notes, row.routePolyline, row.steps,
                ])
                if db.changesCount > 0 {
                    changed = true
                }
            }
            for (old, index) in corrections {
                try Task.checkCancellation()
                // Suppression or a protected destination must never consume the old row.
                guard try Self.storedWorkout(db, batch[index]) == batch[index],
                      try Self.storedWorkout(db, old) == old else {
                    throw CoreStoreError.incompatible("Workout changed")
                }
                try db.execute(sql: "DELETE FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
                               arguments: [old.deviceId, old.startTs, old.sport])
                guard db.changesCount == 1 else { throw CoreStoreError.incompatible("Workout changed") }
                changed = true
            }
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    private static func storedWorkout(_ db: Database, _ row: StorePortWorkoutWrite) throws -> StorePortWorkoutWrite? {
        try StorePortWorkoutWrite.fetchOne(db,
            sql: "SELECT * FROM workout WHERE deviceId = ? AND startTs = ? AND sport = ?",
            arguments: [row.deviceId, row.startTs, row.sport])
    }

    /// A title is an expected snapshot, never a source of data on its own. Read under
    /// the writer lock so a stale request cannot restore details after deletion.
    private static func prepareHealthConnectTitles(
        _ db: Database, _ titles: [StorePortWorkoutWrite], incoming: inout [StorePortWorkoutWrite]
    ) throws -> [(StorePortWorkoutWrite, Int)] {
        guard !titles.isEmpty else { return [] }
        let byStart = Dictionary(grouping: incoming.indices, by: { incoming[$0].startTs })
        var corrections: [(StorePortWorkoutWrite, Int)] = []
        for old in titles {
            try Task.checkCancellation()
            let candidates = byStart[old.startTs, default: []].filter { incoming[$0].deviceId == old.deviceId }
            let matches = candidates.filter { incoming[$0].notes?.trimmingCharacters(in: .whitespacesAndNewlines) == old.sport }
            guard old.deviceId == "health-connect", old.source == "health-connect", !old.sport.isEmpty,
                  matches.count == 1, let index = matches.first,
                  !candidates.contains(where: { incoming[$0].sport == old.sport }),
                  candidates.filter({ incoming[$0].sport == incoming[index].sport }).count == 1,
                  incoming[index].source == old.source, incoming[index].endTs == old.endTs else {
                throw CoreStoreError.invalidArgument("Invalid Health Connect title replacement")
            }
            let current = try storedWorkout(db, old)
            let destination = try storedWorkout(db, incoming[index])
            guard try !isWorkoutSuppressedByDismissal(db, deviceId: old.deviceId, startTs: old.startTs, endTs: old.endTs),
                  current == nil || current == old,
                  old.notes == nil || old.notes?.trimmingCharacters(in: .whitespacesAndNewlines) == old.sport else {
                throw CoreStoreError.incompatible("Workout changed")
            }
            if let destination {
                guard destination.source == old.source, destination.endTs == old.endTs,
                      destination.notes?.trimmingCharacters(in: .whitespacesAndNewlines) == old.sport else {
                    throw CoreStoreError.incompatible("Workout changed")
                }
                incoming[index] = incoming[index].fillingMissingDetails(from: destination)
            }
            if let current {
                incoming[index] = incoming[index].fillingMissingDetails(from: current)
                corrections.append((old, index))
            } else if incoming[index] != destination {
                throw CoreStoreError.incompatible("Workout changed")
            }
        }
        return corrections
    }

    package func upsertStorePortScoreInputProvenanceTransaction(
        _ rows: [StorePortScoreProvenanceWrite]
    ) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO scoreInputProvenance (deviceId, day, key, sourceId)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(deviceId, day, key) DO UPDATE SET
                    sourceId = excluded.sourceId
                WHERE (sourceId) IS NOT (excluded.sourceId)
                """)
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                try Self.validateStorePortIdentifier(row.key)
                try statement.execute(arguments: [row.deviceId, row.dayIso, row.key, row.sourceId])
                if db.changesCount > 0 {
                    changed = true
                }
            }
            return changed
        }
    }

    package func upsertStorePortMetricSeriesTransaction(_ rows: [StorePortMetricSeriesWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO metricSeries (deviceId, day, key, value)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(deviceId, day, key) DO UPDATE SET
                    value = excluded.value
                WHERE (value) IS NOT (excluded.value)
                """)
            var scoring = false
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                try Self.validateStorePortIdentifier(row.key)
                try statement.execute(arguments: [row.deviceId, row.dayIso, row.key, row.value])
                if db.changesCount > 0 {
                    changed = true
                    if Self.storePortScoringMetrics.contains(row.key.lowercased()) {
                        scoring = true
                    }
                }
            }
            if scoring { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func insertCoachMessagesRawTransaction(_ rows: [StorePortCoachMessageWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO coachMessage (id, role, text, provider, createdAt, orderIndex)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    role = excluded.role, text = excluded.text, provider = excluded.provider,
                    createdAt = excluded.createdAt, orderIndex = excluded.orderIndex
                WHERE (role, text, provider, createdAt, orderIndex)
                   IS NOT (excluded.role, excluded.text, excluded.provider, excluded.createdAt, excluded.orderIndex)
                """)
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.id)
                try statement.execute(arguments: [
                    row.id, row.role, row.text, row.provider, row.createdAt, row.orderIndex,
                ])
                if db.changesCount > 0 {
                    changed = true
                }
            }
            return changed
        }
    }

    package func insertLabMarkersRawTransaction(_ rows: [StorePortLabMarkerWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT OR REPLACE INTO labMarker
                    (id, deviceId, markerKey, category, day, takenAt, value, valueText, unit, source, note, referenceText)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                try Self.validateStorePortIdentifier(row.id)
                try statement.execute(arguments: [
                    row.id, row.deviceId, row.markerKey, row.category, row.dayIso, row.takenAt,
                    row.value, row.valueText, row.unit, row.source, row.note, row.referenceText,
                ])
                if db.changesCount > 0 {
                    changed = true
                }
            }
            return changed
        }
    }

    package func setStorePortDayOwnerTransaction(dayIso: String, deviceId: String, locked: Bool) throws -> Bool {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(deviceId)
            try db.execute(
                sql: """
                    INSERT INTO dayOwnership (day, deviceId, locked)
                    VALUES (?, ?, ?)
                    ON CONFLICT(day) DO UPDATE SET
                        deviceId = excluded.deviceId, locked = excluded.locked
                    WHERE (deviceId, locked) IS NOT (excluded.deviceId, excluded.locked)
                    """,
                arguments: [dayIso, deviceId, locked]
            )
            let changed = db.changesCount > 0
            if changed { try Self.markHostWrite(db) }
            return changed
        }
    }

    package func updateStorePortSleepSessionTransaction(_ row: StorePortSleepSessionWrite) throws -> Int {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(row.deviceId)
            guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                throw CoreStoreError.invalidArgument("Invalid interval")
            }
            try db.execute(
                sql: """
                    UPDATE sleepSession
                    SET endTs = ?, efficiency = ?, restingHr = ?, avgHrv = ?, stagesJSON = ?, userEdited = ?,
                        startTsAdjusted = ?, motionJSON = ?, sleepStateJSON = ?, stagingSparse = ?
                    WHERE deviceId = ? AND startTs = ?
                    """,
                arguments: [
                    row.endTs, row.efficiency, row.restingHr, row.avgHrv, row.stagesJSON, row.userEdited,
                    row.startTsAdjusted, row.motionJSON, row.sleepStateJSON, row.stagingSparse,
                    row.deviceId, row.startTs,
                ]
            )
            let count = db.changesCount
            if count > 0 { try Self.markHostWrite(db) }
            return count
        }
    }

    package func upsertStorePortSleepSessionsTransaction(_ rows: [StorePortSleepSessionWrite]) throws -> Bool {
        try runStorePortWrite { db in
            let statement = try db.cachedStatement(sql: """
                INSERT INTO sleepSession (
                    deviceId, startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited, startTsAdjusted,
                    motionJSON, sleepStateJSON, stagingSparse
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(deviceId, startTs) DO UPDATE SET
                    endTs = excluded.endTs, efficiency = excluded.efficiency, restingHr = excluded.restingHr,
                    avgHrv = excluded.avgHrv, stagesJSON = excluded.stagesJSON, userEdited = excluded.userEdited,
                    startTsAdjusted = excluded.startTsAdjusted, motionJSON = excluded.motionJSON,
                    sleepStateJSON = excluded.sleepStateJSON, stagingSparse = excluded.stagingSparse
                WHERE sleepSession.userEdited = 0 AND (
                    endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited, startTsAdjusted, motionJSON,
                    sleepStateJSON, stagingSparse
                ) IS NOT (
                    excluded.endTs, excluded.efficiency, excluded.restingHr, excluded.avgHrv, excluded.stagesJSON,
                    excluded.userEdited, excluded.startTsAdjusted, excluded.motionJSON, excluded.sleepStateJSON,
                    excluded.stagingSparse
                )
                """)
            var changed = false
            for row in rows {
                try Task.checkCancellation()
                try Self.validateStorePortIdentifier(row.deviceId)
                guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                    throw CoreStoreError.invalidArgument("Invalid interval")
                }
                guard !row.userEdited else {
                    throw CoreStoreError.busy("Use the sleep editor")
                }
                let existingEdited = try Bool.fetchOne(
                    db,
                    sql: "SELECT userEdited != 0 FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                    arguments: [row.deviceId, row.startTs]
                ) ?? false
                if !existingEdited,
                   try Self.isSleepSuppressedByDismissal(
                       db,
                       deviceId: row.deviceId,
                       startTs: row.startTs,
                       effectiveStartTs: row.startTsAdjusted ?? row.startTs,
                       endTs: row.endTs
                   ) {
                    continue
                }
                try statement.execute(arguments: [
                    row.deviceId, row.startTs, row.endTs, row.efficiency, row.restingHr, row.avgHrv,
                    row.stagesJSON, row.userEdited, row.startTsAdjusted, row.motionJSON,
                    row.sleepStateJSON, row.stagingSparse,
                ])
                if db.changesCount > 0 {
                    changed = true
                }
            }
            return changed
        }
    }

    package func insertStorePortSleepSessionTransaction(_ row: StorePortSleepSessionWrite) throws -> Int {
        try runStorePortWrite { db in
            try Self.validateStorePortIdentifier(row.deviceId)
            guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                throw CoreStoreError.invalidArgument("Invalid interval")
            }
            guard !row.userEdited else {
                throw CoreStoreError.busy("Use the sleep editor")
            }
            let existingEdited = try Bool.fetchOne(
                db,
                sql: "SELECT userEdited != 0 FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [row.deviceId, row.startTs]
            ) ?? false
            if !existingEdited,
               try Self.isSleepSuppressedByDismissal(
                   db,
                   deviceId: row.deviceId,
                   startTs: row.startTs,
                   effectiveStartTs: row.startTsAdjusted ?? row.startTs,
                   endTs: row.endTs
               ) {
                return -1
            }
            try db.execute(
                sql: """
                    INSERT INTO sleepSession (
                        deviceId, startTs, endTs, efficiency, restingHr, avgHrv, stagesJSON, userEdited, startTsAdjusted,
                        motionJSON, sleepStateJSON, stagingSparse
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(deviceId, startTs) DO NOTHING
                    """,
                arguments: [
                    row.deviceId, row.startTs, row.endTs, row.efficiency, row.restingHr, row.avgHrv,
                    row.stagesJSON, row.userEdited, row.startTsAdjusted, row.motionJSON,
                    row.sleepStateJSON, row.stagingSparse,
                ]
            )
            return db.changesCount > 0 ? Int(db.lastInsertedRowID) : -1
        }
    }
}
