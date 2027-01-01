import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import StrandImport
import Testing
import WhoopStore
@testable import GooseiOS

/// Synthetic host contract tests for `BloodworkVaultScreen` / `BloodworkVaultWorker` CSV import (`LAB-035`):
/// exact replay and single-counting of identical repeats, refusal + user explanation on intra-file competing
/// same-day readings (both orders, value and unit conflicts, with an unrelated valid row), changed prior value
/// refusal, cross-timezone stability, stale picker generation / active restore denial, and Sample isolation.
@MainActor
@Suite(.serialized)
struct BloodworkCsvImportContractTests {
    private final class Fixture {
        let root: URL
        let defaultsSuite: String
        let defaults: UserDefaults
        let coordinator: GooseStoreCoordinator
        let model: GooseAppModel

        @MainActor
        init() throws {
            root = FileManager.default.temporaryDirectory
                .appendingPathComponent("goose-bloodwork-csv-\(UUID().uuidString)", isDirectory: true)
            let sampleRoot = root.appendingPathComponent("samples", isDirectory: true)
            try FileManager.default.createDirectory(at: sampleRoot, withIntermediateDirectories: true)
            defaultsSuite = "goose.tests.bloodwork.csv.\(UUID().uuidString)"
            defaults = try #require(UserDefaults(suiteName: defaultsSuite))
            let corePath = root.appendingPathComponent("whoop.sqlite").path
            let journalPath = root.appendingPathComponent("biohack.sqlite").path
            let ledgerPath = root.appendingPathComponent("ledger.json")
            coordinator = GooseStoreCoordinator(
                whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: corePath) },
                openBiohack: { try SqliteBiohackStore(path: journalPath, zone: .utc, clock: { 1_768_050_000 }) },
                offloadLedger: GooseOffloadLedger { ledgerPath }
            )
            model = GooseAppModel(
                arguments: [],
                defaults: defaults,
                store: coordinator,
                readHealth: { .notRequested },
                sampleRoot: sampleRoot
            )
        }

        deinit {
            defaults.removePersistentDomain(forName: defaultsSuite)
            try? FileManager.default.removeItem(at: root)
        }
    }

    @Test func exactRepeatsCountOnceAndReplayAcrossTimeZonesReportsNothingNew() async throws {
        let fixture = try Fixture()
        defer { HostTimeZone.reset() }

        let csv = Data("""
        date,marker,value,unit
        2026-01-10,LDL,3.1,mmol/L
        2026-01-10,LDL,3.1,mmol/L
        2026-01-10,HbA1c,5.2,%
        2026-01-10,LDL,not-a-number,mmol/L
        """.utf8)

        HostTimeZone.configure(tzId: "America/New_York", tzOffsetSec: -5 * 3_600)
        let first = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv)
        #expect(first == BloodworkCsvImportSummary(inserted: 2, unchanged: 0, skipped: 1, notMeasured: 0))
        #expect(BloodworkVaultWorker.formatImportNotice(first) == "Imported 2 marker(s) · 1 skipped")

        let revisionAfterFirst = fixture.coordinator.revisions.revision

        // Move across time zones (Tokyo UTC+9, then London UTC+0) and re-import the exact same file.
        for (tzId, offset) in [("Asia/Tokyo", 9 * 3_600), ("Europe/London", 0)] {
            HostTimeZone.configure(tzId: tzId, tzOffsetSec: offset)
            let replay = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv)
            #expect(replay == BloodworkCsvImportSummary(inserted: 0, unchanged: 2, skipped: 1, notMeasured: 0))
            #expect(BloodworkVaultWorker.formatImportNotice(replay) == "Already imported · nothing new (2 unchanged) · 1 skipped")
            #expect(fixture.coordinator.revisions.revision == revisionAfterFirst)
        }

        let stored = try await fixture.coordinator.withStrapStore { whoop, _ in
            try await whoop.labMarkers(deviceId: WhoopStore.labBookSourceId, category: LabMarkerCategory.bloodPanel.rawValue)
        }
        #expect(stored.count == 2)
        let storedLdl = try #require(stored.first { $0.markerKey == "ldl" })
        #expect(storedLdl.value == 3.1)
        #expect(storedLdl.takenAt == 1_768_046_400)
    }

    @Test func competingSameDayReadingsInOneCsvRefuseInBothOrdersAndUnitConflictsWithoutMutatingEitherTable() async throws {
        let fixture = try Fixture()
        let ambiguousFiles: [(String, String)] = [
            (
                """
                date,marker,value,unit
                2026-02-14,HDL,1.7,mmol/L
                2026-01-10,LDL,3.4,mmol/L
                2026-01-10,LDL,3.1,mmol/L
                """,
                "Import refused: file has conflicting same-day readings for ldl on 2026-01-10 (3.4 mmol/L vs 3.1 mmol/L). Keep one reading per marker and date."
            ),
            (
                """
                date,marker,value,unit
                2026-01-10,LDL,3.1,mmol/L
                2026-02-14,HDL,1.7,mmol/L
                2026-01-10,LDL,3.4,mmol/L
                """,
                "Import refused: file has conflicting same-day readings for ldl on 2026-01-10 (3.1 mmol/L vs 3.4 mmol/L). Keep one reading per marker and date."
            ),
            (
                """
                date,marker,value,unit
                2026-02-14,HDL,1.7,mmol/L
                2026-01-10,LDL,120,mg/dL
                2026-01-10,LDL,3.1,mmol/L
                """,
                "Import refused: file has conflicting same-day readings for ldl on 2026-01-10 (120 mg/dL vs 3.1 mmol/L). Keep one reading per marker and date."
            ),
            (
                """
                date,marker,value,unit
                2026-01-10,LDL,3.1,mmol/L
                2026-01-10,LDL,3.1,mg/dL
                2026-02-14,HDL,1.7,mmol/L
                """,
                "Import refused: file has conflicting same-day readings for ldl on 2026-01-10 (3.1 mmol/L vs 3.1 mg/dL). Keep one reading per marker and date."
            ),
        ]

        for (csvText, expectedNotice) in ambiguousFiles {
            let pickerContext = try BloodworkVaultWorker.captureContext(from: fixture.model)
            do {
                _ = try await BloodworkVaultWorker.performImportCsv(
                    model: fixture.model,
                    data: Data(csvText.utf8),
                    context: pickerContext
                )
                Issue.record("Expected ambiguous same-day CSV to be refused")
            } catch {
                #expect(BloodworkVaultWorker.formatImportFailure(error) == expectedNotice)
            }

            let (labRows, metricKeys) = try await fixture.coordinator.withStrapStore { whoop, _ in
                (
                    try await whoop.labMarkers(
                        deviceId: WhoopStore.labBookSourceId,
                        category: LabMarkerCategory.bloodPanel.rawValue
                    ),
                    try await whoop.metricKeys(deviceId: WhoopStore.labBookSourceId)
                )
            }
            #expect(labRows.isEmpty)
            #expect(metricKeys.isEmpty)
        }
    }

    @Test func conflictingCsvRefusesWithoutReplacingEarlierReadingOrMutatingMetricSeries() async throws {
        let fixture = try Fixture()
        let initial = Data("""
        date,marker,value,unit
        2026-01-10,LDL,3.1,mmol/L
        """.utf8)
        _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: initial)

        let conflicting = Data("""
        date,marker,value,unit
        2026-01-10,LDL,2.2,mmol/L
        2026-02-14,HDL,1.7,mmol/L
        """.utf8)

        do {
            _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: conflicting)
            Issue.record("Expected conflicting CSV import to be refused")
        } catch {
            #expect(BloodworkVaultWorker.formatImportFailure(error) == "Import refused: 1 marker(s) conflict with existing readings.")
        }

        let (ldlRows, hdlRows, hdlProj) = try await fixture.coordinator.withStrapStore { whoop, _ in
            (
                try await whoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl"),
                try await whoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "hdl"),
                try await whoop.metricSeries(deviceId: WhoopStore.labBookSourceId, key: "hdl", from: "2026-01-01", to: "2026-12-31")
            )
        }
        #expect(ldlRows.map(\.value) == [3.1])
        #expect(hdlRows.isEmpty)
        #expect(hdlProj.isEmpty)
    }

    @Test func stalePickerGenerationAndSampleModeDenyCsvMutationAndKeepLiveAndSampleStoresClean() async throws {
        let fixture = try Fixture()
        let csv = Data("""
        date,marker,value,unit
        2026-03-05,LDL,2.9,mmol/L
        """.utf8)

        // 1. Capture live picker context, then invalidate writer generation via restore quiesce/reopen before executing.
        let stalePickerContext = try BloodworkVaultWorker.captureContext(from: fixture.model)
        _ = try await fixture.coordinator.quiesceAndReopenForRestore { true }
        await #expect(throws: GooseWriterAdmission.Refusal.stale) {
            _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv, context: stalePickerContext)
        }

        // 2. Capture fresh live picker context, toggle Sample on and back off so model is live again under a newer
        //    modeGeneration, and verify the older picker context is still refused without falling back to current generation.
        let preRoundTripContext = try BloodworkVaultWorker.captureContext(from: fixture.model)
        fixture.model.prefs.demoMode = true
        await fixture.model.settle()
        fixture.model.prefs.demoMode = false
        await fixture.model.settle()
        #expect(!fixture.model.inSample && fixture.model.liveSourcesAllowed)
        await #expect(throws: GooseWriterAdmission.Refusal.stale) {
            _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv, context: preRoundTripContext)
        }

        // 3. Capture fresh live picker context, then switch into Sample mode before the import runs.
        let preSampleContext = try BloodworkVaultWorker.captureContext(from: fixture.model)
        fixture.model.prefs.demoMode = true
        await #expect(throws: BloodworkImportFailure.deniedInSampleOrFixture) {
            _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv, context: preSampleContext)
        }

        // 4. Once Sample mode settles, direct CSV import attempts are also denied and neither Sample nor live stores have CSV rows.
        await fixture.model.settle()
        #expect(fixture.model.inSample && !fixture.model.liveSourcesAllowed)
        do {
            _ = try await BloodworkVaultWorker.performImportCsv(model: fixture.model, data: csv)
            Issue.record("Sample mode must deny Bloodwork CSV import")
        } catch {
            #expect(BloodworkVaultWorker.formatImportFailure(error) == "CSV import is enabled on live device data.")
        }

        let sampleCsvRows = try await fixture.model.store.withStrapStore { sampleWhoop, _ in
            try await sampleWhoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
                .filter { $0.source == LabMarkerCsvImport.sourceId && $0.day == "2026-03-05" }
        }
        #expect(sampleCsvRows.isEmpty)

        fixture.model.prefs.demoMode = false
        await fixture.model.settle()
        let liveRows = try await fixture.coordinator.withStrapStore { liveWhoop, _ in
            try await liveWhoop.labMarkers(deviceId: WhoopStore.labBookSourceId, markerKey: "ldl")
        }
        #expect(liveRows.isEmpty)
    }
}
