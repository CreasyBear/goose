import Foundation
import SQLite3
import struct GooseScreenInterfaces.QuickNoteState
import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import StrandImport
import SwiftUI
import Testing
import UIKit
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

/// Food, Behaviours and live telemetry: 04:00 logical food bucketing, DietPlan macro targets, Behaviours Sample Mode
/// isolation, >72h phaseLockNights, the 10h dinner anchor and 15m nadir buckets, and no parity routes left.
@MainActor
@Suite(.serialized)
struct FoodBehavioursAndTelemetryTests {
    /// A switchable app with a real, isolated live pair. A forced demo launch cannot exit the sample.
    private func journalModel(_ files: GooseBackupExportTests.Scratch, suite: String) async throws -> GooseAppModel {
        let settings = try #require(UserDefaults(suiteName: suite))
        let pages = try #require(UserDefaults(suiteName: suite + ".pages"))
        try await GooseImportServiceTests.seed(files, id: "journal-owner")
        let live = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: files.corePath) },
            openBiohack: { try files.journal() },
            offloadLedger: GooseOffloadLedger { files.root.appendingPathComponent("journal-revision.json") },
            admission: GooseWriterAdmission(), revisions: GooseStoreRevisions()
        )
        let model = GooseAppModel(
            arguments: [], defaults: settings, store: live,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { SamplePerson.now }, readHealth: { .notRequested }, requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert),
            archivePaths: .init(core: URL(fileURLWithPath: files.corePath), journal: URL(fileURLWithPath: files.journalPath)),
            backupStagingRoot: files.staging, ownPages: pages, ownFiles: .folder(files.root.appendingPathComponent("own")),
            sampleRoot: files.root.appendingPathComponent("sample")
        )
        model.refresh()
        await model.settle()
        return model
    }

    @Test func recurringDefaultsSurviveReopeningAnIsolatedPreferencesSuite() async throws {
        let suite = "journal.defaults.\(UUID().uuidString)"
        let files = try GooseBackupExportTests.Scratch()
        let model = try await journalModel(files, suite: suite)
        defer { for name in [suite, suite + ".pages"] { model.prefsStore.defaults.removePersistentDomain(forName: name) } }
        let catalog = JournalCatalog.resolve(imported: [], stored: [], profile: .full)
        let read = try #require(catalog.first { $0.canonical == "Did you read before bed?" })
        let sauna = try #require(catalog.first { $0.canonical == "Did you use a sauna?" })
        let liveGeneration = model.sources.modeGeneration
        #expect(BehavioursCheckInResolver.recurringDefaults(model.pageSettings).isEmpty)
        #expect(model.setRecurringAnswer(false, for: read, generation: liveGeneration))
        #expect(model.setRecurringAnswer(true, for: read, generation: liveGeneration))
        #expect(model.setRecurringAnswer(false, for: sauna, generation: liveGeneration))
        let answers = [read.canonical: true, sauna.canonical: false]
        let reopened = try #require(UserDefaults(suiteName: suite + ".pages"))
        #expect(BehavioursCheckInResolver.recurringDefaults(reopened) == answers)
        #expect(BehavioursCheckInResolver.recurringDefaults(model.prefsStore.defaults).isEmpty)
        let pending = JournalCatalog.pendingDefaults(defaults: BehavioursCheckInResolver.recurringDefaults(reopened),
                                                     visible: catalog, answeredKeys: [JournalRead.normalize(read.canonical)])
        #expect(pending == [sauna.canonical: false])

        model.enterSample()
        await model.settle()
        try #require(model.mode == .demo)
        let sampleGeneration = model.sources.modeGeneration
        #expect(BehavioursCheckInResolver.recurringDefaults(model.pageSettings).isEmpty)
        #expect(!model.setRecurringAnswer(true, for: sauna, generation: liveGeneration))
        #expect(model.setRecurringAnswer(false, for: read, generation: sampleGeneration))
        #expect(BehavioursCheckInResolver.recurringDefaults(model.pageSettings) == [read.canonical: false])
        #expect(BehavioursCheckInResolver.recurringDefaults(reopened) == answers)
        model.exitSample()
        await model.settle()
        try #require(model.mode == .live)
        #expect(!model.setRecurringAnswer(nil, for: read, generation: sampleGeneration))
        #expect(BehavioursCheckInResolver.recurringDefaults(model.pageSettings) == answers)
        #expect(model.setRecurringAnswer(nil, for: read, generation: model.sources.modeGeneration))
        let cleared = try #require(UserDefaults(suiteName: suite + ".pages"))
        #expect(BehavioursCheckInResolver.recurringDefaults(cleared) == [sauna.canonical: false])
        let day = BehavioursCheckInResolver.synchronousBehavioursState(
            model: model, bundle: model.pageBundle, liveCustom: nil, dayIso: model.pageDay.description
        )
        #expect(day.defaultIds == [JournalRead.normalize(sauna.canonical)])
        #expect(day.answered == 0)
    }

    @Test func interruptedTrialReplacementKeepsOneActiveTrialOnReopen() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("isolated.sqlite").path
        let strap = try await WhoopStore.inMemory()
        func open() throws -> SqliteBiohackStore {
            try SqliteBiohackStore(path: path, zone: .utc, clock: { 1_797_944_400 }, observesSuspensionNotifications: false)
        }
        func create(_ id: String, in journal: SqliteBiohackStore, revision: UInt64) async throws -> GooseCore.TrialReceipt {
            let command = TrialCommand(sessionId: "isolated", generation: 1, dayISO: "2026-12-22", zoneID: "UTC",
                                       operationId: id, expectedRevision: Int64(revision), trialId: nil, protocolId: id,
                                       draftId: #"create:{"compound":"Magnesium Glycinate","hypothesis":"Sleep","doseMg":300,"metric":"HRV_MS","direction":"INCREASE"}"#)
            return try await GooseCore.applyTrial(command, strap: strap, journal: journal)
        }
        let first = try open()
        let initial = try await create("first", in: first, revision: 0)
        let revision = try await first.journalRevision()
        let undoBefore = try await first.undoable()
        #expect(initial.revision == Int64(revision))
        let original = try await first.listTrials()
        try #require(original.filter { $0.state.isActiveTrial }.count == 1)
        try await first.close()
        var db: OpaquePointer?
        try #require(sqlite3_open(path, &db) == SQLITE_OK)
        let sql = """
            CREATE TRIGGER interrupt_trial BEFORE INSERT ON trials
            WHEN NOT EXISTS (SELECT 1 FROM trials WHERE id = NEW.id)
            BEGIN SELECT RAISE(ABORT, 'interrupted replacement'); END
            """
        let installed = sqlite3_exec(db, sql, nil, nil, nil)
        sqlite3_close(db)
        try #require(installed == SQLITE_OK)
        let interrupted = try open()
        do {
            _ = try await create("second", in: interrupted, revision: revision)
            Issue.record("The replacement INSERT was not interrupted")
        } catch {
            #expect(String(describing: error).contains("interrupted replacement"))
        }
        try await interrupted.close()
        let reopened = try open()
        let restored = try await reopened.listTrials()
        #expect(restored == original)
        #expect(restored.filter { $0.state.isActiveTrial }.map { $0.protocolSpec.trialId } == [initial.trialId])
        #expect(try await reopened.journalRevision() == revision)
        #expect(try await reopened.undoable() == undoBefore)
        try await reopened.close()

        db = nil
        try #require(sqlite3_open(path, &db) == SQLITE_OK)
        let dropped = sqlite3_exec(db, "DROP TRIGGER interrupt_trial", nil, nil, nil)
        sqlite3_close(db)
        try #require(dropped == SQLITE_OK)
        let retry = try open()
        let receipt = try await create("retry", in: retry, revision: revision)
        #expect(receipt.trialId == "T-102")
        #expect(receipt.revision == initial.revision + 1)
        try await retry.close()

        let committed = try open()
        let rows = try await committed.listTrials()
        #expect(rows.count == 2)
        #expect(rows.filter { $0.state.isActiveTrial }.map { $0.protocolSpec.trialId } == [receipt.trialId])
        let prior = try #require(rows.first { $0.protocolSpec.trialId == initial.trialId })
        #expect(prior.protocolSpec == original[0].protocolSpec)
        #expect(prior.state == .inconclusive)
        #expect(Array(prior.transitions.dropLast()) == original[0].transitions)
        #expect(prior.transitions.last?.note.contains(receipt.trialId) == true)
        for stale in [UInt64(0), revision] {
            do {
                _ = try await create("stale", in: committed, revision: stale)
                Issue.record("A stale replacement was accepted")
            } catch TrialVersionGate.Refusal.stale {}
        }
        // Exercise the transaction's own checks independently of the command preflight.
        let now: Int64 = 1_797_944_400
        let frozen = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-103", hypothesisId: "H-103", hypothesisStatement: "Sleep", competingHypothesis: "Noise",
            compound: "Magnesium Glycinate", doseMg: 300, timingRule: "Daily", primaryMetric: .hrvMs,
            expectedDirection: .increase, frozenAtEpochSec: now)
        let candidate = try Nof1ProtocolEngine.beginBaselineGate(frozen, nowSec: now)
        for (expected, replacing) in [(revision, receipt.trialId), (UInt64(receipt.revision), initial.trialId)] {
            do {
                _ = try await committed.commitTrial(candidate, change: .insert(replacing: replacing),
                                                    expectedRevision: expected, nowSec: now)
                Issue.record("A stale revision or superseded identity reached the store")
            } catch SqliteBiohackStore.TrialConflict.stale {}
        }
        #expect(try await committed.journalRevision() == UInt64(receipt.revision))
        #expect(try await committed.listTrials() == rows)
        let undo = try await committed.undoable().filter { !undoBefore.contains($0) }
        try #require(undo.count == 1)
        let answer = try await committed.undo(operationId: undo[0].id, nowMs: undo[0].madeAtMs)
        #expect(answer == .done)
        #expect(try await committed.listTrials() == original)
        try await committed.close()
    }

    @Test func foodSevenDayBentoUsesFourAmLogicalDayRollover() async throws {
        let zone = TimeZone(identifier: "America/New_York")!
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        // Nov 19 2026 02:15 EST belongs to logical day Nov 18 (pre-04:00 rollover)
        let earlyComps = DateComponents(year: 2026, month: 11, day: 19, hour: 2, minute: 15)
        let earlySec = Int64(try #require(cal.date(from: earlyComps)).timeIntervalSince1970)
        // Nov 19 2026 14:00 EST belongs to logical day Nov 19
        let noonComps = DateComponents(year: 2026, month: 11, day: 19, hour: 14, minute: 0)
        let nowSec = Int64(try #require(cal.date(from: noonComps)).timeIntervalSince1970)

        let base = try await SamplePerson.bundle()
        var inputs = base.inputs
        inputs.foodDay = FoodDayInputs(dayIso: "2026-11-19", dayStartEpochSec: earlySec - 2 * 3_600, entries: [], restingKcalPerDay: 1_700)
        inputs.today.nowEpochSec = nowSec
        inputs.weekFood = [
            GooseFoodEntry(id: "late-snack", loggedAtEpochSec: earlySec, name: "Late snack", kcal: 400, proteinG: 20, carbsG: 40, fatG: 16),
        ]
        let custom = try GooseSnapshotBuilder.build(mode: .live, timeZone: zone, inputs: inputs, slotReferenceEpochSec: nowSec)
        let logicalNov18 = DoseDueSlots.logicalDay(nowSec: earlySec, zone: .timeZone(zone)).description
        let logicalNov19 = DoseDueSlots.logicalDay(nowSec: nowSec, zone: .timeZone(zone)).description
        #expect(logicalNov18 == "2026-11-18" && logicalNov19 == "2026-11-19")

        let totalsByDay: [String: NutrientAmounts] = [
            logicalNov18: NutrientAmounts([.energyKcal: 400, .proteinG: 20, .carbsG: 40, .fatG: 16]),
        ]
        let series = FoodLog.evaluateWeekSeries(
            days: FoodLog.weekDays(shown: logicalNov19, today: logicalNov19, calendar: cal),
            intakeByDay: totalsByDay.compactMapValues { $0[.energyKcal] },
            burnByDay: [:],
            targetsByDay: [:],
            completeDays: []
        )
        let nov18Idx = try #require(series.days.firstIndex(of: "2026-11-18"))
        let nov19Idx = try #require(series.days.firstIndex(of: "2026-11-19"))
        #expect(series.kcal[nov18Idx] == 400)
        #expect((totalsByDay[logicalNov18]?[.proteinG] ?? 0) * 4 == 80) // 20g * 4 kcal
        #expect(series.kcal[nov19Idx] == nil) // unlogged Nov 19 stays nil, distinct from 0
        #expect(series.measuredDays == 1)
        let nov19Day = foodDayProjection(from: custom.food, nowEpochSec: nowSec, dayISO: logicalNov19, zoneID: zone.identifier)
        #expect(nov19Day.energyKcal == nil)
    }

    @Test func dietPlanDrivesFoodMacroRailsInsteadOfHardcodedRatios() async throws {
        let suite = "goose.tests.dietplan.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let highPro = DietPlan(goal: .lose, mode: .simple, pacePercent: 0.5, form: .highProtein,
                               proteinPerKg: 2.2, startDay: "2026-11-01", startWeightKg: 80)
        let lowCarb = DietPlan(goal: .lose, mode: .simple, pacePercent: 0.5, form: .lowCarb,
                               proteinPerKg: 1.6, startDay: "2026-11-01", startWeightKg: 80)

        #expect(CoreDietPlan.savePlan(highPro, burnKcal: 2_400, to: scratchDefaults))
        let highProTargets = try #require(
            CoreDietPlan.resolveTargets(day: "2026-11-19", fullDayBurnKcal: 2_400, male: true, weightKg: 80, defaults: scratchDefaults)
        )
        #expect(CoreDietPlan.savePlan(lowCarb, burnKcal: 2_400, to: scratchDefaults))
        let lowCarbTargets = try #require(
            CoreDietPlan.resolveTargets(day: "2026-11-19", fullDayBurnKcal: 2_400, male: true, weightKg: 80, defaults: scratchDefaults)
        )

        #expect(lowCarbTargets.carbsG < highProTargets.carbsG)
        #expect(highProTargets.proteinG > lowCarbTargets.proteinG)
    }

    @Test func customBehaviourSettleWaitsForTheReplacementCatalogue() async throws {
        let suite = "goose.tests.catalogue.\(UUID().uuidString)"
        let files = try GooseBackupExportTests.Scratch()
        let model = try await journalModel(files, suite: suite)
        defer { for name in [suite, suite + ".pages"] { model.prefsStore.defaults.removePersistentDomain(forName: name) } }
        let live = model.sources.liveStore
        try #require(model.presentBundle?.storesId == live.id)
        let serial = model.bundleSerial
        let title = "Did you read today?"
        let now = Int64(SamplePerson.now.timeIntervalSince1970)
        let record = try CustomBehaviourRecord(id: "cb-read", title: title, prompt: title,
                                               createdAtEpochSec: now, updatedAtEpochSec: now)

        // Invalidate each of the first two reads synchronously after it captures its revision.
        // The second rejection puts its replacement behind the normal commit throttle.
        let refresh = model.journal.onRefresh
        model.journal.onRefresh = {
            refresh()
            live.revisions.committed()
        }
        var rebuilds = 0
        let onCommit = model.snapshots.onCommitRefresh
        model.snapshots.onCommitRefresh = {
            onCommit?()
            rebuilds += 1
            if rebuilds == 1 { live.revisions.committed() }
        }

        try #require(await model.saveCustomBehaviour(record)?.value == .saved)
        await model.settle()
        #expect(rebuilds == 2)
        #expect(model.bundleSerial == serial + 1)
        let bundle = try #require(model.presentBundle)
        #expect(bundle.storesId == live.id)
        #expect(bundle.inputs.customBehaviours == [title])
        let items = BehavioursCheckInResolver.catalogItems(for: bundle, liveCustom: nil,
                                                          defaults: model.pageSettings, dayIso: model.pageDay.description)
        #expect(items.contains { $0.canonical == title && $0.custom })
    }

    @Test func behavioursSampleCheckInStaysIsolatedFromLiveStores() async throws {
        let suite = "goose.tests.behav.\(UUID().uuidString)"
        let files = try GooseBackupExportTests.Scratch()
        let model = try await journalModel(files, suite: suite)
        defer { for name in [suite, suite + ".pages"] { model.prefsStore.defaults.removePersistentDomain(forName: name) } }
        func titles(in store: GooseStoreCoordinator) async throws -> [String] {
            try await store.withJournal { journal, _ in
                try await journal.listCustomBehaviours(activeOnly: true).map(\.title)
            }
        }
        func catalogue() throws -> [JournalCatalogItem] {
            let bundle = try #require(model.presentBundle)
            #expect(bundle.storesId == model.store.id)
            return BehavioursCheckInResolver.catalogItems(for: bundle, liveCustom: nil,
                                                          defaults: model.pageSettings, dayIso: model.pageDay.description)
        }
        let live = model.sources.liveStore
        try #require(model.store === live)
        #expect(try await titles(in: live).isEmpty)
        model.enterSample()
        await model.settle()
        let sample = model.store
        try #require(model.mode == .demo && sample !== live)
        let dayIso = model.pageDay.description
        let q = "Did you test isolation?"
        let now = Int64(SamplePerson.now.timeIntervalSince1970)
        let record = try CustomBehaviourRecord(id: "cb-test", title: q, prompt: q, createdAtEpochSec: now, updatedAtEpochSec: now)
        let prior = try await titles(in: sample)
        #expect(!prior.contains(q))
        #expect(await model.saveCustomBehaviour(record)?.value == .saved)
        await model.settle()
        #expect(try await titles(in: sample).contains(q))
        #expect(try await titles(in: live).isEmpty)
        #expect(try catalogue().contains { $0.canonical == q && $0.custom })
        let toggled = model.applyJournalBehaviour(.bool(question: q, answeredYes: true), dayIso: dayIso, source: .demo)
        #expect(await toggled?.value == .saved)
        await model.settle()
        let bundle = try #require(model.presentBundle)
        #expect(bundle.inputs.customBehaviours.contains(q))
        #expect(try catalogue().contains { $0.canonical == q && $0.custom })
        #expect(bundle.inputs.journalEntries.contains { $0.day == dayIso && $0.question == q && $0.answeredYes })
        model.exitSample()
        await model.settle()
        try #require(model.mode == .live && model.store === live)
        #expect(try await titles(in: live).isEmpty)
        #expect(try !catalogue().contains { $0.canonical == q })
        #expect(model.presentBundle?.inputs.journalEntries.contains { $0.question == q } == false)

        let own = "Did you check the live journal?"
        let personal = try CustomBehaviourRecord(id: "cb-own", title: own, prompt: own, createdAtEpochSec: now, updatedAtEpochSec: now)
        let beforeSave = model.bundleSerial
        #expect(await model.saveCustomBehaviour(personal)?.value == .saved)
        await model.settle()
        #expect(model.loadError == nil)
        #expect(model.bundleSerial > beforeSave)
        #expect(model.presentBundle?.inputs.customBehaviours == [own])
        #expect(try catalogue().contains { $0.canonical == own && $0.custom })
        model.enterSample()
        await model.settle()
        try #require(model.mode == .demo && model.store !== live)
        let newSample = try await titles(in: model.store)
        #expect(!newSample.contains(q) && !newSample.contains(own))
        #expect(try !catalogue().contains { $0.canonical == q || $0.canonical == own })
        #expect(try await titles(in: live) == [own])
        model.exitSample()
        await model.settle()
        #expect(try catalogue().contains { $0.canonical == own && $0.custom })
    }

    @Test func liveTelemetryLoadsMoreThanSeventyTwoHoursWithTenHourDinnerAndFifteenMinuteNadir() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-m4-live-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let whoop = try await WhoopStore(path: dir.appendingPathComponent("whoop.sqlite").path)
        let biohack = try SqliteBiohackStore(path: dir.appendingPathComponent("biohack.sqlite").path,
                                             zone: .timeZone(.gmt), clock: { 1_795_200_000 }, observesSuspensionNotifications: false)
        defer {
            try? whoop.close()
        }

        let deviceId = GooseStrapLink.canonicalDeviceId
        let anchor: Int = 1_795_200_000 // GMT 2026-11-19 20:00
        let device = PairedDevice(id: deviceId, brand: "WHOOP", model: "WHOOP 4.0", sourceKind: .liveBLE,
                                  capabilities: [.hrv], status: .paired, addedAt: anchor, lastSeenAt: anchor)
        try whoop.deviceRegistry.add(device)

        var hrPoints: [(Int, Int)] = []
        var foodRows: [FoodLogEntry] = []

        // 6 nights spanning >72h (oldest at anchor - 5*86400)
        for dayBack in 0..<6 {
            let wake = anchor - dayBack * 86_400 - 43_200 // 08:00 GMT
            let onset = wake - 28_800 // 00:00 GMT
            let dinnerAt = onset - 34_200 // 9.5h before sleep onset (beyond old 8h cap, inside 10h anchor)
            foodRows.append(FoodLogEntry(id: "dinner-\(dayBack)", loggedAt: dinnerAt, day: "2026-11-1\(4 + dayBack)",
                                         foodId: nil, name: "Dinner", grams: 300, per100g: nil,
                                         totals: ["energy_kcal": 600], origin: .quick, createdAt: dinnerAt, updatedAt: dinnerAt))
            let stages = AnalyticsEngine.encodeStages([
                .init(start: onset, end: onset + 7_200, stage: "light"),
                .init(start: onset + 7_200, end: onset + 21_600, stage: "deep"),
                .init(start: onset + 21_600, end: wake, stage: "rem"),
            ])
            try await whoop.upsertSleepSessions(
                [.init(startTs: onset, endTs: wake, efficiency: 92, restingHr: 50, avgHrv: 70, stagesJSON: stages)],
                deviceId: deviceId + "-noop"
            )
            var ts = onset - 10_800
            while ts <= wake + 3_600 {
                let bpm = (ts >= onset + 10_800 && ts < onset + 11_700) ? 44 : 58
                hrPoints.append((ts, bpm))
                ts += 300
            }
        }
        _ = try await whoop.insert(Streams(hr: hrPoints.map { .init(ts: $0.0, bpm: $0.1) }),
                                   deviceId: deviceId, clock: .strapClockRaw)
        _ = try await whoop.saveFoodLogEntries(foodRows)

        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { whoop }, openBiohack: { biohack })
        let anchorDate = Date(timeIntervalSince1970: TimeInterval(anchor))
        let historical = try await coordinator.historicalPhaseLockNights(through: anchorDate, timeZone: .gmt)

        #expect(historical.count >= 5) // > 72h cap lifted via historicalPhaseLockNights!
        let lastNight = try #require(historical.last)
        #expect(lastNight.triggerEpochs[.dinner] != nil) // 10h dinner anchor captures dinner at onset - 9.5h
        #expect(lastNight.nadirEpochSec != nil) // asleep nadir preserved from 5m asleep HR buckets
        let aligned = GoosePhaseLockEngine.align(nights: historical, trigger: .sleepOnset)
        #expect(aligned.validNightCount >= 5 && aligned.latestCurve.count == PhaseLockResult.binCount)
    }

    @Test func nutritionLabelParserExtractsMacrosCleanly() {
        let lines = [
            "Nutrition Information",
            "Per 100 g",
            "Serving size (45 g)",
            "Energy 1172 kJ / 280 kcal",
            "Total Fat 9g",
            "Total Carbohydrate 34g",
            "Protein 18g",
        ]
        let parsed = NutritionLabelParser.parse(lines: lines)
        #expect(parsed.per100["energy_kcal"] == 280)
        #expect(parsed.per100["fat_g"] == 9)
        #expect(parsed.per100["carbs_g"] == 34)
        #expect(parsed.per100["protein_g"] == 18)
        #expect(parsed.basis == .per100g)
        #expect(parsed.servingAmount == 45)
        #expect(parsed.isComplete)

        let liquidKjOnly = NutritionLabelParser.parse(lines: [
            "Typical values per 100 ml",
            "Energy 180 kJ",
            "Fat 0g",
            "Carbohydrate 10.6g",
            "Protein 0.5g",
        ])
        #expect(liquidKjOnly.basis == .per100ml)
        #expect(liquidKjOnly.per100["energy_kcal"] == 43)
        #expect(liquidKjOnly.isComplete)

        let incomplete = NutritionLabelParser.parse(lines: ["Nutrition Facts", "Total Fat 9g", "Protein 18g"])
        #expect(!incomplete.isComplete)
        #expect(incomplete.per100["energy_kcal"] == nil && incomplete.per100["carbs_g"] == nil)
    }

    @Test func noParityRouteAndTheSixNativeRoutesAreDefined() async throws {
        let suite = "goose.tests.sixroutes.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }

        let fixedNow = SamplePerson.now
        let nowSec = Int64(fixedNow.timeIntervalSince1970)
        let stores = try await SamplePerson.stores(now: fixedNow)
        let historicalDay = SamplePerson.day.plusDays(-1)
        let drawSec = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: historicalDay, zone: .timeZone(.current))

        // Seed paired strap row, hardware battery telemetry, one blood marker, healthspan metric, and one experiment in isolated stores.
        try await stores.whoop.upsertDevice(id: "strap-six-routes", mac: "AA:BB:CC:DD:EE:01", name: "WHOOP 5MG")
        _ = try await stores.whoop.insert(
            Streams(battery: [
                BatterySample(
                    ts: Int(nowSec - 60),
                    soc: 88.0,
                    mv: 4080,
                    charging: false,
                    source: "pack_info",
                    normalizedPct: 88.0,
                    synced: 1
                ),
            ]),
            deviceId: "strap-six-routes",
            clock: .strapClockRaw
        )
        _ = try await stores.whoop.upsertLabMarkers([
            LabMarkerRow(
                id: "lab-six-1",
                deviceId: WhoopStore.labBookSourceId,
                markerKey: "ferritin",
                category: LabMarkerCategory.bloodPanel.rawValue,
                day: historicalDay.description,
                takenAt: Int(drawSec),
                value: 94.0,
                valueText: nil,
                unit: "ng/mL",
                source: "lab-book",
                note: "Fasted",
                referenceText: "30-300"
            ),
        ])
        // The sample has programs but no trial or evidence rows. The first insert must use the journal's first ID pair.
        let frozenTrial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-101", hypothesisId: "H-101", hypothesisStatement: "Evening magnesium raises HRV",
            competingHypothesis: "Baseline drift", compound: "Magnesium Glycinate", doseMg: 300,
            timingRule: "21:00 daily", primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: nowSec - 86_400
        )
        try await stores.coordinator.withJournal(.liveJournal) { journal, _ in
            let rev = try await journal.journalRevision()
            let trials = try await journal.listTrials()
            let evidence = try await journal.listEvidence()
            try #require(trials.isEmpty && evidence.isEmpty)
            let next = try await journal.commitTrial(frozenTrial, change: .insert(replacing: nil), expectedRevision: rev, nowSec: nowSec)
            let storedRevision = try await journal.journalRevision()
            #expect(next == rev + 1 && storedRevision == next)
        }

        // Attempt retired parity route via launch argument and deep-link boundary: both are ignored with nil launchRoute.
        let model = GooseAppModel(
            arguments: ["-GOOSE_OPEN_ROUTE", "GooseParityRoute"],
            defaults: defaults,
            store: stores.coordinator,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { fixedNow },
            readHealth: { .notRequested },
            requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert), ownPages: defaults
        )
        #expect(!model.consentAccepted && !model.onboardingCompleted)
        model.acceptConsent()
        model.completeOnboarding()
        #expect(model.consentAccepted && model.onboardingCompleted)
        model.refresh()
        await model.settle()
        #expect(model.launchRoute == nil)
        model.selectDay(historicalDay)
        await model.settle()
        #expect(model.selectedDay == historicalDay)

        let navigator = GooseNavigator()
        navigator.select(.more)
        #expect(navigator.tab == .more && navigator.path.count == 0)

        // Negative control: retired parity URL cannot push a generic parity screen or move the navigator off More root.
        model.launchLinks.accept(URL(string: "goose://parity/retired")!)
        #expect(model.launchLinks.queue.isEmpty)
        #expect(navigator.tab == .more && navigator.path.count == 0)

        let sixRoutes: [GooseRoute] = [
            .strapHubAndDevices,
            .hardwareTelemetry,
            .bloodworkVault,
            .healthspan,
            .biohackLab,
            .dayReviewAndSettings,
        ]
        #expect(Set(sixRoutes).count == 6)

        let bundle = try #require(model.bundle)
        #expect(bundle.trends.biomarkerDeltas.contains {
            $0.markerKey == "ferritin" && $0.latestDate == historicalDay.description && $0.latestValue == 94.0
        })
        let trials = try await stores.journal.listTrials()
        #expect(trials == [frozenTrial])

        for route in sixRoutes {
            navigator.open(route)
            #expect(navigator.tab == .more && navigator.path.count == 1)
            let host = UIHostingController(
                rootView: NavigationStack {
                    GooseRouteDestination(route: route)
                }
                .environment(model)
                .environment(navigator)
                .environment(\.gooseTheme, model.theme)
            )
            host.loadViewIfNeeded()
            host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
            host.view.layoutIfNeeded()
            #expect(host.view.bounds.size == CGSize(width: 390, height: 844))
            // Re-selecting the active door pops back to the native root and preserves historical day selection.
            navigator.select(.more)
            #expect(navigator.path.count == 0)
            #expect(model.selectedDay == historicalDay)
        }
    }

    @Test func detachedFoodSessionFailsClosedAndAttachedSessionUsesScopedStoreAndPrefs() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-food-sess-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let suite = "goose.tests.foodsession.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = perth
        let dayISO = "2026-11-19"
        let noonSec = Int64(try #require(cal.date(from: DateComponents(year: 2026, month: 11, day: 19, hour: 12, minute: 0))).timeIntervalSince1970)

        let sessionId = "live-food-\(UUID().uuidString)"
        let dayReq = FoodDayRequest(
            generation: 1,
            sessionId: sessionId,
            sourceRevision: 0,
            nowSec: noonSec,
            dayISO: dayISO,
            zoneID: perth.identifier,
            fromSec: noonSec - 14_400,
            throughSec: noonSec
        )

        await #expect(throws: FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")) {
            _ = try await foodDay(dayReq)
        }
        await #expect(throws: FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")) {
            _ = try await applyFoodSetting(FoodSettingChange(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-unattached",
                expectedRevision: 0,
                draftId: "active_day_energy=true"
            ))
        }

        let whoop = try await WhoopStore(path: dir.appendingPathComponent("whoop.sqlite").path)
        let biohack = try SqliteBiohackStore(
            path: dir.appendingPathComponent("biohack.sqlite").path,
            zone: .timeZone(perth),
            clock: { noonSec },
            observesSuspensionNotifications: false
        )
        defer { try? whoop.close() }

        let customDeviceId = "strap-perth-42"
        try whoop.deviceRegistry.add(
            PairedDevice(
                id: customDeviceId,
                brand: "WHOOP",
                model: "WHOOP 4.0",
                sourceKind: .liveBLE,
                capabilities: [.hrv],
                status: .paired,
                addedAt: Int(noonSec),
                lastSeenAt: Int(noonSec)
            )
        )

        _ = try await whoop.saveFoodLogEntries([
            FoodLogEntry(
                id: "m-510",
                loggedAt: Int(noonSec - 3_600),
                day: dayISO,
                foodId: nil,
                name: "Barramundi bowl",
                grams: 320,
                per100g: nil,
                totals: ["energy_kcal": 510, "protein_g": 42, "carbs_g": 45, "fat_g": 16],
                origin: .quick,
                createdAt: Int(noonSec - 3_600),
                updatedAt: Int(noonSec - 3_600)
            ),
        ])

        attachFoodSession(
            sessionId: sessionId,
            strap: whoop,
            journal: biohack,
            defaults: scratchDefaults,
            activeDeviceId: customDeviceId
        )
        defer { detachFoodSession(sessionId: sessionId) }

        let attachedDay = try await foodDay(dayReq)
        #expect(attachedDay.energyKcal == 510)
        #expect(attachedDay.proteinG == 42)
        #expect(attachedDay.mealIds == ["m-510"])

        let setting = FoodSettingChange(
            sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
            operationId: "replay-after-detach", expectedRevision: 0, draftId: "active_day_energy=true"
        )
        _ = try await applyFoodSetting(setting)
        #expect(scratchDefaults.bool(forKey: "food.plan.activeDays"))
        detachFoodSession(sessionId: sessionId)
        await #expect(throws: FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")) {
            _ = try await applyFoodSetting(setting)
        }
        await #expect(throws: FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")) {
            _ = try await foodDay(dayReq)
        }
    }

    @Test func captureUsesTheSelectedDayAndCopiesOnlyTheChosenRecord() async throws {
        let files = try GooseBackupExportTests.Scratch()
        defer { withExtendedLifetime(files) {} }
        let store = try await WhoopStore(path: files.corePath)
        defer { try? store.close() }
        let session = "capture-history-\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: session))
        defer { defaults.removePersistentDomain(forName: session) }
        attachFoodSession(sessionId: session, strap: store, journal: nil, defaults: defaults)
        defer { detachFoodSession(sessionId: session) }

        let day = "2026-12-22", zone = "Australia/Perth"
        let now: Int64 = 1_797_944_400
        func request(_ selectedDay: String) -> FoodCaptureRequest {
            FoodCaptureRequest(generation: 1, sessionId: session, sourceRevision: 1, nowSec: now,
                               dayISO: selectedDay, zoneID: zone, entryId: nil, consent: false,
                               selectedEpochSec: nil, query: nil, stagedLineIds: [])
        }
        let empty = try await foodCaptureHistory(request(day))
        #expect(empty.recent.isEmpty && empty.dayKcal == 0)
        let lunch = Date(timeIntervalSince1970: Double(now - 8 * 3600))
        var bowl = FoodLog.quickEntry(name: "Chicken rice bowl", kcal: 620, proteinG: 52, carbsG: 58, fatG: 20,
                                      at: lunch, id: "lunch", now: lunch)
        bowl.day = day
        var earlier = bowl
        earlier.id = "other-bowl"
        earlier.loggedAt -= 86_400
        earlier.day = "2026-12-21"
        earlier.grams = 175.5
        earlier.totals = ["energy_kcal": 405, "protein_g": 0, "carbs_g": 12.6, "fiber_g": 4]
        var other = bowl
        other.id = "other"
        other.name = "Other meal"
        other.loggedAt -= 60
        other.totals = ["energy_kcal": 550]
        var future = other
        future.id = "future"
        future.loggedAt = Int(now + 60)
        #expect(try await store.saveFoodLogEntries([earlier, bowl, other, future]))

        let history = try await foodCaptureHistory(request(day))
        let presentation = presentFoodCapture(try await foodCapture(request(day)), history: history)
        #expect(presentation.dayKcal == 1_170)
        let meals = try #require(presentation.recentMeals)
        #expect(meals.map(\.id) == [bowl.id, other.id, earlier.id])
        #expect(meals[0].grams == nil && meals[0].proteinG == 52 && meals[0].carbsG == 58 && meals[0].fatG == 20)
        #expect(meals[2].grams == 175.5 && meals[2].proteinG == 0 && meals[2].carbsG == 12.6 && meals[2].fatG == nil)
        let prior = try await foodCaptureHistory(request(earlier.day))
        #expect(prior.dayKcal == 405 && prior.recent.map(\.id) == [earlier.id])

        for (index, weight) in ["", "325", "175.5"].enumerated() {
            let source = history.recent[index == 2 ? 2 : 0]
            let operation = "portion-\(index)"
            let values = index == 2 ? "kcal=405|p=0|c=12.6|f=" : "kcal=620|p=52|c=58|f=20"
            try stageFoodCaptureDraft(sessionId: session, draftId: operation,
                                      payload: "item=|name=\(source.name)|g=\(weight)|\(values)",
                                      pastDaySavedAtSec: nil, recent: source)
            let command = FoodCommitRequest(sessionId: session, generation: 1, dayISO: day, zoneID: zone,
                                            operationId: operation, expectedRevision: Int64(index + 1),
                                            draftId: operation, selectedEpochSec: now)
            let receipt = try await commitMeal(command)
            #expect(try await commitMeal(command) == receipt)
            let id = try #require(receipt.mealId)
            let persisted = try #require(try await store.foodLogEntry(id: id))
            #expect(persisted.id != source.id && persisted.day == day && persisted.loggedAt == Int(now))
            #expect(persisted.totals == source.totals && persisted.grams == Double(weight))
            if index == 0 {
                let after = try await foodCaptureHistory(request(day))
                #expect(after.dayKcal == 1_790)
            }
        }

        let original = history.recent[0]
        bowl.totals["energy_kcal"] = 621
        #expect(try await store.saveFoodLogEntries([bowl]))
        try stageFoodCaptureDraft(sessionId: session, draftId: "stale", payload: "name=Chicken rice bowl|kcal=620",
                                  pastDaySavedAtSec: nil, recent: original)
        let stale = FoodCommitRequest(sessionId: session, generation: 1, dayISO: day, zoneID: zone,
                                      operationId: "stale", expectedRevision: 4, draftId: "stale", selectedEpochSec: now)
        await #expect(throws: FoodCoreError.writeRejected("recent_meal_changed")) { _ = try await commitMeal(stale) }
        #expect(try await store.foodLogEntry(id: "meal-stale") == nil)
        let detached = request(day)
        detachFoodSession(sessionId: session)
        await #expect(throws: FoodCoreError.self) { _ = try await foodCaptureHistory(detached) }
    }

    @Test func recipeSavePathsAndCaptureKeepTheFirstMeasurementAtOnePortion() async throws {
        let files = try GooseBackupExportTests.Scratch()
        // Scratch removes the directory on deinit. Release it only after both stores close.
        defer { withExtendedLifetime(files) {} }
        let store = try await WhoopStore(path: files.corePath)
        defer { try? store.close() }
        let journal = try files.journal()
        defer { try? journal.closeAllConnections() }
        let session = "live-portion-\(UUID().uuidString)"
        let settings = try #require(UserDefaults(suiteName: session))
        defer { settings.removePersistentDomain(forName: session) }
        attachFoodSession(sessionId: session, strap: store, journal: journal, defaults: settings)
        defer { detachFoodSession(sessionId: session) }
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { store }, openBiohack: { journal },
            admission: GooseWriterAdmission(), revisions: GooseStoreRevisions()
        )
        let day = "2026-11-19"
        let zone = "Australia/Perth"
        let instant = try #require(ISO8601DateFormatter().date(from: "2026-11-19T04:00:00Z"))
        let time = Int64(instant.timeIntervalSince1970)
        var plate = FoodLog.quickEntry(name: "Juniper bowl", kcal: 500, at: instant, id: "a", now: instant)
        plate.day = day
        plate.totals["fiber_g"] = 6
        plate.totals["alcohol_g"] = 2
        var side = FoodLog.quickEntry(name: "Side", kcal: 125, at: instant, id: "b", now: instant)
        side.day = day
        #expect(try await store.saveFoodLogEntries([plate, side]))
        let one = try await coordinator.saveFoodRecipe(mealId: plate.id, expectedRevision: time)
        let ids = [plate.id, side.id]
        let group = try await coordinator.saveFoodRecipe(mealId: plate.id, entryIds: ids)
        await #expect(throws: GooseStoreError.self) {
            _ = try await coordinator.saveFoodRecipe(mealId: plate.id, entryIds: [plate.id, "missing"])
        }
        let saved = try await applyMealAction(MealActionRequest(
            sessionId: session, generation: 1, dayISO: day, zoneID: zone, operationId: "group",
            expectedRevision: 0, mealId: plate.id, action: .recipe, targetDayISO: nil
        ))
        let recipes = try await store.foodRecipes()
        #expect(recipes.count == 3)
        let single = try #require(recipes.first { $0.id == one })
        #expect(single == FoodLog.recipe(of: plate, id: one, now: Date(timeIntervalSince1970: Double(single.createdAt))))
        for id in [group, try #require(saved.resultId)] {
            let recipe = try #require(recipes.first { $0.id == id })
            #expect(recipe.items.map(\.name) == [plate.name, side.name])
            #expect(FoodLog.item(for: recipe)?.portionTotals?["energy_kcal"] == 625)
            // Leave a unique exact match for the free-text path below.
            #expect(try await store.deleteFoodRecipe(id: id))
        }
        let selected = "recipe:\(one)"
        var revision = saved.revision
        for grams in ["", "350"] {
            let draft = "capture-\(grams)"
            try stageFoodCaptureDraft(sessionId: session, draftId: draft,
                                      payload: "draft=\(draft)|item=\(selected)|name=|kcal=|g=\(grams)|p=|c=|f=|caf=")
            let projection = try await foodCapture(FoodCaptureRequest(
                generation: 1, sessionId: session, sourceRevision: revision, nowSec: time, dayISO: day, zoneID: zone,
                entryId: draft, consent: false, selectedEpochSec: time, query: plate.name, stagedLineIds: [selected]
            ))
            let index = try #require(projection.rankedIds.firstIndex(of: selected))
            #expect(projection.portionsG[index] == nil)
            #expect(projection.canSubmit)
            let receipt = try await commitMeal(FoodCommitRequest(
                sessionId: session, generation: 1, dayISO: day, zoneID: zone, operationId: draft,
                expectedRevision: projection.sourceRevision, draftId: draft, selectedEpochSec: time
            ))
            revision = receipt.revision
            let id = try #require(receipt.mealId)
            let entry = try #require(try await store.foodLogEntry(id: id))
            #expect(entry.foodId == selected)
            #expect(entry.grams == Double(grams))
            #expect(entry.totals == plate.totals)
            #expect(entry.loggedAt == Int(time))
            #expect(entry.day == day)
            if grams.isEmpty {
                #expect(entry.per100g == nil)
            } else {
                #expect(abs((FoodLog.edited(entry, grams: 175).totals["energy_kcal"] ?? 0) - 250) < 1e-8)
            }
        }
        let preview = try await quickNote(QuickNoteRequest(
            generation: 1, sessionId: session, sourceRevision: revision, nowSec: time, dayISO: day, zoneID: zone,
            draftId: "note", captureEpochSec: time, text: plate.name, attachmentId: nil
        ))
        #expect(preview.canSubmit)
        #expect(preview.evidenceLabels == ["500 kcal Juniper bowl (1 portion, weight not recorded)"])
        _ = try await confirmNote(NoteCommitRequest(
            sessionId: session, generation: 1, dayISO: day, zoneID: zone, operationId: "note-op",
            expectedRevision: preview.sourceRevision, draftId: "note", confirmedItemIds: preview.itemIds
        ))
        let rows = try await store.foodLogEntries(from: day, to: day)
        let note = try #require(rows.first { $0.id.hasPrefix("note-op-") })
        #expect(note.foodId == selected)
        #expect(note.grams == nil && note.per100g == nil)
        #expect(note.totals == plate.totals)
    }

    @Test func matchingCaffeineWithoutTheMealCommitReceiptCannotBecomeItsUndo() async throws {
        let files = try GooseBackupExportTests.Scratch()
        defer { withExtendedLifetime(files) {} }
        let session = "meal-collision-\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: session))
        defer { defaults.removePersistentDomain(forName: session) }
        let meals = try await WhoopStore(path: files.corePath)
        defer { try? meals.close() }
        let journal = try files.journal()
        attachFoodSession(sessionId: session, strap: meals, journal: journal, defaults: defaults)
        defer { detachFoodSession(sessionId: session) }
        let at: Int64 = 1_797_944_400
        let other = try GooseBackupExportTests.dose("meal-caff-paired", "caffeine", 80, .mg, at: at)
        _ = try await journal.commitDoseWithReceipt(other, stackCaptureId: "other", commitUtcMs: at * 1_000, requestId: "other")
        let request = FoodCommitRequest(sessionId: session, generation: 1, dayISO: "2026-12-22",
                                        zoneID: "Australia/Perth", operationId: "paired", expectedRevision: 0,
                                        draftId: "coffee", selectedEpochSec: at)
        try stageFoodCaptureDraft(sessionId: session, draftId: request.draftId, payload: "name=Coffee|kcal=460|caf=80")
        let partial = try await commitMeal(request)
        #expect(partial.pendingDoseId == other.id)
        #expect(partial.typedDoseId == nil && partial.completedUptimeMs == nil)
        await #expect(throws: DoseStackCommitError.self) { _ = try await commitMeal(request) }
        let remaining = try await journal.listAllDoses()
        #expect(remaining.map(\.id) == [other.id])
        let saved = try await meals.foodLogEntries(ids: ["meal-paired"])
        #expect(saved.count == 1)
        try await journal.close()
    }

    @Test func capturedMealReceiptKeepsItsSourceIDsAndOriginalDeadlineOnReplay() async throws {
        let files = try GooseBackupExportTests.Scratch()
        let suite = "goose.tests.capture.undo.\(UUID().uuidString)"
        let model = try await journalModel(files, suite: suite)
        let session = "live:" + model.store.id.uuidString
        defer {
            detachFoodSession(sessionId: session)
            for key in [suite, suite + ".pages"] { model.prefsStore.defaults.removePersistentDomain(forName: key) }
            withExtendedLifetime(files) {}
        }
        let generation = Int64(model.sources.modeGeneration)
        let request = FoodCommitRequest(sessionId: session, generation: generation, dayISO: "2026-12-22",
                                        zoneID: "Australia/Perth", operationId: "paired", expectedRevision: 0,
                                        draftId: "coffee", selectedEpochSec: 1_797_944_400)
        let (saved, replay) = try await model.writeBothStores { meals, journal in
            await MainActor.run {
                attachFoodSession(sessionId: session, strap: meals, journal: journal, defaults: model.prefsStore.defaults)
            }
            try stageFoodCaptureDraft(sessionId: session, draftId: request.draftId, payload: "name=Coffee|kcal=460|caf=80")
            let saved = try await commitMeal(request)
            return (saved, try await commitMeal(request))
        }
        #expect(replay == saved)
        let completed = try #require(saved.completedUptimeMs)
        model.journal.publishCapturedMeal(saved, for: request, source: .demo, past: nil)
        #expect(model.receipts.isEmpty)
        model.journal.publishCapturedMeal(saved, for: request, source: .live, past: nil)
        model.journal.publishCapturedMeal(replay, for: request, source: .live, past: nil)
        let notice = try #require(model.receipts.first)
        #expect(model.receipts.count == 1)
        #expect(notice.mealId == "meal-paired" && notice.doseId == "meal-caff-paired")
        #expect(notice.label == "Coffee" && notice.source == .live)
        #expect(RootTabView.undoDeadlineMs(for: notice, uptimeMs: completed + 4_999) == completed + 5_000)
        #expect(RootTabView.undoDeadlineMs(for: notice, uptimeMs: completed + 5_000) == nil)

        model.enterSample()
        await model.settle()
        try #require(model.mode == .demo)
        #expect(model.undo(notice) == nil)
        model.exitSample()
        await model.settle()
        try #require(model.mode == .live && Int64(model.sources.modeGeneration) != generation)
        model.journal.clearLiveReceipts()
        model.journal.publishCapturedMeal(replay, for: request, source: .live, past: nil)
        #expect(model.receipts.isEmpty)
        let (meal, dose) = try await model.readBothStores { meals, journal in
            let meal = try await meals.foodLogEntry(id: "meal-paired")
            return (meal, try await journal.getDoseById("meal-caff-paired"))
        }
        #expect(meal?.name == "Coffee" && dose?.doseMg == 80)
    }

    @Test func foodCaptureMealEditAndQuickNoteRejectInvalidDraftsAndPersistScaledRecords() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-food-drafts-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let suite = "goose.tests.fooddrafts.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = perth
        let dayISO = "2026-11-19"
        let noonSec = Int64(try #require(cal.date(from: DateComponents(year: 2026, month: 11, day: 19, hour: 12, minute: 0))).timeIntervalSince1970)

        let whoop = try await WhoopStore(path: dir.appendingPathComponent("whoop.sqlite").path)
        let biohack = try SqliteBiohackStore(
            path: dir.appendingPathComponent("biohack.sqlite").path,
            zone: .timeZone(perth),
            clock: { noonSec },
            observesSuspensionNotifications: false
        )
        defer { try? whoop.close() }

        #expect(try await whoop.saveCustomFood(CustomFood(
            id: "own:rolled-oats",
            name: "Rolled oats",
            servingG: 80,
            per100g: ["energy_kcal": 370, "protein_g": 13, "carbs_g": 60, "fat_g": 7],
            origin: .own,
            createdAt: Int(noonSec),
            updatedAt: Int(noonSec)
        )))

        let sessionId = "live-capture-\(UUID().uuidString)"
        attachFoodSession(sessionId: sessionId, strap: whoop, journal: biohack, defaults: scratchDefaults)
        defer { detachFoodSession(sessionId: sessionId) }

        #expect(throws: FoodCoreError.self) {
            try stageFoodCaptureDraft(
                sessionId: sessionId,
                draftId: "bad-placeholder",
                payload: "draft=bad-placeholder|item=own:new|name=|kcal=|g=|p=|c=|f=|caf="
            )
        }
        #expect(throws: FoodCoreError.self) {
            try stageFoodCaptureDraft(
                sessionId: sessionId,
                draftId: "bad-zero",
                payload: "draft=bad-zero|item=|name=Water|kcal=0|g=|p=|c=|f=|caf="
            )
        }
        try stageFoodCaptureDraft(sessionId: sessionId, draftId: "unstaged-draft", payload: "item=own:rolled-oats|g=80")
        #expect(throws: FoodCoreError.self) {
            try stageFoodCaptureDraft(sessionId: sessionId, draftId: "unstaged-draft", payload: "item=own:rolled-oats|g=0")
        }
        await #expect(throws: FoodCoreError.draftNotFound("unstaged-draft")) {
            _ = try await commitMeal(FoodCommitRequest(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-missing-draft",
                expectedRevision: 0,
                draftId: "unstaged-draft",
                lineIds: ["own:rolled-oats"],
                selectedEpochSec: noonSec
            ))
        }
        try stageFoodCaptureDraft(sessionId: sessionId, draftId: "unknown", payload: "item=own:not-found|kcal=400")
        await #expect(throws: FoodCoreError.mealNotFound("own:not-found")) {
            _ = try await commitMeal(FoodCommitRequest(
                sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
                operationId: "unknown", expectedRevision: 0, draftId: "unknown", selectedEpochSec: noonSec
            ))
        }
        #expect((try await whoop.foodLogEntries(from: dayISO, to: dayISO)).isEmpty)

        try stageFoodCaptureDraft(
            sessionId: sessionId,
            draftId: "cap-oats",
            payload: "draft=cap-oats|item=own:rolled-oats|name=|kcal=|g=150|p=|c=|f=|caf=80"
        )
        let mealTimeSec = noonSec - 1_800
        let commitReceipt = try await commitMeal(FoodCommitRequest(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-cap-oats",
            expectedRevision: 0,
            draftId: "cap-oats",
            lineIds: [],
            selectedEpochSec: mealTimeSec
        ))
        let savedMealId = try #require(commitReceipt.mealId)
        let savedEntry = try #require(try await whoop.foodLogEntries(ids: [savedMealId]).first)
        #expect(savedEntry.name == "Rolled oats")
        #expect(savedEntry.grams == 150)
        #expect(savedEntry.loggedAt == Int(mealTimeSec))
        #expect(savedEntry.totals["energy_kcal"] == 555)
        #expect(savedEntry.totals["protein_g"] == 19.5)
        let savedCaffeine = try #require(try await biohack.getDoseById("meal-caff-op-cap-oats"))
        #expect(savedCaffeine.doseAmount == 80)

        await #expect(throws: FoodCoreError.draftNotFound("unstaged-edit")) {
            _ = try await editMeal(VersionedMealChange(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-missing-edit",
                expectedRevision: commitReceipt.revision,
                mealId: savedMealId,
                draftId: "unstaged-edit"
            ))
        }

        try stageMealEditDraft(
            sessionId: sessionId,
            draftId: "edit-oats-1",
            payload: "mealId=\(savedMealId)|rev=\(savedEntry.updatedAt)|title=Rolled oats with honey|kcal=610|g=165|p=20|c=74|f=11|at=\(noonSec)"
        )
        _ = try await editMeal(VersionedMealChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-edit-oats",
            expectedRevision: commitReceipt.revision,
            mealId: savedMealId,
            draftId: "edit-oats-1"
        ))
        let editedEntry = try #require(try await whoop.foodLogEntries(ids: [savedMealId]).first)
        #expect(editedEntry.name == "Rolled oats with honey")
        #expect(editedEntry.grams == 165)
        #expect(editedEntry.loggedAt == Int(noonSec))
        #expect(editedEntry.totals["energy_kcal"] == 610)
        #expect(editedEntry.totals["protein_g"] == 20)

        await #expect(throws: FoodCoreError.draftNotFound("unpreviewed-note")) {
            _ = try await confirmNote(NoteCommitRequest(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-unpreviewed",
                expectedRevision: 0,
                draftId: "unpreviewed-note",
                confirmedItemIds: ["item-1"]
            ))
        }

        let noJournalSession = "no-journal-\(UUID().uuidString)"
        attachFoodSession(sessionId: noJournalSession, strap: whoop, journal: nil, defaults: scratchDefaults)
        defer { detachFoodSession(sessionId: noJournalSession) }
        let doseWithoutJournal = try await quickNote(QuickNoteRequest(
            generation: 1,
            sessionId: noJournalSession,
            sourceRevision: 0,
            nowSec: noonSec,
            dayISO: dayISO,
            zoneID: perth.identifier,
            draftId: "note-no-j",
            captureEpochSec: noonSec,
            text: "100 mg caffeine",
            attachmentId: nil
        ))
        #expect(!doseWithoutJournal.canSubmit)
        #expect(doseWithoutJournal.missingReasons.contains("journal_store_unattached"))

        let mealWithoutJournal = try await quickNote(QuickNoteRequest(
            generation: 1, sessionId: noJournalSession, sourceRevision: 0, nowSec: noonSec,
            dayISO: dayISO, zoneID: perth.identifier, draftId: "meal-no-j", captureEpochSec: noonSec,
            text: "Rolled oats 100g", attachmentId: nil
        ))
        #expect(!mealWithoutJournal.canSubmit)
        await #expect(throws: FoodCoreError.storeUnavailable("journal_store_unattached")) {
            _ = try await confirmNote(NoteCommitRequest(
                sessionId: noJournalSession, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
                operationId: "no-journal", expectedRevision: 0, draftId: "meal-no-j",
                confirmedItemIds: mealWithoutJournal.itemIds
            ))
        }

        let preview = try await quickNote(QuickNoteRequest(
            generation: 1,
            sessionId: sessionId,
            sourceRevision: 0,
            nowSec: noonSec,
            dayISO: dayISO,
            zoneID: perth.identifier,
            draftId: "note-valid",
            captureEpochSec: noonSec,
            text: "Rolled oats 100g, 100 mg caffeine",
            attachmentId: nil
        ))
        #expect(preview.canSubmit)
        #expect(preview.itemIds.count == 2)
        let noteReceipt = try await confirmNote(NoteCommitRequest(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-note-valid",
            expectedRevision: 0,
            draftId: "note-valid",
            confirmedItemIds: preview.itemIds
        ))
        #expect(noteReceipt.actionReceiptIds == preview.itemIds)
        let noteMealEntry = try #require(try await whoop.foodLogEntries(ids: ["op-note-valid-\(preview.itemIds[0])"]).first)
        #expect(noteMealEntry.name == "Rolled oats")
        #expect(noteMealEntry.totals["energy_kcal"] == 370)
        let noteDose = try #require(try await biohack.getDoseById("op-note-valid-\(preview.itemIds[1])"))
        #expect(noteDose.doseAmount == 100)
        #expect(noteReceipt.mealIds == [noteMealEntry.id])
        #expect(noteReceipt.doseIds == [noteDose.id])

        // One valid meal and one portion rejected by the real store's 10,000 g limit.
        let partial = try await quickNote(QuickNoteRequest(
            generation: 1, sessionId: sessionId, sourceRevision: 0, nowSec: noonSec,
            dayISO: dayISO, zoneID: perth.identifier, draftId: "partial", captureEpochSec: noonSec,
            text: "Rolled oats 50g, Rolled oats 10001g", attachmentId: nil
        ))
        try #require(partial.itemIds.count == 2)
        let partialReceipt = try await confirmNote(NoteCommitRequest(
            sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
            operationId: "partial", expectedRevision: 0, draftId: "partial", confirmedItemIds: partial.itemIds
        ))
        #expect(partialReceipt.actionReceiptIds == [partial.itemIds[0]])
        #expect(partialReceipt.failedItemIds == [partial.itemIds[1]])
        #expect(try await whoop.foodLogEntry(id: "partial-\(partial.itemIds[1])") == nil)
        let submitted = QuickNoteState(generation: partial.generation, sourceRevision: partial.sourceRevision,
            dayISO: dayISO, zoneID: perth.identifier, source: partial.source, missingReasons: partial.missingReasons,
            draftId: partial.draftId, note: partial.note, canSubmit: partial.canSubmit, itemIds: partial.itemIds,
            itemKinds: partial.itemKinds, evidenceLabels: partial.evidenceLabels)
        let retry = submitted.remaining(after: partialReceipt)
        try #require(retry.itemIds == [partial.itemIds[1]])
        let before = try await whoop.foodLogEntries(from: dayISO, to: dayISO).map(\.id).sorted()
        for _ in 1...2 {
            await #expect(throws: (any Error).self) {
                try await confirmNote(NoteCommitRequest(
                    sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
                    operationId: UUID().uuidString, expectedRevision: retry.sourceRevision,
                    draftId: "partial", confirmedItemIds: retry.itemIds))
            }
            let after = try await whoop.foodLogEntries(from: dayISO, to: dayISO).map(\.id).sorted()
            #expect(after == before)
        }
    }

    @Test func dietPlanAndFoodSettingsPersistScopedMutationsAndRejectUnknownDrafts() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-food-plan-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }

        let suite = "goose.tests.foodplan.\(UUID().uuidString)"
        let scratchDefaults = try #require(UserDefaults(suiteName: suite))
        defer { scratchDefaults.removePersistentDomain(forName: suite) }

        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = perth
        let dayISO = "2026-11-19"
        let noonSec = Int64(try #require(cal.date(from: DateComponents(year: 2026, month: 11, day: 19, hour: 12, minute: 0))).timeIntervalSince1970)

        let whoop = try await WhoopStore(path: dir.appendingPathComponent("whoop.sqlite").path)
        defer { try? whoop.close() }

        let sessionId = "live-plan-\(UUID().uuidString)"
        attachFoodSession(sessionId: sessionId, strap: whoop, journal: nil, defaults: scratchDefaults)
        defer { detachFoodSession(sessionId: sessionId) }

        await #expect(throws: FoodCoreError.self) {
            _ = try await saveDietPlan(PlanChange(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-bad-plan",
                expectedRevision: 0,
                draftId: "unknown_plan_token",
                burnRevision: 0
            ))
        }

        for invalid in ["goal=lose", "goal=lose|style=balanced|rev=-1", "clear", "weight_kg=nan"] {
            await #expect(throws: FoodCoreError.self) {
                _ = try await saveDietPlan(PlanChange(
                    sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
                    operationId: invalid, expectedRevision: 0, draftId: invalid, burnRevision: 0
                ))
            }
        }

        let planSaved = try await saveDietPlan(PlanChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-save-plan",
            expectedRevision: 0,
            draftId: "goal=lose|style=high_protein|rev=0",
            burnRevision: 0
        ))
        let decoded = try #require(DietPlan.decode(scratchDefaults.string(forKey: DietPlan.storageKey)))
        #expect(decoded.goal == .lose)
        #expect(decoded.form == .highProtein)

        let weighSaved = try await saveDietPlan(PlanChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-weigh-in",
            expectedRevision: planSaved.revision,
            draftId: "weight_kg=78.4",
            burnRevision: 0
        ))
        let planRead = try await dietPlan(DietPlanRequest(
            generation: 1,
            sessionId: sessionId,
            sourceRevision: weighSaved.revision,
            nowSec: noonSec,
            dayISO: dayISO,
            zoneID: perth.identifier,
            personId: "owner",
            planRevision: weighSaved.revision,
            burnBasis: "",
            trainingDays: []
        ))
        #expect(planRead.weighInsKg == [78.4])
        #expect(planRead.targetKcal != nil)
        #expect(planRead.goal == "lose")
        #expect(planRead.style == "high_protein")
        let replay = try await saveDietPlan(PlanChange(
            sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
            operationId: "op-weigh-in", expectedRevision: planSaved.revision,
            draftId: "weight_kg=78.4", burnRevision: 0
        ))
        #expect(replay == weighSaved)

        let proposal = DietPlanChange(form: .lowCarb, rationale: "Change style", createdAt: Int(noonSec))
        let encodedProposal = try #require(proposal.encoded())
        var revision = weighSaved.revision
        for choice in ["cancel", "confirm"] {
            scratchDefaults.set(encodedProposal, forKey: DietPlanChange.storageKey)
            let result = try await saveDietPlan(PlanChange(
                sessionId: sessionId, generation: 1, dayISO: dayISO, zoneID: perth.identifier,
                operationId: choice, expectedRevision: revision, draftId: "weekly_advice:\(choice)", burnRevision: 0
            ))
            revision = result.revision
            #expect(scratchDefaults.object(forKey: DietPlanChange.storageKey) == nil)
            let changed = try #require(DietPlan.decode(scratchDefaults.string(forKey: DietPlan.storageKey)))
            #expect(changed.form == (choice == "cancel" ? DietForm.highProtein : DietForm.lowCarb))
        }

        _ = try await saveDietPlan(PlanChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-end-plan",
            expectedRevision: revision,
            draftId: "end_plan",
            burnRevision: 0
        ))
        #expect(scratchDefaults.string(forKey: DietPlan.storageKey) == nil)

        await #expect(throws: FoodCoreError.self) {
            _ = try await applyFoodSetting(FoodSettingChange(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-bare-bool",
                expectedRevision: 0,
                draftId: "true"
            ))
        }
        await #expect(throws: FoodCoreError.self) {
            _ = try await applyFoodSetting(FoodSettingChange(
                sessionId: sessionId,
                generation: 1,
                dayISO: dayISO,
                zoneID: perth.identifier,
                operationId: "op-unknown-key",
                expectedRevision: 0,
                draftId: "nonexistent_setting=true"
            ))
        }

        _ = try await applyFoodSetting(FoodSettingChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-active-days",
            expectedRevision: 0,
            draftId: "active_day_energy=true"
        ))
        _ = try await applyFoodSetting(FoodSettingChange(
            sessionId: sessionId,
            generation: 1,
            dayISO: dayISO,
            zoneID: perth.identifier,
            operationId: "op-online-consent",
            expectedRevision: 0,
            draftId: "online_barcode_consent=true"
        ))
        let settingsProj = try await foodSettings(FoodSettingsRequest(
            generation: 1,
            sessionId: sessionId,
            sourceRevision: 0,
            nowSec: noonSec,
            dayISO: dayISO,
            zoneID: perth.identifier,
            localeId: "en_AU",
            capabilities: ["health"],
            granted: [true]
        ))
        #expect(settingsProj.missingReasons.contains("active_days_on"))
        #expect(settingsProj.consent)
        #expect(settingsProj.online)
    }
}
