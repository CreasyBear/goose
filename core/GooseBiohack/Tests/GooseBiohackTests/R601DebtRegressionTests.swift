import Foundation
@testable import GooseBiohack
import Testing

// R6-01b-5 closes the open R6-01 review debt (D34 B5/B6, D37 B1, D38 B1/B2). Each test fails if its fix is reverted.

/// D34 B5: a gap that starts before midnight and spans it. Java `LocalDate.atStartOfDay` returns the transition instant
/// (`trans.getDateTimeAfter()`, local 00:30), not `midnight - offsetBefore` (local 01:00).
@Test func atStartOfDayOnAGapStartingBeforeMidnightIsTheTransitionInstant() throws {
    let day = try #require(PkLocalDate(year: 2026, month: 9, day: 6))
    let transition = day.epochDay * 86_400 - 1_800  // 23:30 at +00:00 jumps to 00:30 at +01:00
    let zone = PkZone.transitions(initialOffsetSec: 0, [.init(epochSec: transition, offsetSec: 3_600)])
    #expect(day.atStartOfDay(zone) == transition)
    #expect(PkLocalDate(epochSec: day.atStartOfDay(zone), zone: zone) == day)
    #expect(PkLocalDate(epochSec: day.atStartOfDay(zone) - 1, zone: zone) == day.plusDays(-1))
    // Days either side keep plain midnight.
    #expect(day.plusDays(-1).atStartOfDay(zone) == (day.epochDay - 1) * 86_400)
    #expect(day.plusDays(1).atStartOfDay(zone) == (day.epochDay + 1) * 86_400 - 3_600)
}

/// D34 B6: Java `\s` is ASCII, so a no-break space does not join "cold" and "brew"; ICU's Unicode `\s` would.
@Test func foodBridgeWhitespaceIsJavaAsciiWhitespace() throws {
    func caffeine(_ name: String) throws -> Double? {
        try CoreFoodPkExtractor.extract(entryId: "f1", loggedAtEpochSec: 1_760_000_000, name: name, brand: nil, grams: 350,
                                        alcoholGrams: nil).first { $0.compoundId == "caffeine" }?.quantity.amount
    }
    #expect(try caffeine("cold brew") != nil)
    #expect(try caffeine("cold\u{00A0}brew") == nil)
    #expect(try caffeine("cold\u{2009}brew") == nil)
}

/// D37 B1: confounders keep the order the user tapped them (Kotlin `LinkedHashSet`), through JSON and into the rationale.
@Test func confounderOrderFollowsFirstSeenOrderLikeKotlin() throws {
    let decoded = try BiohackJsonCodec.decodeObservations(try OrgJson.parseArray(
        #"[{"date":"2026-11-01","metricValue":50.0,"confounders":["ALCOHOL","FEVER","ALCOHOL","NOT_A_TYPE"]}]"#))
    #expect(decoded[0].confounders == [.alcohol, .fever])
    #expect(try OrgJson.serialize(.array(try BiohackJsonCodec.encodeObservations(decoded)))
        == #"[{"date":"2026-11-01","metricValue":50,"confounders":["ALCOHOL","FEVER"]}]"#)
    #expect(DailyTrialObservation(date: "d", metricValue: 1, confounders: [.fever, .alcohol])
        == DailyTrialObservation(date: "d", metricValue: 1, confounders: [.alcohol, .fever]))
    var obs = DailyTrialObservation(date: "d", metricValue: 1)
    obs.confounders = [.travel, .travel, .alcohol]
    #expect(obs.confounders == [.travel, .alcohol])

    let spec = try FrozenTrialProtocol(trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "Magnesium raises HRV",
                                       competingHypothesis: "Placebo", compound: "magnesium", doseMg: 144, timingRule: "21:00",
                                       primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1_780_000_000)
    let base = (1...6).map { DailyTrialObservation(date: "2026-11-0\($0)", metricValue: 50, confounders: [.alcohol, .fever]) }
    let act = (1...6).map { DailyTrialObservation(date: "2026-11-1\($0)", metricValue: 52, doseTaken: true) }
    let trial = TrialRecord(protocolSpec: spec, state: .verdictAudit, baselineObservations: base, activeObservations: act)
    let out = try Nof1ProtocolEngine.finalizeVerdict(trial, evidenceId: "E-1", nowSec: 1_780_100_000, bootstrapIterations: 200)
    #expect(out.state == .confounded)
    #expect(out.evidence?.rationale.hasSuffix("(Alcohol, Fever).") == true, "\(out.evidence?.rationale ?? "")")
}

/// A verdict is final, so a trial does not learn from its rest and sick nights, and waits while nobody can say which they are.
@Test func aTrialLeavesItsRestAndSickNightsOut() throws {
    let spec = try FrozenTrialProtocol(trialId: "T-2", hypothesisId: "H-2", hypothesisStatement: "Magnesium raises HRV",
                                       competingHypothesis: "Placebo", compound: "magnesium", doseMg: 144, timingRule: "21:00",
                                       primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1_780_000_000)
    let base = (1...14).map { DailyTrialObservation(date: String(format: "2026-10-%02d", $0), metricValue: 50) }
    // The doses of 20 and 21 October were answered by the nights of the 21st and the 22nd, when the wearer was ill.
    let act = (15...28).map { DailyTrialObservation(date: "2026-10-\($0)", metricValue: (20...21).contains($0) ? 10 : 50, doseTaken: true) }
    let trial = TrialRecord(protocolSpec: spec, state: .verdictAudit, baselineObservations: base, activeObservations: act)
    func verdict(_ leavingOut: Set<String>?) throws -> EvidenceEntry? {
        try Nof1ProtocolEngine.finalizeVerdict(trial, evidenceId: "E-2", nowSec: 1_780_100_000, bootstrapIterations: 200,
                                               leavingOut: leavingOut).evidence
    }
    let asked = try #require(try verdict(["2026-10-21", "2026-10-22"]))
    #expect(asked.effect.activeCount == 12 && asked.effect.pointEstimate == 0 && asked.leftOut == 2)
    let every = try #require(try verdict([]))
    #expect(every.effect.activeCount == 14 && every.leftOut == 0)
    // The verdict is kept with its reason. An entry with none left out is written as it was before the count existed.
    #expect(try BiohackJsonCodec.decodeEvidence(try BiohackJsonCodec.encodeEvidence(asked)) == asked)
    #expect(try BiohackJsonCodec.encodeEvidence(every).contains("leftOut") == false)
    // Not read is a state of its own. It is no refusal of the trial and no empty list of findings, and a page says "Not loaded".
    #expect(throws: DaysNotLoaded.self) { try verdict(nil) }
    #expect(throws: DaysNotLoaded.self) {
        try JournalImpactEngine.evaluate(outcomesByName: [:], journalRows: [], feverDays: nil)
    }
    #expect(DaysNotLoaded().description == "Not loaded")
}

/// D39-4: `MetabolicDayLog.confounders` (Kotlin `DailyLog`'s `LinkedHashSet`) keeps insertion and decoded order through the
/// stored JSON, and still compares and hashes as a set.
@Test func metabolicDayLogConfoundersKeepInsertionOrderAndCompareAsASet() throws {
    let log = MetabolicDayLog(date: "2026-11-01", confounders: [.travel, .alcohol, .travel])
    #expect(log.confounders == [.travel, .alcohol])
    let json = try BiohackJsonCodec.encodeMetabolic(log)
    #expect(json.contains(#""confounders":["TRAVEL","ALCOHOL"]"#), "\(json)")
    let decoded = try BiohackJsonCodec.decodeMetabolic(
        #"{"date":"2026-11-01","confounders":["FEVER","ALCOHOL","FEVER","NOT_A_TYPE"]}"#)
    #expect(decoded.confounders == [.fever, .alcohol])
    #expect(try BiohackJsonCodec.encodeMetabolic(decoded).contains(#""confounders":["FEVER","ALCOHOL"]"#))
    var edited = decoded
    edited.confounders = [.alcohol, .fever, .alcohol]
    #expect(edited.confounders == [.alcohol, .fever])
    #expect(edited == decoded)
    #expect(Set([edited, decoded]).count == 1)
    #expect(MetabolicDayLog(date: "2026-11-01", confounders: [.fever]) != decoded)
}

/// D38 B1: `ZoneOffset` caps the total at ±18:00, so Java `Instant.parse` throws beyond it.
@Test func instantParseRefusesOffsetsBeyondEighteenHours() {
    #expect(javaInstantParseEpochSecond("2026-02-28T10:00:00+18:30") == nil)
    #expect(javaInstantParseEpochSecond("2026-03-01T10:00:00-18:01") == nil)
    #expect(javaInstantParseEpochSecond("2026-02-28T10:00:00+18:00") == 1_772_208_000)
    #expect(javaInstantParseEpochSecond("2026-03-01T10:00:00-18:00") == 1_772_424_000)
}

/// D38 B2: evidence ids compare as UTF-16 like Kotlin, so NFC "é" and NFD "e\u{301}" are two verdicts, not one.
@Test func ledgerKeysCompareAsUtf16NotCanonicalEquivalence() {
    func entry(_ id: String) -> EvidenceEntry {
        EvidenceEntry(evidenceId: id, trialId: "T", hypothesisId: "H", compound: "magnesium", doseMg: 144, primaryMetric: .hrvMs,
                      expectedDirection: .increase, verdict: .negative,
                      effect: BlockBootstrapResult(metric: .hrvMs, pointEstimate: 0, ciLower95: -1, ciUpper95: 1, baselineMeanResidual: 0,
                                                   activeMeanResidual: 0, baselineCount: 14, activeCount: 14, blockLengthDays: 3,
                                                   bootstrapIterations: 2000, practicalThreshold: 3),
                      adherencePct: 95, confounderOverlapPct: 5, observedConfounders: [], washoutCleanDays: 7,
                      auditedAtEpochSec: 1_780_000_000, rationale: "")
    }
    let day = ArchiveDayRecord(civilDateIso: "2026-11-01", wristValid: true, auditedEvidenceEntries: [entry("E-\u{E9}"), entry("E-e\u{301}")])
    #expect(ActivityUnlockLedger.evaluate([day]).popperNullVerdictCount == 2)
}
