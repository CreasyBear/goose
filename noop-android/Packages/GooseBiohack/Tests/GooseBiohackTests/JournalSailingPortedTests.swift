import Foundation
@testable import GooseBiohack
import Testing

// Ports of `biohack-core/src/test/.../JournalSentenceParserTest.kt` and `SailingTelemetryEngineTest.kt`.

private typealias J = JournalSentenceParser
private let journalDate = PkLocalDate(year: 2026, month: 11, day: 28)!
private let bedtime2300 = journalDate.epochDay * 86_400 + 23 * 3_600

private func starterCatalog(magnesiumNumeric: Bool = false) -> [JournalCatalogDescriptor] {
    J.starterCanonicals.map {
        magnesiumNumeric && $0 == J.canonicalMagnesium
            ? JournalCatalogDescriptor(canonical: $0, displayName: "Magnesium", isNumeric: true, unit: "mg")
            : JournalCatalogDescriptor(canonical: $0)
    }
}

private func parse(_ s: String, _ catalog: [JournalCatalogDescriptor] = starterCatalog()) throws -> ParsedCheckInDraft {
    try J.parse(s, date: journalDate, zone: .utc, plannedBedtimeEpochSec: bedtime2300, catalog: catalog)
}

/// UTC wall clock `HH:mm` of an epoch second.
private func hm(_ epochSec: Int64) -> String {
    let m = Int(((epochSec % 86_400) + 86_400) % 86_400) / 60
    return String(format: "%02d:%02d", m / 60, m % 60)
}

private func proposal(_ d: ParsedCheckInDraft, _ canonical: String) -> JournalProposal? {
    let hits = d.journalProposals.filter { $0.canonical == canonical }
    return hits.count == 1 ? hits[0] : nil
}

@Test func workedExampleParsesCaffeinePharmacokineticsLateMealStressAndMagnesium() throws {
    let sentence = "2 coffees before noon, late dinner at 9:30, felt stressed after work, took 400mg magnesium"
    let draft = try parse(sentence)
    #expect(draft.caffeineDoses.count == 1)
    let caf = try #require(draft.caffeineDoses.first)
    #expect(caf.count == 2 && caf.doseMgEach == 100 && caf.totalMg == 200 && hm(caf.inferredEpochSec) == "11:00")
    #expect(proposal(draft, J.canonicalLateCaffeine)?.answeredYes == false, "200 mg at 11:00 (~44 mg at 23:00) is not late")
    let meal = try #require(draft.mealTiming)
    #expect(hm(meal.inferredEpochSec) == "21:30" && meal.classification == .lateMeal && meal.countsAsConfounder)
    #expect(proposal(draft, J.canonicalLateMeal)?.answeredYes == true)
    #expect(proposal(draft, J.canonicalStressed)?.answeredYes == true && proposal(draft, J.canonicalStressed)?.noteSnippet == "after work")
    let mag = try #require(proposal(draft, J.canonicalMagnesium))
    #expect(mag.answeredYes && mag.numericValue == nil && mag.noteSnippet == "400mg")
    let numeric = try #require(proposal(try parse(sentence, starterCatalog(magnesiumNumeric: true)), J.canonicalMagnesium))
    #expect(numeric.answeredYes && numeric.numericValue == 400)
}

@Test func scopedNegationDoesNotBleedAcrossClauses() throws {
    let draft = try parse("no alcohol, 2 coffees before noon, didn't view a screen in bed, used sauna")
    #expect(proposal(draft, J.canonicalAlcohol)?.answeredYes == false)
    #expect(draft.caffeineDoses.count == 1 && draft.caffeineDoses.first?.totalMg == 200)
    #expect(proposal(draft, J.canonicalScreenInBed)?.answeredYes == false)
    #expect(proposal(draft, J.canonicalSauna)?.answeredYes == true, "used sauna must not be negated by a prior clause")
}

@Test func lateEspressoAndWineTriggerLateCaffeineAndAlcoholYes() throws {
    let draft = try parse("espresso at 4:30pm and 2 glasses of wine, scrolled in bed")
    let dose = try #require(draft.caffeineDoses.first)
    #expect(draft.caffeineDoses.count == 1 && dose.doseMgEach == 75 && hm(dose.inferredEpochSec) == "16:30")
    #expect(proposal(draft, J.canonicalLateCaffeine)?.answeredYes == true)
    let alcohol = try #require(proposal(draft, J.canonicalAlcohol))
    #expect(alcohol.answeredYes && alcohol.noteSnippet?.contains("2 drinks") == true)
    #expect(proposal(draft, J.canonicalScreenInBed)?.answeredYes == true)
}

@Test func highMorningCaffeineExceeding50MgAtBedtimeStillFlagsLateCaffeineYes() throws {
    let draft = try parse("300mg caffeine before noon")
    #expect(draft.caffeineDoses.count == 1 && draft.caffeineDoses.first?.totalMg == 300)
    #expect(proposal(draft, J.canonicalLateCaffeine)?.answeredYes == true, "~66 mg at bedtime is late")
}

@Test func cleanRecoveryDayResolvesAllProtectiveBehaviorsAsExpected() throws {
    let draft = try parse("sober, no caffeine, early dinner at 6.30 pm, felt calm, took magnesium, read before bed")
    #expect(draft.caffeineDoses.isEmpty)
    for c in [J.canonicalAlcohol, J.canonicalLateCaffeine, J.canonicalLateMeal, J.canonicalStressed] {
        #expect(proposal(draft, c)?.answeredYes == false, "\(c)")
    }
    #expect(proposal(draft, J.canonicalMagnesium)?.answeredYes == true && proposal(draft, J.canonicalReadBeforeBed)?.answeredYes == true)
    let meal = try #require(draft.mealTiming)
    #expect(hm(meal.inferredEpochSec) == "18:30" && meal.classification == .optimalFasted && !meal.countsAsConfounder)
}

@Test func customCatalogAliasesNumericDosesAndColdPlungeGuardWorkCleanly() throws {
    let catalog = starterCatalog() + [
        JournalCatalogDescriptor(canonical: "Did you take creatine?", displayName: "Creatine", aliases: ["creatine monohydrate"], isNumeric: true,
                                 unit: "g"),
        JournalCatalogDescriptor(canonical: "Cold plunge", displayName: "Cold plunge", aliases: ["ice bath", "cold exposure"]),
    ]
    let draft = try parse("5g creatine monohydrate, ice bath in the morning, cold plunge skipped? no just ice bath", catalog)
    let creatine = try #require(proposal(draft, "Did you take creatine?"))
    #expect(creatine.answeredYes && creatine.numericValue == 5)
    #expect(proposal(draft, "Cold plunge")?.answeredYes == true)
    #expect(!draft.journalProposals.contains { $0.canonical == J.canonicalSick }, "cold plunge must never read as sick")
}

@Test func beverageDefaultsAndBeforeBedCueAreAccurate() throws {
    let draft = try parse("matcha in the morning, energy drink at 13:30, snack before bed")
    #expect(draft.caffeineDoses.count == 2)
    #expect(draft.caffeineDoses.first?.doseMgEach == 50 && draft.caffeineDoses.first.map { hm($0.inferredEpochSec) } == "08:30")
    #expect(draft.caffeineDoses.last?.doseMgEach == 160 && draft.caffeineDoses.last.map { hm($0.inferredEpochSec) } == "13:30")
    let meal = try #require(draft.mealTiming)
    #expect(meal.inferredEpochSec == bedtime2300 - 45 * 60 && meal.classification == .lateMeal)
    #expect(proposal(draft, J.canonicalLateMeal)?.answeredYes == true)
    #expect(!draft.journalProposals.contains { $0.canonical == J.canonicalAlcohol }, "energy drink is not alcohol")
}

@Test func unmatchedClausesPreservedCleanlyAndEmptyInputReturnsEmptyDraft() throws {
    let empty = try parse("   \n\t  ")
    #expect(empty.journalProposals.isEmpty && empty.caffeineDoses.isEmpty && empty.mealTiming == nil && empty.unmatchedClauses.isEmpty)
    let partial = try parse("great sailing session on the harbor, took magnesium, stretched hamstrings")
    #expect(partial.journalProposals.map(\.canonical) == [J.canonicalMagnesium])
    #expect(partial.unmatchedClauses == ["great sailing session on the harbor", "stretched hamstrings"])
}

@Test func dottedMeridiemTokensParseExactAmPmWithoutLeakingM() throws {
    let coffee = try parse("coffee at 9 p.m.")
    #expect(coffee.unmatchedClauses.isEmpty && coffee.caffeineDoses.count == 1)
    #expect(coffee.caffeineDoses.first.map { hm($0.inferredEpochSec) } == "21:00")
    #expect(proposal(coffee, J.canonicalLateCaffeine)?.answeredYes == true)
    let dinner = try parse("late dinner at 9:30 p.m.")
    #expect(dinner.unmatchedClauses.isEmpty && dinner.mealTiming.map { hm($0.inferredEpochSec) } == "21:30")
    #expect(dinner.mealTiming?.classification == .lateMeal && proposal(dinner, J.canonicalLateMeal)?.answeredYes == true)
    let morning = try parse("meal at 11 a.m.")
    #expect(morning.unmatchedClauses.isEmpty && morning.mealTiming.map { hm($0.inferredEpochSec) } == "11:00")
    #expect(morning.mealTiming?.classification == .optimalFasted && proposal(morning, J.canonicalLateMeal)?.answeredYes == false)
}

@Test func timelessMealClausesStayUnmatchedAndZeroMgCaffeineDoesNotEmitDose() throws {
    let timeless = try parse("ate sushi with friends, took magnesium")
    #expect(timeless.mealTiming == nil && !timeless.journalProposals.contains { $0.canonical == J.canonicalLateMeal })
    #expect(timeless.unmatchedClauses == ["ate sushi with friends"])
    let zero = try parse("0mg caffeine")
    #expect(zero.caffeineDoses.isEmpty && proposal(zero, J.canonicalLateCaffeine)?.answeredYes == false)
    let multi = try parse("2 large iced coffees before noon, couple of beers")
    #expect(multi.caffeineDoses.count == 1 && multi.caffeineDoses.first?.count == 2)
    let alcohol = try #require(proposal(multi, J.canonicalAlcohol))
    #expect(alcohol.answeredYes && alcohol.noteSnippet?.contains("2 drinks") == true)
}

@Test func asciiRegexClassesKeepJavaMeaningsUnderIcu() {
    // `\d`, `\s`, `\w` and `\b` are ASCII on the JVM; ICU alone would treat Arabic-Indic digits and NBSP as matches.
    #expect(JavaRegex(#"^\d$"#).containsMatch(in: "7") && !JavaRegex(#"^\d$"#).containsMatch(in: "\u{0667}"))
    #expect(!JavaRegex(#"a\sb"#).containsMatch(in: "a\u{00A0}b") && JavaRegex(#"a\sb"#).containsMatch(in: "a\u{0B}b"))
    #expect(JavaRegex(#"\bab\b"#).containsMatch(in: "éab") && !JavaRegex(#"\w"#).containsMatch(in: "é"))
    #expect(JavaRegex.asciiClasses(#"[\s-]\D"#) == #"[ \t\n\x{0B}\f\r-][^0-9]"#)
}

// MARK: - SailingTelemetryEngineTest

@Test func syntheticThreeHourSailingSessionDetectsBaseTackBurstsAndTwelvePercentCardiacDrift() throws {
    let start: Int64 = 1_730_000_000
    let bursts = [1200, 2600, 4400, 6100, 7900, 9500]
    let samples = (0..<10_800).map { sec -> HrRrSample in
        let inBurst = bursts.contains { (0..<35).contains(sec - $0) }
        let bpm = inBurst ? (bursts.contains { sec == $0 + 18 } ? 178.0 : 168.0) : (sec < 3600 ? 120.0 : sec < 7200 ? 127.2 : 134.4)
        return HrRrSample(timestampSec: start + Int64(sec), bpm: bpm, rrMs: 60_000 / bpm)
    }
    let gpx = SailingTelemetryEngine.parseGpxTrack("""
        <gpx version="1.1">
          <trk><trkseg>
            <trkpt lat="37.8000" lon="-122.4500"><time>2026-10-25T10:00:00Z</time><speed>3.5</speed></trkpt>
            <trkpt lat="37.8200" lon="-122.4500"><time>2026-10-25T11:00:00Z</time><speed>4.2</speed></trkpt>
            <trkpt lat="37.8400" lon="-122.4200"><time>2026-10-25T12:00:00Z</time><speed>5.1</speed></trkpt>
            <trkpt lat="37.8100" lon="-122.4400"><time>2026-10-25T13:00:00Z</time><speed>4.0</speed></trkpt>
          </trkseg></trk>
        </gpx>
        """)
    #expect(gpx.count == 4)
    let r = try SailingTelemetryEngine.analyze(sessionId: "sail_synth_3h", title: "Synthetic 3h Bay Regatta", hrSamples: samples, gpxPoints: gpx,
                                               maxHr: 195, ambientTempC: 26, sodiumMgPerLiter: 950,
                                               priorDailyLoads: [Double](repeating: 180, count: 27))
    #expect(r.durationSec == 10_799 && r.tackBurstCount == 6)
    #expect(abs((r.peakBurstHr ?? 0) - 178) <= 0.1)
    #expect(r.isometricZ1Z2BasePct > 90)
    #expect(abs(r.firstWindowBaselineHr - 120) <= 0.2 && abs(r.finalWindowBaselineHr - 134.4) <= 0.2 && abs(r.cardiacDriftPct - 12) <= 0.3)
    #expect(r.driftSeverity == .high)
    #expect((1.5...5.0).contains(r.estimatedFluidLossLiters) && (1500...5000).contains(r.estimatedSodiumLossMg))
    #expect((r.distanceNm ?? 0) > 3 && (r.maxSpeedKnots ?? 0) > 9)
    #expect((0.8...1.3).contains(r.acwr ?? 0) && r.acwrBand == .sweetSpot)
}

@Test func sailingAnalyzeRequiresTwoSamplesLikeKotlinRequire() {
    #expect(throws: PkInvalidArgument.self) {
        try SailingTelemetryEngine.analyze(sessionId: "s", title: "t", hrSamples: [HrRrSample(timestampSec: 1, bpm: 100)])
    }
}
