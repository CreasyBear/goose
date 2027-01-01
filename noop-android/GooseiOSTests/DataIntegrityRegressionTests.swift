import Darwin
import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import Testing
import WhoopProtocol
import WhoopStore
import ZIPFoundation
@testable import GooseiOS

@Suite(.serialized)
struct DataIntegrityRegressionTests {
    typealias Scratch = GooseBackupExportTests.Scratch

    // MARK: - P0-5 & P1-5: HealthKit overlapping sleep union, sleepSession persistence & rescore

    @Test func healthKitOverlappingMultiSourceSleepUnionsToRealDurationAndPersistsSleepSession() async throws {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "UTC")!
        let nightStart = Date(timeIntervalSince1970: 1_760_000_400) // 2025-10-09 01:00:00 UTC

        func t(_ offsetMinutes: Int) -> Date {
            nightStart.addingTimeInterval(TimeInterval(offsetMinutes * 60))
        }

        // Apple Watch staged 8h night: 120m deep + 120m REM + 210m core + 30m awake = 450m asleep
        // Overlapping Oura/iPhone 8h generic asleepUnspecified (should NOT sum to 930m / 15.5h!)
        // Duplicate Watch deep segment (should NOT double count)
        let intervals: [HealthKitBridge.HealthKitSleepInterval] = [
            .init(start: t(0), end: t(120), stage: .asleepDeep, sourceName: "Apple Watch"),
            .init(start: t(0), end: t(120), stage: .asleepDeep, sourceName: "Apple Watch"),
            .init(start: t(120), end: t(240), stage: .asleepREM, sourceName: "Apple Watch"),
            .init(start: t(240), end: t(270), stage: .awake, sourceName: "Apple Watch"),
            .init(start: t(270), end: t(480), stage: .asleepCore, sourceName: "Apple Watch"),
            .init(start: t(0), end: t(480), stage: .asleepUnspecified, sourceName: "Oura"),
            .init(start: t(0), end: t(480), stage: .asleepUnspecified, sourceName: "iPhone"),
        ]

        let resolved = HealthKitBridge.resolveSleepSamples(intervals, calendar: cal)
        #expect(resolved.daily.count == 1)
        let day = try #require(resolved.daily.first)
        #expect(abs(day.asleepMin - 450.0) < 0.01)
        #expect(abs((day.deepMin ?? 0) - 120.0) < 0.01)
        #expect(abs((day.remMin ?? 0) - 120.0) < 0.01)
        #expect(abs((day.coreMin ?? 0) - 210.0) < 0.01)

        // Staged sleepSession persisted alongside dailyMetric
        #expect(resolved.sessions.count == 1)
        let session = try #require(resolved.sessions.first)
        #expect(session.startTs == Int(t(0).timeIntervalSince1970))
        #expect(session.endTs == Int(t(480).timeIntervalSince1970))
        #expect(abs((session.efficiency ?? 0) - (450.0 / 480.0)) < 0.001)
        let stages = try #require(SleepStageTotals.minutes(fromStagesJSON: session.stagesJSON))
        #expect(abs(stages.deep - 120.0) < 0.01)
        #expect(abs(stages.rem - 120.0) < 0.01)
        #expect(abs(stages.light - 210.0) < 0.01)
        #expect(abs(stages.awake - 30.0) < 0.01)

        let s = try Scratch()
        try await GooseBackupExportTests.withCore(s.corePath) { store in
            let written = try await store.upsertSleepSessions(resolved.sessions, deviceId: "apple-health")
            #expect(written == 1)
            let stored = try await store.sleepSessions(deviceId: "apple-health", from: 0, to: 2_000_000_000, limit: 10)
            #expect(stored.count == 1)
            #expect(stored.first?.stagesJSON == session.stagesJSON)
        }
    }

    @Test func healthKitUnstagedOrAwakeOnlySleepDoesNotFabricateStagedSleepSession() {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "UTC")!
        let start = Date(timeIntervalSince1970: 1_760_000_400)
        let intervals: [HealthKitBridge.HealthKitSleepInterval] = [
            .init(start: start, end: start.addingTimeInterval(3600), stage: .asleepUnspecified, sourceName: "iPhone"),
            .init(start: start.addingTimeInterval(7200), end: start.addingTimeInterval(9000), stage: .awake, sourceName: "Apple Watch"),
        ]
        let resolved = HealthKitBridge.resolveSleepSamples(intervals, calendar: cal)
        #expect(resolved.daily.count == 1)
        #expect(abs(resolved.daily[0].asleepMin - 60.0) < 0.01)
        #expect(resolved.daily[0].deepMin == nil)
        #expect(resolved.sessions.isEmpty)
    }

    @MainActor
    @Test func importPersistMarksAnalysisInputsChangedAndTriggersScoring() async throws {
        let s = try Scratch()
        let ledgerFile = s.root.appendingPathComponent("ledger.json")
        let ledger = GooseOffloadLedger { ledgerFile }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: s.corePath) },
            openBiohack: { try s.journal() },
            offloadLedger: ledger
        )
        func inputSequence() async throws -> Int {
            try await coordinator.withStrapStore { store, _ in try await store.sensorWriteSeq() }
        }

        let runner = GooseAnalysisRunner(store: coordinator, ledger: ledger, days: 7, body: { BodyDetails() })
        var publications = 0
        runner.onScoreCommitted = { publications += 1 }

        @MainActor func scoreImport() async throws {
            let dirty = try await ledger.dirtyEntries()
            #expect(dirty.count == 1)
            let pending = try #require(dirty.first)
            #expect(pending.key.deviceId == "my-whoop")
            #expect(pending.key.clockEpoch == GooseOffloadLedger.externalInputsClockEpoch)
            #expect(pending.lastDurableDataRevision > pending.lastScoredRevision)

            let before = publications
            runner.request()
            await runner.settle()
            let dirtyAfter = try await ledger.dirtyEntries()
            let scored = try await ledger.entry(for: pending.key)
            let passLog = CoreAnalysis.PassLog.drain().joined(separator: " | ")
            let acceptsLive = GooseWriterAdmission.shared.acceptsLiveWork
            #expect(runner.lastError == nil)
            #expect(publications > before)
            #expect(scored.lastScoredRevision == pending.lastDurableDataRevision)
            #expect(dirtyAfter.isEmpty, "lastError=\(runner.lastError ?? "nil") acceptsLive=\(acceptsLive) dirty=\(dirtyAfter) log=\(passLog)")
        }

        let initialSeq = try await inputSequence()
        let csv = GooseImportServiceTests.cycleData(3)
        let src = try GooseImportServiceTests.zip("cycles.zip", in: s, entries: [("physiological_cycles.csv", csv)])
        let receipt = try await coordinator.importFile(src)
        guard case .imported(_, let changed) = receipt else {
            Issue.record("Expected imported receipt")
            return
        }
        #expect(changed > 0)

        let afterCycles = try await inputSequence()
        #expect(afterCycles > initialSeq)
        let cycles = try await coordinator.withStrapStore { store, _ in
            try await store.dailyMetrics(deviceId: "my-whoop", from: "0001-01-01", to: "9999-12-31")
        }
        #expect(cycles.map(\.avgHrv) == [39, 40, 41])
        try await scoreImport()

        // Idempotent re-import produces 0 changes and does not re-dirty analysis
        let beforeReplay = try await inputSequence()
        let repeatReceipt = try await coordinator.importFile(src)
        guard case .imported(_, let repeatChanged) = repeatReceipt else {
            Issue.record("Expected imported receipt")
            return
        }
        #expect(repeatChanged == 0)
        let afterReplay = try await inputSequence()
        #expect(afterReplay == beforeReplay)
        #expect(try await ledger.dirtyEntries().isEmpty)

        // Six recent Apple Health days must trigger a second scoring pass.
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = .gmt
        formatter.dateFormat = "yyyy-MM-dd HH:mm:ss"
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = .gmt
        let today = Date()
        let xmlRecords = (0..<6).reversed().map { offset -> String in
            let dayDate = cal.date(byAdding: .day, value: -offset, to: today)!
            let stamp = formatter.string(from: dayDate)
            return """
              <Record type="HKQuantityTypeIdentifierHeartRateVariabilitySDNN" sourceName="Watch" unit="ms" value="\(55 + offset)"
                  startDate="\(stamp) +0000" endDate="\(stamp) +0000"/>
              <Record type="HKQuantityTypeIdentifierRestingHeartRate" sourceName="Watch" unit="count/min" value="\(52 + offset % 3)"
                  startDate="\(stamp) +0000" endDate="\(stamp) +0000"/>
            """
        }.joined(separator: "\n")
        let recentXML = Data("""
            <?xml version="1.0" encoding="UTF-8"?>
            <HealthData locale="en_US">
            \(xmlRecords)
            </HealthData>
            """.utf8)
        let recentZip = try GooseImportServiceTests.zip("apple-recent.zip", in: s, entries: [
            ("apple_health_export/export.xml", recentXML)
        ])
        let recentReceipt = try await coordinator.importFile(recentZip)
        guard case .imported(_, let recentChanged) = recentReceipt else {
            Issue.record("Expected imported receipt for recent Apple Health ZIP")
            return
        }
        #expect(recentChanged > 0)
        let afterRecent = try await inputSequence()
        #expect(afterRecent > afterReplay)
        let apple = try await coordinator.withStrapStore { store, _ in
            try await store.dailyMetrics(deviceId: "apple-health", from: "0001-01-01", to: "9999-12-31")
        }
        #expect(apple.map(\.avgSdnn) == [60, 59, 58, 57, 56, 55])
        try await scoreImport()

        _ = try? await coordinator.withStrapStore { store, _ in
            try store.close()
        }
    }

    // MARK: - P0-6 & P1-4: Full .noopbak round-trip (settings, prefs, bloodwork PDFs) & core-only restore

    @Test func noopbakRoundTripPreservesSettingsSkinTempPrefsGoalsAndBloodworkPDFs() async throws {
        let srcScratch = try Scratch()
        let dstScratch = try Scratch()
        let srcSuite = "goose.tests.backup.src.\(UUID().uuidString)"
        let dstSuite = "goose.tests.backup.dst.\(UUID().uuidString)"
        let srcDefaults = try #require(UserDefaults(suiteName: srcSuite))
        let dstDefaults = try #require(UserDefaults(suiteName: dstSuite))
        defer {
            srcDefaults.removePersistentDomain(forName: srcSuite)
            dstDefaults.removePersistentDomain(forName: dstSuite)
        }

        // Seed whitelisted BackupSettings (including units.skinTempDisplay), customBehaviors, goals, and goose_prefs
        srcDefaults.set(36, forKey: "profile.ageYears")
        srcDefaults.set(188, forKey: "profile.maxHrBpm")
        srcDefaults.set("imperial", forKey: "units.system")
        dstDefaults.set(1960, forKey: "profile.birthYear")
        srcDefaults.set("female", forKey: "profile.sex")
        srcDefaults.set(62.5, forKey: "profile.weightKg")
        srcDefaults.set("absolute", forKey: "units.skinTempDisplay")
        srcDefaults.set("04:00", forKey: "noop.dayCycleMode")
        srcDefaults.set("Cold plunge\nMagnesium", forKey: GooseBackupExport.customBehaviorsKey)
        srcDefaults.set(11_000, forKey: "momentum.stepGoal")
        srcDefaults.set(3, forKey: "goals.limit")
        srcDefaults.set(true, forKey: "noop.backgroundConnection")
        srcDefaults.set(false, forKey: "noop.illnessWatch")
        srcDefaults.set(true, forKey: "goose.structuredExperimentsEnabled")

        let srcBloodwork = srcScratch.root.appendingPathComponent("src-bloodwork", isDirectory: true)
        let dstBloodwork = dstScratch.root.appendingPathComponent("dst-bloodwork", isDirectory: true)
        try FileManager.default.createDirectory(at: srcBloodwork, withIntermediateDirectories: true)
        let pdfBytes = Data("%PDF-1.4\n%Synthetic lab panel\n%%EOF\n".utf8)
        try pdfBytes.write(to: srcBloodwork.appendingPathComponent("lipid-panel-2026.pdf"))

        try await GooseImportServiceTests.seed(srcScratch, id: "src")
        try await GooseImportServiceTests.seed(dstScratch, id: "dst")

        let journal = try srcScratch.journal()
        let staged = try await GooseBackupExportTests.withCore(srcScratch.corePath) { core in
            try await GooseBackupExport.stage(
                journal: journal, core: core, corePath: srcScratch.corePath,
                root: srcScratch.staging, now: Date(timeIntervalSince1970: 1_796_083_200),
                appVersion: "0.2.2", appBuild: "4",
                defaults: srcDefaults, pages: srcDefaults, bloodworkDirectory: srcBloodwork
            )
        }
        try await journal.close()

        let dstPaths = GooseArchiveRestore.Paths(
            core: URL(fileURLWithPath: dstScratch.corePath),
            journal: URL(fileURLWithPath: dstScratch.journalPath),
            defaultsSuiteName: dstSuite,
            bloodworkDirectory: dstBloodwork
        )
        let coordinator = GooseImportServiceTests.coordinator(dstScratch)
        let receipt = try await coordinator.importFile(staged.url, allowReplacement: true, paths: dstPaths)
        guard case .restored = receipt else {
            Issue.record("Expected restored receipt")
            return
        }

        // Verify restored settings, skinTempDisplay, custom behaviors, goals, goose_prefs, and Bloodwork PDF
        // As the profile page and the core read them.
        #expect(GooseBody.entered([dstDefaults]) == BodyDetails(weightKg: 62.5, ageYears: 36, sex: "female", maxHeartRate: 188))
        #expect(dstDefaults.string(forKey: "units.system") == "imperial")
        #expect(dstDefaults.string(forKey: "profile.sex") == "female")
        #expect(dstDefaults.double(forKey: "profile.weightKg") == 62.5)
        #expect(dstDefaults.string(forKey: "units.skinTempDisplay") == "absolute")
        #expect(dstDefaults.string(forKey: "noop.dayCycleMode") == "04:00")
        #expect(dstDefaults.string(forKey: GooseBackupExport.customBehaviorsKey) == "Cold plunge\nMagnesium")
        #expect(dstDefaults.integer(forKey: "momentum.stepGoal") == 11_000)
        #expect(dstDefaults.integer(forKey: "goals.limit") == 3)
        #expect(dstDefaults.object(forKey: "noop.backgroundConnection") as? Bool == true)
        #expect(dstDefaults.object(forKey: "noop.illnessWatch") as? Bool == false)
        #expect(dstDefaults.object(forKey: "goose.structuredExperimentsEnabled") as? Bool == true)

        let restoredPDF = dstBloodwork.appendingPathComponent("lipid-panel-2026.pdf")
        #expect(try Data(contentsOf: restoredPDF) == pdfBytes)

        let pair = try await GooseImportServiceTests.pair(coordinator)
        #expect(pair.0 == ["src"])
        #expect(pair.1 == ["src"])
    }

    /// A phone that is used with a strap alone has a journal that nobody wrote in.
    @Test func aBackupWhoseJournalHasNoEntryLeavesTheDosesOfThisPhone() async throws {
        let src = try Scratch(), dst = try Scratch()
        try await GooseImportServiceTests.seed(dst, id: "existing")
        let journal = try src.journal()
        let staged = try await GooseBackupExportTests.withCore(src.corePath) { core in
            _ = try await core.saveFoodLogEntries([
                GooseBackupExportTests.meal("other-meal", at: 1_793_694_600, day: "2026-11-03", kcal: 420, created: 1)
            ])
            return try await GooseBackupExport.stage(journal: journal, core: core, corePath: src.corePath, root: src.staging,
                                                     now: Date(timeIntervalSince1970: 1_796_083_200), appVersion: "0.2.2", appBuild: "4")
        }
        try await journal.close()
        let coordinator = GooseImportServiceTests.coordinator(dst)
        let suite = "goose.tests.noentry.\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: dst.corePath), journal: URL(fileURLWithPath: dst.journalPath),
                                              defaultsSuiteName: suite)
        do {
            _ = try await coordinator.importFile(staged.url, paths: paths)
            Issue.record("a backup replaced what is here without a question")
        } catch GooseArchiveRestore.Failure.confirmReplacement(let withoutDoses) {
            #expect(withoutDoses == GooseFormatter.noJournalInIt, "the question says that the doses stay")
        }
        _ = try await coordinator.importFile(staged.url, allowReplacement: true, paths: paths)
        let pair = try await GooseImportServiceTests.pair(coordinator)
        #expect(pair.0 == ["other-meal"])
        #expect(pair.1 == ["existing"])
    }

    /// Once the two stores are in place nothing is taken back. What a stop or an error left is put in place at the next start, once.
    @Test func theSettingsAndReportsOfADecidedRestoreAreFinishedAtTheNextStart() throws {
        let phone = try Scratch()
        let suite = "goose.tests.settled.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let reports = phone.root.appendingPathComponent("reports", isDirectory: true)
        let paths = GooseArchiveRestore.Paths(core: URL(fileURLWithPath: phone.corePath), journal: URL(fileURLWithPath: phone.journalPath),
                                              defaultsSuiteName: suite, bloodworkDirectory: reports)
        let its = paths.settled.appendingPathComponent(NoopBakArchive.restoredBloodworkName, isDirectory: true)
        for folder in [its, reports] { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        try #require(BackupSettings.encode(["profile.sex": "male"]))
            .write(to: paths.settled.appendingPathComponent(NoopBakArchive.restoredSettingsName))
        try Data("%PDF of the backup".utf8).write(to: its.appendingPathComponent("panel.pdf"))
        try Data("%PDF of this phone".utf8).write(to: reports.appendingPathComponent("panel.pdf"))

        try GooseArchiveRestore.recoverBeforeOpen(paths)
        #expect(defaults.string(forKey: "profile.sex") == "male")
        #expect(!FileManager.default.fileExists(atPath: paths.settled.path))
        let there = try FileManager.default.contentsOfDirectory(at: reports, includingPropertiesForKeys: nil).map { try Data(contentsOf: $0) }
        #expect(Set(there) == [Data("%PDF of the backup".utf8), Data("%PDF of this phone".utf8)])

        defaults.set("female", forKey: "profile.sex")
        try GooseArchiveRestore.recoverBeforeOpen(paths)
        #expect(defaults.string(forKey: "profile.sex") == "female")
    }

    @Test func aBackupWithoutDosesLeavesThoseOfThisPhoneAndDuplicatesAndACorruptEndAreRefused() async throws {
        let src = try Scratch()
        let dst = try Scratch()
        let dstSuite = "goose.tests.coreonly.\(UUID().uuidString)"
        let dstDefaults = try #require(UserDefaults(suiteName: dstSuite))
        defer { dstDefaults.removePersistentDomain(forName: dstSuite) }

        try await GooseBackupExportTests.withCore(src.corePath) { core in
            _ = try await core.saveFoodLogEntries([
                GooseBackupExportTests.meal("android-meal", at: 1_793_694_600, day: "2026-11-03", kcal: 420, created: 1)
            ])
        }
        let archiveURL = src.root.appendingPathComponent("android-core-only.noopbak")
        let settings = try #require(BackupSettings.encode([
            "units.skinTempDisplay": "delta",
            "profile.sex": "male",
        ]))
        let scratchZip = src.root.appendingPathComponent("zip-scratch", isDirectory: true)
        try FileManager.default.createDirectory(at: scratchZip, withIntermediateDirectories: true)
        let exportResult = try await GooseBackupExportTests.withCore(src.corePath) { core in
            await CoreBackup.export(
                store: core, dbPath: src.corePath, to: archiveURL.path, scratch: scratchZip.path,
                appVersion: "0.2.2", appBuild: "4", hostSettings: settings, platform: "android"
            )
        }
        #expect(exportResult == .done)

        try await GooseImportServiceTests.seed(dst, id: "existing")
        let coordinator = GooseImportServiceTests.coordinator(dst)
        let dstPaths = GooseArchiveRestore.Paths(
            core: URL(fileURLWithPath: dst.corePath),
            journal: URL(fileURLWithPath: dst.journalPath),
            defaultsSuiteName: dstSuite
        )
        let receipt = try await coordinator.importFile(archiveURL, allowReplacement: true, paths: dstPaths)
        guard case .restored = receipt else {
            Issue.record("Expected restored receipt for core-only archive")
            return
        }
        let pair = try await GooseImportServiceTests.pair(coordinator)
        #expect(pair.0 == ["android-meal"])
        #expect(pair.1 == ["existing"])
        #expect(dstDefaults.string(forKey: "units.skinTempDisplay") == "delta")
        #expect(dstDefaults.string(forKey: "profile.sex") == "male")

        // Corrupt EOCD ZIP must fail closed
        let truncated = dst.root.appendingPathComponent("truncated.noopbak")
        let raw = try Data(contentsOf: archiveURL)
        try raw.prefix(max(30, raw.count - 12)).write(to: truncated)
        await #expect(throws: (any Error).self) {
            _ = try await coordinator.importFile(truncated, allowReplacement: true, paths: dstPaths)
        }

        // Duplicate basename ZIP must fail closed
        let dupZip = try GooseImportServiceTests.zip("dup.noopbak", in: dst, entries: [
            ("a/whoop.sqlite", Data(contentsOf: URL(fileURLWithPath: src.corePath))),
            ("b/whoop.sqlite", Data(contentsOf: URL(fileURLWithPath: src.corePath))),
        ])
        await #expect(throws: (any Error).self) {
            _ = try await coordinator.importFile(dupZip, allowReplacement: true, paths: dstPaths)
        }
    }

    // MARK: - P1-2: AHEI-2010 sugary drink penalty & sex thresholds in GooseSnapshotBuilder

    @Test func aheiWeekInSnapshotBuilderScoresSugaryDrinksAndSexThresholdsAccurately() throws {
        var cal = Calendar(identifier: .gregorian)
        let tz = TimeZone(identifier: "UTC")!
        cal.timeZone = tz
        let days = ["2026-11-02", "2026-11-03", "2026-11-04", "2026-11-05", "2026-11-06"]
        let baseSec = 1_793_620_800 // 2026-11-02 12:00:00 UTC

        // 5 days with sugary soda (per100g sugar_g = 10.6 -> drink limit penalty) + 28g/day alcohol (2 drinks/day)
        let rawEntries = days.enumerated().map { idx, day -> FoodLogEntry in
            let at = baseSec + idx * 86_400
            return FoodLogEntry(
                id: "drink-\(idx)",
                loggedAt: at,
                day: day,
                foodId: "en:cola-\(idx)",
                name: "Cola soda",
                grams: 500,
                per100g: ["sugar_g": 10.6],
                totals: [
                    "energy_kcal": 2_000,
                    "protein_g": 80,
                    "carbs_g": 220,
                    "fat_g": 70,
                    "sodium_mg": 2_750,
                    "alcohol_g": 28, // 2 drinks/day -> female worst=2.5 (2.0 pts), male worst=3.5 (~4.29 pts)
                ],
                origin: .search,
                createdAt: at,
                updatedAt: at
            )
        }
        let facts: [String: FoodScore.FoodFacts] = Dictionary(
            uniqueKeysWithValues: days.indices.map { ("en:cola-\($0)", FoodScore.FoodFacts(group: "beverages", nova: 4)) }
        )

        func makeBundle(male: Bool?) throws -> GooseSnapshotBundle {
            let reads = GooseLiveInputs.Reads(
                now: Date(timeIntervalSince1970: TimeInterval(baseSec + 4 * 86_400)),
                timeZone: tz,
                doses: [],
                schedules: [],
                food: rawEntries.map(GooseLiveInputs.food),
                rawFood: rawEntries,
                foodFacts: facts,
                male: male,
                metrics: []
            )
            let inputs = GooseLiveInputs.make(reads)
            return try GooseSnapshotBuilder.build(mode: .live, timeZone: tz, inputs: inputs)
        }

        let femaleScore = try #require(try makeBundle(male: false).food.aheiWeek)
        let maleScore = try #require(try makeBundle(male: true).food.aheiWeek)

        let femaleSugary = try #require(femaleScore.parts.first { $0.component == "sugaryDrinks" })
        #expect(femaleSugary.points == 0) // 2 portions/day (500g / 250g) >= worst(1) -> 0 pts (NOT 10!)
        let femaleSodium = try #require(femaleScore.parts.first { $0.component == "sodium" })
        #expect(femaleSodium.points < 10.0)
        #expect(femaleScore.processedShare == 1.0)

        let femaleAlcohol = try #require(femaleScore.parts.first { $0.component == "alcohol" })
        let maleAlcohol = try #require(maleScore.parts.first { $0.component == "alcohol" })
        #expect(maleAlcohol.points > femaleAlcohol.points)
    }

    // MARK: - P1-3 & P1-9: BLE 0-chunk HISTORY_COMPLETE, ACK-23 settle order, lastSyncedAt seed, device-tagged rejects, widget lock

    @MainActor
    @Test func zeroChunkHistoryCompleteIsDrainedAndUnfinishedWithoutCompleteRemainsInterrupted() async throws {
        var completeCoverage = GooseHistoryAckCoverage()
        let completeFrame = Self.puffinHistoryCompleteFrame()
        let meta = completeCoverage.observe(completeFrame, parsed: parseFrame(completeFrame, family: .whoop5), family: .whoop5)
        #expect(meta == .complete)
        #expect(completeCoverage.endsSeen == 0)
        #expect(completeCoverage.isComplete)

        let incompleteCoverage = GooseHistoryAckCoverage()
        #expect(!incompleteCoverage.isComplete)

        let file = FileManager.default.temporaryDirectory.appendingPathComponent("ledger-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: file) }
        let ledger = GooseOffloadLedger { file }
        let key = try await ledger.key(deviceId: "my-whoop", clockEpoch: 0)
        let session = UUID()
        try await ledger.begin(key, session: session, ackEnabled: true)
        try await ledger.finish(key, session: session, terminal: true, coverage: completeCoverage)
        let entry = try await ledger.entry(for: key)
        #expect(entry.freshness == .drained)
    }

    @MainActor
    @Test func bleAck23SettleWaitsForReceiptAndASyncThatSavedNothingLeavesLastSync() async throws {
        let s = try Scratch()
        let ledger = GooseOffloadLedger { s.root.appendingPathComponent("ledger.json") }
        let state = LiveState()
        let ble = BLEManager(state: state, deviceId: "my-whoop", collector: nil)
        ble.ackSettleTimeout = .seconds(2)
        let key = try await ledger.key(deviceId: "my-whoop", clockEpoch: 0)
        let session = UUID()
        var coverage = GooseHistoryAckCoverage()
        let endFrame = Self.puffinHistoryEndFrame()
        let endMeta = coverage.observe(endFrame, parsed: parseFrame(endFrame, family: .whoop5), family: .whoop5)
        if case .end = endMeta {} else { Issue.record("Expected .end metadata") }
        let completeFrame = Self.puffinHistoryCompleteFrame()
        #expect(coverage.observe(completeFrame, parsed: parseFrame(completeFrame, family: .whoop5), family: .whoop5) == .complete)

        try await ble.prepareOffloadSettleForTest(key: key, session: session, generation: 0, coverage: coverage, ledger: ledger)
        ble.enqueueHistoryAckForTest(session: session)

        let settleTask = Task { @MainActor in
            await ble.completeBackfillSettleForTest(ledger: ledger)
        }
        await Task.yield()
        // While ACK-23 is still pending, ledger must NOT have been finalized as interruptedGap
        #expect(try await ledger.entry(for: key).offloadState == .inProgress)

        // CoreBluetooth delivers didWriteValueFor -> settleCommandWriteReceipt(success: true)
        ble.settleCommandWriteReceipt(success: true)
        await settleTask.value

        let settled = try await ledger.entry(for: key)
        #expect(settled.freshness == .drained)
        #expect(ble.offloadFreshness == .drained)
        #expect(state.lastSyncedAt == nil)
    }

    /// A phone that once had a date weeks ahead, or a strap whose clock is ahead, still syncs by itself.
    @Test func noWrongDateStopsTheSyncsForGood() {
        let now: TimeInterval = 1_800_000_000
        for trigger in [BackfillTrigger.periodic, .connect, .foreground, .strap] {
            #expect(BackfillPolicy.shouldRun(trigger: trigger, now: now, lastBackfillAt: now + 21 * 86_400))
        }
        #expect(BackfillPolicy.shouldRun(trigger: .periodic, now: now, lastBackfillAt: now - 3_600, clockUntrusted: true))
        #expect(!BackfillPolicy.shouldRun(trigger: .periodic, now: now, lastBackfillAt: now - 900, clockUntrusted: true))
    }

    @MainActor
    @Test func bleSeedsLastSyncedAtPerActiveStrapAndTagsRejectArchivesByDeviceId() async throws {
        let suite = "goose.tests.ble.seed.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let uuidA = UUID().uuidString
        let uuidB = UUID().uuidString
        let keyA = try #require(LastSyncAttribution.prefKey(peripheralId: uuidA))
        defaults.set(1_760_100_000.0, forKey: keyA)
        defaults.set(1_760_200_000.0, forKey: "noop.lastSyncAt") // legacy global must not leak across 2 straps

        let rows = [
            PairedDevice(id: "whoop-a", brand: "WHOOP", model: "WHOOP 4.0", nickname: "A",
                         peripheralId: uuidA, sourceKind: .historyBLE, capabilities: [.hr, .hrv],
                         status: .active, addedAt: 1, lastSeenAt: 1),
            PairedDevice(id: "whoop-b", brand: "WHOOP", model: "WHOOP 5.0", nickname: "B",
                         peripheralId: uuidB, sourceKind: .historyBLE, capabilities: [.hr, .hrv],
                         status: .paired, addedAt: 2, lastSeenAt: 2),
        ]

        let state = LiveState()
        let ble = BLEManager(state: state, deviceId: "whoop-a", collector: nil)
        #expect(ble.seedLastSyncFromActiveStrap(rows: rows, defaults: defaults) == 1_760_100_000.0)
        #expect(state.lastSyncedAt == 1_760_100_000.0)

        let bleB = BLEManager(state: state, deviceId: "whoop-b", collector: nil)
        #expect(bleB.seedLastSyncFromActiveStrap(rows: rows, defaults: defaults) == nil)
        #expect(state.lastSyncedAt == nil)
        #expect(GooseStrapStatus.read(state).historyWords == "Not synced yet")

        // The list of straps is not open here. Nobody knows when this strap synced, so no page says that it never did.
        bleB.setActiveDeviceId("whoop-a")
        #expect(GooseStrapStatus.read(state).historyWords == "Last sync not known yet")
    }

    @Test func widgetDarwinSyncPostsAfterStoreLockIsReleased() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-widget-lock-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let suite = "goose.tests.widget.lock.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: dir)
        }

        let nowSec: Int64 = 1_765_000_000
        let zone = TimeZone(identifier: "UTC")!
        let path = dir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
        let store = try SqliteBiohackStore(path: path, zone: .timeZone(zone), clock: { nowSec }, observesSuspensionNotifications: true)
        try await store.upsertSchedule(try DoseSchedule(
            id: "s1", compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365)]
        ))
        try await store.close()

        let changes = GooseDarwinSync.changes()
        let observedLockFreeAtNotification = Task<Bool, Never> {
            var it = changes.makeAsyncIterator()
            _ = await it.next()
            let lockPath = dir.appendingPathComponent("goose-stores.lock").path
            let fd = open(lockPath, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
            guard fd >= 0 else { return false }
            defer { close(fd) }
            let unlocked = flock(fd, LOCK_EX | LOCK_NB) == 0
            if unlocked { _ = flock(fd, LOCK_UN) }
            return unlocked
        }

        defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        try GooseDosePrefs(defaults: defaults, directory: dir).setNativeAvailable(true)
        GooseDosePrefs(defaults: defaults).hideCompoundNames = false
        let runner = GooseWidgetActionRunner(
            storeDirectory: dir, prefs: GooseDosePrefs(defaults: defaults), timeZone: zone, nowMs: { nowSec * 1_000 }
        )
        let dayIso = DoseDueSlots.logicalDay(nowSec: nowSec, zone: .timeZone(zone)).description
        let card = await runner.snapshot()?.takeable?.card
        let result = await runner.take(scheduleId: "s1", dayIso: dayIso, card: card)
        guard case .committed? = result else {
            observedLockFreeAtNotification.cancel()
            Issue.record("Expected committed widget take")
            return
        }
        #expect(await observedLockFreeAtNotification.value)
    }

    // MARK: - Helpers

    private static func puffinHistoryEndFrame() -> [UInt8] {
        let token: [UInt8] = [0x18, 0xD2, 0, 0, 0x89, 0xab, 0xcd, 0xef]
        return puffinHistoryMetadata(kind: 2, token: token)
    }

    private static func puffinHistoryCompleteFrame() -> [UInt8] {
        puffinHistoryMetadata(kind: 3, token: [])
    }

    private static func puffinHistoryMetadata(kind: UInt8, token: [UInt8]) -> [UInt8] {
        func littleEndian(_ value: UInt32) -> [UInt8] {
            (0..<4).map { UInt8(truncatingIfNeeded: value >> ($0 * 8)) }
        }
        let inner = [UInt8(49), 0, kind] + littleEndian(1_760_000_000) + Array(repeating: UInt8(0), count: 6) + token
        let prefix: [UInt8] = [0xAA, 1, UInt8(inner.count + 4), 0, 1, 0]
        let crc = crc16Modbus(prefix)
        let header = prefix + [UInt8(crc & 0xFF), UInt8(crc >> 8)]
        let body = inner + [0, 0, 0, 0]
        var frame = header + body
        let bodyCrc = crc32(Array(body.dropLast(4)))
        for i in 0..<4 { frame[frame.count - 4 + i] = UInt8(truncatingIfNeeded: bodyCrc >> (i * 8)) }
        return frame
    }

    /// Live Today takes its sleep need from the daily pass's stored `sleep_need_min` (minutes): tonight's own, else the
    /// newest of the 3 nights before it, said beside it (`need from Tue`), and none at all past 3 nights.
    @Test func liveSleepNeedIsTonightsOrCarriedAtMostThreeNightsWithADisclosure() throws {
        #expect(GooseLiveInputs.sleepNeedCarryNights == 3)
        #expect(GooseLiveInputs.storedSleepNeedMinutes(.empty, day: "2026-12-09") == nil)
        func need(_ stored: [String: Double], on day: String) -> (minutes: Double, night: String)? {
            GooseLiveInputs.storedSleepNeed(RestTraitLookup(needMinByDay: stored, consistencyPctByDay: [:]), day: day)
        }
        let same = need(["2026-12-09": 470, "2026-12-08": 465], on: "2026-12-09")
        #expect(same?.minutes == 470 && same?.night == "2026-12-09")
        let oneBack = need(["2026-12-08": 465], on: "2026-12-09")
        #expect(oneBack?.minutes == 465 && oneBack?.night == "2026-12-08")
        let threeBack = need(["2026-12-06": 455], on: "2026-12-09")
        #expect(threeBack?.minutes == 455 && threeBack?.night == "2026-12-06")
        #expect(need(["2026-12-05": 450], on: "2026-12-09") == nil)               // 4 nights back: too old
        #expect(need(["2026-12-08": 0], on: "2026-12-09") == nil)                 // a stored 0 is no need
        #expect(need(["2026-12-10": 480], on: "2026-12-09") == nil)               // a later night is never used

        // Through make() (now is Wed 9 Dec 2026, 07:00 UTC; the 04:00 day is the 9th).
        var reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: 1_796_799_600), timeZone: .gmt, doses: [], schedules: [],
                                          food: [], metrics: [])
        func tile(_ stored: [String: Double]) -> (need: Double?, caption: String?) {
            reads.restTraits = RestTraitLookup(needMinByDay: stored, consistencyPctByDay: [:])
            var metrics = GooseLiveInputs.make(reads).today.metrics
            metrics.sleepMinutes = 447
            return (metrics.sleepNeedMinutes, TodayVitalsLayout.carriedSleepNeedText(metrics))
        }
        let tonight = tile(["2026-12-09": 480])
        #expect(tonight.need == 480 && tonight.caption == nil)
        let carriedOne = tile(["2026-12-08": 465])
        #expect(carriedOne.need == 465 && carriedOne.caption == "need from Tue")
        let carriedThree = tile(["2026-12-06": 455])
        #expect(carriedThree.need == 455 && carriedThree.caption == "need from Sun")
        let tooOld = tile(["2026-12-05": 450])
        #expect(tooOld.need == nil && tooOld.caption == nil)
    }

    /// A stored 0 is no need, and it is dropped before the night is chosen: the day's own 0 never hides a real need
    /// stored one to three nights before it.
    @Test func aStoredZeroNeedNeverHidesACarriedNeed() throws {
        func need(_ stored: [String: Double], on day: String) -> (minutes: Double, night: String)? {
            GooseLiveInputs.storedSleepNeed(RestTraitLookup(needMinByDay: stored, consistencyPctByDay: [:]), day: day)
        }
        let carried = need(["2026-12-09": 0, "2026-12-07": 460], on: "2026-12-09")
        #expect(carried?.minutes == 460 && carried?.night == "2026-12-07")
        // A 0 on a nearer night is skipped the same way; a NaN counts as none too.
        let pastZero = need(["2026-12-09": 0, "2026-12-08": 0, "2026-12-07": 460], on: "2026-12-09")
        #expect(pastZero?.minutes == 460 && pastZero?.night == "2026-12-07")
        let pastNaN = need(["2026-12-09": .nan, "2026-12-07": 460], on: "2026-12-09")
        #expect(pastNaN?.night == "2026-12-07")
        // Only zeros, or a real need past the 3-night window: still none.
        #expect(need(["2026-12-09": 0, "2026-12-08": 0], on: "2026-12-09") == nil)
        #expect(need(["2026-12-09": 0, "2026-12-05": 450], on: "2026-12-09") == nil)

        // Through make() (now is Wed 9 Dec 2026, 07:00 UTC; the 04:00 day is the 9th).
        var reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: 1_796_799_600), timeZone: .gmt, doses: [], schedules: [],
                                          food: [], metrics: [])
        reads.restTraits = RestTraitLookup(needMinByDay: ["2026-12-09": 0, "2026-12-07": 460], consistencyPctByDay: [:])
        var metrics = GooseLiveInputs.make(reads).today.metrics
        metrics.sleepMinutes = 447
        #expect(metrics.sleepNeedMinutes == 460)
        #expect(TodayVitalsLayout.carriedSleepNeedText(metrics) == "need from Mon")
    }

    /// A carried need is read aloud with its weekday in full.
    @Test func aCarriedNeedIsReadAloudWithItsWholeWeekday() throws {
        // Now is Wed 9 Dec 2026, 07:00 UTC; the 04:00 day is the 9th.
        var reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: 1_796_799_600), timeZone: .gmt, doses: [], schedules: [],
                                          food: [], metrics: [])
        func spoken(_ stored: [String: Double]) -> String? {
            reads.restTraits = RestTraitLookup(needMinByDay: stored, consistencyPctByDay: [:])
            return TodayVitalsLayout.carriedSleepNeedText(GooseLiveInputs.make(reads).today.metrics, spoken: true)
        }
        #expect(spoken(["2026-12-08": 465]) == "need from Tuesday")
        #expect(spoken(["2026-12-09": 480]) == nil)
    }

    /// SLEEP-031, 032 and 051: a debt says how many nights it rests on, and with too few there is no figure in its place.
    @Test func aSleepDebtSaysWhatItRestsOnOrWhyThereIsNone() {
        let today = PkLocalDate(epochDay: 20_809) // Tue 22 Dec 2026
        func debt(_ balance: Double?, nights: Int, isDefault: Bool = false) -> SleepHistoryRead.Debt {
            SleepHistoryRead.debt(CoreSleepDebt.output(
                SleepDebtLedger(balanceMin: balance, nights: (0..<nights).map { SleepDebtNight(day: "2026-12-\(9 + $0)", sleptMin: 420, deltaMin: -60) },
                                needMin: 480, firstDay: "2026-12-09", lastDay: "2026-12-22"), needIsDefault: isDefault))
        }
        let owed = debt(-90, nights: 12)
        #expect(SleepWords.debt(owed).aloud() == "1h 30m" && SleepWords.debtNights(owed, today: today) == "12 nights, 9 to 22 Dec")
        let few = debt(nil, nights: 3, isDefault: true)
        #expect(SleepWords.debt(few) == .missing(.tooFewNights(have: 3, need: SleepDebt.minimumNights)) && few.owed == nil)
        #expect(SleepWords.debtNights(few, today: today) == nil && few.defaultNeed == 480)
        #expect(SleepWords.debt(debt(nil, nights: 0)) == .missing(.noNights))
    }
}
