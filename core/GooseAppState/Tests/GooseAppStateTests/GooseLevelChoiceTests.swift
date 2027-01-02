import Testing
@testable import GooseAppState
import GooseBiohack

// Which curves one plot draws, on the sample person's evening with six compounds and on curves made for one rule each.

@Test func sixCompoundsWithFourColoursGiveTheCurvesTheFileSays() async throws {
    let person = try await SamplePerson()
    let scenario = try #require(person.at("scenarios", "sixOnBoard") as? [String: Any])
    let now = "2026-12-22T21:00"
    for dose in try #require(scenario["add"] as? [[String: Any]]) {
        _ = try await person.save(try await person.make(
            try #require(dose["compound"] as? String), try #require(dose["amount"] as? Double), .mg,
            taken: try #require(dose["at"] as? String), now: now, route: .oral).get())
    }
    let day = DoseDueSlots.logicalDayWindow(PkLocalDate(iso: "2026-12-22")!, zone: SamplePerson.perth)
    let channels = try TodaySnapshot.allRankedStreamChannels(
        doses: try await person.journal.listAllDoses().map { try $0.toPkDoseInput() }, meals: [], windowStart: day.start, windowEnd: day.end,
        customCompounds: try await person.journal.listCustomCompounds(),
        compoundPlaces: try await person.journal.compoundPlaces()).map(\.channel)
    let choice = GooseLevelChoice(channels, windowStart: day.start, windowEnd: day.end, moment: SamplePerson.at(now), figure: "caffeine")
    #expect(choice.drawn.map(\.compoundId) == scenario["drawn"] as? [String])
    // The file names these two in another order. The rule puts the higher share first.
    #expect(Set(choice.notDrawn.map(\.compoundId)) == Set(try #require(scenario["notDrawn"] as? [String])))
    #expect(choice.notDrawn.map(\.compoundId) == ["l_theanine", "semaglutide_sc"])
}

private func chosen(_ curves: [(id: String, slot: Int, samples: Float32Samples)], at moment: Int64?, figure: String? = nil) -> GooseLevelChoice {
    GooseLevelChoice(curves.map {
        GooseLevelChoice.Curve(compoundId: $0.id, slot: $0.slot, samples: $0.samples, windowStart: 0, windowEnd: 100, moment: moment)
    }, figure: figure)
}

@Test func theMomentDecidesAndAPastDayGoesByItsHighest() {
    let curves: [(id: String, slot: Int, samples: Float32Samples)] = [
        ("early", 1, [0.9, 0.4, 0.1]), ("steady", 2, [0.5, 0.5, 0.5]), ("late", 0, [0.1, 0.4, 0.9]),
    ]
    #expect(chosen(curves, at: 0).drawn.map(\.compoundId) == ["early", "steady", "late"])
    #expect(chosen(curves, at: 90).drawn.map(\.compoundId) == ["late", "steady", "early"])
    // Both reach the same height, so the lower place goes first.
    #expect(chosen(curves, at: nil).drawn.map(\.compoundId) == ["late", "early", "steady"])
}

@Test func theFigureKeepsItsCurveAndNoColourIsDrawnTwice() {
    // The slots 0 and 4 have one colour, and so have 1 and 5.
    let curves: [(id: String, slot: Int, samples: Float32Samples)] = [
        ("a", 0, [0.9, 0.9]), ("b", 1, [0.8, 0.8]), ("c", 2, [0.7, 0.7]), ("e", 4, [0.2, 0.2]), ("f", 5, [0.6, 0.6]),
    ]
    let plain = chosen(curves, at: 50)
    #expect(plain.drawn.map(\.compoundId) == ["a", "b", "c"] && plain.notDrawn.map(\.compoundId) == ["f", "e"])
    let about = chosen(curves, at: 50, figure: "e")
    #expect(about.drawn.map(\.compoundId) == ["e", "b", "c"] && about.notDrawn.map(\.compoundId) == ["a", "f"])
    #expect(chosen(curves, at: 50, figure: "never_logged") == plain)
}
