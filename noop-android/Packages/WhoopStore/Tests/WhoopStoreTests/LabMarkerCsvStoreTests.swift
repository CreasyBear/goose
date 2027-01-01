import Foundation
import XCTest
@testable import WhoopStore

/// Synthetic regression suite for `WhoopStore.importLabMarkerCsv` (`LAB-035`):
/// exact replay and single-counting of identical repeats, store-level bypass refusal on competing same-day
/// readings (both orders, value and unit conflicts, with an unrelated valid row), changed prior value refusal +
/// atomic zero-write rollback, preservation of the explicit `upsertLabMarkers` update path, cross-timezone
/// invariance against legacy local-noon rows, and isolated/read-only writer denial.
final class LabMarkerCsvStoreTests: XCTestCase {

    private func withScratchDirectory<T>(_ body: (URL) async throws -> T) async throws -> T {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("whoopstore-labcsv-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        return try await body(dir)
    }

    func testExactReplayAndIntraFileIdenticalRepeatsAreCountedOnce() async throws {
        let store = try await WhoopStore.inMemory()
        // 2026-01-10 12:00:00 UTC == 1_768_046_400.
        // Exact identical repeats within one batch collapse and count once.
        let batch = [
            LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
            LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
            LabMarkerCsvCandidate(markerKey: "hba1c", category: "bloodPanel", day: "2026-01-10", value: 5.2, unit: "%"),
        ]

        let first = try await store.importLabMarkerCsv(batch)
        XCTAssertEqual(first, LabMarkerCsvImportOutcome(inserted: 2, unchanged: 0))

        let ldlRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
        XCTAssertEqual(ldlRows.count, 1)
        XCTAssertEqual(ldlRows[0].id, "csv-ldl-2026-01-10")
        XCTAssertEqual(ldlRows[0].takenAt, 1_768_046_400, "canonical UTC noon independent of phone time zone")
        XCTAssertEqual(ldlRows[0].value, 3.1)
        XCTAssertEqual(ldlRows[0].unit, "mmol/L")
        XCTAssertEqual(ldlRows[0].source, "lab-csv")

        let projectedLdl = try await store.metricSeries(
            deviceId: WhoopStore.labBookSourceId,
            key: "ldl",
            from: "2026-01-01",
            to: "2026-12-31"
        )
        XCTAssertEqual(projectedLdl, [MetricPoint(day: "2026-01-10", key: "ldl", value: 3.1)])

        // Exact replay (still carrying the exact repeat) writes 0 rows and counts each unique reading once.
        let replay = try await store.importLabMarkerCsv(batch)
        XCTAssertEqual(replay, LabMarkerCsvImportOutcome(inserted: 0, unchanged: 2))

        let allRowsAfterReplay = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, category: "bloodPanel")
        XCTAssertEqual(allRowsAfterReplay.count, 2)
    }

    func testStoreLevelBypassRefusesCompetingSameDayValuesUnitsAndReversedOrderWithoutMutatingEitherTable() async throws {
        let store = try await WhoopStore.inMemory()
        let unrelatedHdl = LabMarkerCsvCandidate(
            markerKey: "hdl",
            category: "bloodPanel",
            day: "2026-02-01",
            value: 1.6,
            unit: "mmol/L"
        )

        let cases: [([LabMarkerCsvCandidate], LabMarkerCsvAmbiguousCell)] = [
            // 1. Value conflict (3.4 vs 3.1) with unrelated valid row ahead of it.
            (
                [
                    unrelatedHdl,
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.4, unit: "mmol/L"),
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                ],
                LabMarkerCsvAmbiguousCell(
                    markerKey: "ldl",
                    day: "2026-01-10",
                    firstValue: 3.4,
                    firstUnit: "mmol/L",
                    competingValue: 3.1,
                    competingUnit: "mmol/L"
                )
            ),
            // 2. Reversed order (3.1 vs 3.4) with unrelated valid row.
            (
                [
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                    unrelatedHdl,
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.4, unit: "mmol/L"),
                ],
                LabMarkerCsvAmbiguousCell(
                    markerKey: "ldl",
                    day: "2026-01-10",
                    firstValue: 3.1,
                    firstUnit: "mmol/L",
                    competingValue: 3.4,
                    competingUnit: "mmol/L"
                )
            ),
            // 3. Unit conflict (same numeric value, different unit) with unrelated valid row.
            (
                [
                    unrelatedHdl,
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mg/dL"),
                ],
                LabMarkerCsvAmbiguousCell(
                    markerKey: "ldl",
                    day: "2026-01-10",
                    firstValue: 3.1,
                    firstUnit: "mmol/L",
                    competingValue: 3.1,
                    competingUnit: "mg/dL"
                )
            ),
            // 4. Unit + value conflict in reversed unit order (mg/dL then mmol/L).
            (
                [
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 120, unit: "mg/dL"),
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                    unrelatedHdl,
                ],
                LabMarkerCsvAmbiguousCell(
                    markerKey: "ldl",
                    day: "2026-01-10",
                    firstValue: 120,
                    firstUnit: "mg/dL",
                    competingValue: 3.1,
                    competingUnit: "mmol/L"
                )
            ),
        ]

        for (batch, expectedConflict) in cases {
            do {
                _ = try await store.importLabMarkerCsv(batch)
                XCTFail("Expected ambiguousSameDayReadings refusal for \(expectedConflict)")
            } catch let LabMarkerCsvImportError.ambiguousSameDayReadings(cells) {
                XCTAssertEqual(cells, [expectedConflict])
            }
            let allLabRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, category: "bloodPanel")
            XCTAssertTrue(allLabRows.isEmpty, "labMarker must remain unmutated on ambiguous batch")
            let metricKeys = try await store.metricKeys(deviceId: WhoopStore.labBookSourceId)
            XCTAssertTrue(metricKeys.isEmpty, "metricSeries must remain unmutated on ambiguous batch")
        }
    }

    func testConflictingFileRefusesAtomicallyWhilePreservingExplicitUpsertUpdatePath() async throws {
        let store = try await WhoopStore.inMemory()
        _ = try await store.importLabMarkerCsv([
            LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
        ])
        _ = try await store.upsertLabMarkers([
            LabMarkerRow(
                id: "manual-crp",
                deviceId: WhoopStore.labBookSourceId,
                markerKey: "hs_crp",
                category: "bloodPanel",
                day: "2026-01-15",
                takenAt: 1_768_450_000,
                value: 0.9,
                valueText: nil,
                unit: "mg/L",
                source: "manual",
                note: nil,
                referenceText: nil
            ),
        ])

        let conflictingBatch = [
            LabMarkerCsvCandidate(markerKey: "hdl", category: "bloodPanel", day: "2026-02-01", value: 1.6, unit: "mmol/L"),
            LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 2.4, unit: "mmol/L"),
            LabMarkerCsvCandidate(markerKey: "hs_crp", category: "bloodPanel", day: "2026-01-15", value: 2.7, unit: "mg/L"),
        ]

        do {
            _ = try await store.importLabMarkerCsv(conflictingBatch)
            XCTFail("Expected conflictingExistingReadings error")
        } catch let LabMarkerCsvImportError.conflictingExistingReadings(conflicts) {
            XCTAssertEqual(conflicts.map(\.markerKey), ["ldl", "hs_crp"])
            XCTAssertEqual(conflicts[0].existingValue, 3.1)
            XCTAssertEqual(conflicts[0].incomingValue, 2.4)
            XCTAssertEqual(conflicts[1].existingValue, 0.9)
            XCTAssertEqual(conflicts[1].incomingValue, 2.7)
        }

        let hdlRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "hdl")
        XCTAssertTrue(hdlRows.isEmpty, "conflicting batch must roll back atomically without partial inserts")
        let hdlProj = try await store.metricSeries(
            deviceId: WhoopStore.labBookSourceId,
            key: "hdl",
            from: "2026-01-01",
            to: "2026-12-31"
        )
        XCTAssertTrue(hdlProj.isEmpty, "metricSeries must not receive unrelated row from rejected file")
        let ldlRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
        XCTAssertEqual(ldlRows.map(\.value), [3.1])
        let crpProj = try await store.metricSeries(
            deviceId: WhoopStore.labBookSourceId,
            key: "hs_crp",
            from: "2026-01-01",
            to: "2026-12-31"
        )
        XCTAssertEqual(crpProj.map(\.value), [0.9], "manual reading projection must not be replaced by conflicting CSV")

        // Explicit update path (`upsertLabMarkers`) remains intact.
        _ = try await store.upsertLabMarkers([
            LabMarkerRow(
                id: "csv-ldl-2026-01-10",
                deviceId: WhoopStore.labBookSourceId,
                markerKey: "ldl",
                category: "bloodPanel",
                day: "2026-01-10",
                takenAt: 1_768_046_400,
                value: 2.8,
                valueText: nil,
                unit: "mmol/L",
                source: "lab-csv",
                note: nil,
                referenceText: nil
            ),
        ])
        let updatedLdl = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
        XCTAssertEqual(updatedLdl.map(\.value), [2.8])
        let updatedProj = try await store.metricSeries(
            deviceId: WhoopStore.labBookSourceId,
            key: "ldl",
            from: "2026-01-01",
            to: "2026-12-31"
        )
        XCTAssertEqual(updatedProj.map(\.value), [2.8])
    }

    func testLegacyLocalNoonReadingStaysUnchangedAcrossTimeZonesAndCatchesConflicts() async throws {
        let store = try await WhoopStore.inMemory()
        let legacyNyNoon = 1_768_064_400
        _ = try await store.upsertLabMarkers([
            LabMarkerRow(
                id: "csv-ldl-2026-01-10",
                deviceId: WhoopStore.labBookSourceId,
                markerKey: "ldl",
                category: "bloodPanel",
                day: "2026-01-10",
                takenAt: legacyNyNoon,
                value: 3.4,
                valueText: nil,
                unit: "mmol/L",
                source: "lab-csv",
                note: nil,
                referenceText: nil
            ),
        ])

        let mixed = try await store.importLabMarkerCsv([
            LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.4, unit: "mmol/L"),
            LabMarkerCsvCandidate(markerKey: "hdl", category: "bloodPanel", day: "2026-01-10", value: 1.5, unit: "mmol/L"),
        ])
        XCTAssertEqual(mixed, LabMarkerCsvImportOutcome(inserted: 1, unchanged: 1))

        let ldlRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
        XCTAssertEqual(ldlRows.count, 1)
        XCTAssertEqual(ldlRows[0].takenAt, legacyNyNoon, "existing identical row stays untouched across time zones")
        let hdlRows = try await store.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "hdl")
        XCTAssertEqual(hdlRows.count, 1)
        XCTAssertEqual(hdlRows[0].takenAt, 1_768_046_400)

        do {
            _ = try await store.importLabMarkerCsv([
                LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 4.1, unit: "mmol/L"),
            ])
            XCTFail("Expected conflict against legacy local-noon row")
        } catch let LabMarkerCsvImportError.conflictingExistingReadings(conflicts) {
            XCTAssertEqual(conflicts.count, 1)
            XCTAssertEqual(conflicts[0].existingId, "csv-ldl-2026-01-10")
        }
    }

    func testDeniesMalformedInputsIsolatedWriterAndReadOnlyStore() async throws {
        try await withScratchDirectory { dir in
            let path = dir.appendingPathComponent("lab.sqlite").path
            let store = try await WhoopStore(path: path)

            do {
                _ = try await store.importLabMarkerCsv([
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-02-30", value: 3.1, unit: "mmol/L"),
                ])
                XCTFail("Expected invalidDay error")
            } catch let error as LabMarkerCsvImportError {
                XCTAssertEqual(error, .invalidDay("2026-02-30"))
            }

            let readOnly = try WhoopStore.readOnly(path: path)
            defer { try? readOnly.close() }
            do {
                _ = try await readOnly.importLabMarkerCsv([
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                ])
                XCTFail("Read-only store must refuse CSV writes")
            } catch {
                // Expected SQLite read-only refusal.
            }

            store.setDurableResetHookForTesting { _ in
                throw NSError(domain: "LabMarkerCsvStoreTests", code: 99)
            }
            _ = try? await store.syncWrite(durably: true) { db in
                try WhoopStore.set(db: db, key: "lab.csv.isolation.probe", value: "1")
            }
            XCTAssertTrue(store.isWriterIsolated)

            do {
                _ = try await store.importLabMarkerCsv([
                    LabMarkerCsvCandidate(markerKey: "ldl", category: "bloodPanel", day: "2026-01-10", value: 3.1, unit: "mmol/L"),
                ])
                XCTFail("Isolated writer must deny importLabMarkerCsv")
            } catch let WhoopStore.CoreStoreError.unavailable(reason) {
                XCTAssertTrue(reason.contains("isolated"))
            }

            store.setDurableResetHookForTesting(nil)
            try store.close()
        }
    }
}
