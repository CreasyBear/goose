import Foundation
@testable import GooseBiohack
import Testing

// R6-01b-6b: `GooseBiohack/Journal` against `JournalSentenceParser.kt` and `SailingTelemetryEngine.kt` through
// `journal_sailing_golden.json` (Kotlin-generated, synthetic). Discrete outputs exact; doubles to H7.

private func fixture() throws -> OrgJsonObject { try twinFixture("journal_sailing_golden.json") }

private func zones(_ journal: OrgJsonObject) throws -> [String: PkZone] {
    var out: [String: PkZone] = [:]
    for (name, table) in try journal.v("zones").pairs() {
        let t = try table.array()
        let transitions = try t[1].array().map { row -> PkZone.Transition in
            let p = try row.array()
            return PkZone.Transition(epochSec: try p[0].long(), offsetSec: try p[1].int())
        }
        out[try name.string()] = PkZone.transitions(initialOffsetSec: try t[0].int(), transitions)
    }
    return out
}

private func catalogs(_ journal: OrgJsonObject) throws -> [[JournalCatalogDescriptor]] {
    try journal.arr("catalogs").map { variant in
        try variant.array().map { item in
            let a = try item.array()
            return JournalCatalogDescriptor(canonical: try a[0].string(), displayName: try a[1].string(),
                                            aliases: try a[2].array().map { try $0.string() }, isNumeric: try a[3].bool(),
                                            unit: try a[4].optionalString())
        }
    }
}

@Test func journalSentenceParserMatchesKotlinDrafts() throws {
    let journal = try fixture().obj("journal")
    let zoneByName = try zones(journal)
    let catalogList = try catalogs(journal)
    let cases = try journal.arr("cases").map { try $0.object() }
    #expect(cases.count >= 100)
    for c in cases {
        let sentence = try c.str("sentence")
        guard let zone = zoneByName[try c.str("zone")] else {
            Issue.record("zone \(try c.str("zone"))")
            continue
        }
        let draft = try JournalSentenceParser.parse(sentence, date: try isoDate(try c.str("date")), zone: zone,
                                                    plannedBedtimeEpochSec: try c.long("bedtime"), catalog: catalogList[try c.int("catalog")])
        let e = try c.obj("draft")
        let proposals = try e.arr("proposals").map { try $0.array() }
        #expect(draft.journalProposals.count == proposals.count, "\(sentence): \(draft.journalProposals)")
        for (p, x) in zip(draft.journalProposals, proposals) {
            #expect(try p.canonical == (try x[0].string()) && p.displayName == (try x[1].string()) && p.answeredYes == (try x[2].bool())
                    && parityClose(p.numericValue, try x[3].optionalDouble()) && p.noteSnippet == (try x[4].optionalString())
                    && p.sourceClause == (try x[5].string()) && p.origin == (try en(x[6], JournalProposalOrigin.self)),
                    "\(sentence): \(p) vs Kotlin \(x)")
        }
        let doses = try e.arr("caffeine").map { try $0.array() }
        #expect(draft.caffeineDoses.count == doses.count, "\(sentence): caffeine \(draft.caffeineDoses)")
        for (d, x) in zip(draft.caffeineDoses, doses) {
            #expect(try d.count == (try x[0].int()) && parityClose(d.doseMgEach, try x[1].double()) && d.inferredEpochSec == (try x[2].long())
                    && d.label == (try x[3].string()), "\(sentence): \(d) vs Kotlin \(x)")
        }
        if try e.v("meal").isJsonNull {
            #expect(draft.mealTiming == nil, "\(sentence): meal")
        } else {
            let m = try e.arr("meal")
            #expect(try draft.mealTiming?.inferredEpochSec == (try m[0].long())
                    && draft.mealTiming?.classification == (try en(m[1], MealTimingClass.self))
                    && draft.mealTiming?.countsAsConfounder == (try m[2].bool()), "\(sentence): meal \(draft.mealTiming as Any)")
        }
        #expect(draft.unmatchedClauses == (try e.strings("unmatched")), "\(sentence): unmatched")
        #expect(draft.rawSentence == sentence)

        let clauses = JournalSentenceParser.segmentClauses(sentence)
        #expect(clauses == (try c.strings("clauses")), "\(sentence): clauses")
        #expect(clauses.map(JournalSentenceParser.hasClauseNegation) == (try c.arr("negated").map { try $0.bool() }), "\(sentence): negation")
        #expect(JournalSentenceParser.normalizeKey(sentence) == (try c.str("normalizeKey")), "\(sentence): normalizeKey")
        #expect(parityClose(JournalSentenceParser.extractMoodScore(sentence), try c.optDbl("mood")), "\(sentence): mood")
        #expect(JournalSentenceParser.isMoodClause(sentence) == (try c.bool("isMood")), "\(sentence): isMood")
    }
}

private func reportDiff(_ r: SailingSessionReport, _ e: OrgJsonObject) throws -> [String] {
    var d: [String] = []
    func num(_ n: String, _ a: Double?, _ key: String) throws { if !parityClose(a, try e.optDbl(key)) { d.append("\(n) \(a as Any)") } }
    func same<T: Equatable>(_ n: String, _ a: T, _ b: T) { if a != b { d.append("\(n) \(a) vs \(b)") } }
    same("sessionId", r.sessionId, try e.str("sessionId"))
    same("title", r.title, try e.str("title"))
    same("startedAtSec", r.startedAtSec, try e.long("startedAtSec"))
    same("durationSec", r.durationSec, try e.long("durationSec"))
    try num("avgHr", r.avgHr, "avgHr")
    try num("peakHr", r.peakHr, "peakHr")
    let zones = try e.doubles("zoneMinutes")
    for z in 1...5 where !parityClose(r.zoneMinutes[z], zones[z - 1]) { d.append("zone \(z)") }
    try num("isometric", r.isometricZ1Z2BasePct, "isometric")
    try num("anaerobic", r.anaerobicZ4Z5Pct, "anaerobic")
    let bursts = try e.arr("bursts").map { try $0.array() }
    same("burstCount", r.tackBursts.count, bursts.count)
    for (b, x) in zip(r.tackBursts, bursts) {
        let ok = try b.startSec == x[0].long() && b.endSec == x[1].long() && b.durationSec == x[2].long()
            && parityClose(b.peakHr, x[3].double()) && parityClose(b.avgHr, x[4].double())
        if !ok { d.append("burst \(b)") }
    }
    try num("peakBurstHr", r.peakBurstHr, "peakBurstHr")
    try num("firstHr", r.firstWindowBaselineHr, "firstHr")
    try num("finalHr", r.finalWindowBaselineHr, "finalHr")
    try num("drift", r.cardiacDriftPct, "drift")
    same("driftSeverity", r.driftSeverity, try e.e("driftSeverity"))
    same("driftLabel", r.driftSeverity.label, try e.str("driftLabel"))
    try num("fluid", r.estimatedFluidLossLiters, "fluid")
    try num("sodium", r.estimatedSodiumLossMg, "sodium")
    try num("load", r.sessionLoadScore, "load")
    try num("acute", r.acuteLoad7d, "acute")
    try num("chronic", r.chronicLoad28d, "chronic")
    try num("acwr", r.acwr, "acwr")
    same("acwrBand", r.acwrBand, try e.e("acwrBand"))
    same("acwrLabel", r.acwrBand.label, try e.str("acwrLabel"))
    try num("distanceNm", r.distanceNm, "distanceNm")
    try num("avgKnots", r.avgSpeedKnots, "avgKnots")
    try num("maxKnots", r.maxSpeedKnots, "maxKnots")
    try num("durationMinutes", r.durationMinutes, "durationMinutes")
    same("tackBurstCount", r.tackBurstCount, try e.int("burstCount"))
    return d
}

@Test func sailingTelemetryMatchesKotlinOnSyntheticTracks() throws {
    let f = try fixture().obj("sailing")
    let sessions = try f.arr("sessions").map { try $0.object() }
    #expect(sessions.count == 8)
    for (i, s) in sessions.enumerated() {
        let hr = try s.arr("hr").map { row -> HrRrSample in
            let a = try row.array()
            return HrRrSample(timestampSec: try a[0].long(), bpm: try a[1].double(), rrMs: try a[2].optionalDouble())
        }
        let gpx = try s.arr("gpx").map { row -> GpxTrackPoint in
            let a = try row.array()
            return GpxTrackPoint(timestampSec: try a[0].long(), lat: try a[1].double(), lon: try a[2].double(), speedKnots: try a[3].optionalDouble())
        }
        let report = try SailingTelemetryEngine.analyze(
            sessionId: "S\(i)", title: "Synthetic session \(i)", hrSamples: hr, gpxPoints: gpx, maxHr: try s.int("maxHr"),
            ambientTempC: try s.dbl("ambientTempC"), sodiumMgPerLiter: try s.dbl("sodiumMgPerLiter"), priorDailyLoads: try s.doubles("prior"),
            minBurstDurationSec: try s.long("minBurst"), burstMergeGapSec: try s.long("mergeGap"))
        let diff = try reportDiff(report, try s.obj("report"))
        #expect(diff.isEmpty, "session \(i): \(diff)")
    }
    for row in try f.arr("gpx").map({ try $0.array() }) {
        let doc = try row[0].string()
        let points = SailingTelemetryEngine.parseGpxTrack(doc)
        let expected = try row[1].array().map { try $0.array() }
        #expect(points.count == expected.count, "gpx \(doc): \(points)")
        for (p, x) in zip(points, expected) {
            #expect(try p.timestampSec == (try x[0].long()) && sameBits(p.lat, try x[1].double()) && sameBits(p.lon, try x[2].double())
                    && parityClose(p.speedKnots, try x[3].optionalDouble()), "gpx point \(p) vs Kotlin \(x)")
        }
    }
    for (sec, text) in try f.v("formatDurationHm").pairs() {
        #expect(SailingTelemetryEngine.formatDurationHm(try sec.long()) == (try text.string()), "formatDurationHm(\(sec))")
    }
    for (bpm, zone) in try f.v("zoneForBpm").pairs() {
        #expect(SailingTelemetryEngine.zoneForBpm(try bpm.double(), 190.0) == (try zone.int()), "zoneForBpm(\(bpm))")
    }
}

@Test func sailingAndJournalEnginesAreSendableAcrossDetachedTasks() async throws {
    let samples = (0..<120).map { HrRrSample(timestampSec: 1_000 + Int64($0) * 5, bpm: 100 + Double($0 % 40)) }
    let local = try SailingTelemetryEngine.analyze(sessionId: "s", title: "t", hrSamples: samples)
    let detached = try await Task.detached { try SailingTelemetryEngine.analyze(sessionId: "s", title: "t", hrSamples: samples) }.value
    #expect(local == detached)
    let date = try isoDate("2026-11-28")
    let parsed = try await Task.detached {
        try JournalSentenceParser.parse("2 coffees before noon, late dinner at 9:30", date: date, zone: .utc,
                                        plannedBedtimeEpochSec: date.epochDay * 86_400 + 23 * 3_600)
    }.value
    #expect(parsed.caffeineDoses.count == 1 && parsed.caffeineDoses[0].count == 2)
}
