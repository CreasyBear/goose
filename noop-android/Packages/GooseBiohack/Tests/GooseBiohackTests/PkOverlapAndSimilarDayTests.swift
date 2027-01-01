import Foundation
@testable import GooseBiohack
import Testing

// Ports of `PkOverlapNotesTest` and `PkSimilarDayMatcherTest`.

private let overlapBase: Int64 = 1_764_547_200  // 2026-12-01 00:00:00 UTC
private func h(_ hours: Int64) -> Int64 { overlapBase + hours * 3_600 }

private func window(_ spec: PkCompoundSpec, _ route: Route, taken: Int64, start: Int64, end: Int64) throws -> PkActiveCompoundWindow {
    try PkActiveCompoundWindow(compoundId: spec.id, compoundName: spec.name, route: route, takenAtEpochSec: taken,
                               activeStartEpochSec: start, activeEndEpochSec: end)
}

@Test func glp1DuringAnOralDoseEmitsTheGastricEmptyingNote() throws {
    let notes = PkOverlapNotes.findOverlaps([
        try window(PkCompoundCatalog.tirzepatideSC, .subcutaneous, taken: h(-48), start: h(0), end: h(24)),
        try window(PkCompoundCatalog.caffeine, .oral, taken: h(8), start: h(8), end: h(18)),
    ])
    #expect(notes.count == 1)
    let n = try #require(notes.first)
    #expect(n.kind == .glp1OralAbsorptionTiming)
    #expect(n.headline == "GLP-1 peak window delays gastric emptying (oral absorption timing)")
    #expect(Set(n.compoundIds).isSuperset(of: ["tirzepatide_sc", "caffeine"]))
    #expect(n.compoundIds == ["caffeine", "tirzepatide_sc"])
    #expect(n.citation.contains("FDA DailyMed"))
    // Bounded to the 4 h oral absorption window.
    #expect(n.overlapStartEpochSec == h(8) && n.overlapEndEpochSec == h(12))
}

@Test func twoStimulantsNearBedtimeEmitThePreSleepNoteOnlyInsideSixHours() throws {
    let bedtime = h(23)
    var caf = try window(PkCompoundCatalog.caffeine, .oral, taken: h(16), start: h(16), end: h(22))
    var nic = try window(PkCompoundCatalog.nicotineBuccal, .buccal, taken: h(18), start: h(18), end: h(21))
    let notes = PkOverlapNotes.findOverlaps([caf, nic], bedtimeEpochSec: bedtime)
    #expect(notes.count == 1)
    #expect(notes.first?.kind == .multipleStimulantsPreSleep)
    #expect(notes.first?.headline == "Multiple active stimulants near sleep window")
    #expect(notes.first?.compoundIds == ["caffeine", "nicotine_buccal"])
    #expect(notes.first?.detail.hasPrefix("Caffeine & Nicotine") == true)
    (caf.takenAtEpochSec, caf.activeStartEpochSec, caf.activeEndEpochSec) = (h(6), h(6), h(14))
    (nic.takenAtEpochSec, nic.activeStartEpochSec, nic.activeEndEpochSec) = (h(8), h(8), h(12))
    #expect(PkOverlapNotes.findOverlaps([caf, nic], bedtimeEpochSec: bedtime).isEmpty)
}

@Test func ethanolWithACnsActiveCompoundEmitsAnObservationalNote() throws {
    let eth = try window(PkCompoundCatalog.ethanol, .oral, taken: h(20), start: h(20), end: h(25))
    var caf = try window(PkCompoundCatalog.caffeine, .oral, taken: h(16), start: h(16), end: h(23))
    let notes = PkOverlapNotes.findOverlaps([eth, caf])
    #expect(notes.count == 1)
    let n = try #require(notes.first)
    #expect(n.kind == .ethanolCnsActiveOverlap && n.headline.contains("Alcohol") && n.headline.contains("Caffeine"))
    #expect(n.overlapStartEpochSec == h(20) && n.overlapEndEpochSec == h(23))
    #expect(n.compoundIds == ["caffeine", "ethanol"])
    let combined = "\(n.headline) \(n.detail) \(PkOverlapNotes.observationalFooter)".lowercased()
    for phrase in ["avoid", "do not take", "consult your doctor", "dangerous", "safe to drive", "tripsit"] { #expect(!combined.contains(phrase)) }
    (caf.takenAtEpochSec, caf.activeStartEpochSec, caf.activeEndEpochSec) = (h(7), h(7), h(15))
    #expect(PkOverlapNotes.findOverlaps([eth, caf]).isEmpty)
    #expect(throws: PkInvalidArgument.self) {
        try PkActiveCompoundWindow(compoundId: " ", compoundName: "x", route: .oral, takenAtEpochSec: 0, activeStartEpochSec: 0, activeEndEpochSec: 1)
    }
}

@Test func overlapsFromCurvesBuildWindowsFromSolvedCurvesAndUncoveredOralDoses() throws {
    let sema = try PkDoseInput(id: "s", compoundId: "semaglutide_sc", quantity: DoseQuantity(0.5, .mg), takenAtEpochSec: h(-24), route: .subcutaneous)
    let semaCurve = try PkEngine.evaluateCurve(compound: PkCompoundCatalog.semaglutideSC, doses: [sema], startEpochSec: h(0), endEpochSec: h(24))
    let events = [try DoseEvent("s", "semaglutide_sc", "Semaglutide", 0.5, h(-24), 168, route: .subcutaneous),
                  try DoseEvent("mg", "magnesium_glycinate", "Magnesium Glycinate", 200, h(8), 0)]
    let notes = try PkOverlapNotes.findOverlapsFromCurves(events, curvesByCompoundId: [("semaglutide_sc", semaCurve)])
    #expect(notes.map(\.kind) == [.glp1OralAbsorptionTiming])
    #expect(notes.first?.detail.hasPrefix("Sema SC active during oral Magnesium Bisglycinate window") == true)
}

// MARK: - Similar days

private let anchorDay = date(2026, 11, 20)
private func epochOn(_ daysBefore: Int64, _ hour: Int, _ minute: Int) -> Int64 { anchorDay.plusDays(-daysBefore).at(hour, minute, .utc) }
private func dayIso(_ daysBefore: Int64) -> String { anchorDay.plusDays(-daysBefore).description }
private func outcome(_ daysBefore: Int64, confounders: Set<String> = []) throws -> PkDayBodyOutcome {
    try PkDayBodyOutcome(dayIso: dayIso(daysBefore), sleepPerfPct: 78, asleepMinutes: 430, deepMinutes: 60, remMinutes: 95,
                         restingHrBpm: 54, hrvMs: 62, recoveryPct: 70, dayStrain: 11, rhrNadirOffsetHours: 3.5, confounders: confounders)
}
private func outcomes(_ days: [Int64], confounders: Set<String> = []) throws -> [String: PkDayBodyOutcome] {
    Dictionary(uniqueKeysWithValues: try days.map { (dayIso($0), try outcome($0, confounders: confounders)) })
}
private func caffeineDose(_ id: String, _ daysBefore: Int64, _ hour: Int, _ minute: Int, _ mg: Double) throws -> DoseEvent {
    try DoseEvent(id, "caffeine", "Caffeine", mg, epochOn(daysBefore, hour, minute), 5.5, doseAmount: mg, doseUnit: .mg)
}

@Test func acutePrimaryTierSuppressesFallbackOnlyWhenThreeOrMoreExist() throws {
    let target = try caffeineDose("target", 0, 15, 30, 100)
    let primaryOnly = try PkSimilarDayMatcher.findSimilarDays(
        targetDose: target,
        candidateDoses: [caffeineDose("p1", 3, 15, 15, 105), caffeineDose("p2", 7, 16, 0, 110), caffeineDose("p3", 12, 14, 10, 90),
                         caffeineDose("fb", 2, 12, 30, 100)],
        outcomesByDayIso: outcomes([3, 7, 12, 2]))
    #expect(primaryOnly.count == 3 && primaryOnly.allSatisfy { $0.matchTierLabel == "Similar dose & time" })
    #expect(!primaryOnly.contains { $0.referenceDose.id == "fb" })

    let broadened = try PkSimilarDayMatcher.findSimilarDays(
        targetDose: target,
        candidateDoses: [caffeineDose("p1", 4, 15, 0, 100), caffeineDose("fb1", 6, 12, 15, 100), caffeineDose("fb2", 9, 13, 0, 120),
                         caffeineDose("morn", 5, 11, 30, 100), caffeineDose("eve", 8, 17, 30, 100)],
        outcomesByDayIso: outcomes([4, 6, 9, 5, 8]))
    #expect(broadened.count == 3 && broadened[0].referenceDose.id == "p1" && broadened[0].matchTierLabel == "Similar dose & time")
    #expect(broadened.dropFirst().allSatisfy { $0.matchTierLabel == "Same afternoon window" })
    #expect(Set(broadened.map(\.referenceDose.id)) == ["p1", "fb1", "fb2"])
}

@Test func weeklyGlp1IsolatesTitrationStepsAndIgnoresTimeOfDay() throws {
    func tirz(_ id: String, _ daysBefore: Int64, _ hour: Int, _ mg: Double) throws -> DoseEvent {
        try DoseEvent(id, "tirzepatide_sc", "Tirzepatide (SC Weekly)", mg, epochOn(daysBefore, hour, 0), 120, doseAmount: mg, doseUnit: .mg, route: .subcutaneous)
    }
    let candidates = [try tirz("w_25a", 42, 8, 2.5), try tirz("w_25b", 35, 8, 2.5), try tirz("w_50a", 21, 20, 5), try tirz("w_50b", 14, 9, 5),
                      try tirz("w_50c", 7, 8, 5), try tirz("w_75", 28, 8, 7.5)]
    let outs = try outcomes([42, 35, 28, 21, 14, 7])
    let m5 = try PkSimilarDayMatcher.findSimilarDays(targetDose: tirz("t_cur", 0, 8, 5), candidateDoses: candidates, outcomesByDayIso: outs)
    #expect(m5.map(\.referenceDose.id) == ["w_50c", "w_50b", "w_50a"])
    #expect(m5.allSatisfy { $0.matchTierLabel == "Other 5 mg weeks" })
    let m25 = try PkSimilarDayMatcher.findSimilarDays(targetDose: tirz("t_25", 0, 8, 2.5), candidateDoses: candidates, outcomesByDayIso: outs)
    #expect(m25.map(\.referenceDose.id) == ["w_25b", "w_25a"])
    #expect(m25.allSatisfy { $0.matchTierLabel == "Other 2.5 mg weeks" })
}

@Test func ethanolUsesAFourteenGramToleranceAndResolvesTheAlias() throws {
    func drink(_ id: String, _ cid: String, _ daysBefore: Int64, _ grams: Double) throws -> DoseEvent {
        try DoseEvent(id, cid, "Ethanol (Alcohol)", grams * 1000, epochOn(daysBefore, 20, 0), 0, doseAmount: grams, doseUnit: .g)
    }
    let m = try PkSimilarDayMatcher.findSimilarDays(
        targetDose: drink("e_cur", "ethanol", 0, 28),
        candidateDoses: [drink("e_14g", "alcohol", 4, 14), drink("e_42g", "ethanol", 8, 42), drink("e_45g", "ethanol", 6, 45),
                         drink("e_10g", "ethanol", 5, 10), drink("e_28g", "ethanol", 10, 28)],
        outcomesByDayIso: outcomes([4, 5, 6, 8, 10], confounders: ["ALCOHOL"]))
    #expect(m.count == 3 && m[0].referenceDose.id == "e_28g")
    #expect(Set(m.map(\.referenceDose.id)) == ["e_28g", "e_14g", "e_42g"])
}

@Test func rankingTieBreaksByRecencyCapsAtFourAndDeduplicatesDays() throws {
    let target = try caffeineDose("t", 0, 10, 0, 100)
    let candidates = [
        try caffeineDose("same_day", 0, 9, 45, 100), try caffeineDose("tie_old", 30, 10, 0, 100), try caffeineDose("tie_mid", 15, 10, 0, 100),
        try caffeineDose("tie_new", 5, 10, 0, 100), try caffeineDose("d10_worse", 10, 11, 0, 125), try caffeineDose("d10_best", 10, 10, 5, 100),
        try caffeineDose("fifth", 180, 10, 30, 110), try caffeineDose("too_old", 181, 10, 0, 100), try caffeineDose("too_high", 2, 10, 0, 136),
        try DoseEvent("wrong_unit", "caffeine", "Caffeine", 100, epochOn(3, 10, 0), 5.5, doseAmount: 100, doseUnit: .iu),
    ]
    let outs = try outcomes([0, 2, 3, 5, 10, 15, 30, 180, 181])
    let m = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: candidates, outcomesByDayIso: outs)
    #expect(m.map(\.referenceDose.id) == ["tie_new", "tie_mid", "tie_old", "d10_best"])
    let edge = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: candidates.filter { ["fifth", "too_old"].contains($0.id) },
                                                       outcomesByDayIso: outs)
    #expect(edge.map(\.referenceDose.id) == ["fifth"])
}

@Test func emptyAndUnknownTargetsReturnNothing() throws {
    let target = try caffeineDose("t", 0, 16, 0, 100)
    #expect(try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: [], outcomesByDayIso: [:]).isEmpty)
    var unknown = target
    unknown.doseUnknown = true
    #expect(try PkSimilarDayMatcher.findSimilarDays(targetDose: unknown, candidateDoses: [caffeineDose("c1", 2, 16, 0, 100)],
                                                    outcomesByDayIso: outcomes([2])).isEmpty)
    // Zero-stats guard: no statistical verdict fields on the match or outcome types.
    let forbidden = ["pvalue", "p_value", "confidence", "ci_", "slope", "regression", "verdict", "forecast", "effect", "zscore"]
    let fields = Mirror(reflecting: try PkSimilarDayMatch(referenceDose: target, matchTierLabel: "", timeDiffMinutes: 0, doseDiffPct: 0,
                                                          outcome: outcome(1))).children.compactMap(\.label)
        + Mirror(reflecting: try outcome(1)).children.compactMap(\.label)
    for f in fields { for bad in forbidden { #expect(!f.lowercased().contains(bad)) } }
    expectInvalid { _ = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: [], outcomesByDayIso: [:], maxMatches: 0) }
}

@Test func primaryTierOutranksCloserDoseFallbacks() throws {
    let m = try PkSimilarDayMatcher.findSimilarDays(
        targetDose: caffeineDose("target", 0, 15, 30, 100),
        candidateDoses: [caffeineDose("prim_a", 10, 14, 15, 135), caffeineDose("prim_b", 12, 14, 10, 135), caffeineDose("fb_1", 1, 13, 50, 100),
                         caffeineDose("fb_2", 2, 13, 50, 100), caffeineDose("fb_3", 3, 13, 50, 100), caffeineDose("fb_4", 4, 13, 50, 100)],
        outcomesByDayIso: outcomes([1, 2, 3, 4, 10, 12]))
    #expect(m.map(\.referenceDose.id) == ["prim_a", "prim_b", "fb_1", "fb_2"])
    #expect(m.map(\.matchTierLabel) == ["Similar dose & time", "Similar dose & time", "Same afternoon window", "Same afternoon window"])
}

@Test func midnightWrapAndNonUtcZonesKeepLocalDaysApart() throws {
    let wrap = try PkSimilarDayMatcher.findSimilarDays(targetDose: caffeineDose("late_target", 0, 23, 30, 100),
                                                       candidateDoses: [caffeineDose("early_past", 2, 0, 15, 100)],
                                                       // 00:15 is of the evening before.
                                                       outcomesByDayIso: outcomes([3]), zone: .utc)
    #expect(wrap.count == 1 && wrap.first?.timeDiffMinutes == 45 && wrap.first?.matchTierLabel == "Similar dose & time")

    let la = zone("America/Los_Angeles")
    func laDose(_ id: String, _ day: PkLocalDate, _ hour: Int, _ minute: Int, _ mg: Double) throws -> DoseEvent {
        try DoseEvent(id, "caffeine", "Caffeine", mg, day.at(hour, minute, la), 5.5, doseAmount: mg, doseUnit: .mg)
    }
    let m = try PkSimilarDayMatcher.findSimilarDays(
        targetDose: laDose("la_target", date(2026, 11, 20), 20, 0, 100),
        candidateDoses: [laDose("la_same_day", date(2026, 11, 20), 19, 30, 100), laDose("la_prev_day", date(2026, 11, 19), 20, 15, 105)],
        outcomesByDayIso: ["2026-11-20": try PkDayBodyOutcome(dayIso: "2026-11-20", sleepPerfPct: 70),
                           "2026-11-19": try PkDayBodyOutcome(dayIso: "2026-11-19", sleepPerfPct: 82)],
        zone: la)
    #expect(m.count == 1 && m.first?.referenceDose.id == "la_prev_day" && m.first?.outcome.dayIso == "2026-11-19")
    #expect(m.first?.timeDiffMinutes == 15 && m.first?.matchTierLabel == "Similar dose & time")
}

@Test func westwardShiftUsesTheCaptureOffsetSoMorningsNeverPairWithThePriorNight() throws {
    func morning(_ back: Int64) throws -> DoseEvent {
        try DoseEvent("morning_\(back)", "caffeine", "Caffeine", 120, anchorDay.plusDays(-back).at(6, 30, .utc), 5.5, doseAmount: 120, doseUnit: .mg, utcOffsetSeconds: 0)
    }
    let wrongNight = try DoseEvent("wrong_night_2230", "caffeine", "Caffeine", 120, anchorDay.plusDays(-1).at(22, 30, .utc), 5.5,
                                   doseAmount: 120, doseUnit: .mg, utcOffsetSeconds: 0)
    var outs: [String: PkDayBodyOutcome] = [:]
    for back in Int64(1)...5 { outs[dayIso(back)] = try PkDayBodyOutcome(dayIso: dayIso(back), deepMinutes: 70 - Double(back)) }
    let m = try PkSimilarDayMatcher.findSimilarDays(targetDose: morning(0), candidateDoses: (1...4).map(morning) + [wrongNight],
                                                    outcomesByDayIso: outs, zone: .fixed(offsetSec: -8 * 3_600), maxMatches: 4)
    #expect(m.map(\.referenceDose.id) == ["morning_1", "morning_2", "morning_3", "morning_4"])
    #expect(m.allSatisfy { $0.timeDiffMinutes == 0 })
}
