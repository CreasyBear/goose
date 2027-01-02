import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandCore
import SwiftUI
import Testing
import WhoopStore
@testable import GooseiOS

/// The dose behaviours of `docs/behaviour/doses.md` that a wrong tap, a wait or a midnight used to break: what the Log
/// dose sheet stores, what Undo takes back, and what a day that is over shows. Synthetic data in scratch stores.
@Suite(.serialized)
struct DoseEntryTests {
    // MARK: Fixtures

    private static let bpc = "bpc157_sc", caffeine = "caffeine", theanine = "l_theanine"
    /// An injected compound of the catalog, for a test that asks the catalog about it. `bpc` is in none.
    private static let catalogued = "semaglutide_sc"

    private func zone(_ id: String = "Australia/Perth") throws -> TimeZone { try #require(TimeZone(identifier: id)) }

    private func at(_ iso: String, _ hour: Int, _ minute: Int = 0, _ zone: TimeZone) throws -> Date {
        let day = try #require(PkLocalDate(iso: iso))
        return Date(timeIntervalSince1970: TimeInterval(
            PkZone.timeZone(zone).epochSec(ofLocalSeconds: day.epochDay * 86_400 + Int64(hour * 3_600 + minute * 60))))
    }

    private func live(_ zone: TimeZone, past: String? = nil) -> GooseEntryTarget {
        GooseEntryTarget(source: .live, pastDay: past.flatMap(PkLocalDate.init(iso:)), zone: zone)
    }

    private func dose(_ compound: String, _ amount: String, _ unit: DoseUnit) -> GooseQuickDoseDraft {
        var dose = GooseQuickDoseDraft()
        dose.pickCompound(compound)
        dose.entry = DoseAmountEntry(text: amount, unit: unit)
        return dose
    }

    private func entry(_ dose: GooseQuickDoseDraft, target: GooseEntryTarget, now: Date) -> QuickLogDraft {
        var entry = QuickLogDraft(target: target, now: now)
        entry.dose = dose
        return entry
    }

    private func vial(_ id: String, compound: String = bpc, left: Double, at now: Date) throws -> InventoryLot {
        let sec = Int64(now.timeIntervalSince1970)
        return try InventoryLot(id: id, compoundId: compound, label: "Vial \(id)", mode: .vialReconstitution,
                                initialAmount: 10, remainingAmount: left, unitLabel: "mg", vialMg: 10, diluentMl: 2,
                                reconstitutedAtEpochSec: sec - 86_400, expiresAtEpochSec: sec + 30 * 86_400, isActiveDraw: true)
    }

    struct Stores {
        let directory: URL
        let journal: SqliteBiohackStore
        let strap: WhoopStore
        let coordinator: GooseStoreCoordinator

        init(now: Date, zone: TimeZone = .gmt) async throws {
            directory = FileManager.default.temporaryDirectory.appendingPathComponent("goose-dose-entry-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let sec = Int64(now.timeIntervalSince1970)
            let journal = try SqliteBiohackStore(path: directory.appendingPathComponent("biohack.sqlite").path,
                                                 zone: .timeZone(zone), clock: { sec })
            let strap = try await WhoopStore(path: directory.appendingPathComponent("whoop.sqlite").path)
            self.journal = journal
            self.strap = strap
            coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { strap }, openBiohack: { journal }, clock: { now })
        }

        func remove() { try? FileManager.default.removeItem(at: directory) }
    }

    @MainActor
    private func controller(_ stores: Stores, now: Date, mode: GooseDataMode = .live,
                            bundle: GooseSnapshotBundle? = nil) -> GooseJournalController {
        let coordinator = stores.coordinator
        return GooseJournalController(readContext: {
            .init(mode: mode, modeGeneration: 0, isSwitchingSample: false, bundleMode: mode, store: coordinator,
                  presentBundle: bundle, prefs: GooseAppPrefs(), now: now)
        }, onRefresh: {})
    }

    // MARK: The doses that meals give

    /// A meal's doses are made with it, go with it, and come back with it (`MealDoses`, on the iPhone's own writes).
    @Test func aRemovedMealTakesItsDosesAndUndoBringsThemBack() async throws {
        let now = Date(), stores = try await Stores(now: now)
        defer { stores.remove() }
        let id = try await stores.coordinator.logFood(
            GooseFoodEntry(id: "", loggedAtEpochSec: Int64(now.timeIntervalSince1970), name: "Filter coffee", kcal: 5,
                           proteinG: 0, carbsG: 0, fatG: 0))
        func caffeine() async throws -> Int { try await stores.journal.listAllDoses().filter { $0.compoundId == "caffeine" }.count }
        #expect(try await caffeine() == 1)
        // With an Undo the page asks nothing.
        #expect(await stores.coordinator.mealDeleteHasUndo())

        let gone = try await stores.coordinator.deleteFoodMeal(id: id)
        let removal = try #require(gone.removal)
        #expect(gone.found && gone.noUndo == nil && removal.sentence.hasPrefix("Deleted Filter coffee"))
        #expect(try await caffeine() == 0)
        #expect(await stores.coordinator.openMealRemovals().map(\.id) == [removal.id])

        try await stores.coordinator.putBackMeal(removal.id)
        #expect(try await caffeine() == 1)
        #expect(try await stores.strap.foodLogEntries(ids: [id]).count == 1)
    }

    /// doses-131: an edited meal keeps the time it was logged at, and its change is later than that, so it can be told apart.
    @Test func anEditedMealKeepsWhenItWasLogged() async throws {
        let now = Date(), stores = try await Stores(now: now)
        defer { stores.remove() }
        var meal = GooseFoodEntry(id: "meal", loggedAtEpochSec: Int64(now.timeIntervalSince1970), name: "Oats", kcal: 300,
                                  proteinG: 10, carbsG: 50, fatG: 5)
        try await stores.coordinator.logFood(meal)
        let logged = try #require(try await stores.strap.foodLogEntry(id: "meal"))
        meal.kcal = 350
        try await stores.coordinator.updateFoodMeal(meal)
        let edited = try #require(try await stores.strap.foodLogEntry(id: "meal"))
        #expect(edited.createdAt == logged.createdAt && edited.updatedAt > edited.createdAt && edited.totals["energy_kcal"] == 350)
    }

    /// The Undo of a logged meal is not a removal: nothing keeps the meal to offer it again. A dose of it, the typed one too,
    /// that the user changed since stands in the way, and then nothing is taken back.
    @MainActor
    @Test func theUndoOfALoggedMealIsNotARemoval() async throws {
        let now = Date(), stores = try await Stores(now: now)
        defer { stores.remove() }
        let journal = controller(stores, now: now), nowMs = Int64(now.timeIntervalSince1970) * 1_000
        let meal = GooseFoodEntry(id: "meal", loggedAtEpochSec: Int64(now.timeIntervalSince1970), name: "Filter coffee", kcal: 5,
                                  proteinG: 0, carbsG: 0, fatG: 0)
        var typed = try #require(GooseAppModel.caffeineDose(for: meal, mg: 120))
        typed.id = "typed"
        #expect(await journal.logFood(meal, caffeine: typed, source: .live)?.value == .saved)
        let receipt = try #require(journal.receipts.last)
        let saved = try await stores.journal.listAllDoses().count

        var changed = try #require(try await stores.journal.getDoseById("typed"))
        (changed.doseAmount, changed.doseMg) = (150, 150)
        try await stores.journal.updateDose(changed)
        guard case .failed(let words)? = await journal.undo(receipt)?.value else { Issue.record("taken back"); return }
        #expect(words.contains("Caffeine"), "\(words)")
        #expect(try await stores.strap.foodLogEntries(ids: ["meal"]).count == 1)
        #expect(try await stores.journal.listAllDoses().count == saved)

        let change = try #require(try await stores.journal.undoable(nowMs: nowMs).first)
        #expect(try await stores.journal.undo(operationId: change.id, nowMs: nowMs) == .done)
        #expect(await journal.undo(receipt)?.value == .saved)
        #expect(try await stores.strap.foodLogEntries(ids: ["meal"]).isEmpty)
        #expect(try await stores.journal.listAllDoses().isEmpty)
        #expect(try await stores.journal.mealRows().isEmpty)
        #expect(journal.receipts.isEmpty)
    }

    // MARK: A compound of the owner's own

    @Test func aNewCompoundKeepsNothingOfTheOneBeforeIt() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        var program = ProgramEditorDraft(kind: .steppedTitration, base: .new(compoundId: Self.caffeine, now: Int64(now.timeIntervalSince1970), zone: .utc))
        program.base.dose = DoseAmountEntry(text: "100", unit: .mg)
        program.steps = [.init(dose: DoseAmountEntry(text: "200", unit: .mg), weeks: 4)]

        var own = GooseOwnCompoundDraft(name: " TB mix ")
        #expect(own.compound == nil && own.problem != nil, "a unit or a route was made up")
        (own.halfLife, own.unit, own.route) = ("4,5", .iu, .subcutaneous)
        let new = try #require(own.compound)
        let spec = try await stores.coordinator.addCompound(new).compound
        program.pickCompound(spec.id, dose: DoseAmountEntry(unit: spec.defaultDose.unit))

        let stored = try #require(try await stores.journal.listCustomCompounds().first)
        #expect(stored.name == "TB mix" && stored.defaultDose == DoseQuantity(0, .iu) && stored.halfLifeHours == 4.5)
        #expect(stored.defaultRoute == .subcutaneous)
        #expect(PendingDoseLargeAmount(DoseQuantity(100_000, .iu), usualOf: stored) == nil, "0 was read as a usual dose")
        #expect(program.base.compoundId == spec.id && program.base.amount == nil && program.base.unit == .iu)
        #expect(program.steps.map(\.amount) == [nil] && program.problem != nil)

        // The same form again writes nothing. Another form with the name is told it exists, and writes nothing over it.
        #expect(try await stores.coordinator.addCompound(new).compound.id == spec.id)
        var other = GooseOwnCompoundDraft(name: "tb mix")
        (other.unit, other.route) = (.mg, .oral)
        guard case .exists(let known) = try await stores.coordinator.addCompound(try #require(other.compound)) else {
            Issue.record("a second compound took the name"); return
        }
        #expect(known.id == spec.id)
        #expect(try await stores.journal.listCustomCompounds() == [stored])
        let library = GooseCompoundResolver(customCompounds: [stored])

        // Logged later, it opens in its own unit and not the last compound's.
        var sheet = QuickLogDraft(target: .present(.live), now: now)
        sheet.dose.pickCompound(stored.id)
        sheet.nameOwnCompounds(library)
        #expect(sheet.dose.unit == .iu && sheet.dose.amount == nil)
    }

    /// The program form saves a stack whole: the same form saved twice is still two doses, and its switch pauses both.
    @Test func aStackSavedTwiceIsOneProgramAndItsSwitchPausesEveryDose() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), sec = Int64(now.timeIntervalSince1970)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        var form = ProgramEditorDraft(kind: .dailyStack, base: .new(compoundId: Self.caffeine, now: sec, zone: .utc))
        form.extras = [.init(id: "x", compoundId: "l_theanine", dose: DoseAmountEntry(text: "200", unit: .mg))]
        let records = try form.records(replacing: nil, now: sec, zone: .utc)
        let draft = try form.programDraft(of: records, replacing: nil, zoneId: "UTC")
        try await stores.coordinator.saveProgram(draft, records: records)
        try await stores.coordinator.saveProgram(draft, records: records)
        #expect(try await stores.journal.listSchedules().count == 2)
        #expect(try await stores.journal.listPrograms(activeOnly: false).map(\.id) == [form.newProgramId])

        // Opened again on one dose and switched off, the whole program is paused.
        let stored = try #require(try await stores.journal.listSchedules().first { $0.compoundId == Self.caffeine })
        let shown = GooseScheduleRecord(stored)
        var edit = try #require(ProgramEditorDraft(shown, zone: .utc))
        edit.base.active = false
        let changed = try edit.records(replacing: shown, now: sec, zone: .utc)
        try await stores.coordinator.saveProgram(try edit.programDraft(of: changed, replacing: shown, zoneId: "UTC"),
                                                 records: changed)
        #expect(try await stores.journal.listSchedules().map(\.active) == [false, false])
    }

    @Test func programEditorRetainsPausedIdentityAndRejectsStaleAndMissingEdits() async throws {
        let sec: Int64 = 1_766_200_000
        let stores = try await Stores(now: Date(timeIntervalSince1970: Double(sec)))
        defer { stores.remove() }
        let journal = stores.journal
        let before = try await journal.journalRevision()
        var form = ProgramEditorDraft(kind: .steppedTitration, base: .new(compoundId: Self.caffeine, now: sec, zone: .utc))
        form.base.active = false
        form.steps = [.init(dose: .init(text: "0.15", unit: .g), weeks: 2)]
        form.firstLength.count = 0
        #expect(form.problem == .stepLength(-1))
        form.firstLength.count = 2
        let records = try form.records(replacing: nil, now: sec, zone: .utc)
        let command = try form.programDraft(of: records, replacing: nil, zoneId: "UTC")
        try await stores.coordinator.saveProgram(command, records: records, expectedRevision: before)
        let revision = try await journal.journalRevision()
        #expect(revision > before)
        let start = ProgramEditorStart.edit(id: form.newId)
        #expect(start.modalId == "edit|\(form.newId)")
        let read = try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: sec, zone: .utc,
                                                         revision: revision, start: start))
        #expect(read.scheduleId == form.newId && read.editableReason == nil)
        #expect(read.schedules.map(\.id) == [form.newId])
        let paused = try #require(read.programs.first)
        #expect(paused.stands == .paused && paused.nextStepDayIso == nil)
        let reopened = try #require(read.draft)
        #expect(!reopened.base.active && reopened.base.compoundId == Self.caffeine)
        #expect(reopened.steps.first?.dose == DoseAmountEntry(text: "0.15", unit: .g))
        #expect(try JSONDecoder().decode(ProgramEditorRead.self, from: JSONEncoder().encode(read)) == read)
        await #expect(throws: ScheduleEditorError.staleRevision(expected: before, actual: revision)) {
            try await stores.coordinator.saveProgram(command, records: records, expectedRevision: before)
        }
        await #expect(throws: ScheduleEditorError.notFound) {
            try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: sec, zone: .utc,
                                                    revision: revision, start: .edit(id: "missing")))
        }
        let undo = try await journal.undoable(nowMs: sec * 1_000)
        #expect(undo.count == 1)
        let receipt = try #require(undo.first)
        #expect(try await journal.undo(operationId: receipt.id, nowMs: sec * 1_000) == .done)
        #expect(try await journal.listSchedules().isEmpty)
    }

    @Test func twoDailyDosesSpanTheShortNewYorkDayBeforeTheNextStep() async throws {
        let ny = try zone("America/New_York")
        let now = try at("2026-03-07", 8, 0, ny)
        let sec = Int64(now.timeIntervalSince1970)
        let transition = try at("2026-03-08", 3, 0, ny)
        let zone = GooseZoneRecord(offsetSec: -18_000, transitions: [
            .init(epochSec: Int64(transition.timeIntervalSince1970), offsetSec: -14_400)
        ])
        let stores = try await Stores(now: now, zone: ny)
        defer { stores.remove() }
        let journal = stores.journal
        let revision = try await journal.journalRevision()
        let blank = try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: sec, zone: zone,
                                                          revision: revision, start: .new))
        var form = try #require(blank.draft)
        form.kind = .steppedTitration
        form.base.hour = 9
        form.firstLength = .init(days: 2)
        #expect(form.problem == .stepAmount(0))
        form.steps = [.init(dose: .init(text: "150", unit: .mg), weeks: 1)]
        let records = try form.records(replacing: nil, now: sec, zone: zone.pkZone)
        let command = try form.programDraft(of: records, replacing: nil, zoneId: ny.identifier)
        try await stores.coordinator.saveProgram(command, records: records, expectedRevision: revision)
        let saved = try await journal.journalRevision()
        let list = try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: sec, zone: zone,
                                                         revision: saved, start: .list))
        let overview = try #require(list.programs.first)
        #expect(overview.stepState == .onTime && overview.nextStepDayIso == "2026-03-09")
        let first = try #require(overview.nextAtEpochSec)
        let second = try #require(overview.thenAtEpochSec)
        #expect(second - first == 23 * 3_600)
        await #expect(throws: ScheduleEditorError.staleRevision(expected: revision, actual: saved)) {
            try await GooseCore.programEditor(.init(journal: journal, nowEpochSec: sec, zone: zone,
                                                    revision: revision, start: .list))
        }
        let receipt = try #require(try await journal.undoable(nowMs: sec * 1_000).first)
        #expect(try await journal.undo(operationId: receipt.id, nowMs: sec * 1_000) == .done)
        #expect(try await journal.listSchedules().isEmpty)
    }

    // MARK: Amount, unit and route

    @Test func changingTheUnitKeepsTheDoseOrClearsTheAmount() throws {
        var draft = dose(Self.bpc, "250", .mcg)
        draft.entry.pickedUnit = .mg
        #expect(draft.unit == .mg && draft.amount == 0.25)
        let now = Date(timeIntervalSince1970: 1_766_200_000)
        let saved = try entry(draft, target: live(.gmt), now: now).save(target: live(.gmt), lots: [], history: [], now: now).get()
        let storedMg = try #require(saved.commits.first).event(tapMs: 0).doseMg
        #expect(abs(storedMg - 0.25) < 1e-12, "250 mcg saved as something else")
        draft.entry.pickedUnit = .mcg
        #expect(draft.amount == 250)
        draft.amountText = "0,5"
        draft.entry.pickedUnit = .g
        #expect(draft.amount == 0.000_000_5, "a small dose was rounded away")

        // Nothing converts mass to a volume or an activity: the number goes, it is never relabelled.
        for other in [DoseUnit.ml, .iu] {
            var cleared = dose(Self.bpc, "250", .mcg)
            cleared.entry.pickedUnit = other
            #expect(cleared.unit == other && cleared.amountText.isEmpty && cleared.amount == nil)
        }
        var invalid = dose(Self.bpc, "abc", .mcg)
        invalid.entry.pickedUnit = .mg
        #expect(invalid.amountText.isEmpty)
    }

    /// DOSES-006: a large amount is asked about with the usual one beside it, and never refused. The core sets the limit.
    @Test func aLargeAmountIsAskedAboutAndNeverRefused() throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        func large(_ dose: GooseQuickDoseDraft, history: [GooseDoseRecord] = []) throws -> [GooseLargeAmount] {
            let sheet = entry(dose, target: target, now: now)
            guard case .dose = sheet.offer(target: target, lots: [], now: now) else { Issue.record("the amount was refused"); return [] }
            return try sheet.save(target: target, lots: [], history: history, now: now).get().large
        }
        // Caffeine's catalog dose is 100 mg. In grams it is the same dose.
        let asked = try #require(GooseLargeAmountQuestion(try large(dose(Self.caffeine, "10000", .mg)), verb: "Log"))
        #expect(asked.title.contains("100 times your usual dose") && asked.message.contains("Usual 100 mg") && asked.message.contains("Typed"))
        #expect(try large(dose(Self.caffeine, "10", .g)).count == 1)
        #expect(GooseLargeAmountQuestion(try large(dose(Self.caffeine, "200", .mg)), verb: "Log") == nil)
        // Someone who takes more has a higher usual dose, and a compound with none has nothing to compare.
        let high = (0..<5).map { GooseDoseRecord(id: "h\($0)", compoundId: Self.caffeine, amount: 4_000, unit: .mg, takenAtEpochSec: 1_766_000_000 + Int64($0)) }
        #expect(try large(dose(Self.caffeine, "10000", .mg), history: high).isEmpty)
        #expect(try large(dose("custom_mine", "10000", .mg)).isEmpty)
        // An edit is not measured by the dose it corrects.
        #expect(GooseLargeAmount.recent(Self.caffeine, in: high, except: "h4").count == 4)
    }

    /// A program repeats its amount with every dose, so it is asked about once, when it is saved.
    @Test func aProgramAsksAboutTheAmountsItChanges() throws {
        func program(_ amounts: [Double]) -> GooseScheduleRecord {
            GooseScheduleRecord(id: "p", compoundId: "semaglutide_sc", startEpochSec: 0, active: true, steps: amounts.enumerated().map {
                .init(stepIndex: $0.offset, amount: $0.element, unit: .mg, intervalHours: 168, durationDays: 28)
            }, route: .subcutaneous)
        }
        let compounds = GooseCompoundResolver()
        func asked(_ next: [Double], from stored: [Double]?) -> [String] {
            GooseLargeAmount.inProgram([program(next)], replacing: stored.map(program), history: [], compounds: compounds).map(\.name)
        }
        let name = try #require(PkCompoundCatalog.findByIdOrAlias("semaglutide_sc")).name
        #expect(asked([0.25, 250], from: nil) == ["\(name), step 2"])
        #expect(asked([0.25, 250], from: [0.25, 250]).isEmpty, "an amount already agreed to was asked about again")
        #expect(asked([250, 250], from: [0.25]).count == 1)
    }

    @Test func changingTheRouteDropsASiteAndVialThatNoLongerFit() throws {
        var draft = dose(Self.bpc, "250", .mcg)
        draft.pickedRoute = .subcutaneous
        draft.siteDecision = .confirmed(.abdomenUR, source: .userPicked)
        draft.pickVial("v")
        var muscle = draft
        muscle.pickedRoute = .intramuscular
        #expect(muscle.siteDecision == .notRecorded, "an abdomen site was kept on an IM dose")
        #expect(muscle.selectedLotId == "v")
        var quad = draft
        quad.siteDecision = .confirmed(.leftQuad, source: .userPicked)
        quad.pickedRoute = .intramuscular
        #expect(quad.selectedSite == .leftQuad)
        draft.pickedRoute = .oral
        #expect(draft.siteDecision == .notRecorded && draft.lotDecision == .notRecorded && draft.selectedLotId == nil)
    }

    @Test func aSiteUsedForAnotherCompoundIsNotRested() {
        let now: Int64 = 1_766_200_000
        let yesterday = GooseDoseRecord(id: "a", compoundId: "semaglutide_sc", amount: 0.5, unit: .mg, takenAtEpochSec: now - 86_400,
                                        route: .subcutaneous, injectionSite: .abdomenUR)
        let status = SiteRotationSheet.rotation(route: .subcutaneous, doses: [yesterday], nowEpochSec: now)
        #expect(status.lastUsedSite == .abdomenUR && status.recommendedSite != .abdomenUR)
        #expect(status.daysSinceBySite[InjectionSite.abdomenUR.rawValue] == .some(.some(1)))
    }

    @Test func theOnlyUsableVialIsOfferedAndTheOwnersChoiceStays() throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), sec = Int64(now.timeIntervalSince1970)
        let one = try vial("v1", left: 10, at: now), other = try vial("v2", left: 10, at: now), low = try vial("v3", left: 0.1, at: now)
        var draft = dose(Self.bpc, "250", .mcg)
        draft.pickedRoute = .subcutaneous
        draft.offerVial(lots: [one, low], presets: [], atSec: sec)
        #expect(draft.selectedLotId == "v1", "the one vial that can give the dose was not offered")
        draft.offerVial(lots: [one, other], presets: [], atSec: sec)
        #expect(draft.selectedLotId == nil, "one of two vials was picked for the owner")
        #expect(GooseQuickDoseDraft.vialWords(draft, vials: [one, other], listed: [], usable: 2) == "Choose a vial")
        guard case .blocked("Choose a vial") = entry(draft, target: live(.gmt), now: now).offer(target: live(.gmt), lots: [one, other], presets: [], now: now)
        else { Issue.record("a dose with two vials to choose from was saved with neither"); return }
        // "No vial" stays, and so does a vial they picked.
        draft.pickVial(nil)
        draft.offerVial(lots: [one], presets: [], atSec: sec)
        #expect(draft.selectedLotId == nil)
        #expect(GooseQuickDoseDraft.vialWords(draft, vials: [one, other], listed: [], usable: 2) == "No vial")
        draft.pickVial("v2")
        draft.offerVial(lots: [one], presets: [], atSec: sec)
        #expect(draft.selectedLotId == "v2")
        // Another compound starts again; a swallowed dose comes from no vial.
        draft.pickCompound(Self.caffeine)
        draft.entry = DoseAmountEntry(text: "100", unit: .mg)
        draft.offerVial(lots: [one], presets: [], atSec: sec)
        #expect(draft.selectedLotId == nil && !draft.vialChosen)
    }

    // MARK: Time

    @MainActor
    @Test func bothDenverDoseTimesSurvivePreviewAndReceipt() throws {
        let denver = try zone("America/Denver"), target = live(denver)
        let day = try #require(PkLocalDate(iso: "2026-11-01")), previous = day.plusDays(-1)
        let now = try at(day.description, 12, 0, denver)
        let clock = PkZone.timeZone(denver)
        // Independently specified UTC instants, so a resolver picking the same side twice cannot pass.
        for (hour, offset, which) in [(7, -21_600, "first"), (8, -25_200, "second")] {
            let moment = Int64(try at(day.description, hour, 30, .gmt).timeIntervalSince1970)
            let time = "01:30 (the \(which) time)"
            var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
            sheet.time = .at(moment)
            let save = try sheet.save(target: target, lots: [], history: [], now: now).get()
            let commit = try #require(save.commits.first)
            let event = try commit.event(tapMs: commit.nowMs)
            #expect(event.takenAtEpochSec == moment && event.utcOffsetSeconds == offset)
            #expect(GooseLiveInputs.dose(event).logicalDay(or: clock) == previous)
            let lines = QuickLogCommitBar.lines(save.commits, notes: [], listedUnder: previous, today: day)
            #expect(lines.first?.hasSuffix("Sun 1 Nov, \(time), listed under Sat 31 Oct") == true)
            #expect(commit.spoken().hasSuffix("Sun 1 Nov, \(time)"))
            let undo = GooseJournalController.undoLabel(save.commits, past: save.past)
            #expect(undo.contains(" at \(time) on Sun 1 Nov"))
            let amount = GooseFormatter.amount(100, unit: .mg)
            #expect(GooseFormatter.doseDateTime(moment, zone: clock, today: day, loggedOffsetSec: offset) == "Sun 1 Nov, \(time)")
            #expect(GooseFormatter.useDoseTimeButton(moment, zone: clock, today: day) == "Use Sun 1 Nov, \(time)")
            #expect(GooseFormatter.takenSlot(moment, amount: amount, site: nil, zone: clock, loggedOffsetSec: offset) == "\(time), 100 mg")
            let late = GooseFormatter.lateDose(taken: moment, due: moment - 900, amount: amount, zone: clock, loggedOffsetSec: offset)
            #expect(late == "\(time), due 01:15, 100 mg")
            #expect(GooseFormatter.takenDetail(moment, route: .oral, hasVial: false, hasCurve: true, zone: clock,
                                               loggedOffsetSec: offset) == "\(time), oral")
            #expect(GooseFormatter.deleteDoseButton(amount, moment: moment, zone: clock, today: day,
                                                    loggedOffsetSec: offset) == "Delete 100 mg, Sun 1 Nov, \(time)")
            #expect(GooseFormatter.deletedDose(amount, compound: "Caffeine", moment: moment, zone: clock, today: day,
                                               loggedOffsetSec: offset) == "Deleted 100 mg Caffeine, Sun 1 Nov, \(time)")
        }
    }

    @Test func doseTimesRequireARealOverlapOnTheRecordedClock() throws {
        let day = try #require(PkLocalDate(iso: "2026-11-01"))
        let transition = day.epochDay * 86_400 + 2 * 3_600
        let zone = PkZone.transitions(initialOffsetSec: 0, [.init(epochSec: transition, offsetSec: -1_800)])
        func taken(_ at: Int64, offset: Int? = nil, place: String? = nil) -> String {
            GooseFormatter.takenDetail(at, route: nil, hasVial: false, hasCurve: true, zone: zone, loggedOffsetSec: offset, place: place)
        }
        #expect(taken(transition - 1_801) == "01:29, route not recorded")
        #expect(taken(transition - 900) == "01:45 (the first time), route not recorded")
        #expect(taken(transition + 901, offset: -1_800) == "01:45 (the second time), route not recorded")
        #expect(taken(transition + 1_800) == "02:00, route not recorded")
        #expect(taken(transition + 900, offset: 0) == "02:15 local time, route not recorded")
        #expect(taken(transition + 900, offset: 28_800, place: "Perth") == "10:15 Perth time, route not recorded")
        #expect(GooseFormatter.doseDateTime(transition + 900, zone: zone, today: day, loggedOffsetSec: 28_800,
                                           place: "Perth") == "Sun 1 Nov, 10:15 Perth time")
        #expect(GooseFormatter.repeatedDoseTime(transition + 900, zone: zone, loggedOffsetSec: 0) == nil)
        #expect(GooseFormatter.useTimeButton(transition + 900, zone: zone, today: day) == "Use Sun 1 Nov, 01:45")
        let fixed = PkZone.fixed(offsetSec: -1_800)
        #expect(GooseFormatter.takenDetail(transition + 900, route: nil, hasVial: false, hasCurve: true, zone: fixed) == "01:45, route not recorded")
        #expect(GooseFormatter.dateTime(transition + 900, zone: zone, today: day) == "Sun 1 Nov, 01:45")
    }

    @Test func nowIsTheTimeOfTheTapNotOfTheLastRedraw() throws {
        let perth = try zone(), opened = try at("2026-12-14", 13, 0, perth), tapped = opened.addingTimeInterval(600)
        let sheet = entry(dose(Self.caffeine, "100", .mg), target: live(perth), now: opened)
        let save = try sheet.save(target: live(perth), lots: [], history: [], now: tapped).get()
        #expect(try save.commits[0].event(tapMs: 0).takenAtEpochSec == Int64(tapped.timeIntervalSince1970))
        #expect(save.past == nil && save.commits[0].sentence().hasSuffix("now"))
    }

    @Test func aSheetOpenAcrossFourStaysOnNowAndSavesOnTheNewDay() throws {
        let perth = try zone(), opened = try at("2026-12-14", 3, 58, perth), tapped = try at("2026-12-14", 4, 2, perth)
        let sheet = entry(dose(Self.caffeine, "100", .mg), target: live(perth), now: opened)
        #expect(sheet.time == .now)
        let taken = try sheet.save(target: live(perth), lots: [], history: [], now: tapped).get().commits[0].event(tapMs: 0).takenAtEpochSec
        #expect(taken == Int64(tapped.timeIntervalSince1970))
        #expect(DoseDueSlots.logicalDay(nowSec: taken, zone: .timeZone(perth)).description == "2026-12-14")

        // A time typed before the roll is that time after it, and never turns into Now.
        var typed = sheet
        typed.time = .at(Int64(try at("2026-12-13", 23, 30, perth).timeIntervalSince1970))
        let kept = try typed.save(target: live(perth), lots: [], history: [], now: tapped).get()
        #expect(kept.past?.epochSec == Int64(try at("2026-12-13", 23, 30, perth).timeIntervalSince1970))
    }

    @Test func aTimeTypedAfterMidnightIsThisCalendarMorning() throws {
        let perth = try zone(), target = live(perth), now = try at("2026-12-14", 2, 0, perth)
        /// As the pane "Taken" sets it: the date is the last time the clock showed that hour, until the user picks one.
        func save(_ hour: Int, at clock: Date, date: String? = nil) throws -> Result<QuickLogSave, QuickLogRefusal> {
            var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: clock)
            let zone = PkZone.timeZone(perth), nowSec = Int64(clock.timeIntervalSince1970), minute = hour * 60
            let day = try date.map { try #require(PkLocalDate(iso: $0)) } ?? GooseWallTime.lastDate(minute: minute, zone: zone, now: nowSec)
            sheet.time = .at(try #require(GooseWallTime.moments(day: day, minute: minute, zone: zone).first))
            return sheet.save(target: target, lots: [], history: [], now: clock)
        }
        // 02:00, and the app still calls it the 13th. 01:00 is an hour ago and shows under the 13th.
        let hourAgo = try #require(try save(1, at: now).get().past)
        #expect(hourAgo.epochSec == Int64(now.timeIntervalSince1970) - 3_600)
        #expect(DoseDueSlots.logicalDay(nowSec: hourAgo.epochSec, zone: .timeZone(perth)).description == "2026-12-13")
        #expect(GooseEntryTime.refusal(hourAgo, mode: .live, now: now, zone: perth, allowsToday: true) == nil)
        // The evening before is still the evening before, and a time still to come is refused.
        #expect(try save(23, at: now).get().past?.epochSec == Int64(try at("2026-12-13", 23, 0, perth).timeIntervalSince1970))
        #expect(try save(3, at: now).get().past?.epochSec == Int64(try at("2026-12-13", 3, 0, perth).timeIntervalSince1970))
        #expect(throws: QuickLogRefusal.self) { try save(3, at: now, date: "2026-12-14").get() }
        // Picking the real calendar date is the same time, not "has not happened yet".
        #expect(try save(1, at: now, date: "2026-12-14").get().past?.epochSec == hourAgo.epochSec)
        // In the afternoon 01:00 is this morning's.
        let afternoon = try at("2026-12-14", 14, 0, perth)
        #expect(try save(1, at: afternoon).get().past?.epochSec == Int64(try at("2026-12-14", 1, 0, perth).timeIntervalSince1970))

        var choice = GooseTakenChoice(day: try #require(PkLocalDate(iso: "2026-12-13")))
        choice.setsTime = true
        choice.draft = GoosePastTimeDraft(hour: 1, minute: 0)
        let line = choice.line(mode: .live, zone: perth, now: now, frozen: true, today: choice.day)
        let chosenDay = try #require(PkLocalDate(iso: "2026-12-14"))
        #expect(line.contains("01:00") && line.contains(GooseFormat.fullDay(chosenDay)))
    }

    // MARK: The stack

    @Test func aStagedStackAndAFilledDoseAreOneSave() throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
        sheet.stageDose()
        #expect(sheet.staged.count == 1 && sheet.dose.isBlank)
        guard case .stack(let alone) = sheet.offer(target: target, lots: [], now: now) else { Issue.record("the stack is not offered"); return }
        #expect(alone.count == 1)

        sheet.dose = dose(Self.theanine, "200", .mg)
        guard case .stack(let offered) = sheet.offer(target: target, lots: [], now: now) else {
            Issue.record("the filled dose is not part of the save"); return
        }
        let today = try #require(PkLocalDate(iso: "2025-12-20"))
        #expect(QuickLogCommitBar.lines(offered, notes: [], listedUnder: nil, today: today) == ["100 mg Caffeine and 200 mg L-Theanine, both oral, now"])
        let both = try sheet.save(target: target, lots: [], history: [], now: now).get()
        #expect(both.isStack && both.commits.map(\.draft.compoundId) == [Self.caffeine, Self.theanine])

        // A dose that was begun is in the list of what will be saved, so nothing is saved before it is whole or taken out.
        sheet.dose = dose(Self.theanine, "", .mg)
        guard case .blocked("Enter an amount") = sheet.offer(target: target, lots: [], now: now) else {
            Issue.record("an unfinished dose was dropped without a word"); return
        }
        sheet.removeDose()
        #expect(sheet.dose.isBlank && sheet.staged.count == 1)
        #expect(try sheet.save(target: target, lots: [], history: [], now: now).get().commits.count == 1)

        // What was taken out keeps its place, and comes back there.
        let first = sheet.staged[0].requestId
        sheet.removeStaged(first)
        #expect(sheet.staged.isEmpty && sheet.rows.map(\.id).first == first)
        sheet.putBack(first)
        #expect(sheet.staged.map(\.compoundId) == [Self.caffeine])
    }

    /// A dose that was really taken from a vial that is expired or was counted too low can be saved: with a yes, and for an expired
    /// one with a time set by hand. Nothing else gets round the refusal.
    @Test func aDoseAlreadyTakenFromAnExpiredOrShortVialIsSavedAfterAYes() throws {
        let perth = try zone(), now = try at("2026-12-26", 21, 20, perth), target = live(perth), sec = Int64(now.timeIntervalSince1970)
        let expired = try InventoryLot(id: "b", compoundId: Self.catalogued, label: "Vial B", mode: .vialReconstitution, initialAmount: 2,
                                       remainingAmount: 0.75, unitLabel: "mg", vialMg: 2, diluentMl: 0.8, reconstitutedAtEpochSec: sec - 42 * 86_400,
                                       expiresAtEpochSec: sec - 12 * 86_400, isActiveDraw: true, lastDayIso: "2026-12-14")
        var drawn = dose(Self.catalogued, "0.25", .mg)
        drawn.pickedRoute = .subcutaneous
        drawn.pickVial("b")
        var sheet = entry(drawn, target: target, now: now)
        #expect(throws: QuickLogRefusal.self) { try sheet.save(target: target, lots: [expired], presets: [], history: [], now: now).get() }

        sheet.dose.pickTakenVial("b")
        guard case .blocked("Choose a time") = sheet.offer(target: target, lots: [expired], presets: [], now: now) else {
            Issue.record("a dose from an expired vial was offered as taken now"); return
        }
        sheet.time = .at(sec - 1_200)
        let commit = try #require(try sheet.save(target: target, lots: [expired], presets: [], history: [], now: now).get().commits.first)
        #expect(commit.draft.takenFromVial && commit.draw?.units == 10)
        #expect(commit.savedDose.vialExpired, "the line above the button does not say that the vial had expired")

        // Counted too low: the yes is enough, and another vial takes it back.
        let short = try vial("c", compound: Self.catalogued, left: 0.1, at: now)
        sheet.time = .now
        sheet.dose.pickVial("c")
        #expect(throws: QuickLogRefusal.self) { try sheet.save(target: target, lots: [short], presets: [], history: [], now: now).get() }
        sheet.dose.pickTakenVial("c")
        #expect(try sheet.save(target: target, lots: [short], presets: [], history: [], now: now).get().commits[0].draft.takenFromVial)
        sheet.dose.pickVial("c")
        #expect(sheet.dose.takenFromVial == nil)
    }

    /// Nobody said in which unit or which way, so nothing is filled in as if they had.
    @Test func aCompoundFromTheListAsksForWhatNobodySaid() throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt), caffeine = PkCompoundCatalog.caffeine
        var fresh = GooseQuickDoseDraft()
        fresh.choose(caffeine, habit: CompoundHabit(compoundId: caffeine.id, doses: [], spec: caffeine))
        #expect(fresh.asksUnit == true && fresh.asksRoute == true && fresh.amountText.isEmpty)
        fresh.amountText = "120"
        func asks(_ dose: GooseQuickDoseDraft) -> String? {
            guard case .blocked(let words) = entry(dose, target: target, now: now).offer(target: target, lots: [], now: now) else { return nil }
            return words
        }
        #expect(asks(fresh) == "Choose a unit")
        fresh.chooseUnit(.mg)
        #expect(fresh.amount == 120, "a number typed before its unit was converted")
        #expect(asks(fresh) == "Choose a route")
        fresh.pickedRoute = .oral
        #expect(asks(fresh) == nil)

        // The unit and the route of the last dose of this same compound are the user's own words.
        let last = DoseDueSlots.DoseEvidence(GooseDoseRecord(id: "l", compoundId: caffeine.id, amount: 0.1, unit: .g, takenAtEpochSec: 1, route: .sublingual))
        var again = GooseQuickDoseDraft()
        again.choose(caffeine, habit: CompoundHabit(compoundId: caffeine.id, doses: [last], spec: caffeine))
        #expect(again.unit == .g && again.route == .sublingual && again.asksUnit != true && again.asksRoute != true)
    }

    @Test func dosesThatTogetherEmptyAVialAreRefused() throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let lot = try vial("v1", compound: Self.catalogued, left: 1.2, at: now)
        func drawing(_ amount: String, _ unit: DoseUnit) -> GooseQuickDoseDraft {
            var item = dose(Self.catalogued, amount, unit)
            item.route = .subcutaneous
            item.pickVial(lot.id)
            return item
        }
        var sheet = entry(drawing("0.7", .mg), target: target, now: now)
        sheet.stageDose()
        #expect(try sheet.save(target: target, lots: [lot], history: [], now: now).get().commits.count == 1)
        sheet.dose = drawing("700", .mcg)
        let name = try #require(PkCompoundCatalog.findByIdOrAlias(Self.catalogued)).name
        #expect(throws: QuickLogRefusal("\(name): Vial v1 has too little left for all of these doses")) {
            try sheet.save(target: target, lots: [lot], history: [], now: now).get()
        }
        // 0.3 mL of a 5 mg/mL vial is 1.5 mg, more than the 1.2 mg left.
        let volume = entry(drawing("0.3", .ml), target: target, now: now)
        #expect(throws: QuickLogRefusal.self) { try volume.save(target: target, lots: [lot], history: [], now: now).get() }
    }

    /// On a real store: a recipe's injection is drawn from the one open vial and named with it, and
    /// an item of a deleted compound stops the save by name.
    @MainActor
    @Test func aRecipeDrawsFromTheOneOpenVialAndADeletedCompoundIsNotSaved() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), sec = Int64(now.timeIntervalSince1970), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let mine = try NewCompound(requestId: "mine", name: "Mine", unit: .iu, route: .oral, halfLifeHours: 6, usualAmount: 10).spec()
        try await stores.journal.upsertCustomCompound(mine)
        let recipe = try StackRecipeRecord(id: "r", name: "Evening", items: [
            StackRecipeItem(compoundId: Self.catalogued, doseAmount: 250, doseUnit: .mcg, route: .subcutaneous),
            StackRecipeItem(compoundId: mine.id, doseAmount: 10, doseUnit: .iu, route: .oral),
        ])
        func loaded(_ lots: [InventoryLot]) async throws -> QuickLogDraft {
            var sheet = QuickLogDraft(target: target, now: now)
            let found = try await RecipeDoses.look(recipe, store: stores.journal, atSec: sec, zone: .utc)
            sheet.stage(QuickLogSheet.recipeDrafts(found), recipe: recipe.name)
            sheet.offerVials(lots: lots, presets: [], atSec: sec)
            return sheet
        }
        let one = try vial("v1", compound: Self.catalogued, left: 5, at: now),
            two = try vial("v2", compound: Self.catalogued, left: 5, at: now)
        let sheet = try await loaded([one])
        #expect(sheet.staged.map(\.selectedLotId) == ["v1", nil])
        #expect(try sheet.save(target: target, lots: [one], presets: [], history: [], now: now).get().commits.count == 2)
        #expect(try await loaded([one, two]).staged.map(\.selectedLotId) == [nil, nil], "one of two vials was picked for the user")

        #expect(try await stores.journal.deleteCustomCompound(mine.id))
        let after = try await loaded([one])
        guard case .failure(let refusal) = after.save(target: target, lots: [one], presets: [], history: [], now: now) else {
            Issue.record("a dose of a deleted compound was saved"); return
        }
        #expect(refusal.message.hasPrefix("Mine: It is not in your library"), "\(refusal.message)")
    }

    /// SUPPLY-055: the vial was open when the sheet was filled in, and closed before the save.
    @MainActor
    @Test func aVialClosedBeforeTheSaveIsNamedAndNothingIsStored() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let open = try vial("v1", compound: "semaglutide_sc", left: 10, at: now)
        let closed = try open.with(isActiveDraw: false)
        try await stores.journal.saveInventoryLot(closed)
        var drawn = dose("semaglutide_sc", "0.25", .mg)
        drawn.pickVial("v1")
        let sheet = entry(drawn, target: target, now: now)

        // The page still holds the open one, so only the store can say.
        let save = try sheet.save(target: target, lots: [open], presets: [], history: [], now: now).get()
        // The save holds the controller weakly, so the test has to keep it.
        let journal = controller(stores, now: now)
        let result = await journal.commitPendingDose(try #require(save.commits.first), source: .live)?.value
        guard case .failed(let message)? = result else { Issue.record("not refused: \(String(describing: result))"); return }
        #expect(message.contains("Semaglutide (SC Weekly): Vial v1 was closed before this dose"), "\(message)")
        #expect(try await stores.journal.listAllDoses().isEmpty)

        // Once the page has read it again, the sheet says the same before the tap.
        guard case .blocked(let words) = sheet.offer(target: target, lots: [closed], presets: [], now: now) else {
            Issue.record("a closed vial was offered"); return
        }
        #expect(words.hasPrefix("Vial v1 was closed before this dose"))
    }

    /// A scheduled dose logged late, whose slot was filled meanwhile: not reported as saved, and its Undo never takes the other.
    @MainActor
    @Test func aSlotThatHasADoseAlreadyIsNotLoggedAgain() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt), sec = Int64(now.timeIntervalSince1970)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let key = "sched:s:2025-12-20"
        try await stores.journal.logDose(try DoseEvent("first", Self.caffeine, "Caffeine", 100, sec - 3_600, 5, doseAmount: 100, doseUnit: .mg,
                                                       route: .oral, scheduleId: "s", externalRefId: key))
        var late = dose(Self.caffeine, "100", .mg)
        late.slot = PendingDoseSlotRef(scheduleId: "s", slotKey: key, programId: "", scheduleStepIndex: 0)
        let save = try entry(late, target: target, now: now).save(target: target, lots: [], history: [], now: now).get()
        let journal = controller(stores, now: now)
        let result = await journal.commitPendingDose(try #require(save.commits.first), source: .live)?.value
        guard case .failed(let message)? = result else { Issue.record("not refused: \(String(describing: result))"); return }
        #expect(message.contains("Caffeine: The scheduled dose is already logged") && journal.receipts.isEmpty, "\(message)")
        #expect(try await stores.journal.listAllDoses().map(\.id) == ["first"])

        // Once the page holds that dose, the sheet says so before the tap, and names it.
        let page = GooseSlotContext(try await stores.coordinator.liveBundle(now: now, timeZone: .gmt))
        guard case .blocked(let words) = entry(late, target: target, now: now).offer(target: target, lots: [], context: page, now: now) else {
            Issue.record("a filled slot was offered"); return
        }
        #expect(words.hasPrefix("The scheduled dose is already logged: 100 mg at "), "\(words)")
    }

    @MainActor
    @Test func repeatKeepsAnUncertainRequestAndRejectsLateButtonDelivery() async throws {
        let second: Int64 = 1_796_126_400
        let now = Date(timeIntervalSince1970: TimeInterval(second))
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let journal = controller(stores, now: now)
        let last = GooseDoseRecord(id: "dose:req-original", compoundId: Self.caffeine, amount: 100,
                                   unit: .mg, takenAtEpochSec: second, route: .oral)
        var request = DosesRepeatRow.Request()
        let offered = request.id
        let commit = try DosesRepeatRow.build(last, requestId: offered, compounds: GooseCompoundResolver(),
                                              nowEpochSec: second, timeZone: .gmt).get()
        var submissions = 0
        @MainActor func submit() -> GooseWrite? {
            submissions += 1
            return journal.commitPendingDose(commit, source: .live)
        }
        let first = request.begin(offered, submit: submit)
        let duplicate = request.begin(offered, submit: submit)
        #expect(duplicate == nil && submissions == 1)
        try #require(await first?.value == .saved)
        // Lose the reply after SQLite committed. Only another explicit tap should ask again.
        request.finish(offered, result: .failed("Save could not be confirmed"))
        #expect(request.id == offered && !request.working && request.problem != nil && submissions == 1)
        let retry = request.begin(offered, submit: submit)
        let result = try #require(await retry?.value)
        #expect(result == .saved)
        request.finish(offered, result: result)
        let next = request.id
        #expect(next != offered && !request.working && request.problem == nil)
        let late = request.begin(offered, submit: submit)
        request.finish(offered, result: .failed("Late failure"))
        #expect(late == nil && submissions == 2 && request.id == next && request.problem == nil)
        let rows = try await stores.journal.listAllDoses()
        #expect(rows.map(\.id) == [PendingDoseDraft.doseId(ofRequest: offered)])
    }

    @MainActor
    @Test func repeatRedeliveryCannotRestoreAnUndoneDoseOrReplaceAFreshRepeat() async throws {
        let second: Int64 = 1_796_126_400
        let now = Date(timeIntervalSince1970: TimeInterval(second))
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let journal = controller(stores, now: now)
        let original = GooseDoseRecord(id: "dose:req-original", compoundId: Self.caffeine, amount: 100,
                                       unit: .mg, takenAtEpochSec: second, route: .oral)
        func make(_ request: String) throws -> PendingDoseCommit {
            try DosesRepeatRow.build(original, requestId: request, compounds: GooseCompoundResolver(),
                                     nowEpochSec: second, timeZone: .gmt).get()
        }
        let first = try make("repeat-first")
        let fresh = try make("repeat-fresh")
        #expect(await journal.commitPendingDose(first, source: .live)?.value == .saved)
        #expect(await journal.commitPendingDose(first, source: .live)?.value == .saved)
        let before = try await stores.journal.listAllDoses()
        #expect(before.map(\.id) == ["dose:repeat-first"])
        let undo = try #require(try await stores.coordinator.undoable().first { $0.id == "commit:commit:repeat-first" })
        #expect(await journal.undo(undo)?.value == .saved)
        #expect(try await stores.journal.listAllDoses().isEmpty)
        #expect(await journal.commitPendingDose(fresh, source: .live)?.value == .saved)
        let replay = await journal.commitPendingDose(first, source: .live)?.value
        guard case .failed(let message)? = replay else { Issue.record("Retired Repeat accepted"); return }
        #expect(message.contains("removed"))
        let after = try await stores.journal.listAllDoses()
        #expect(after.map(\.id) == ["dose:repeat-fresh"])
        #expect(after.first?.takenAtEpochSec == second && after.first?.doseAmount == 100)
    }

    @MainActor
    @Test func theSameSaveAfterItsDoseWasRemovedIsNotReportedAsSaved() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let save = try entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
            .save(target: target, lots: [], history: [], now: now).get()
        let commit = try #require(save.commits.first)
        let journal = controller(stores, now: now)
        #expect(await journal.commitPendingDose(commit, source: .live)?.value == .saved)
        let id = try #require(try await stores.journal.listAllDoses().first?.id)
        #expect(try await stores.coordinator.undo(doseId: id))

        let result = await journal.commitPendingDose(commit, source: .live)?.value
        guard case .failed(let message)? = result else { Issue.record("reported as saved: \(String(describing: result))"); return }
        #expect(message.contains("removed"), "\(message)")
        #expect(try await stores.journal.listAllDoses().isEmpty)
    }

    @MainActor
    @Test func oneUndoTakesBackTheWholeStackAndTheVial() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let lot = try vial("v1", left: 10, at: now)
        try await stores.journal.saveInventoryLot(lot)
        var drawn = dose(Self.bpc, "0.5", .mg)
        drawn.route = .subcutaneous
        drawn.pickVial(lot.id)
        var sheet = entry(drawn, target: target, now: now)
        sheet.stageDose()
        sheet.dose = dose(Self.caffeine, "100", .mg)
        let save = try sheet.save(target: target, lots: [lot], history: [], now: now).get()

        let journal = controller(stores, now: now)
        #expect(await journal.commitPendingStack(save.commits, stackName: nil, source: .live)?.value == .saved)
        let stored = try await stores.journal.listAllDoses()
        #expect(stored.count == 2 && Set(stored.map(\.takenAtEpochSec)).count == 1 && Set(stored.map(\.stackCaptureId)).count == 1)
        #expect(try await stores.journal.getInventoryLot(lot.id)?.remainingAmount == 9.5)
        #expect(journal.receipts.count == 1, "a stack left more than one Undo")

        let receipt = try #require(journal.receipts.first)
        #expect(await journal.undo(receipt)?.value == .saved)
        #expect(try await stores.journal.listAllDoses().isEmpty)
        #expect(try await stores.journal.getInventoryLot(lot.id)?.remainingAmount == 10)
        #expect(journal.receipts.isEmpty)
    }

    @MainActor
    @Test func aStackWithOneBadDoseSavesNothingAndNamesIt() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        // The store's vial holds another compound than the page thought: the second dose is refused as it is written.
        try await stores.journal.saveInventoryLot(try vial("v1", compound: "tirzepatide_sc", left: 10, at: now))
        var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
        sheet.stageDose()
        var drawn = dose("semaglutide_sc", "0.25", .mg)
        drawn.pickVial("v1")
        sheet.dose = drawn
        let save = try sheet.save(target: target, lots: [try vial("v1", compound: "semaglutide_sc", left: 10, at: now)], history: [], now: now).get()

        let journal = controller(stores, now: now)
        let result = await journal.commitPendingStack(save.commits, stackName: nil, source: .live)?.value
        guard case .failed(let message)? = result else { Issue.record("not refused: \(String(describing: result))"); return }
        #expect(message.contains("Semaglutide (SC Weekly)") && message.contains("Vial v1 holds another compound"), "\(message)")
        #expect(try await stores.journal.listAllDoses().isEmpty && journal.receipts.isEmpty)

        // The entry is whole, so the owner fixes the one dose and saves both.
        sheet.dose.pickVial(nil)
        let rest = try sheet.save(target: target, lots: [], history: [], now: now).get()
        #expect(await journal.commitPendingStack(rest.commits, stackName: nil, source: .live)?.value == .saved)
        #expect(try await stores.journal.listAllDoses().map(\.compoundId).sorted() == [Self.caffeine, "semaglutide_sc"])
    }

    @Test func loggingARecipeMakesNoOtherRecipe() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.saveStackRecipe(try StackRecipeRecord(
            id: "sr-1", name: "Morning", signature: "caffeine:100:mg",
            items: [try StackRecipeItem(compoundId: Self.caffeine, doseAmount: 100, doseUnit: .mg, route: .oral)],
            updatedAtEpochSec: 1_766_000_000))
        var sheet = QuickLogDraft(target: target, now: now)
        sheet.stage([dose(Self.caffeine, "100", .mg)], recipe: "Morning")
        let save = try sheet.save(target: target, lots: [], history: [], now: now).get()
        #expect(sheet.stackName == "Morning" && save.recipeName == nil)
        _ = try await stores.coordinator.commitPendingStack(save.commits, stackName: save.recipeName)
        #expect(try await stores.journal.listStackRecipes(activeOnly: false).map(\.id) == ["sr-1"])
        #expect(try await stores.journal.listAllDoses().count == 1)

        // A new name is a new recipe, and an emptied stack forgets the old one.
        sheet.stackName = "Evening"
        #expect(try sheet.save(target: target, lots: [], history: [], now: now).get().recipeName == "Evening")
        sheet.removeStaged(sheet.staged[0].requestId)
        #expect(sheet.staged.isEmpty && sheet.stackName.isEmpty && sheet.loadedRecipeName == nil)
    }

    // MARK: The draft

    @Test func anUnsavedEntryComesBackOnceAfterTheAppIsClosed() throws {
        let perth = try zone(), now = try at("2026-12-14", 13, 0, perth), target = live(perth, past: "2026-12-12")
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("goose-held-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: url) }
        var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
        sheet.stageDose()
        sheet.dose = dose(Self.bpc, "250", .mcg)
        sheet.dose.siteDecision = .confirmed(.abdomenUL, source: .userPicked)
        sheet.dose.note = "before gym"
        sheet.stackName = "Mine"
        sheet.time = .at(Int64(try at("2026-12-12", 9, 15, perth).timeIntervalSince1970))
        QuickLogHeldDraft.keep(sheet, target: target, now: now, at: url)

        #expect(QuickLogHeldDraft.takeRequest(source: .demo, now: now, at: url) == nil, "a live entry was offered in the sample")
        let back = try #require(QuickLogHeldDraft.takeRequest(source: .live, now: now.addingTimeInterval(60), at: url))
        #expect(back.held == sheet && back.target == target && back.mode == .dose)
        #expect(QuickLogHeldDraft.takeRequest(source: .live, now: now, at: url) == nil, "it came back twice")
        // An empty sheet keeps nothing. An entry of days ago comes back for its own day, and never as a dose of now.
        QuickLogHeldDraft.keep(QuickLogDraft(target: target, now: now), target: target, now: now, at: url)
        #expect(!FileManager.default.fileExists(atPath: url.path))
        QuickLogHeldDraft.keep(sheet, target: target, now: now, at: url)
        #expect(QuickLogHeldDraft.takeRequest(source: .live, now: now.addingTimeInterval(2 * 86_400), at: url)?.held == sheet)
        let present = live(perth), typed = entry(dose(Self.caffeine, "100", .mg), target: present, now: now)
        #expect(QuickLogHeldDraft.keep(typed, target: present, now: now, at: url))
        let late = try #require(QuickLogHeldDraft.takeRequest(source: .live, now: now.addingTimeInterval(2 * 86_400), at: url))
        #expect(late.target.pastDay?.description == "2026-12-14" && late.held?.time == .unset && late.held?.dose.amountText == "100")
        // What the phone could not write is said, and what it cannot read is left where it is.
        let nowhere = url.deletingLastPathComponent().appendingPathComponent("not-there-\(UUID().uuidString)/held.json")
        #expect(!QuickLogHeldDraft.keep(typed, target: present, now: now, at: nowhere))
    }

    // MARK: Due doses

    @Test func aLaterDoseIsComingUpAndNotDue() {
        let day: Int64 = 1_766_188_800, nine = day + 9 * 3_600, evening = day + 21 * 3_600
        #expect(DueStackRowSpec.state(dueAtSec: evening, nowSec: nine) == .upcoming)
        #expect(DueStackRowSpec.state(dueAtSec: evening, nowSec: evening - 20 * 60) == .upcoming)
        #expect(DueStackRowSpec.state(dueAtSec: evening, nowSec: evening) == .due)
        #expect(DueStackRowSpec.state(dueAtSec: evening, nowSec: evening + 29 * 60) == .due)
        #expect(DueStackRowSpec.state(dueAtSec: evening, nowSec: evening + 30 * 60) == .overdue)
    }

    @Test func calendarResolvesOnlyTheRequestedStandaloneSchedule() async throws {
        let now = try at("2026-11-19", 12, 0, .gmt)
        let day = try #require(PkLocalDate(iso: "2026-11-17"))
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let start = Int64(try at("2026-11-17", 0, 0, .gmt).timeIntervalSince1970)
        for (id, hour) in [("early", 9), ("late", 16)] {
            try await stores.journal.upsertSchedule(try DoseSchedule(
                id: id, compoundId: Self.caffeine, startEpochSec: start, steps: [
                    TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(150, .mg), intervalHours: 24,
                                  durationDays: 30, targetLocalMin: hour * 60)
                ], endEpochSec: start + 86_400 - 1))
        }
        func calendar(_ route: CalendarProgramRoute?) async throws -> CalendarRead? {
            try await CalendarRead.scoped(stores.journal, month: day, program: route,
                                          now: Int64(now.timeIntervalSince1970), zone: .utc).calendar
        }
        let all = try #require(try await calendar(nil))
        #expect(Set(all.slots.map(\.scheduleId)) == ["early", "late"])
        let one = try #require(try await calendar(.schedule("late")))
        #expect(one.slots.map(\.scheduleId) == ["late"])
        let wrongKind = try await calendar(.program("late"))
        let removed = try await calendar(.schedule("gone"))
        #expect(wrongKind == nil)
        #expect(removed == nil)
    }

    @Test func aDoseLoggedLateFillsTheSlotItMissed() async throws {
        let now = try at("2026-11-19", 12, 0, .gmt), day = try #require(PkLocalDate(iso: "2026-11-17"))
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        let start = Int64(try at("2026-11-17", 0, 0, .gmt).timeIntervalSince1970)
        try await stores.journal.upsertSchedule(try DoseSchedule(
            id: "s1", compoundId: Self.caffeine, startEpochSec: start, steps: [
                TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(150, .mg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60),
            ], endEpochSec: start + 86_400 - 1))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        let nowSec = Int64(now.timeIntervalSince1970)
        let missed = try #require(GooseMissedSlot.only(on: day, in: bundle, nowSec: nowSec))
        let target = live(.gmt, past: "2026-11-17")
        var sheet = QuickLogDraft(target: target, now: now, missed: missed)
        #expect(sheet.dose.compoundId == Self.caffeine && sheet.dose.amount == 150)
        #expect(sheet.time == .unset && sheet.wasDue == missed.slot.scheduledEpochSec, "a time nobody set was filled in")
        sheet.time = .at(Int64(try at("2026-11-17", 11, 20, .gmt).timeIntervalSince1970))
        let commit = try #require(try sheet.save(target: target, lots: [], history: [], now: now).get().commits.first)
        _ = try await stores.coordinator.commitPendingDose(commit)
        let stored = try #require(try await stores.journal.listAllDoses().first)
        #expect(stored.externalRefId == missed.slot.slotKey && stored.scheduleId == "s1" && stored.programId == nil)
        #expect(stored.takenAtEpochSec == Int64(try at("2026-11-17", 11, 20, .gmt).timeIntervalSince1970))
        let after = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        #expect(GooseMissedSlot.only(on: day, in: after, nowSec: nowSec) == nil, "the slot is still open")

        // Another compound is not that slot's dose.
        sheet.dose.pickCompound(Self.theanine)
        #expect(sheet.dose.slot == nil)
    }

    /// Typed by hand while it is due, a dose is stored with no slot and the core counts it as the due one, so Take has
    /// nothing left to store. A second one in the same save is said in words.
    @Test func aDueDoseLoggedByHandIsNotOfferedAgain() async throws {
        let now = try at("2026-11-19", 12, 0, .gmt), nowSec = Int64(now.timeIntervalSince1970), target = live(.gmt)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.upsertSchedule(try DoseSchedule(
            id: "s1", compoundId: Self.caffeine, startEpochSec: Int64(try at("2026-11-17", 0, 0, .gmt).timeIntervalSince1970), steps: [
                TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(150, .mg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60),
            ]))
        let before = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: .timeZone(.gmt)), open = GooseMissedSlot.due(on: today, in: before, nowSec: nowSec)
        let context = try #require(GooseSlotContext(before, of: .live))
        #expect(open.count == 1 && GooseSlotContext(before, of: .demo) == nil, "another source's due doses were offered")
        func words(_ sheet: QuickLogDraft) -> [String] {
            sheet.notes(context: context, takenSec: nowSec, nowSec: nowSec, zone: .gmt).map(\.text)
        }

        // Another amount is not that dose, and the sheet says the due one stays.
        var sheet = entry(dose(Self.caffeine, "100", .mg), target: target, now: now)
        #expect(words(sheet) == ["The 150 mg Caffeine due 09:00 stays due"])

        sheet.dose = dose(Self.caffeine, "0.15", .g)
        sheet.stageDose()
        sheet.dose = dose(Self.caffeine, "150", .mg)
        #expect(words(sheet) == ["Caffeine twice: 0.15 g and 150 mg, 0.3 g in all", "Marks the 150 mg Caffeine due 09:00 as taken"])
        let commits = try sheet.save(target: target, lots: [], history: [], now: now).get().commits
        #expect(commits.map { $0.draft.slot?.slotKey } == [nil, nil])

        _ = try await stores.coordinator.commitPendingStack(commits, stackName: nil)
        _ = try? await stores.coordinator.takeDue(before.today.dueCheckIns, shown: before.today.shownDoses, atMs: nowSec * 1_000)
        #expect(try await stores.journal.listAllDoses().count == 2, "Take stored the due dose again")
        let after = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        #expect(!after.today.dueCheckIns.contains { $0.slotKey == open.first?.slot.slotKey })
        #expect(GooseMissedSlot.due(on: today, in: after, nowSec: nowSec).isEmpty)
    }

    // MARK: Lists and labels

    @Test func smallAndUnrecordedAmountsAreShownAsTheyAre() {
        #expect(GooseFormat.dose(0.125, .mg) == "0.125 mg" && GooseFormat.dose(0.001, .mg) == "0.001 mg")
        #expect(GooseFormat.dose(0.5, .mg) == "0.5 mg" && GooseFormat.dose(100, .mg) == "100 mg")
        let unknown = GooseDoseRecord(id: "u", compoundId: Self.caffeine, amount: 0, unit: .mg, takenAtEpochSec: 1, doseUnknown: true)
        #expect(GooseFormat.dose(unknown) == "Amount not recorded")
    }

    @MainActor
    @Test func deletingRepeatingAndOpeningADoseSayWhatTheyAreAbout() {
        let now: Int64 = 1_766_200_000
        let unknown = GooseDoseRecord(id: "u", compoundId: Self.caffeine, amount: 0, unit: .mg, takenAtEpochSec: now - 60, doseUnknown: true)
        #expect(JournalPage.amount(unknown).text == GooseFormatter.amountNotRecorded)

        let injected = GooseDoseRecord(id: "i", compoundId: Self.bpc, amount: 0.25, unit: .mg, takenAtEpochSec: now - 60,
                                       route: .subcutaneous, injectionSite: .abdomenUL, lotId: "v1")
        // The line under "Log again" is what the core would store: neither the site nor the vial of the last one goes with it.
        let made = DosesRepeatRow.build(injected, requestId: "repeat-test", compounds: GooseCompoundResolver(), nowEpochSec: now, timeZone: .gmt)
        let commit = try? made.get()
        #expect(commit?.draft.site == .notRecorded && commit?.draft.lot == .notRecorded && commit?.draft.fedState == .auto)
        #expect(DosesRepeatRow.lines(injected, made: made, in: nil).first == "Subcutaneous, site not recorded, no vial, now")
        let blank = DosesRepeatRow.build(unknown, requestId: "repeat-blank", compounds: GooseCompoundResolver(), nowEpochSec: now, timeZone: .gmt)
        #expect((try? blank.get())?.draft.amount == .unrecorded && DosesRepeatRow.lines(unknown, made: blank, in: nil).first == "Oral, now")

        let doses = (1...4).map { GooseDoseRecord(id: "d\($0)", compoundId: Self.caffeine, amount: 100, unit: .mg, takenAtEpochSec: now + Int64($0)) }
        #expect(DoseHistory.history(doses + [injected], of: Self.caffeine).map(\.id) == ["d4", "d3", "d2", "d1"])
        #expect(DoseRoute(compoundId: Self.caffeine, doseId: "d2") != DoseRoute(compoundId: Self.caffeine, doseId: "d3"))
    }

    @MainActor
    @Test func historyFollowsOnlyTheCapturedRecordThroughAnEditAndUndo() throws {
        let day = try #require(PkLocalDate(iso: "2026-12-26")), previous = day.plusDays(-1)
        let zone = PkZone.fixed(offsetSec: 8 * 3600)
        let boundary = DoseDueSlots.logicalDayWindow(day, zone: zone).start
        let dose = GooseDoseRecord(id: "selected", compoundId: Self.caffeine, amount: 60, unit: .mg,
                                   takenAtEpochSec: boundary, utcOffsetSeconds: 8 * 3600)
        let source = DoseHistory.Source(store: UUID(), session: 1, generation: 2)
        let selected = DoseHistory.Selection(dose, zone: .utc, source: source)
        var other = dose
        other.id = "later"
        other.takenAtEpochSec += 60
        let now = boundary + 3600
        #expect(selected.day == day)
        #expect(selected.record(in: [other, dose], showing: day, zone: .utc, now: now) == dose)
        #expect(selected.record(in: [other], showing: day, zone: .utc, now: now) == nil)
        #expect(selected.record(in: [dose], showing: previous, zone: .utc, now: now) == nil)
        #expect(selected.record(in: [dose], showing: day, zone: .utc, now: boundary - 1) == nil)
        let plotZone = selected.plotZone(for: dose, on: day, phone: .utc)
        #expect(DoseDueSlots.logicalDayWindow(day, zone: plotZone).start == boundary)

        var moved = dose
        moved.takenAtEpochSec -= 60
        func follow(_ rows: [GooseDoseRecord]?, from: PkLocalDate, showing: PkLocalDate) -> PkLocalDate? {
            selected.movedDay(in: rows, from: from, showing: showing, zone: .utc, today: day)
        }
        #expect(follow(nil, from: day, showing: day) == nil)
        #expect(follow([dose], from: day, showing: day) == nil)
        #expect(follow([other, moved], from: day, showing: day) == previous)
        #expect(selected.record(in: [other, moved], showing: previous, zone: .utc, now: now) == moved)
        #expect(follow([other, dose], from: previous, showing: previous) == day)
        #expect(follow([dose], from: previous, showing: previous.plusDays(-1)) == nil)
    }

    @MainActor
    @Test func historyRejectsStalePushesAndRestoresOnlyItsOwnJournalDay() throws {
        let suite = "goose.doseHistory.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let now = try at("2026-12-26", 12, 0, .gmt)
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: GooseStoreCoordinator.inert,
                                  clock: .fixed(instant: now), readHealth: { .notRequested }, ownPages: defaults)
        let navigator = GooseNavigator()
        navigator.openJournal(.doses)
        let today = model.journalToday, previous = today.plusDays(-1)
        let dose = GooseDoseRecord(id: "earlier", compoundId: Self.caffeine, amount: 45, unit: .mg,
                                   takenAtEpochSec: DoseDueSlots.logicalDayWindow(today, zone: .utc).start - 60)
        let source = DoseHistory.Source(model)
        let stale = DoseHistory.Source(store: source.store, session: source.session, generation: source.generation &+ 1)
        let refused = DoseHistory.open(dose, zone: .utc, source: stale, model: model, navigator: navigator)
        #expect(refused == nil && navigator.path.isEmpty && model.pageOverride == nil)
        let saved = try #require(DoseHistory.open(dose, zone: .utc, source: source, model: model, navigator: navigator))
        #expect(navigator.path.count == 1 && model.pageDay == previous && model.selectedDay == today)
        navigator.path.removeLast()
        DoseHistory.Origin(source: stale, day: today, inherited: true).restore(model)
        #expect(model.pageDay == previous)
        saved.restore(model)
        #expect(model.pageOverride == nil && model.pageDay == today)
    }

    @Test func aDrawnCompoundTakesTheColourOfThePlaceItIsGiven() {
        let ids = ["caffeine", "melatonin_er", "custom_a"]
        let hues = GoosePhosphorRiverHelpers.hues(for: ids, places: ["melatonin_er": 0, "caffeine": 2])
        let palette = GooseColorRoles.dark.compoundPalette
        #expect(GooseSwiftUITheme.standard.compoundRGBA(slot: hues["melatonin_er"]?.compoundSlot) == palette[0])
        #expect(GooseSwiftUITheme.standard.compoundRGBA(slot: hues["caffeine"]?.compoundSlot) == palette[2])
        #expect(hues["custom_a"] == GooseCompoundTints.unplaced)
        #expect(GoosePhosphorRiverHelpers.hues(for: ids.reversed(), places: ["melatonin_er": 0, "caffeine": 2]) == hues)
    }

    @MainActor
    @Test func aRecipeOpenedFromAPastDayLogsOnThatDay() async throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.recipe.\(UUID().uuidString)")))
        model.refresh()
        await model.settle()
        #expect(StackRecipesSheetView.captureTarget(model)?.pastDay == nil && StackRecipesSheetView.captureTarget(model) != nil)
        model.stepPage(-2)
        #expect(StackRecipesSheetView.captureTarget(model) == nil, "a day still loading fell back to today")
        await model.settle()
        #expect(StackRecipesSheetView.captureTarget(model)?.pastDay == model.pageDay)
    }

    // MARK: A day that is over

    @MainActor
    @Test func whatWasLoggedAfterMidnightStaysOnItsDayOnceItIsPast() async throws {
        let now = try at("2026-11-19", 12, 0, .gmt), late = try at("2026-11-18", 1, 0, .gmt)
        let lateSec = Int64(late.timeIntervalSince1970)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.logDose(try DoseEvent("late", Self.caffeine, "Caffeine", 100, lateSec, 5.5, doseAmount: 100, doseUnit: .mg))
        try await stores.journal.logDose(try DoseEvent("mg", "magnesium_glycinate", "Magnesium", 200, lateSec, 0, doseAmount: 200, doseUnit: .mg))
        #expect(try await stores.strap.saveFoodLogEntries([FoodLogEntry(
            id: "late-meal", loggedAt: Int(lateSec) + 1_800, day: "2026-11-17", foodId: nil, name: "Toast", grams: nil, per100g: nil,
            totals: ["energy_kcal": 200], origin: .quick, createdAt: Int(lateSec), updatedAt: Int(lateSec))]))

        let day = try #require(PkLocalDate(iso: "2026-11-17"))
        let past = try await stores.coordinator.liveBundle(day: day, now: now, timeZone: .gmt)
        #expect(past.today.dayIso == "2026-11-17" && past.trends.endDayIso == "2026-11-17" && past.isPastDay)
        #expect(past.today.nowEpochSec == Int64(try at("2026-11-18", 4, 0, .gmt).timeIntervalSince1970) - 1)
        #expect(past.today.doseMarks.contains { $0.takenAtEpochSec == lateSec }, "the 01:00 dose is missing from its day")
        #expect(past.inputs.foodDay.entries.map(\.id) == ["late-meal"])

        let next = try await stores.coordinator.liveBundle(day: day.plusDays(1), now: now, timeZone: .gmt)
        #expect(!next.today.doseMarks.contains { $0.takenAtEpochSec == lateSec } && next.inputs.foodDay.entries.isEmpty)
        let present = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        #expect(!present.isPastDay)

        // Its figure and its levels are those at bed, and the week is seven days that end with it (DOSES-056, DOSES-063).
        let page = JournalDoses(past, chosen: nil)
        #expect(!page.isToday && page.day.description == "2026-11-17")
        // Nobody set a bedtime and no night is recorded, so it says the hour and not "at bed", and has no beam (round 9).
        #expect(page.isBedAssumed && page.bedBeam == nil && page.figure.label.hasSuffix("level at 23:00"))
        let week = try JournalLevels(past, days: 7)
        #expect(week.end == past.today.nowEpochSec + 1 && week.end - week.start == 7 * 86_400)

        // A compound with no model is listed as taken, and has no level (DOSES-057).
        let magnesium = try #require(page.taken.first { JournalPage.canonical($0.compoundId) == "magnesium_glycinate" })
        #expect(magnesium.takenAtEpochSec == lateSec && page.levels["magnesium_glycinate"] == nil)
        #expect(!JournalDoses(present, chosen: nil).taken.contains { $0.id == magnesium.id })
    }

    @MainActor
    @Test func theLevelIsOneNumberAndWhatTheChartLeavesOffIsNamed() async throws {
        let bundle = try await SamplePerson.bundle()
        let page = JournalDoses(bundle, chosen: nil), lanes = page.lanes(atBed: nil)
        // Every count and list of what is on board is the core's, and every lane has its number.
        #expect(Set(lanes.map(\.id)) == Set(bundle.substances.onBoard.map { JournalPage.canonical($0.compoundId) }) && !lanes.isEmpty)
        for item in JournalPage.onBoard(bundle) {
            let lane = try #require(lanes.first { $0.id == JournalPage.canonical(item.compoundId) })
            #expect(lane.shown == .value(JournalPage.levelReadout(item, in: bundle)), "\(item.compoundId)")
        }
        // A curve is on the plot or its name is under it, and one chosen alone is in its own unit with no such line.
        let plot = page.plot(page.levels)
        #expect(plot.curves.count + plot.others.count == page.levels.all.filter(\.isOnPlot).count)
        // One taken two weeks ago has no line on this day, so it is in no count and in no name under the plot.
        #expect(!page.inPlot.contains { $0.id == "l_theanine" })
        // Two doses of one moment go by name, the same on every phone.
        for (one, next) in zip(page.taken, page.taken.dropFirst()) where one.takenAtEpochSec == next.takenAtEpochSec {
            #expect(GooseAppModel.compoundName(one.compoundId) <= GooseAppModel.compoundName(next.compoundId))
        }
        #expect([7, 30, 90, 400].map(DoseHistory.daysAhead) == [1, 5, 15, 15])
        let one = try #require(page.inPlot.last), alone = JournalDoses(bundle, chosen: one.id)
        #expect(alone.plot(alone.levels).curves.map(\.name) == [one.curve.name] && alone.plot(alone.levels).others.isEmpty && alone.plot(alone.levels).ownUnit)
        #expect(alone.figure.label.hasPrefix(one.curve.name))
    }

    @MainActor
    @Test func aDosePageOffersSitesOnlyForAnInjection() {
        func taken(_ compound: String, _ route: Route?) -> GooseDoseRecord {
            GooseDoseRecord(id: "r", compoundId: compound, amount: 1, unit: .mg, takenAtEpochSec: 1_766_200_000, route: route)
        }
        #expect(DoseDetailScreen.injectedRoute(of: Self.caffeine, doses: [taken(Self.caffeine, .oral)], page: nil) == nil)
        #expect(DoseDetailScreen.injectedRoute(of: Self.catalogued, doses: [], page: nil) == .subcutaneous)
        #expect(DoseDetailScreen.injectedRoute(of: "testosterone", doses: [taken("testosterone", .intramuscular)], page: nil) == .intramuscular)
    }

    @Test func aDoseOlderThanThePageIsInItsHistory() async throws {
        let now = Date(timeIntervalSince1970: 1_766_200_000), old = Int64(1_766_200_000 - 400 * 86_400)
        let stores = try await Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.logDose(try DoseEvent("old", Self.caffeine, "Caffeine", 100, old, 5.5, doseAmount: 100, doseUnit: .mg))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        #expect(!bundle.inputs.today.doses.contains { $0.id == "old" })
        let all = try await DoseHistory.stored(stores.journal)
        #expect(DoseHistory.history(all, of: Self.caffeine).map(\.id) == ["old"])
    }

    // MARK: Rest Mode (RECOVERY-027)

    @Test func restModeTurnsOnStaysOnAndTurnsOff() async throws {
        let stores = try await Stores(now: Date())
        defer { stores.remove() }
        #expect(try !GooseStoreCoordinator.isRestModeOn(stores.strap, now: Date()))
        try await stores.coordinator.setRestMode(enabled: true, dayIso: StoreReader.localDayKey(Date()))
        #expect(try GooseStoreCoordinator.isRestModeOn(stores.strap, now: Date()))
        #expect(try GooseStoreCoordinator.isRestModeOn(stores.strap, now: Date().addingTimeInterval(3 * 86_400)))
        try await stores.coordinator.setRestMode(enabled: false, dayIso: StoreReader.localDayKey(Date()))
        #expect(try !GooseStoreCoordinator.isRestModeOn(stores.strap, now: Date().addingTimeInterval(1)))
    }
}
