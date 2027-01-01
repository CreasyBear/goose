import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import StrandImport
import SwiftUI
import Testing
import WhoopStore
@testable import GooseiOS

/// No fabricated numbers:
/// bloodwork PDF backup round-trip, anti-fabrication guards on Health Monitor & Strain RPE,
/// PlotSpec axis suppression when `showsAxisLabels == false`, numeral toggle polarity, and crash-log redaction.
@MainActor
struct ZeroParityAndAntiFabricationTests {
    @Test func noopbakIncludesBloodworkPDFsAndRestoresCleanly() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-m5-pdf-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let srcBlood = root.appendingPathComponent("src-bloodwork", isDirectory: true)
        let dstBlood = root.appendingPathComponent("dst-bloodwork", isDirectory: true)
        try FileManager.default.createDirectory(at: srcBlood, withIntermediateDirectories: true)
        let expectedPdf = Data("%PDF-1.4\n%Bloodwork M5 RoundTrip\n%%EOF\n".utf8)
        try expectedPdf.write(to: srcBlood.appendingPathComponent("comprehensive-panel.pdf"))

        let srcCorePath = root.appendingPathComponent("src.sqlite").path
        let srcJournalPath = root.appendingPathComponent("src-bio.sqlite").path
        let staged: GooseBackupExport.Staged = try await {
            let core = try await WhoopStore(path: srcCorePath)
            _ = try await core.upsertLabMarkers([
                LabMarkerRow(
                    id: "lab-apob-1",
                    deviceId: WhoopStore.labBookSourceId,
                    markerKey: "apob",
                    category: LabMarkerCategory.bloodPanel.rawValue,
                    day: "2026-11-18",
                    takenAt: 1_795_000_000,
                    value: 68.0,
                    valueText: nil,
                    unit: "mg/dL",
                    source: "lab-csv",
                    note: nil,
                    referenceText: nil
                )
            ])
            let journal = try SqliteBiohackStore(path: srcJournalPath, zone: .timeZone(.gmt), clock: { 1_795_000_000 },
                                                 observesSuspensionNotifications: false)
            let staged = try await GooseBackupExport.stage(
                journal: journal,
                core: core,
                corePath: srcCorePath,
                root: root.appendingPathComponent("stage", isDirectory: true),
                now: Date(timeIntervalSince1970: 1_795_000_000),
                appVersion: "1.0",
                appBuild: "1",
                bloodworkDirectory: srcBlood
            )
            try await journal.close()
            try? core.close()
            return staged
        }()

        let dstDir = root.appendingPathComponent("dst-store", isDirectory: true)
        try FileManager.default.createDirectory(at: dstDir, withIntermediateDirectories: true)
        let dstCorePath = dstDir.appendingPathComponent("whoop.sqlite").path
        let dstJournalPath = dstDir.appendingPathComponent("goose_biohack.sqlite").path
        let dstPaths = GooseArchiveRestore.Paths(
            core: URL(fileURLWithPath: dstCorePath),
            journal: URL(fileURLWithPath: dstJournalPath),
            defaultsSuiteName: "goose.tests.m5.pdf.\(UUID().uuidString)",
            bloodworkDirectory: dstBlood
        )
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: dstCorePath) },
            openBiohack: { try SqliteBiohackStore(path: dstJournalPath, zone: .timeZone(.gmt), clock: { 1_795_000_000 }, observesSuspensionNotifications: false) },
            offloadLedger: GooseOffloadLedger { dstDir.appendingPathComponent("revision.json") }
        )
        let receipt = try await coordinator.importFile(staged.url, allowReplacement: true, paths: dstPaths)
        guard case .restored = receipt else {
            Issue.record("Expected restored receipt")
            return
        }
        let restoredPdf = try Data(contentsOf: dstBlood.appendingPathComponent("comprehensive-panel.pdf"))
        #expect(restoredPdf == expectedPdf)
        _ = try? await coordinator.withStrapStore { whoop, _ in
            try? whoop.close()
        }
    }

    @Test func healthMonitorEmitsZeroFabricatedBaselinesWhenDailyHistoryAbsent() async throws {
        let suite = "goose.tests.m5.hm.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let model = GooseAppModel(arguments: ["Goose", GooseAppModel.demoLaunchArgument], defaults: defaults)
        await model.start()
        await model.settle()
        let bundle = try #require(model.selectedBundle ?? model.bundle)

        // A range that was not read draws no band.
        let notLoaded = HealthMonitorScreen.monitorRows(bundle)
        let sample = HealthMonitorScreen.monitorRows(bundle, usual: HealthMonitorScreen.sampleRanges(bundle))
        for id in ["resp", "temp"] {
            let unread = try #require(notLoaded.first { $0.id == id })
            #expect(unread.usual == nil)
            #expect(HealthMonitorScreen.band(unread) == nil)
            // The sample holds no breathing or skin temperature nights: too few, never 14.5 or [-0.3...0.2].
            let none = try #require(sample.first { $0.id == id })
            #expect(none.usual == .tooFew(nights: 0, needed: 4))
            #expect(HealthMonitorScreen.band(none) == nil)
        }

        // Negative control: the core's range is drawn as it was given.
        let given = HealthMonitorScreen.monitorRows(bundle, usual: ["resp": .range(low: 14, high: 16, nights: 5)])
        let resp = try #require(given.first { $0.id == "resp" })
        let band = try #require(HealthMonitorScreen.band(resp))
        #expect(band.lo == 14 && band.hi == 16)
    }

    @Test func plotSpecRespectsShowsAxisLabelsFalseAcrossAllFormats() {
        let origin: Int64 = 1_795_000_000_000
        let end = origin + 7 * 86_400_000
        for format in [PlotSpec.AxisFormat.clock24h, .calendarDays, .relativeHours(originEpochMs: origin), .minutesSeconds] {
            let hidden = PlotSpec(mode: .line, domain: origin...end, lanes: [], spoken: "Hidden",
                                  axisFormat: format, showsAxisLabels: false)
            #expect(hidden.resolvedAxisLabels(timeZone: .gmt).isEmpty)

            let shown = PlotSpec(mode: .line, domain: origin...end, lanes: [], spoken: "Shown",
                                 axisFormat: format, showsAxisLabels: true)
            #expect(shown.resolvedAxisLabels(timeZone: .gmt).count == 3)
        }
    }

    @Test func dotMatrixHeroNumeralsTogglePolarityAndDockDoorIdentifiers() throws {
        let suite = "goose.tests.m5.prefs.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let store = GoosePrefsStore(defaults: defaults)
        #expect(store.prefs.dotMatrixNumerals)
        #expect(store.prefs.numeralStyle == .dotMatrix)
        store.prefs.dotMatrixNumerals = false
        #expect(!store.prefs.dotMatrixNumerals)
        #expect(store.prefs.numeralStyle == .tabular)
        store.prefs.dotMatrixNumerals = true
        #expect(store.prefs.numeralStyle == .dotMatrix)

        #expect(RootTabView.Tab.allCases.map(\.accessibilityId) == ["tab.today", "tab.journal", "tab.trends", "tab.more"])
    }

    @Test func safeModeCrashLogRedactionStripsPathsUuidsAndTokens() {
        let sample = "Crash in /Users" + "/alice/Library/App token=secret_xyz UUID 123E4567-E89B-12D3-A456-426614174000"
        let clean = SafeModeDiagnosticsStore.redact(sample)
        #expect(!clean.contains("alice"))
        #expect(!clean.contains("secret_xyz"))
        #expect(!clean.contains("123E4567-E89B-12D3-A456-426614174000"))
        #expect(clean.contains("/Users/<redacted>"))
        #expect(clean.contains("<uuid>"))
        #expect(clean.contains("<redacted-token>"))
    }
}
