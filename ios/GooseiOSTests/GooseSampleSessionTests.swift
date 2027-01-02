import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import StrandAnalytics
import StrandCore
import Testing
import struct WhoopProtocol.HRSample
import struct WhoopProtocol.Streams
import WhoopStore
@testable import GooseiOS

/// Sample data on the app's own stores (SHELL-004, SHELL-008 to 011, SHELL-051): what is done there is done by the functions that
/// the user's own data takes, none of it reaches the user's files or settings, and all of it goes with the sample.
///
/// The user here has their own two stores on disk, with a dose and a meal, their own settings and a folder for the sample.
@MainActor
@Suite(.serialized) // the settings that pages read are one for the process while a sample shows
struct GooseSampleSessionTests {
    @Test func rrWindowUsesTheBundleVariantEvenWhenNoStoreIsOpen() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let path = root.appendingPathComponent("spec/golden-snapshots/00_zero_compounds.json").path
        let fixture = GooseSnapshotBundle(golden: try GooseGoldenFixtureBoot.load(path))
        let zone = fixture.inputs.today.zone.pkZone
        let date = PkLocalDate(epochSec: fixture.today.streamWindowStartEpochSec, zone: zone)
        for (variant, hour) in [(SampleVariant.base, 2), (.area5, 8)] {
            let bundle = GooseSnapshotBundle(
                mode: .demo, timeZone: fixture.timeZone, inputs: fixture.inputs, today: fixture.today,
                calibration: fixture.calibration, substances: fixture.substances, doseDetail: fixture.doseDetail,
                food: fixture.food, trends: fixture.trends, foodDay: fixture.foodDay, pkOverlay: fixture.pkOverlay,
                sampleVariant: variant
            )
            let expected = zone.epochSec(ofLocalSeconds: date.epochDay * 86_400 + Int64(hour * 3_600))
            #expect(GooseRRPresentation.resolveWindowStartSec(bundle: bundle) == expected)
            #expect(GooseRRPresentation.makeTraces(bundle: bundle).primary.windowStartSec == expected)
        }
    }

    /// Half past nine has gone by, so the BPC-157 of 21:30 is due.
    private static let evening = SamplePerson.at(21, 35)

    @MainActor
    private final class User {
        let files: GooseBackupExportTests.Scratch
        let suite: String
        let defaults: UserDefaults
        /// The settings that their pages keep.
        let pages: UserDefaults
        /// The files that the app keeps beside its stores.
        var folder: URL { files.root.appendingPathComponent("own", isDirectory: true) }
        let coordinator: GooseStoreCoordinator
        var samples: URL { files.root.appendingPathComponent("goose-sample", isDirectory: true) }

        init() async throws {
            let files = try GooseBackupExportTests.Scratch(), suite = "goose.tests.session.\(UUID().uuidString)"
            let defaults = try #require(UserDefaults(suiteName: suite)), pages = try #require(UserDefaults(suiteName: suite + ".pages"))
            try await GooseImportServiceTests.seed(files, id: "own")
            let ledger = GooseOffloadLedger { files.root.appendingPathComponent("revision.json") }
            defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            try GooseDosePrefs(defaults: defaults, directory: files.root).setNativeAvailable(true)
            self.files = files
            self.suite = suite
            self.defaults = defaults
            self.pages = pages
            coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: files.corePath) },
                                                openBiohack: { try files.journal() }, offloadLedger: ledger)
            // One of each: a lab report, a crash log, and what they let Goose tell their strap.
            for (path, text) in [("Bloodwork/own-panel.pdf", "%PDF-1.4 own"), ("Diagnostics/own-crash.log", "own crash")] {
                let file = folder.appendingPathComponent(path)
                try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
                try Data(text.utf8).write(to: file)
            }
            pages.set(80.0, forKey: "profile.weightKg")
            GooseBleSafetyGates(persistentStrapWritesEnabled: true).save(to: defaults)
        }

        /// `sampleRoot`: where the samples go, when it is not the usual folder. The user's own scoring runs on no store here: it
        /// writes to theirs by right, and these tests ask what the sample writes.
        func app(now: @escaping () -> Date, sampleRoot: URL? = nil) async -> GooseAppModel {
            let model = GooseAppModel(arguments: [], defaults: defaults, store: coordinator,
                                      liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()), now: now,
                                      readHealth: { .notRequested }, requestHealth: { .notRequested },
                                      analysis: GooseAnalysisRunner(store: .inert),
                                      archivePaths: .init(core: URL(fileURLWithPath: files.corePath), journal: URL(fileURLWithPath: files.journalPath)),
                                      backupStagingRoot: files.staging, ownPages: pages, ownFiles: .folder(folder), sampleRoot: sampleRoot ?? samples)
            model.refresh()
            await model.settle()
            return model
        }

        /// Every byte the user's stores are made of, and every file beside them. SQLite puts a commit in the `-wal` file first.
        func bytes() -> [String: Data] {
            var out: [String: Data] = [:]
            for path in [files.corePath, files.journalPath] {
                for file in [path, path + "-wal"] { out[(file as NSString).lastPathComponent] = FileManager.default.contents(atPath: file) }
            }
            out["revision.json"] = FileManager.default.contents(atPath: files.root.appendingPathComponent("revision.json").path)
            for file in FileManager.default.enumerator(atPath: folder.path)?.allObjects as? [String] ?? [] {
                out[file] = FileManager.default.contents(atPath: folder.appendingPathComponent(file).path)
            }
            return out
        }

        /// What the user has saved, in the app group's settings and in the pages' own. The widget's copy of the journal
        /// is among the first. Their own page writes that copy, so once it shows again `withoutWidget` leaves it out.
        func settings(withoutWidget: Bool = false) -> [String: NSDictionary] {
            let shared = (defaults.persistentDomain(forName: suite) ?? [:]).filter { !withoutWidget || $0.key != GooseDosePrefs.snapshotKey }
            // A page that names the app's settings by itself writes past both. Other tests save there too, so only what pages save.
            let past = UserDefaults.standard.dictionaryRepresentation().filter { key, _ in
                ["profile.", "goose.sleepPlanner.", "goose.safeMode."].contains { key.hasPrefix($0) }
                    || [UnitPrefs.systemKey, UnitPrefs.temperatureKey, UnitPrefs.effortScaleKey].contains(key)
            }
            return ["shared": shared as NSDictionary, "pages": (pages.persistentDomain(forName: suite + ".pages") ?? [:]) as NSDictionary,
                    "past": past as NSDictionary]
        }

        /// The widget has the user's own journal: their page has published it.
        func widgetIsBuilt() async throws {
            for _ in 0..<400 where defaults.data(forKey: GooseDosePrefs.snapshotKey) == nil { try await Task.sleep(for: .milliseconds(10)) }
            try #require(defaults.data(forKey: GooseDosePrefs.snapshotKey) != nil, "the user's page published nothing")
        }

        func left() -> [String] { (try? FileManager.default.contentsOfDirectory(atPath: samples.path)) ?? [] }

        func remove() { for name in [suite, suite + ".pages"] { defaults.removePersistentDomain(forName: name) } }
    }

    private func save(_ write: GooseWrite?, _ what: Comment) async { #expect(await write?.value == .saved, what) }

    private func vial(_ label: String, in bundle: GooseSnapshotBundle) -> Double? {
        bundle.vials.first { $0.label == label }?.remainingAmount
    }

    // MARK: The user's files

    /// The tripwire. One of everything that a page can save, then the user's files byte for byte.
    @Test func oneOfEverythingInTheSampleLeavesTheUsersFilesByteForByte() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        let background = CoreAnalysis.Background.isBackground
        defer { CoreAnalysis.Background.setPacing(background: background) }
        model.sources.sceneIsInFrontAtStart = { true }
        model.sources.seedSceneActivity()
        #expect(model.presentBundle?.storesId == user.coordinator.id)
        try await user.widgetIsBuilt()
        let (files, settings, ownSettings) = (user.bytes(), user.settings(), user.settings(withoutWidget: true))
        #expect(files["whoop.sqlite"]?.isEmpty == false && files["goose_biohack.sqlite"]?.isEmpty == false) // there is something to compare

        model.enterSample()
        await model.settle()
        let page = try #require(model.presentBundle), source = page.mode, now = page.today.nowEpochSec
        #expect(model.mode == .demo && page.storesId == model.store.id && model.store !== user.coordinator)
        #expect(page.persistedSampleVariant == .base)
        #expect(GooseRRPresentation.resolveWindowStartSec(bundle: page) == Int64(SamplePerson.at(2).timeIntervalSince1970))
        // Every header says when the sample person's strap last synced. No link does, for there is none.
        let strap = GooseStrapNow()
        strap.sample = model.inSample
        await strap.lookUp(model)
        #expect(strap.state == .sample && strap.syncedAt == Int64(SamplePerson.at(20, 40).timeIntervalSince1970))

        // Doses: log, edit, delete and its Undo, take and its Undo, skip.
        var dose = GooseDoseRecord(id: "s-dose", compoundId: PkCompoundCatalog.caffeine.id, amount: 25, unit: .mg, takenAtEpochSec: now)
        await save(model.logDose(dose, source: source), "log a dose")
        dose.amount = 50
        await save(model.updateDose(dose, note: "strong", source: source), "edit a dose")
        await save(model.deleteDose(id: dose.id, source: source), "delete a dose")
        let deleted = try #require(model.receipts.last)
        await save(model.undo(deleted, within: GooseAppModel.undoWindow), "undo the delete")
        let slot = try #require(page.today.dueCheckIns.first { $0.compoundId == "bpc_157" })
        var taken: [GooseUndoReceipt] = []
        await save(model.takeAll([slot], vials: SamplePerson.vials(for: [slot], in: page), shown: page.today.shownDoses, source: source, onReceipt: { taken.append($0) }), "take")
        await save(model.undo(try #require(taken.first), within: GooseAppModel.undoWindow), "undo the take")
        await save(model.skip(slot, source: source), "skip")

        // Food.
        var meal = GooseFoodEntry(id: "s-meal", loggedAtEpochSec: now, name: "Sample supper", kcal: 300, proteinG: 20, carbsG: 30, fatG: 9)
        await save(model.logFood(meal, caffeine: nil, source: source), "log a meal")
        meal.kcal = 350
        await save(model.updateFoodMeal(meal, source: source), "edit a meal")
        await save(model.saveFoodRecipe(from: meal, source: source), "save a recipe")
        let other = GooseFoodEntry(id: "s-meal-2", loggedAtEpochSec: now, name: "Sample snack", kcal: 90, proteinG: 1, carbsG: 20, fatG: 1)
        await save(model.logFood(other, caffeine: nil, source: source), "log another meal")
        await save(model.deleteFoodMeal(id: other.id, source: source), "delete a meal")

        // Vials, compounds, programs.
        await save(model.reconstituteVial(try ReconstituteVialInput(
            compoundId: "semaglutide_sc", label: "Vial S", amount: DoseQuantity(5, .mg), diluentMl: 1, targetDoseAmount: 0.25, targetDoseUnit: .mg,
            shelfLifeDays: 28, route: .subcutaneous, reconstitutedAtEpochSec: now)), "mix a vial")
        await save(model.write(source: source, failure: "compound") { store, _ in
            _ = try await store.addCompound(NewCompound(requestId: UUID().uuidString, name: "Sample root", unit: .mg, route: .oral))
            return nil
        }, "add a compound")
        let zone = page.inputs.today.zone.pkZone
        let schedule = try ScheduleInput.new(compoundId: "l_theanine", now: now, zone: zone)
            .record(replacing: nil, now: now, zone: zone) { "s-schedule" }
        await save(model.saveProgram(ProgramDraft(programId: "s-program", active: true, zoneId: TimeZone.current.identifier,
                                                  schedules: [try schedule.schedule()]), records: [schedule], source: source), "make a program")
        let edited = try await model.readJournal { journal in
            let revision = try await journal.journalRevision()
            return try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: now, zone: page.inputs.today.zone,
                                                         revision: revision, start: .edit(id: "s-schedule")))
        }
        #expect(edited.draft?.base.id == "s-schedule" && edited.draft?.base.compoundId == "l_theanine")
        let ended = try #require(page.inputs.today.schedules.first)
        await save(model.deleteProgram(of: ended, source: source), "delete a program")

        // The body: a workout typed, one that runs, a nap, a night's stages, the night itself, a behaviour, Rest Mode.
        let noon = Int(SamplePerson.at(12).timeIntervalSince1970)
        await save(model.logWorkout(.init(start: noon, end: noon + 1_800, sport: "Running", strain: 6, energyKcal: 200), source: source), "log a workout")
        let began = SamplePerson.at(19)
        await model.runningWorkout.start(sport: "Rowing", now: began)
        #expect(model.runningWorkout.record != nil, "a workout did not start")
        await save(model.finishWorkout(sport: "Rowing", keepShort: true, ended: began.addingTimeInterval(1_200)), "finish the running workout")
        await save(model.logNap(startTs: noon + 5_400, endTs: noon + 7_200, source: source), "log a nap")
        let night = try #require(page.spacetime?.nightRef), hours = try #require(page.today.sleepArc)
        let light = [StageSegment(start: Int(hours.startEpochSec), end: Int(hours.endEpochSec), stage: "light")]
        await save(model.editSleepStages(night: night, startTs: Int(hours.startEpochSec), stages: light, source: source), "edit the stages")
        await save(model.undoSleepEdit(night: night, startTs: Int(hours.startEpochSec), source: source), "undo the edit")
        await save(model.deleteNight(night, source: source), "delete the night")
        await save(
            model.applyJournalBehaviour(
                .bool(question: "Read before bed", answeredYes: true),
                dayIso: page.today.dayIso,
                source: source
            ),
            "answer a behaviour"
        )
        await save(model.write(source: source, failure: "rest") { store, _ in
            try await store.setRestMode(enabled: true, dayIso: page.today.dayIso)
            return nil
        }, "turn on Rest Mode")

        // A trial, as Trials makes one.
        try await model.writeBothStores { whoop, biohack in
            let rev = try await biohack.journalRevision()
            _ = try? await GooseCore.applyTrial(
                TrialCommand(
                    sessionId: "sample",
                    generation: 1,
                    dayISO: page.today.dayIso,
                    zoneID: page.timeZone.identifier,
                    operationId: "sample-trial-1",
                    expectedRevision: rev,
                    trialId: nil,
                    protocolId: "Sample root",
                    draftId: #"{"compound":"Sample root","hypothesis":"Sample","doseMg":100,"metric":"HRV_MS","direction":"INCREASE"}"#
                ),
                strap: whoop,
                journal: biohack
            )
            if try await biohack.listTrials().isEmpty {
                var created = try Nof1ProtocolEngine.createFrozenTrial(
                    trialId: "T-1",
                    hypothesisId: "H-1",
                    hypothesisStatement: "Sample",
                    competingHypothesis: "H0: Observed difference is attributable to noise or confounders",
                    compound: "Sample root",
                    doseMg: 100,
                    timingRule: "Daily self-tracked protocol",
                    primaryMetric: .hrvMs,
                    expectedDirection: .increase,
                    baselineDaysRequired: 3,
                    activeDaysRequired: 3,
                    washoutDays: 2,
                    frozenAtEpochSec: now
                )
                created = try Nof1ProtocolEngine.beginBaselineGate(created, nowSec: now)
                try await biohack.saveTrial(created)
            }
        }
        let trial = try #require(try await model.readJournal { try await $0.listTrials() }.first)

        // Files beside the stores: a lab report, the crash logs and an unsaved dose.
        let report = user.files.root.appendingPathComponent("sample-panel.pdf")
        try Data("%PDF-1.4 sample".utf8).write(to: report)
        // Whose folder it is stands once for the process. Nothing waits from here to the last of these calls, so it is the sample's for all.
        try #require(try GooseInSample.folder().path.hasPrefix(user.samples.path))
        try GooseBloodworkVault.save(report)
        #expect(SafeModeDiagnosticsStore.readRedactedLogs().isEmpty, "the user's crash log shows in the sample")
        SafeModeDiagnosticsStore.clearLogs()
        QuickLogHeldDraft.discard()

        // Settings: the ones behind More, and those that pages keep by themselves.
        model.prefs.pureOled.toggle()
        model.prefs.hideDoseNames.toggle()
        for (key, value) in [("profile.weightKg", 99.5), (UnitPrefs.systemKey, "imperial"), (UnitPrefs.temperatureKey, "fahrenheit"),
                             (SafeModeDiagnosticsStore.safeModeKey, true)] as [(String, Any)] { model.pageSettings.set(value, forKey: key) }
        GoalPreferences.standard.set("sample plan", forKey: DietPlan.storageKey)
        // Nothing of the sample goes online, to the strap or into a file.
        model.sources.askOnline = { _ in
            Issue.record("the sample asked online")
            return nil
        }
        #expect(await model.sources.lookUpOnline(barcode: "00000000") == nil)
        #expect(await model.sources.keptJournals() == nil && model.bleGates == GooseBleSafetyGates())
        model.connectStrap()
        #expect(model.sources.strap == nil && model.strap == nil)
        #expect(await model.importArchive(user.files.root, replaceLocalData: true) == .failed(.sample))
        await #expect(throws: GooseAppModel.SampleRefusal.self) { try await model.stageBackup() }
        model.completeOnboarding()
        model.acceptConsent()

        // It all happened, and on the sample's own stores.
        await model.settle()
        let after = try #require(model.presentBundle)
        #expect(after.inputs.substances.doses.contains { $0.id == dose.id && $0.amount == 50 })
        #expect(after.inputs.foodDay.entries.contains { $0.id == meal.id && $0.kcal == 350 } && !after.inputs.foodDay.entries.contains { $0.id == other.id })
        #expect(!after.today.dueCheckIns.contains { $0.slotKey == slot.slotKey } && vial("Vial C", in: after) == vial("Vial C", in: page))
        #expect(vial("Vial S", in: after) == 5 && after.today.sleepArc != page.today.sleepArc)
        #expect(GoalPreferences.standard.double(forKey: "profile.weightKg") == 99.5)

        // The scoring that a new store is owed, over the sample's stores too.
        try await SamplePerson.scored(model)
        #expect(user.bytes() == files, "the sample wrote to the user's files")
        #expect(user.settings() == settings, "the sample wrote to the user's settings or their widget")

        model.exitSample()
        await model.settle()
        #expect(model.mode == .live && model.store === user.coordinator && model.presentBundle?.storesId == user.coordinator.id)
        #expect(user.bytes() == files && user.settings(withoutWidget: true) == ownSettings, "leaving wrote to the user's files or settings")
        #expect(GooseDosePrefs(defaults: user.defaults).snapshot?.due.isEmpty == true, "the widget has a dose of the sample")
        #expect(user.left().isEmpty, "the sample's files stayed")
        #expect(!model.prefs.pureOled && model.prefs.hideDoseNames && !model.onboardingCompleted)
        #expect(model.bleGates.persistentStrapWritesEnabled && SafeModeDiagnosticsStore.readRedactedLogs().count == 1)
        // A trial that a page of the sample still holds is saved nowhere else.
        await #expect(throws: TrialVersionGate.Refusal.stale) {
            try await model.writeJournal { try await TrialVersionGate.require(trial, in: $0) }
        }
        #expect(model.receipts.isEmpty && model.visibleWriteError == nil)
        let own = try await GooseImportServiceTests.pair(user.coordinator)
        #expect(own.0 == ["own"] && own.1 == ["own"])
    }

    // MARK: A dose in the sample is a dose

    /// Log, edit, delete, undo and take change the day, the level, what is due and the vial, as they do for the user.
    @Test func aSampleDoseChangesTheDayTheLevelWhatIsDueAndTheVial() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        model.enterSample()
        await model.settle()
        let before = try #require(model.presentBundle), now = before.today.nowEpochSec
        func level(_ bundle: GooseSnapshotBundle) -> Double { bundle.today.caffeine.atBedtimeMg }

        // Three hours ago, so it has been absorbed.
        var coffee = GooseDoseRecord(id: "s-coffee", compoundId: PkCompoundCatalog.caffeine.id, amount: 100, unit: .mg, takenAtEpochSec: now - 10_800)
        await save(model.logDose(coffee, source: before.mode), "log")
        await model.settle()
        let logged = try #require(model.presentBundle)
        #expect(level(logged) > level(before) && logged.inputs.substances.doses.contains { $0.id == coffee.id })

        coffee.amount = 200
        await save(model.updateDose(coffee, source: logged.mode), "edit")
        await model.settle()
        let edited = try #require(model.presentBundle)
        #expect(level(edited) > level(logged))

        await save(model.deleteDose(id: coffee.id, source: edited.mode), "delete")
        await model.settle()
        let gone = try #require(model.presentBundle)
        #expect(abs(level(gone) - level(before)) < 0.001 && !gone.inputs.substances.doses.contains { $0.id == coffee.id })
        // The core's own list has it, by the name of what was done.
        let undoable = try await model.undoable()
        await save(model.undo(try #require(undoable.first)), "undo by the core's list")
        await model.settle()
        let back = try #require(model.presentBundle)
        #expect(abs(level(back) - level(edited)) < 0.001 && back.inputs.substances.doses.contains { $0.id == coffee.id && $0.amount == 200 })

        let slot = try #require(back.today.dueCheckIns.first { $0.compoundId == "bpc_157" })
        await save(model.takeAll([slot], vials: SamplePerson.vials(for: [slot], in: back), shown: back.today.shownDoses, source: back.mode, onReceipt: { _ in }), "take")
        await model.settle()
        let taken = try #require(model.presentBundle)
        #expect(vial("Vial C", in: back) == 1.75 && vial("Vial C", in: taken) == 1.5)
        #expect(!taken.today.dueCheckIns.contains { $0.slotKey == slot.slotKey })

        // The doses it came with are doses too: the coffee of 18:00 edited, and a BPC-157 of an earlier day deleted.
        var coffeeThere = try #require(taken.inputs.substances.doses.first {
            $0.compoundId == PkCompoundCatalog.caffeine.id && $0.takenAtEpochSec == Int64(SamplePerson.at(18).timeIntervalSince1970)
        })
        coffeeThere.amount = 60
        await save(model.updateDose(coffeeThere, source: taken.mode), "edit a seeded dose")
        await model.settle()
        let less = try #require(model.presentBundle)
        #expect(level(less) < level(taken) && less.inputs.substances.doses.contains { $0.id == coffeeThere.id && $0.amount == 60 })
        let drawn = try #require(less.inputs.substances.doses.first { $0.compoundId == "bpc_157" && $0.externalRefId != slot.slotKey && $0.lotId != nil })
        func left(_ bundle: GooseSnapshotBundle) -> Double? { bundle.vials.first { $0.id == drawn.lotId }?.remainingAmount }
        await save(model.deleteDose(id: drawn.id, source: less.mode), "delete a seeded dose")
        await model.settle()
        let without = try #require(model.presentBundle), had = try #require(left(less)), has = try #require(left(without))
        #expect(!without.inputs.substances.doses.contains { $0.id == drawn.id } && abs(has - had - 0.25) < 0.000_001, "\(had) to \(has)")
        model.exitSample()
        await model.settle()
    }

    /// The sample is on the phone's clock: a time typed for earlier today is that time, and is stored.
    @Test func aTimeTypedForEarlierTodayIsThePhonesTime() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        model.enterSample()
        await model.settle()
        let target = GooseEntryTarget.present(model.mode)
        #expect(target.zone.identifier == TimeZone.autoupdatingCurrent.identifier)
        guard case .exact(let nine) = GooseEntryTime.resolve(day: model.today, hour: 9, minute: 0, zone: target.zone) else {
            Issue.record("09:00 is not one moment"); return
        }
        #expect(nine.epochSec == Int64(SamplePerson.at(9).timeIntervalSince1970))
        let dose = GooseDoseRecord(id: "s-nine", compoundId: PkCompoundCatalog.caffeine.id, amount: 60, unit: .mg, takenAtEpochSec: nine.epochSec)
        await save(model.logDose(dose, source: target.source, past: nine, allowsToday: true), "log at 09:00")
        await model.settle()
        #expect(model.presentBundle?.inputs.substances.doses.contains { $0.id == dose.id && $0.takenAtEpochSec == nine.epochSec } == true)
        model.exitSample()
        await model.settle()
    }

    @Test func aDayWithOnlyFoodAndDosesCarriesItsReadContextAndMissingRecovery() async throws {
        let user = try await User()
        defer { user.remove() }
        let sample = GooseClock.fixed(instant: Self.evening, zone: .current, sessionRevision: 17).snapshot()
        let result = try await user.coordinator.publication(sample: sample)
        #expect(result.context.sessionRevision == 17)
        #expect(result.context.capturedAt.epochMilliseconds == sample.epochMillis)
        #expect(result.context.day.day.isoDate == sample.logicalDayKey)
        #expect(result.context.day.loadState == .missing)
        #expect(result.range.contains(sample.epochSeconds))
        #expect(result.source == .fixed && result.mode == .live)
        #expect(result.bundle.storesId == user.coordinator.id)
        #expect(result.recovery == nil)
        #expect(result.missingReason?.isEmpty == false)
    }

    @Test func newYorkSessionsKeepCivilDatesAndRollAtFourAcrossBothClockChanges() throws {
        let zone = try #require(TimeZone(identifier: "America/New_York"))
        let iso = ISO8601DateFormatter()
        let suite = "day-boundary-\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        for (utc, previous, current, hours) in [
            ("2026-03-08T08:00:00Z", "2026-03-07", "2026-03-08", 23),
            ("2026-11-01T09:00:00Z", "2026-10-31", "2026-11-01", 25)
        ] {
            let roll = try #require(iso.date(from: utc))
            let before = GooseClock.fixed(instant: roll.addingTimeInterval(-60), zone: zone, source: .sample, mode: .sample)
            let after = GooseClock.fixed(instant: roll, zone: zone)
            let earlier = GooseAppModel(arguments: [], defaults: defaults, store: .inert, clock: before, ownPages: defaults)
            let later = GooseAppModel(arguments: [], defaults: defaults, store: .inert, clock: after, ownPages: defaults)
            #expect(earlier.today.description == previous)
            #expect(later.today.description == current)
            #expect(earlier.sessionSnapshot().calendarDate.description == current)
            #expect(later.sessionNow() == roll)
            #expect(earlier.sessionNow() == roll.addingTimeInterval(-60))
            let end = GooseStoreCoordinator.lastSecond(of: earlier.today, zone)
            let prior = GooseStoreCoordinator.lastSecond(of: earlier.today.plusDays(-1), zone)
            #expect(end + 1 == Int64(roll.timeIntervalSince1970))
            #expect(end - prior == Int64(hours * 3_600))
        }
    }

    /// The page was read twenty minutes ago. What is logged "now" is logged now.
    @Test func whatIsLoggedNowIsLoggedAtTheTap() async throws {
        let user = try await User()
        defer { user.remove() }
        var clock = GooseClock.fixed(instant: SamplePerson.at(21), zone: .current)
        let model = await user.app(now: { clock.commitInstant() })
        model.enterSample()
        await model.settle()
        let read = try #require(model.presentBundle).today.nowEpochSec
        clock = .fixed(instant: SamplePerson.at(21, 20), zone: .current)
        let tap = model.sessionSnapshot()
        #expect(tap.mode == .sample && tap.source == .sample)
        #expect(tap.epochSeconds == read + 1_200)
        model.exitSample()
        await model.settle()
    }

    // MARK: Opening, the next day, and an app that was stopped

    @Test func stressChoiceRescoresTodayHistoryAndStressOnOneDate() async throws {
        let user = try await User()
        defer { user.remove() }
        // Thirty measured days around 60 bpm, then a flat 75 bpm waking day.
        // Its elevation is visible only against the personal baseline.
        try await GooseBackupExportTests.withCore(user.files.corePath) { store in
            var hr: [HRSample] = []
            for back in (0...30).reversed() {
                let morning = try #require(Calendar.current.date(byAdding: .day, value: -back, to: SamplePerson.at(8)))
                let start = Int(morning.timeIntervalSince1970)
                let bpm = back == 0 ? 75 : 59 + back % 3
                for minute in 0..<(10 * 60) {
                    hr.append(HRSample(ts: start + minute * 60, bpm: bpm))
                }
            }
            _ = try await store.insert(Streams(hr: hr), deviceId: GooseStrapLink.canonicalDeviceId, clock: .imported)
        }
        let model = await user.app(now: { Self.evening })
        let bundle = try #require(model.selectedRead.bundle)
        let metric = try #require(MetricCatalog.metric(key: "stress", source: "my-whoop"))
        let clock = model.sessionSnapshot()

        func readAll(_ id: StressReadID) async throws -> Double {
            #expect(!id.sample && id.day == SamplePerson.day)
            let detail = try await model.readStrapStore { store in
                try await id.output(reader: GooseLiveInputs.reader(store), now: clock.instant)
            }
            let mean = try #require(detail.dayMean)
            #expect(detail.usesPersonalBaseline == id.choice.personal)
            let today = await TodayReads.read(model, bundle, clock: clock, id: id)
            #expect(today.stress.value?.mean == mean)
            let history = try await MetricHistoryScreen.load(metric, model: model, source: id, days: 7, bundle: bundle)
            #expect(history.points.last?.day == id.day.description)
            #expect(history.points.last?.value == mean)
            return mean
        }

        let personal = try #require(model.stressReadID)
        #expect(personal.choice.personal)
        let elevated = try await readAll(personal)
        #expect(elevated > 1.5)
        model.toggleStressBaseline(for: personal)
        let relative = try #require(model.stressReadID)
        #expect(relative != personal && !relative.choice.personal)
        #expect(!StressBaselinePreference().choice(activeSample: false, persisted: nil, settings: user.pages).personal)
        let neutral = try await readAll(relative)
        #expect(neutral == 1.5)
        model.toggleStressBaseline(for: relative)
        let restored = try #require(model.stressReadID)
        #expect(restored != personal && restored.choice.personal)
        let reread = try await readAll(restored)
        #expect(reread == elevated)
    }

    @Test func lateStressReadsAndTapsCannotCrossChoiceOrSourceChanges() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        let original = try #require(model.stressReadID)
        var displayed = ""
        await original.perform(in: model) {
            model.toggleStressBaseline(for: original)
            if let current = model.stressReadID {
                await current.perform(in: model) { "new" } publish: { displayed = $0 }
            }
            return "late"
        } publish: { displayed = $0 }
        #expect(displayed == "new")
        let relative = try #require(model.stressReadID)
        #expect(!relative.sample && !relative.choice.personal)
        let saved = try #require(user.pages.persistentDomain(forName: user.suite + ".pages")) as NSDictionary
        await relative.perform(in: model) {
            model.enterSample()
            await model.settle()
            return "old live"
        } publish: { displayed = $0 }
        let sample = try #require(model.stressReadID)
        #expect(displayed == "new" && sample.sample && !sample.choice.personal)
        model.toggleStressBaseline(for: relative)
        model.toggleStressBaseline(for: sample)
        await sample.perform(in: model) {
            model.exitSample()
            await model.settle()
            return "old sample"
        } publish: { displayed = $0 }
        let returned = try #require(model.stressReadID)
        #expect(displayed == "new" && returned != relative && !returned.sample && !returned.choice.personal)
        model.toggleStressBaseline(for: relative)
        #expect(model.stressReadID == returned)
        let after = try #require(user.pages.persistentDomain(forName: user.suite + ".pages")) as NSDictionary
        #expect(saved == after)
    }

    @Test func activeAndPersistedSamplesSkipLiveStressSettings() throws {
        let preference = StressBaselinePreference()
        let scratch = try #require(UserDefaults(suiteName: "goose.tests.stress.\(UUID().uuidString)"))
        func forbidden() -> UserDefaults {
            Issue.record("Sample requested the live settings")
            return scratch
        }
        let sources: [(Bool, SampleVariant?)] = [(true, nil), (false, .base), (false, .area5)]
        for (active, variant) in sources {
            let choice = preference.choice(activeSample: active, persisted: variant, settings: forbidden())
            #expect(choice == .sample && !choice.personal)
        }
    }

    /// The pages read the sample's settings while it shows, and the user's again after it.
    @Test func thePagesReadTheSamplesSettingsAndThenTheUsersAgain() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        #expect(model.pageSettings === user.pages && GoalPreferences.standard === user.pages)
        model.enterSample()
        await model.settle()
        #expect(model.pageSettings !== user.pages && GoalPreferences.standard === model.pageSettings)
        let body = GooseBody.entered([model.pageSettings])
        #expect(body.weightKg != nil && body.heightCm != nil && body.sex != nil, "the sample person has no body")
        model.exitSample()
        await model.settle()
        #expect(model.pageSettings === user.pages && GoalPreferences.standard === user.pages)
    }

    /// The sample is for one day. On the next, it is filled for that day, and what was logged in it is gone.
    @Test func onTheNextDayTheSampleIsFilledAgain() async throws {
        let user = try await User()
        defer { user.remove() }
        var clock = Self.evening
        let model = await user.app(now: { clock })
        model.enterSample()
        await model.settle()
        let first = try #require(model.presentBundle)
        let dose = GooseDoseRecord(id: "s-old", compoundId: PkCompoundCatalog.caffeine.id, amount: 25, unit: .mg,
                                   takenAtEpochSec: first.today.nowEpochSec)
        await save(model.logDose(dose, source: first.mode), "log")
        await model.settle()

        clock = try #require(Calendar.current.date(byAdding: .day, value: 1, to: clock))
        model.refresh()
        await model.settle()
        let next = try #require(model.presentBundle)
        #expect(model.mode == .demo && next.today.dayIso == SamplePerson.day.plusDays(1).description)
        #expect(next.storesId != first.storesId && !next.inputs.substances.doses.contains { $0.id == dose.id })
        #expect(next.inputs.foodDay.entries.count == first.inputs.foodDay.entries.count && user.left().count == 1)
        model.exitSample()
        await model.settle()
    }

    /// The system stops the app while the sample shows. The next launch is on the user's own data, and nothing of the sample stays.
    @Test func anAppStoppedInTheSampleOpensOnTheUsersDataAndDeletesIt() async throws {
        let user = try await User()
        defer { user.remove() }
        // What an earlier process left: a folder that no sample of this one has, and the settings of the same name.
        let id = "0f3ab-left", left = user.samples.appendingPathComponent(id, isDirectory: true)
        try FileManager.default.createDirectory(at: left, withIntermediateDirectories: true)
        try Data("journal".utf8).write(to: left.appendingPathComponent(GooseStoreCoordinator.biohackFileName))
        try #require(UserDefaults(suiteName: "goose.sample.\(id)")).set(99.5, forKey: "profile.weightKg")

        let model = await user.app(now: { Self.evening })
        await model.start()
        #expect(model.mode == .live && model.store === user.coordinator)
        #expect(!FileManager.default.fileExists(atPath: left.path))
        #expect((UserDefaults.standard.persistentDomain(forName: "goose.sample.\(id)") ?? [:]).isEmpty)

        // Only what is left over goes, never the sample that shows.
        model.enterSample()
        await model.settle()
        GooseSampleSession.removeLeftOvers(in: user.samples)
        #expect(user.left().count == 1 && model.presentBundle != nil)
        model.exitSample()
        await model.settle()
        #expect(user.left().isEmpty)
    }

    /// SHELL-009: a dose that was typed in the sample and not saved is kept with the sample, and goes with it.
    @Test func anUnsavedDoseOfTheSampleNeverTakesThePlaceOfTheUsers() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        let own = try #require(QuickLogHeldDraft.fileURL), target = GooseEntryTarget.present(.live)
        try #require(own.path.hasPrefix(user.folder.path))
        func typed(_ amount: String) -> QuickLogDraft {
            var dose = GooseQuickDoseDraft()
            dose.pickCompound(PkCompoundCatalog.caffeine.id)
            dose.entry = DoseAmountEntry(text: amount, unit: .mg)
            var entry = QuickLogDraft(target: target, now: Self.evening)
            entry.dose = dose
            return entry
        }
        let first = typed("100")
        QuickLogHeldDraft.keep(first, target: target, now: Self.evening, at: own)
        let kept = try Data(contentsOf: own)

        model.enterSample()
        #expect(QuickLogHeldDraft.fileURL == nil, "on the way there is nobody to keep it for")
        await model.settle()
        let sample = try #require(QuickLogHeldDraft.fileURL)
        try #require(sample.path.hasPrefix(user.samples.path))
        QuickLogHeldDraft.keep(typed("200"), target: target, now: Self.evening)
        #expect(FileManager.default.fileExists(atPath: sample.path))
        QuickLogHeldDraft.discard()
        QuickLogHeldDraft.keep(typed("300"), target: target, now: Self.evening)
        #expect(try Data(contentsOf: own) == kept)

        model.exitSample()
        await model.settle()
        #expect(QuickLogHeldDraft.fileURL == own && !FileManager.default.fileExists(atPath: sample.path))
        #expect(QuickLogHeldDraft.takeRequest(source: .live, now: Self.evening, at: own)?.held == first)
    }

    /// A backup is of one pair of stores, and takes the lab reports that lie with them.
    @Test func aBackupTakesTheLabReportsOfItsOwnStores() async throws {
        let user = try await User()
        defer { user.remove() }
        let model = await user.app(now: { Self.evening })
        let staged = try await model.stageBackup()
        // A name stands in an archive as it is.
        #expect(try Data(contentsOf: staged.url).range(of: Data("own-panel.pdf".utf8)) != nil)
        await model.discardBackup(staged)
    }

    /// Nothing can be written where the sample goes. The user's own data shows again, and the words say why.
    @Test func aSampleThatDoesNotOpenLeavesTheUserOnTheirOwnData() async throws {
        let user = try await User()
        defer { user.remove() }
        // A file stands where the folder should be.
        let blocked = user.files.root.appendingPathComponent("blocked")
        try Data("x".utf8).write(to: blocked)
        let model = await user.app(now: { Self.evening }, sampleRoot: blocked)
        let files = user.bytes()
        model.enterSample()
        await model.settle()
        #expect(model.mode == .live && !model.prefs.demoMode && !model.isSwitchingSample)
        #expect(model.sampleProblem?.isEmpty == false && model.presentBundle?.storesId == user.coordinator.id)
        #expect(model.pageSettings === user.pages && user.bytes() == files)
        model.dismissSampleProblem()
        #expect(model.sampleProblem == nil && model.liveSourcesAllowed)
    }

    /// Area 5 sample selection (`DC-P3TVS-463`): verifies all five readbacks, a rolled clock, teardown disposal,
    /// separate golden fixture launch, and byte-identical user files and settings.
    @Test func area5SampleSelectionIsolatesFiveReadbacksRollsClockAndLeavesUserFilesUntouched() async throws {
        let user = try await User()
        defer { user.remove() }
        let liveModel = await user.app(now: { Self.evening })
        try await user.widgetIsBuilt()
        let initialBytes = user.bytes()
        let initialSettings = user.settings(withoutWidget: true)
        _ = liveModel

        // 1. GooseThreePatientBoot rejects area5 on non-SAMPLE patients and rejects unknown variants before writes.
        let rejectedDir = user.files.root.appendingPathComponent("patient-rejected", isDirectory: true)
        await #expect(throws: (any Error).self) {
            try await GooseThreePatientBoot.seed(
                patient: .empty,
                in: rejectedDir,
                variant: .area5,
                arguments: []
            )
        }
        #expect(!FileManager.default.fileExists(atPath: rejectedDir.path))
        await #expect(throws: (any Error).self) {
            try await GooseThreePatientBoot.seed(
                patient: .sample,
                in: rejectedDir,
                arguments: [GooseThreePatientBoot.sampleVariantArgument, "not-a-variant"]
            )
        }
        #expect(!FileManager.default.fileExists(atPath: rejectedDir.path))

        // 2. GooseThreePatientBoot SAMPLE with explicit area5 option (.file clock, Perth 2026-12-22 21:00).
        let bootDir = user.files.root.appendingPathComponent("patient-sample-area5", isDirectory: true)
        let bootSuite = "goose.tests.boot.area5.\(UUID().uuidString)"
        let bootSettings = try #require(UserDefaults(suiteName: bootSuite))
        defer {
            bootSettings.removePersistentDomain(forName: bootSuite)
            try? FileManager.default.removeItem(at: bootDir)
        }
        try await GooseThreePatientBoot.seed(
            patient: .sample,
            in: bootDir,
            settings: bootSettings,
            arguments: [
                GooseThreePatientBoot.launchArgument, "SAMPLE",
                GooseThreePatientBoot.sampleVariantArgument, "area5",
            ]
        )
        #expect(bootSettings.string(forKey: GooseSamplePerson.sampleVariantHostKey) == SampleVariant.area5.rawValue)

        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        let fileNowSec = GooseThreePatientBoot.Patient.sample.nowEpochSec
        HostTimeZone.configure(tzId: perth.identifier, tzOffsetSec: 28_800)
        do {
            defer { HostTimeZone.reset() }
            let bootWhoop = try await WhoopStore(
                path: bootDir.appendingPathComponent("whoop_store.sqlite").path,
                clockNowMs: { fileNowSec * 1_000 }
            )
            defer { try? bootWhoop.close() }
            let bootBiohack = try SqliteBiohackStore(
                path: bootDir.appendingPathComponent("goose_biohack.sqlite").path,
                zone: .timeZone(perth),
                clock: { fileNowSec }
            )

            let reader = try GooseLiveInputs.reader(bootWhoop)
            let stress = await CoreStress.day(
                reader: reader,
                personalBaseline: false,
                day: "2026-12-22",
                now: Date(timeIntervalSince1970: TimeInterval(fileNowSec))
            )
            #expect(stress.hoursScored == 9 && stress.dayMean == 1.5 && stress.activityMaskedHours == 1 && !stress.sustainedHigh)
            #expect(stress.minutes?.low == 0 && stress.minutes?.medium == 540 && stress.minutes?.high == 0 && stress.minutes?.total == 540)

            let rrStart = Int(fileNowSec - 13 * 3_600)
            let rrRead = await reader.rrWithProvenance(from: rrStart, to: rrStart + 3_600)
            let hrv = HRVAnalyzer.analyze(rawRR: rrRead.intervals.map { Double($0.rrMs) })
            #expect(!rrRead.truncated && rrRead.intervals.count == 3_600)
            #expect(hrv.nInput == 3_600 && hrv.nClean == 3_600 && hrv.meanNN == 1_000 && hrv.rmssd == 20 && hrv.pnn50 == 0)

            let strips = try await bootWhoop.ecgReadings()
            #expect(strips.count == 1 && strips[0].id == "sample-ecg-01")
            let flat = CoreEcg.flatten(try await bootWhoop.ecgReadingPackets(id: strips[0].id))
            let ecg = try #require(CoreEcg.analysis(flat))
            #expect(flat.count == 1_200 && ecg.beatsDetected == 12 && ecg.beatsAveraged == 11 && ecg.irregularBeats == 0)
            #expect(ecg.meanHeartRate == 60 && ecg.minHeartRate == 60 && ecg.maxHeartRate == 60)

            let panels = try await bootBiohack.listBiomarkerPanels()
            let ferritin = try #require(BiomarkerVault.computeLongitudinalDeltas(panels).first { $0.markerKey == "ferritin" })
            #expect(panels.count == 4 && ferritin.latestValue == 100 && ferritin.previousValue == 80)
            #expect(ferritin.absoluteDelta == 20 && ferritin.percentDelta == 25 && ferritin.latestBand == .optimal)

            let healthspan = try #require(GooseSamplePerson.sampleHealthspanSource(from: bootWhoop)?.evaluate())
            #expect(GooseSamplePerson.readPersistedVariant(from: bootWhoop) == .area5)
            #expect(healthspan.result.componentsUsed == 9 && healthspan.result.healthspanAge == 30 && healthspan.result.deltaYears == 0)
            #expect(healthspan.paceOfAging == 1)

            try? await bootBiohack.close()
        }

        // 3. GooseSampleSession.open(..., variant: .area5) + production GooseAppModel / GooseSnapshotStore bundle on phone clock & rolled clock.
        let session = try await GooseSampleSession.open(
            now: { Self.evening },
            display: GooseAppPrefs(),
            in: user.samples,
            variant: .area5
        )
        #expect(session.variant == .area5 && user.left().count == 1)
        let area5AppSuite = "goose.tests.app.area5.\(UUID().uuidString)"
        let area5AppDefaults = try #require(UserDefaults(suiteName: area5AppSuite))
        defer { area5AppDefaults.removePersistentDomain(forName: area5AppSuite) }
        let area5Model = GooseAppModel(
            arguments: [],
            defaults: area5AppDefaults,
            store: session.store,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            now: { Self.evening },
            readHealth: { .notRequested },
            requestHealth: { .notRequested },
            analysis: GooseAnalysisRunner(store: .inert),
            archivePaths: .init(core: URL(fileURLWithPath: user.files.corePath), journal: URL(fileURLWithPath: user.files.journalPath)),
            backupStagingRoot: user.files.staging,
            ownPages: session.settings,
            ownFiles: .folder(session.folder),
            sampleRoot: user.samples
        )
        area5Model.refresh()
        await area5Model.settle()
        let sampleBundle = try #require(area5Model.presentBundle)
        #expect(sampleBundle.storesId == session.store.id)
        #expect(sampleBundle.sampleVariant == .area5)
        let expectedEightAm = Int64(SamplePerson.at(8).timeIntervalSince1970)
        // Production 1-arg call (as RRIntervalsSheet.swift:259 invokes it) must read bundle.sampleVariant and resolve to 08:00.
        let rrWindowStart = GooseRRPresentation.resolveWindowStartSec(bundle: sampleBundle)
        #expect(rrWindowStart == expectedEightAm)
        let fallbackTraces = GooseRRPresentation.makeTraces(bundle: sampleBundle)
        #expect(fallbackTraces.primary.windowStartSec == expectedEightAm)
        #expect(fallbackTraces.primary.beats.isEmpty && fallbackTraces.compare == nil && !fallbackTraces.primary.isDemo)

        let sessionRr = try await session.store.withStrapStore { whoop, _ in
            let reader = try GooseLiveInputs.reader(whoop)
            return await reader.rrWithProvenance(from: Int(rrWindowStart), to: Int(rrWindowStart + 3_600))
        }
        #expect(!sessionRr.truncated && sessionRr.intervals.count == 3_600)
        await session.close()
        #expect(user.left().isEmpty)

        // Rolled clock: next day at 09:30 (after 08:00..09:00 R-R hour, before 10:00 ECG strip).
        let nextDayMorning = try #require(Calendar.current.date(byAdding: .day, value: 1, to: SamplePerson.at(9, 30)))
        let rolled = try await GooseSampleSession.open(
            now: { nextDayMorning },
            display: GooseAppPrefs(),
            in: user.samples,
            variant: .area5
        )
        #expect(rolled.day == SamplePerson.day.plusDays(1))
        let rolledChecks = try await rolled.store.withBothStores { whoop, biohack, _ -> (Int, Int, [String]) in
            let reader = try GooseLiveInputs.reader(whoop)
            let eightAm = Int(nextDayMorning.addingTimeInterval(-90 * 60).timeIntervalSince1970)
            let rr = await reader.rrWithProvenance(from: eightAm, to: eightAm + 3_600)
            let ecgs = try await whoop.ecgReadings()
            let dates = try await biohack.listBiomarkerPanels().map(\.date)
            return (rr.intervals.count, ecgs.count, dates)
        }
        #expect(rolledChecks.0 == 3_600)
        #expect(rolledChecks.1 == 0, "10:00 ECG strip must stay clipped out at 09:30 on the rolled clock")
        #expect(rolledChecks.2 == ["2026-09-26", "2026-10-24", "2026-11-21", "2026-12-19"])
        await rolled.close()
        #expect(user.left().isEmpty)

        // 4. Golden fixture process remains separate and store-free, and user files/settings remain byte-identical.
        let fixtureSuite = "goose.tests.golden.sep.\(UUID().uuidString)"
        let fixtureDefaults = try #require(UserDefaults(suiteName: fixtureSuite))
        defer { fixtureDefaults.removePersistentDomain(forName: fixtureSuite) }
        let fixturePath = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("spec/golden-snapshots/00_zero_compounds.json").path
        func unexpectedStore() -> GooseStoreCoordinator {
            Issue.record("A fixture launch evaluated its live store")
            return .inert
        }
        let golden = GooseAppModel(
            arguments: [GooseGoldenFixtureBoot.launchArgument, fixturePath],
            defaults: fixtureDefaults,
            store: unexpectedStore(),
            ownPages: fixtureDefaults
        )
        // A fixture is a frozen demo behind the sample privacy boundary, with no seeded session.
        #expect(golden.isFixtureLaunch && golden.mode == .demo && golden.inSample)
        #expect(!golden.liveSourcesAllowed && golden.sources.strap == nil)
        #expect(golden.patientSeed == nil && golden.sources.sample == nil && user.left().isEmpty)
        #expect(golden.snapshots.pinnedFixture && golden.presentBundle?.mode == .demo)
        #expect(user.bytes() == initialBytes, "Area 5 sample sessions modified user files")
        #expect(user.settings(withoutWidget: true) == initialSettings, "Area 5 sample sessions modified user settings")
    }
}
