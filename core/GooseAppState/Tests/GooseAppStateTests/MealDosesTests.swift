import Testing
import Foundation
import GRDB
@testable import GooseAppState
@testable import GooseBiohack
import WhoopStore

// The caffeine and alcohol doses that meals give have one owner on both phones. Every case runs on a real food log and a real
// journal.

private let perth = PkZone.fixed(offsetSec: 8 * 3_600)
private let sunday = PkLocalDate(iso: "2026-03-08")!

private func at(_ day: PkLocalDate, _ hour: Int64, _ minute: Int64 = 0) -> Int64 {
    day.atStartOfDay(perth) + hour * 3_600 + minute * 60
}

private func meal(_ id: String, _ name: String, at moment: Int64, on day: PkLocalDate = sunday, grams: Double? = 200,
                  alcohol: Double? = nil) -> FoodLogEntry {
    var totals = ["energy_kcal": 5.0]
    if let alcohol { totals["alcohol_g"] = alcohol }
    return FoodLogEntry(id: id, loggedAt: Int(moment), day: day.description, foodId: nil, name: name, grams: grams, per100g: nil, totals: totals,
                        origin: .quick, createdAt: Int(moment), updatedAt: Int(moment))
}

private struct Phone {
    var meals: WhoopStore
    let journal: SqliteBiohackStore

    init(mealsPath: String? = nil) async throws {
        if let mealsPath {
            meals = try await WhoopStore(path: mealsPath)
        } else {
            meals = try await WhoopStore.inMemory()
        }
        journal = try SqliteBiohackStore(path: nil, zone: perth, clock: { at(sunday, 21) })
    }

    @discardableResult
    func save(_ meal: FoodLogEntry) async throws -> Bool {
        let store = meals
        return try await MealDoses.change([meal.day], ids: [meal.id], meals: meals, journal: journal, zone: perth) {
            try await store.saveFoodLogEntries([meal])
        }.isSettled
    }

    @discardableResult
    func delete(_ id: String) async throws -> MealRemoval? {
        let store = meals
        return try await MealDoses.change([], ids: [id], meals: meals, journal: journal, zone: perth) {
            try await store.deleteFoodLogEntries(ids: [id])
        }.removal
    }

    /// A dose typed on the meal's own sheet, as both phones save it: with a receipt.
    func logTyped(_ id: String, mg: Double, at moment: Int64) async throws {
        _ = try await journal.commitDoseWithReceipt(try DoseEvent(id, "caffeine", "Caffeine", mg, moment, 5.5), stackCaptureId: "log:\(id)",
                                                    commitUtcMs: at(sunday, 21) * 1_000, requestId: id)
    }

    func takeBack(_ id: String, typed: [String] = []) async throws -> MealDoses.TakenBack {
        try await MealDoses.takeBack([id], typed: typed, meals: meals, journal: journal, zone: perth)
    }

    @discardableResult
    func read(_ day: PkLocalDate = sunday) async throws -> Int { try await MealDoses.settle(day: day, meals: meals, journal: journal, zone: perth) }

    /// The payload of a dose is cut off, as a damaged file leaves it.
    func cutOff(_ id: String) async throws {
        try await journal.writer.write { db in try db.execute(sql: "UPDATE dose_logs SET payload = '{' WHERE id = ?", arguments: [id]) }
    }

    func doses() async throws -> [String] {
        try await journal.listAllDoses().map { "\($0.id) \($0.doseAmount) \($0.doseUnit.symbol)" }.sorted()
    }
}

@Test func aMealGivesItsDosesOnceAndTheyFollowIt() async throws {
    let phone = try await Phone()
    #expect(try await phone.save(meal("m1", "Filter coffee", at: at(sunday, 9))))
    #expect(try await phone.save(meal("m2", "Pale ale", at: at(sunday, 19), alcohol: 14)))
    #expect(try await phone.save(meal("m3", "Oat porridge", at: at(sunday, 8))))
    #expect(try await phone.doses() == ["food:m1:caffeine 80.0 mg", "food:m2:ethanol 14.0 g"])
    let coffee = try #require(try await phone.journal.getDoseById("food:m1:caffeine"))
    #expect(coffee.takenAtEpochSec == at(sunday, 9) && coffee.sourceKind == .foodLogEstimated && coffee.utcOffsetSeconds == 8 * 3_600)

    // A page reads its day as often as it likes, and nothing is written. The first read notes that every meal was worked out.
    try await phone.read()
    let revision = try await phone.journal.journalRevision()
    #expect(try await phone.read() == 0)
    #expect(try await phone.journal.journalRevision() == revision)

    // Half a cup, an hour later: the same dose, changed. Without caffeine it gives none.
    try await phone.save(meal("m1", "Filter coffee", at: at(sunday, 10), grams: 100))
    #expect(try await phone.doses() == ["food:m1:caffeine 40.0 mg", "food:m2:ethanol 14.0 g"])
    #expect(try await phone.journal.getDoseById("food:m1:caffeine")?.takenAtEpochSec == at(sunday, 10))
    try await phone.save(meal("m1", "Decaf coffee", at: at(sunday, 10), grams: 100))
    try await phone.delete("m2")
    #expect(try await phone.doses().isEmpty)
    // Put back by an Undo, the meal gives its dose again.
    try await phone.save(meal("m2", "Pale ale", at: at(sunday, 19), alcohol: 14))
    #expect(try await phone.doses() == ["food:m2:ethanol 14.0 g"])
}

@Test func whatTheUserDidToADoseStays() async throws {
    let phone = try await Phone(), journal = phone.journal
    for (k, id) in ["edited", "noted", "deleted"].enumerated() { try await phone.save(meal(id, "Filter coffee", at: at(sunday, 8 + 2 * Int64(k)))) }
    var edited = try #require(try await journal.getDoseById("food:edited:caffeine"))
    edited.doseAmount = 150
    edited.doseMg = 150
    try await journal.updateDose(edited)
    try await journal.insertDoseNote(try DoseSessionNote(id: "n", doseId: "food:noted:caffeine", recordedAtEpochSec: at(sunday, 11), text: "Jittery"))
    #expect(try await journal.deleteDose("food:deleted:caffeine"))
    let kept = ["food:edited:caffeine 150.0 mg", "food:noted:caffeine 80.0 mg"]
    try await phone.read()
    #expect(try await phone.doses() == kept)

    // The meals change, and then they are gone without the user removing them, as after a restore. What was edited or has a note
    // stays, and what was deleted does not come back.
    for id in ["edited", "noted", "deleted"] { try await phone.save(meal(id, "Filter coffee", at: at(sunday, 9), grams: 400)) }
    #expect(try await phone.doses() == kept)
    _ = try await phone.meals.deleteFoodLogEntries(ids: ["edited", "noted", "deleted"])
    try await phone.read()
    #expect(try await phone.doses() == kept)
    #expect(try await journal.getDoseNotes("food:noted:caffeine").count == 1)
}

/// The user removes a meal: its doses go with it, whatever was done to them, and Undo brings all of it back as it was. The app can
/// also stop when the meal is gone and its doses are not.
@Test(arguments: [false, true]) func aRemovedMealTakesItsDosesAndUndoBringsBothBack(stopsHalfWay: Bool) async throws {
    let phone = try await Phone(), journal = phone.journal, now = at(sunday, 21) * 1_000
    try await phone.save(meal("m", "Irish coffee", at: at(sunday, 9), alcohol: 14))
    try await phone.save(meal("other", "Filter coffee", at: at(sunday, 15)))
    var edited = try #require(try await journal.getDoseById("food:m:caffeine"))
    (edited.doseAmount, edited.doseMg) = (150, 150)
    try await journal.updateDose(edited)
    try await journal.insertDoseNote(try DoseSessionNote(id: "n", doseId: edited.id, recordedAtEpochSec: at(sunday, 11), text: "Jittery"))
    try await phone.read()
    let meals = try await phone.meals.foodLogEntries(from: sunday.description, to: sunday.description)
    let doses = try await journal.listAllDoses(), notes = try await journal.listAllDoseNotes()
    #expect(try await phone.doses() == ["food:m:caffeine 150.0 mg", "food:m:ethanol 14.0 g", "food:other:caffeine 80.0 mg"])

    if stopsHalfWay {
        let food = String(decoding: try JSONEncoder().encode(meals.filter { $0.id == "m" }), as: UTF8.self)
        _ = try await PendingFoodWrite().begin(journal, days: [sunday.description], food: food)
        _ = try await phone.meals.deleteFoodLogEntries(ids: ["m"])
        try await phone.read()
    } else {
        try await phone.delete("m")
    }
    let removal = try #require(try await journal.mealRemovals(nowMs: now).first)
    #expect(removal.sentence == "Deleted Irish coffee, Sun 8 Mar, 09:00. 150 mg Caffeine and 14 g Ethanol (Alcohol) went with it")
    try await phone.read()
    #expect(try await phone.doses() == ["food:other:caffeine 80.0 mg"])
    #expect(try await journal.listAllDoseNotes().isEmpty)
    #expect(try await phone.meals.foodLogEntry(id: "m") == nil)

    #expect(try await MealDoses.putBack(removal.id, meals: phone.meals, journal: journal, zone: perth, nowMs: now + 60_000) == .done)
    #expect(try await phone.meals.foodLogEntries(from: sunday.description, to: sunday.description) == meals)
    #expect(try await phone.read() == 0)
    #expect(try await journal.listAllDoses() == doses)
    #expect(try await journal.listAllDoseNotes() == notes)
    #expect(try await journal.recoveries().isEmpty)
    #expect(try await MealDoses.putBack(removal.id, meals: phone.meals, journal: journal, zone: perth, nowMs: now + 61_000) == .notFound)
}

/// 120 mg logged at 09:10 and a coffee at 09:00 that gives another amount: one of the two is counted, and the answer says which.
@Test func aMealNamesTheLoggedDoseThatStandsForItsOwn() async throws {
    let phone = try await Phone()
    func standIns() async throws -> [MealDoseStandIn] {
        try await MealDoses.standIns(on: sunday, meals: phone.meals, journal: phone.journal, zone: perth)
    }
    try await phone.save(meal("m", "Filter coffee", at: at(sunday, 9)))
    let given = try #require(try await phone.journal.listAllDoses().first)
    #expect(try await standIns().isEmpty)

    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9, 10))
    try await phone.read()
    #expect(try await phone.doses() == ["typed 120.0 mg"])
    let one = try #require(try await standIns().first)
    #expect(one.mealId == "m" && one.doseId == "typed" && one.compoundId == "caffeine")
    #expect(one.sentence == "\(DoseQuantity(given.doseAmount, given.doseUnit).exactText) Caffeine from this meal is not counted. 120 mg Caffeine, logged for 09:10, stands for it")

    // Without it the meal gives its own again, and a dose of the meal that the user deleted is not one that another stands for.
    #expect(try await phone.journal.deleteDoseForUndo("typed", operationId: "undo-typed", journalOnly: false))
    try await phone.read()
    #expect(try await phone.doses().count == 1)
    #expect(try await standIns().isEmpty)
    #expect(try await phone.journal.deleteDose(given.id))
    try await phone.logTyped("again", mg: 120, at: at(sunday, 9, 10))
    #expect(try await standIns().isEmpty)
}

/// The Undo of a log is not a removal: the meal, its doses and the one typed with it go, and no start offers them again. The app can
/// also stop when the meal is gone and its doses are not.
@Test(arguments: [false, true]) func aLogThatIsTakenBackIsNotOfferedAgain(stopsHalfWay: Bool) async throws {
    let phone = try await Phone(), journal = phone.journal, now = at(sunday, 21) * 1_000
    let irish = meal("m", "Irish coffee", at: at(sunday, 9), alcohol: 14)
    try await phone.save(irish)
    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
    try await phone.save(meal("other", "Filter coffee", at: at(sunday, 15)))
    #expect(try await phone.doses() == ["food:m:ethanol 14.0 g", "food:other:caffeine 80.0 mg", "typed 120.0 mg"])
    if stopsHalfWay {
        let food = String(decoding: try JSONEncoder().encode([irish]), as: UTF8.self)
        _ = try await PendingFoodWrite().begin(journal, days: [sunday.description], food: food, isTakenBack: true, typed: ["typed"])
        _ = try await phone.meals.deleteFoodLogEntries(ids: ["m"])
    } else {
        let taken = try await phone.takeBack("m", typed: ["typed"])
        #expect(taken.answer == .done && taken.entries.map(\.id) == ["m"] && taken.isSettled)
    }
    // The app starts.
    _ = try await MealDoses.settle(meals: phone.meals, journal: journal, zone: perth)
    #expect(try await phone.doses() == ["food:other:caffeine 80.0 mg"])
    #expect(try await journal.mealRemovals(nowMs: now).isEmpty)
    #expect(try await journal.undoable(nowMs: now).isEmpty)
    #expect(try await journal.recoveries().isEmpty)
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .notFound)
}

/// The app can also stop before the meal went. Then nothing was taken back, and the typed dose stays with its meal.
@Test func aTakeBackThatStoppedBeforeTheMealWentChangesNothing() async throws {
    let phone = try await Phone(), porridge = meal("m", "Oat porridge", at: at(sunday, 9))
    try await phone.save(porridge)
    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
    let food = String(decoding: try JSONEncoder().encode([porridge]), as: UTF8.self)
    _ = try await PendingFoodWrite().begin(phone.journal, days: [sunday.description], food: food, isTakenBack: true, typed: ["typed"])
    for _ in 0..<2 { _ = try await MealDoses.settle(meals: phone.meals, journal: phone.journal, zone: perth) }
    #expect(try await phone.meals.foodLogEntry(id: "m") != nil)
    #expect(try await phone.doses() == ["typed 120.0 mg"])
    #expect(try await phone.journal.recoveries().isEmpty)

    // The user undoes the caffeine by itself first, and then the meal. There is nothing left that this would lose.
    #expect(try await phone.journal.deleteDoseForUndo("typed", operationId: "undo-1", journalOnly: false))
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .done)
    #expect(try await phone.meals.foodLogEntry(id: "m") == nil)
}

/// The Undo of a log takes back all that one tap saved, or nothing. What the user did since to a dose that the meal gave, or to the
/// caffeine typed with it, would be lost, so it has to be undone first.
@Test(arguments: ["edit", "delete", "note"], [false, true])
func aDoseTouchedSinceKeepsTheWholeActFromBeingTakenBack(touch: String, isTyped: Bool) async throws {
    let phone = try await Phone(), journal = phone.journal, now = at(sunday, 21) * 1_000, id = isTyped ? "typed" : "food:m:ethanol"
    try await phone.save(meal("m", "Irish coffee", at: at(sunday, 9), alcohol: 14))
    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
    try await phone.read()
    #expect(try await phone.doses() == ["food:m:ethanol 14.0 g", "typed 120.0 mg"])
    var dose = try #require(try await journal.getDoseById(id))
    switch touch {
    case "edit":
        dose.takenAtEpochSec += 600
        try await journal.updateDose(dose)
    case "delete": #expect(try await journal.deleteDose(id))
    default: try await journal.insertDoseNote(try DoseSessionNote(id: "n", doseId: id, recordedAtEpochSec: at(sunday, 11), text: "Jittery"))
    }
    let doses = try await journal.listAllDoses(), notes = try await journal.listAllDoseNotes()
    let refused = try await phone.takeBack("m", typed: ["typed"])
    if case .changedSince(_, let name, _) = refused.answer { #expect(name.contains(isTyped ? "Caffeine" : "Ethanol")) } else { Issue.record("\(refused.answer)") }
    #expect(refused.entries.isEmpty)
    #expect(try await phone.meals.foodLogEntry(id: "m") != nil)
    #expect(try await journal.listAllDoses() == doses)
    #expect(try await journal.listAllDoseNotes() == notes)

    let last = try #require(try await journal.undoable(nowMs: now).first)
    #expect(try await journal.undo(operationId: last.id, nowMs: now) == .done)
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .done)
    #expect(try await phone.doses().isEmpty)
}

/// A dose that cannot be read never goes, so an act with one in it is not taken back at all, and the answer says why.
@Test(arguments: [false, true]) func aDoseThatCannotBeReadKeepsTheWholeActFromBeingTakenBack(isTyped: Bool) async throws {
    let phone = try await Phone(), now = at(sunday, 21) * 1_000, id = isTyped ? "typed" : "food:m:ethanol"
    try await phone.save(meal("m", "Irish coffee", at: at(sunday, 9), alcohol: 14))
    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
    try await phone.read()
    try await phone.cutOff(id)
    let doses = try await phone.journal.listAllDoses()
    #expect(doses.map(\.id).sorted() == ["food:m:ethanol", "typed"])
    let inTheWay = UndoAnswer.changedSince(kind: "dose.logged", name: GooseFormatter.unreadableDose, atMs: at(sunday, 9) * 1_000)
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == inTheWay)
    #expect(try await phone.meals.foodLogEntry(id: "m") != nil)
    // The Undo of the typed dose by itself gives the same answer.
    if isTyped, let last = try await phone.journal.undoable(nowMs: now).first {
        #expect(try await phone.journal.undo(operationId: last.id, nowMs: now) == inTheWay)
    }
    #expect(try await phone.journal.listAllDoses() == doses)
}

/// It is there, so its meal gives no second one, and it stays with its notes when the user removes the meal. The notice says so.
@Test func aDoseThatCannotBeReadStaysWhateverBecomesOfItsMeal() async throws {
    let phone = try await Phone(), journal = phone.journal, now = at(sunday, 21) * 1_000, id = "food:m:caffeine"
    try await phone.save(meal("m", "Filter coffee", at: at(sunday, 9)))
    try await journal.insertDoseNote(try DoseSessionNote(id: "n", doseId: id, recordedAtEpochSec: at(sunday, 11), text: "Jittery"))
    try await phone.cutOff(id)
    let doses = try await journal.listAllDoses()
    #expect(doses.map(\.id) == [id])
    #expect(try await phone.save(meal("m", "Filter coffee", at: at(sunday, 15), grams: 400)))
    #expect(try await journal.listAllDoses() == doses)

    let removal = try #require(try await phone.delete("m"))
    #expect(removal.sentence.hasSuffix(". 1 logged dose stays"), "\(removal.sentence)")
    try await phone.read()
    #expect(try await journal.listAllDoses() == doses)
    #expect(try await journal.getDoseNotes(id).map(\.id) == ["n"])
    #expect(try await MealDoses.putBack(removal.id, meals: phone.meals, journal: journal, zone: perth, nowMs: now) == .done)
    #expect(try await phone.meals.foodLogEntry(id: "m") != nil)
    #expect(try await journal.listAllDoses() == doses)
}

/// The meal of the act can be what was deleted. It has an Undo of its own, and the caffeine typed with it stays until then.
@Test func aMealDeletedSinceKeepsTheDoseTypedWithIt() async throws {
    let phone = try await Phone(), now = at(sunday, 21) * 1_000
    try await phone.save(meal("m", "Oat porridge", at: at(sunday, 9)))
    try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
    let removal = try #require(try await phone.delete("m"))
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .changedSince(kind: "meal.deleted", name: "Oat porridge", atMs: now))
    #expect(try await phone.doses() == ["typed 120.0 mg"])
    #expect(try await MealDoses.putBack(removal.id, meals: phone.meals, journal: phone.journal, zone: perth, nowMs: now) == .done)
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .done)
    #expect(try await phone.doses().isEmpty)
}

@Test func aTypedDoseNearTheMealIsThatMealsDose() async throws {
    let phone = try await Phone()
    try await phone.save(meal("m", "Filter coffee", at: at(sunday, 9)))
    try await phone.journal.logDose(try DoseEvent("typed", "caffeine", "Caffeine", 120, at(sunday, 9, 30), 5.5))
    try await phone.read()
    #expect(try await phone.doses() == ["typed 120.0 mg"])
    // A minute further away it is another dose.
    try await phone.save(meal("m", "Filter coffee", at: at(sunday, 8, 59)))
    #expect(try await phone.doses() == ["food:m:caffeine 80.0 mg", "typed 120.0 mg"])
}

/// The app can stop after the days were left in the journal, and after the meal was written. The next run needs neither the page
/// nor the day that was open.
@Test(arguments: [false, true]) func aStopBetweenTheTwoStoresIsFinishedByTheNextRun(mealWasWritten: Bool) async throws {
    let phone = try await Phone(), stopped = PendingFoodWrite()
    try await phone.save(meal("before", "Filter coffee", at: at(sunday, 7)))
    try await phone.read()
    _ = try await stopped.begin(phone.journal, days: [sunday.description])
    if mealWasWritten {
        try await phone.meals.saveFoodLogEntries([meal("m", "Espresso", at: at(sunday, 9), grams: 30)])
        _ = try await phone.meals.deleteFoodLogEntries(ids: ["before"])
    }
    let changed = try await MealDoses.settle(meals: phone.meals, journal: phone.journal, zone: perth)
    #expect(changed == (mealWasWritten ? 2 : 0))
    #expect(try await phone.doses().map { $0.split(separator: " ")[0] } == [mealWasWritten ? "food:m:caffeine" : "food:before:caffeine"])
    #expect(try await phone.journal.recoveries().isEmpty)
    #expect(try await MealDoses.settle(meals: phone.meals, journal: phone.journal, zone: perth) == 0)
}

/// doses-108: a meal and the dose typed on its form are one save. The app stops after the meal, and the next run stores the dose, once.
/// When the meal was not saved, neither is the dose.
@Test(arguments: [false, true]) func aStopBetweenAMealAndItsTypedDoseLosesNeither(mealWasWritten: Bool) async throws {
    let phone = try await Phone(), stopped = PendingFoodWrite()
    let dose = try DoseEvent("typed", "caffeine", "Caffeine", 120, at(sunday, 9), 5.5)
    let typed = TypedMealDose(dose, mealId: "m", tapMs: at(sunday, 21) * 1_000)
    _ = try await stopped.begin(phone.journal, days: [sunday.description], toStore: typed)
    if mealWasWritten { try await phone.meals.saveFoodLogEntries([meal("m", "Oat porridge", at: at(sunday, 9))]) }
    _ = try await MealDoses.settle(meals: phone.meals, journal: phone.journal, zone: perth)
    #expect(try await phone.doses() == (mealWasWritten ? ["typed 120.0 mg"] : []))
    #expect(try await phone.journal.mealRows().isEmpty)
    #expect(try await MealDoses.settle(meals: phone.meals, journal: phone.journal, zone: perth) == 0)
}

/// With no stop the one call saves both, the same save again adds nothing, and the Undo of the log takes both.
@Test func aMealAndItsTypedDoseAreOneSave() async throws {
    let phone = try await Phone(), meals = phone.meals, porridge = meal("m", "Oat porridge", at: at(sunday, 9))
    let typed = TypedMealDose(try DoseEvent("typed", "caffeine", "Caffeine", 120, at(sunday, 9), 5.5), mealId: "m", tapMs: at(sunday, 21) * 1_000)
    for _ in 0..<2 {
        _ = try await MealDoses.change([porridge.day], ids: ["m"], typed: typed, meals: meals, journal: phone.journal, zone: perth) {
            try await meals.saveFoodLogEntries([porridge])
        }
        try await phone.logTyped("typed", mg: 120, at: at(sunday, 9))
        #expect(try await phone.doses() == ["typed 120.0 mg"])
    }
    #expect(try await phone.takeBack("m", typed: ["typed"]).answer == .done)
    #expect(try await phone.doses().isEmpty)
}

/// doses-123: a meal whose row cannot be read is not a deleted one, so the dose it gave stays.
@Test func aMealThatCannotBeReadKeepsItsDose() async throws {
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("meal-doses-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    let mealsPath = folder.appendingPathComponent("meals.sqlite").path
    var phone = try await Phone(mealsPath: mealsPath)
    defer {
        try? phone.meals.close()
        try? FileManager.default.removeItem(at: folder)
    }
    try await phone.save(meal("m", "Filter coffee", at: at(sunday, 9)))
    try phone.meals.close()
    do {
        let fixture: any DatabaseWriter = try DatabaseQueue(path: mealsPath)
        defer { try? fixture.close() }
        try await fixture.write { db in try db.execute(sql: "UPDATE foodLogEntry SET origin = 'tomorrow' WHERE id = 'm'") }
    }
    phone.meals = try await WhoopStore(path: mealsPath)
    #expect(try await phone.read() == 0)
    #expect(try await phone.doses() == ["food:m:caffeine 80.0 mg"])
}

/// A coffee at 01:00 is filed under the evening before on the iPhone. The day its time falls on must not take its dose away.
@Test func aMealAfterMidnightKeepsItsDoseWhicheverDayIsRead() async throws {
    let phone = try await Phone(), monday = sunday.plusDays(1)
    try await phone.save(meal("late", "Black tea", at: at(monday, 1), on: sunday))
    let one = try await phone.doses()
    #expect(one.count == 1)
    for day in [monday, sunday, monday.plusDays(4), monday] {
        try await phone.read(day)
        #expect(try await phone.doses() == one)
    }
}

/// An iPhone's journal from before the rule, one that Android filled, and one that came as text without its meals.
@Test func anOlderJournalIsWorkedOutOnceAndNothingIsMadeTwice() async throws {
    let phone = try await Phone(), january = sunday.plusDays(-60)
    try await phone.meals.saveFoodLogEntries([meal("old", "Filter coffee", at: at(january, 9), on: january), meal("m", "Filter coffee", at: at(sunday, 9))])
    // Android's own, as it stored it: the id is the meal and the compound.
    try await phone.journal.logDose(try DoseEvent(
        "food:m:caffeine", "caffeine", "Caffeine", 80, at(sunday, 9), 5.5, doseAmount: 80, doseUnit: .mg, note: "Estimated",
        sourceKind: .foodLogEstimated, externalRefId: "food:m:caffeine"))
    let foreign = try DoseEvent("food:x:ethanol", "ethanol", "Ethanol (Alcohol)", 12_000, at(sunday, 20), 0, doseAmount: 12, doseUnit: .g,
                                note: "Imported", sourceKind: .foodLogMeasured, externalRefId: "food:x:ethanol")
    try await phone.journal.logDose(foreign)
    try await phone.journal.saveRecovery(BiohackStoreConstants.unresolvedFoodPrefix + "food:x:ethanol", payload: #"{"kind":"unresolvedFood"}"#)

    #expect(try await phone.read() == 1)
    let all = ["food:m:caffeine 80.0 mg", "food:old:caffeine 80.0 mg", "food:x:ethanol 12.0 g"]
    #expect(try await phone.doses() == all)
    #expect(try await phone.read() == 0)

    // The mark goes once the meal is on this phone, and from then on the dose goes with the meal.
    try await phone.save(meal("x", "Red wine", at: at(sunday, 20), alcohol: 12))
    #expect(try await phone.journal.recoveries().isEmpty)
    #expect(try await phone.doses() == all)
    try await phone.delete("x")
    #expect(try await phone.doses() == Array(all.dropLast()))
}

@Test func aMealIsSavedWhenTheJournalIsShut() async throws {
    let phone = try await Phone(), store = phone.meals, coffee = meal("m", "Filter coffee", at: at(sunday, 9))
    let change = try await MealDoses.change([coffee.day], meals: phone.meals, journal: nil, zone: perth) { try await store.saveFoodLogEntries([coffee]) }
    #expect(change.value && !change.isSettled)
    #expect(try await phone.doses().isEmpty)
    #expect(try await phone.read() == 1)
}
