import Foundation
import GRDB

// MARK: - Typed Atomic CSV Import for Lab Book Markers (LAB-035)

/// One dated CSV lab reading candidate for atomic comparison and insert (`LAB-035`).
public struct LabMarkerCsvCandidate: Equatable, Sendable {
    public var markerKey: String
    public var category: String
    /// Literal `yyyy-MM-dd` draw date from the CSV.
    public var day: String
    public var value: Double
    public var unit: String
    public var note: String?
    public var referenceText: String?

    public init(
        markerKey: String,
        category: String,
        day: String,
        value: Double,
        unit: String,
        note: String? = nil,
        referenceText: String? = nil
    ) {
        self.markerKey = markerKey
        self.category = category
        self.day = day
        self.value = value
        self.unit = unit
        self.note = note
        self.referenceText = referenceText
    }
}

/// Competing distinct readings supplied within the same CSV batch for one `(markerKey, day)` cell.
public struct LabMarkerCsvAmbiguousCell: Equatable, Sendable {
    public var markerKey: String
    public var day: String
    public var firstValue: Double
    public var firstUnit: String
    public var competingValue: Double
    public var competingUnit: String

    public init(
        markerKey: String,
        day: String,
        firstValue: Double,
        firstUnit: String,
        competingValue: Double,
        competingUnit: String
    ) {
        self.markerKey = markerKey
        self.day = day
        self.firstValue = firstValue
        self.firstUnit = firstUnit
        self.competingValue = competingValue
        self.competingUnit = competingUnit
    }
}

/// Stored reading that conflicts with an incoming CSV candidate on `(deviceId, markerKey, day)` or row `id`.
public struct LabMarkerCsvConflict: Equatable, Sendable {
    public var existingId: String
    public var deviceId: String
    public var markerKey: String
    public var day: String
    public var existingValue: Double?
    public var existingValueText: String?
    public var existingUnit: String
    public var incomingValue: Double
    public var incomingUnit: String

    public init(
        existingId: String,
        deviceId: String,
        markerKey: String,
        day: String,
        existingValue: Double?,
        existingValueText: String?,
        existingUnit: String,
        incomingValue: Double,
        incomingUnit: String
    ) {
        self.existingId = existingId
        self.deviceId = deviceId
        self.markerKey = markerKey
        self.day = day
        self.existingValue = existingValue
        self.existingValueText = existingValueText
        self.existingUnit = existingUnit
        self.incomingValue = incomingValue
        self.incomingUnit = incomingUnit
    }
}

public enum LabMarkerCsvImportError: Error, Equatable, Sendable {
    case emptyDeviceOrSource
    case emptyMarkerKey
    case invalidDay(String)
    case nonFiniteValue(markerKey: String, day: String)
    case ambiguousSameDayReadings([LabMarkerCsvAmbiguousCell])
    case conflictingExistingReadings([LabMarkerCsvConflict])
}

public struct LabMarkerCsvImportOutcome: Equatable, Sendable {
    /// Newly inserted distinct `(markerKey, day)` readings persisted in this transaction.
    public var inserted: Int
    /// Distinct `(markerKey, day)` readings already stored identically (`0` writes performed).
    public var unchanged: Int

    public init(inserted: Int, unchanged: Int) {
        self.inserted = inserted
        self.unchanged = unchanged
    }
}

extension WhoopStore {

    /// Atomically validates intra-batch consistency, folds exact identical repeats once, compares CSV lab marker
    /// candidates against stored readings on `(deviceId, markerKey, day)`, and writes only genuinely new readings at
    /// canonical UTC noon (`12:00:00 UTC`), keeping identical re-imports unchanged across time zones and refusing
    /// ambiguous or conflicting files before mutating `labMarker` or `metricSeries` (`LAB-035`).
    ///
    /// CONTRACT: importLabMarkerCsv(_:deviceId:source:)
    ///   Requires: - store writer is admissible (`!isWriterIsolated`) and writable (`!readOnly`), task not cancelled;
    ///             - `deviceId` and `source` are non-empty;
    ///             - every candidate carries a non-empty `markerKey`, a valid Gregorian `yyyy-MM-dd` `day`, and a
    ///               finite `value`.
    ///   Ensures:  - exact identical repeats for the same `(markerKey, day)` within `candidates` collapse and are
    ///               counted once;
    ///             - if `candidates` supplies two or more distinct readings (differing in value, unit, category, note,
    ///               or reference range, in any order) for the same `(markerKey, day)`, throws
    ///               `LabMarkerCsvImportError.ambiguousSameDayReadings` before mutating `labMarker` or `metricSeries`;
    ///             - identical stored readings on `(deviceId, markerKey, day)` (including rows previously written at
    ///               phone-local noon in another time zone) are reported in `unchanged` with 0 database mutations;
    ///             - if any stored reading on `(deviceId, markerKey, day)` or target `id` disagrees in value, unit,
    ///               qualitative text, category, note, or reference range, throws
    ///               `LabMarkerCsvImportError.conflictingExistingReadings` before mutating `labMarker` or `metricSeries`;
    ///             - newly inserted rows write canonical UTC-noon `takenAt` and update `metricSeries` under
    ///               `WhoopStore.labBookSourceId` using latest-numeric-per-day projection, leaving `upsertLabMarkers`
    ///               (the explicit update path) unchanged.
    ///   Invariant: `labMarker` and `metricSeries` stay consistent across commit and rollback; rejected files write 0 rows.
    ///   On violation: throws `CancellationError`, `CoreStoreError.unavailable` (if isolated), `LabMarkerCsvImportError`,
    ///                 or underlying SQLite write error.
    public func importLabMarkerCsv(
        _ candidates: [LabMarkerCsvCandidate],
        deviceId: String = WhoopStore.labBookSourceId,
        source: String = "lab-csv"
    ) async throws -> LabMarkerCsvImportOutcome {
        try Task.checkCancellation()
        if isWriterIsolated {
            _ = try syncWrite { _ in () }
        }
        let trimmedDevice = deviceId.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedSource = source.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedDevice.isEmpty, !trimmedSource.isEmpty else {
            throw LabMarkerCsvImportError.emptyDeviceOrSource
        }
        guard !candidates.isEmpty else {
            return LabMarkerCsvImportOutcome(inserted: 0, unchanged: 0)
        }

        struct PreparedEntry {
            let candidate: LabMarkerCsvCandidate
            let rowId: String
            let utcNoon: Int
        }

        struct CellKey: Hashable {
            let markerKey: String
            let day: String
        }

        // Validate every row, fold exact identical repeats once, and record any competing same-day reading
        // in encounter order without dropping the earlier candidate.
        var uniqueByCell: [CellKey: PreparedEntry] = [:]
        var ambiguousCells: [LabMarkerCsvAmbiguousCell] = []
        for raw in candidates {
            let markerKey = raw.markerKey.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !markerKey.isEmpty else {
                throw LabMarkerCsvImportError.emptyMarkerKey
            }
            guard let utcNoon = Self.strictUtcNoonEpoch(forIsoDay: raw.day) else {
                throw LabMarkerCsvImportError.invalidDay(raw.day)
            }
            guard raw.value.isFinite else {
                throw LabMarkerCsvImportError.nonFiniteValue(markerKey: markerKey, day: raw.day)
            }
            var normalized = raw
            normalized.markerKey = markerKey
            let cell = CellKey(markerKey: markerKey, day: raw.day)
            if let first = uniqueByCell[cell] {
                if first.candidate != normalized {
                    ambiguousCells.append(
                        LabMarkerCsvAmbiguousCell(
                            markerKey: markerKey,
                            day: raw.day,
                            firstValue: first.candidate.value,
                            firstUnit: first.candidate.unit,
                            competingValue: normalized.value,
                            competingUnit: normalized.unit
                        )
                    )
                }
                continue
            }
            let rowId = trimmedDevice == Self.labBookSourceId
                ? "csv-\(markerKey)-\(raw.day)"
                : "csv-\(trimmedDevice)-\(markerKey)-\(raw.day)"
            uniqueByCell[cell] = PreparedEntry(
                candidate: normalized,
                rowId: rowId,
                utcNoon: utcNoon
            )
        }

        if !ambiguousCells.isEmpty {
            throw LabMarkerCsvImportError.ambiguousSameDayReadings(ambiguousCells)
        }

        let orderedEntries = uniqueByCell.values.sorted { lhs, rhs in
            if lhs.candidate.day != rhs.candidate.day {
                return lhs.candidate.day < rhs.candidate.day
            }
            return lhs.candidate.markerKey < rhs.candidate.markerKey
        }

        return try syncWrite { db in
            try Task.checkCancellation()
            var conflicts: [LabMarkerCsvConflict] = []
            var toInsert: [PreparedEntry] = []
            var unchangedCount = 0

            for entry in orderedEntries {
                let c = entry.candidate
                let existingRows = try Row.fetchAll(
                    db,
                    sql: """
                        SELECT * FROM labMarker
                        WHERE (deviceId = ? AND markerKey = ? AND day = ?)
                           OR id = ?
                        ORDER BY takenAt ASC, id ASC
                        """,
                    arguments: [trimmedDevice, c.markerKey, c.day, entry.rowId]
                ).map(LabMarkerRow.decode)

                if existingRows.isEmpty {
                    toInsert.append(entry)
                    continue
                }

                var rowConflicts = false
                for existing in existingRows {
                    let matches = existing.deviceId == trimmedDevice
                        && existing.markerKey == c.markerKey
                        && existing.day == c.day
                        && existing.category == c.category
                        && existing.value == c.value
                        && existing.valueText == nil
                        && existing.unit == c.unit
                        && existing.note == c.note
                        && existing.referenceText == c.referenceText
                    if !matches {
                        rowConflicts = true
                        conflicts.append(
                            LabMarkerCsvConflict(
                                existingId: existing.id,
                                deviceId: existing.deviceId,
                                markerKey: c.markerKey,
                                day: c.day,
                                existingValue: existing.value,
                                existingValueText: existing.valueText,
                                existingUnit: existing.unit,
                                incomingValue: c.value,
                                incomingUnit: c.unit
                            )
                        )
                    }
                }
                if !rowConflicts {
                    unchangedCount += 1
                }
            }

            if !conflicts.isEmpty {
                throw LabMarkerCsvImportError.conflictingExistingReadings(conflicts)
            }

            guard !toInsert.isEmpty else {
                return LabMarkerCsvImportOutcome(inserted: 0, unchanged: unchangedCount)
            }

            for entry in toInsert {
                let c = entry.candidate
                try db.execute(
                    sql: """
                        INSERT INTO labMarker
                            (id, deviceId, markerKey, category, day, takenAt,
                             value, valueText, unit, source, note, referenceText)
                        VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)
                        """,
                    arguments: [
                        entry.rowId, trimmedDevice, c.markerKey, c.category, c.day, entry.utcNoon,
                        c.value, c.unit, trimmedSource, c.note, c.referenceText,
                    ]
                )
                try Self.projectLatestNumericLabMarkerCell(
                    db,
                    deviceId: trimmedDevice,
                    markerKey: c.markerKey,
                    day: c.day
                )
            }

            try Task.checkCancellation()
            return LabMarkerCsvImportOutcome(inserted: toInsert.count, unchanged: unchangedCount)
        }
    }

    /// Recomputes the `metricSeries` cell under `WhoopStore.labBookSourceId` for `(deviceId, markerKey, day)` using
    /// the latest numeric `takenAt` row (`LabBookProjection.project(.latest)` semantics).
    private static func projectLatestNumericLabMarkerCell(
        _ db: Database,
        deviceId: String,
        markerKey: String,
        day: String
    ) throws {
        let latest = try Double.fetchOne(
            db,
            sql: """
                SELECT value FROM labMarker
                WHERE deviceId = ? AND markerKey = ? AND day = ? AND value IS NOT NULL
                ORDER BY takenAt DESC
                LIMIT 1
                """,
            arguments: [deviceId, markerKey, day]
        )
        if let v = latest {
            try db.execute(
                sql: """
                    INSERT INTO metricSeries (deviceId, day, key, value)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(deviceId, day, key) DO UPDATE SET value = excluded.value
                    """,
                arguments: [Self.labBookSourceId, day, markerKey, v]
            )
        } else {
            try db.execute(
                sql: """
                    DELETE FROM metricSeries
                    WHERE deviceId = ? AND day = ? AND key = ?
                    """,
                arguments: [Self.labBookSourceId, day, markerKey]
            )
        }
    }

    /// Parses a strict 10-character `yyyy-MM-dd` Gregorian date into `12:00:00 UTC` epoch seconds, rejecting
    /// malformed strings or out-of-range calendar days (such as `2026-02-30`).
    private static func strictUtcNoonEpoch(forIsoDay day: String) -> Int? {
        let utf8 = Array(day.utf8)
        guard utf8.count == 10, utf8[4] == 45, utf8[7] == 45 else { return nil }
        let parts = day.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3,
              parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              let year = Int(parts[0]),
              let month = Int(parts[1]), (1...12).contains(month),
              let dayOfMonth = Int(parts[2]), (1...31).contains(dayOfMonth) else {
            return nil
        }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0) ?? .gmt
        var comps = DateComponents()
        comps.year = year
        comps.month = month
        comps.day = dayOfMonth
        comps.hour = 12
        comps.minute = 0
        comps.second = 0
        guard let date = cal.date(from: comps) else { return nil }
        let roundTrip = cal.dateComponents([.year, .month, .day], from: date)
        guard roundTrip.year == year, roundTrip.month == month, roundTrip.day == dayOfMonth else {
            return nil
        }
        return Int(date.timeIntervalSince1970)
    }
}
