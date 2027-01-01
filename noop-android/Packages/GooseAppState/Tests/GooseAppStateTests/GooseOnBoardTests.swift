import Testing
@testable import GooseAppState
import GooseBiohack

// What is on board has one answer, for every page on both phones (SHARED-044).

private func board(_ person: SamplePerson, at moment: String) async throws -> GooseOnBoard {
    try GooseOnBoard.at(SamplePerson.at(moment), doses: try await person.journal.listAllDoses().map { try $0.toPkDoseInput() }, meals: [],
                        zone: SamplePerson.perth, customCompounds: try await person.journal.listCustomCompounds())
}

@Test func theSamplePersonHasTheCompoundsOnBoardThatTheFileGivesALevel() async throws {
    let person = try await SamplePerson()
    // Not L-Theanine, from two weeks ago, and not melatonin, which is due and was never taken.
    let evening = try await board(person, at: "2026-12-22T21:00")
    let levels = try #require(person.at("expected", "levelNow") as? [String: Double])
    #expect(Set(evening.compoundIds) == Set(levels.keys) && evening.count == 4 && evening.almostGoneIds.isEmpty)
    #expect(evening.withoutLevelIds == ["magnesium_glycinate"])
    // The evening before: what is left of Saturday's doses is named, and does not count.
    let monday = try await board(person, at: "2026-12-21T23:00")
    let left = try #require(person.at("expected", "levelMondayBed") as? [String: Double])
    #expect(Set(monday.compoundIds) == Set(left.keys) && monday.almostGoneIds == ["ashwagandha", "caffeine"])
    #expect(try await board(person, at: "2026-11-01T12:00").compoundIds.isEmpty)
}

private let taken: Int64 = 1_772_971_200  // 2026-03-08 12:00 UTC
private let hour: Int64 = 3_600

private func dose(_ compound: String, _ amount: Double, _ unit: DoseUnit = .mg, at moment: Int64 = taken) throws -> PkDoseInput {
    try PkDoseInput(id: "\(compound)-\(moment)", compoundId: compound, quantity: DoseQuantity(amount, unit), takenAtEpochSec: moment)
}

private func isOnBoard(_ doses: [PkDoseInput], after hours: Double) throws -> Bool {
    try !GooseOnBoard.at(taken + Int64(hours * Double(hour)), doses: doses, meals: [], zone: .utc).compoundIds.isEmpty
}

@Test func aCompoundLeavesTheListUnderOneHundredthOfItsLastDose() throws {
    let coffee = [try dose("caffeine", 100)]
    // From its first trace, before the level has reached anything, to 1% of its peak: a day later there are still 4%.
    #expect(try isOnBoard(coffee, after: 1.0 / 60) && isOnBoard(coffee, after: 24) && isOnBoard(coffee, after: 36))
    #expect(try !isOnBoard(coffee, after: 38))
    #expect(try isOnBoard([try dose("semaglutide_sc", 0.5)], after: 21 * 24))
    #expect(try !isOnBoard([try dose("ethanol", 28_000)], after: 14))
    // The last dose decides, and not the largest one of the day.
    let small = [try dose("caffeine", 400), try dose("caffeine", 5, at: taken + 30 * hour)]
    #expect(try isOnBoard(small, after: 40) && !isOnBoard([small[0]], after: 40))
}

/// A compound with a level and a dose that cannot be used says so on its row; one whose doses can none of them be used is
/// named once, in `withoutLevelIds`, and has no row at all.
@Test func aCompoundIsNamedOnceAndNotTwoWays() throws {
    let coffee = try dose("caffeine", 100), noStrength = try dose("caffeine", 2, .ml, at: taken + hour)
    let board = try GooseOnBoard.at(taken + 2 * hour, doses: [coffee, noStrength], meals: [], zone: .utc)
    #expect(board.compoundIds == ["caffeine"] && board.withoutLevelIds.isEmpty)
    let left = try #require(board.dosesLeftOut["caffeine"])
    #expect(left.count == 1 && left.withoutStrength == 1 && left.text == "1 dose left out, in mL of unknown strength")

    // Nobody can give this one a level: it is in `withoutLevelIds`, and never twice.
    let alone = try GooseOnBoard.at(taken + 2 * hour, doses: [noStrength], meals: [], zone: .utc)
    #expect(alone.compoundIds.isEmpty && alone.withoutLevelIds == ["caffeine"] && alone.dosesLeftOut.isEmpty)

    // Every dose can be used: no row says anything was left out.
    #expect(try GooseOnBoard.at(taken + hour, doses: [coffee], meals: [], zone: .utc).dosesLeftOut.isEmpty)
}

@Test func whatHasNoLevelIsNamedAndNeverZero() throws {
    let noStrength = try dose("caffeine", 2, .ml), creatine = try dose("creatine_monohydrate", 5, .g), stranger = try dose("nobody_knows", 1)
    let board = try GooseOnBoard.at(taken + hour, doses: [noStrength, creatine, stranger], meals: [], zone: .utc)
    #expect(board.compoundIds.isEmpty && Set(board.withoutLevelIds) == ["caffeine", "creatine_monohydrate", "nobody_knows"])
    // One that has a level from another dose is on board.
    let both = try GooseOnBoard.at(taken + hour, doses: [noStrength, try dose("caffeine", 100)], meals: [], zone: .utc)
    #expect(both.compoundIds == ["caffeine"] && both.withoutLevelIds.isEmpty)
    // Yesterday's is not today's.
    #expect(try GooseOnBoard.at(taken + 24 * hour, doses: [creatine], meals: [], zone: .utc).withoutLevelIds.isEmpty)
}
