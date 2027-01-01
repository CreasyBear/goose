import Foundation
import GRDB
@testable import GooseBiohack
import Testing

@Test func decodeDistinguishesRecordedOralOmittedNullBlankAndUnrecognizedAcrossFastAndFullPaths() throws {
    let v1Omitted = #"{"id":"v1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5}"#
    let nullRoute = #"{"id":"n1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":null}"#
    let blankRoute = #"{"id":"b1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"   "}"#
    let unknownRoute = #"{"id":"u1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"bogus"}"#
    let explicitOral = #"{"id":"o1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"ORAL"}"#
    let explicitSubq = #"{"id":"s1","compoundId":"semaglutide_sc","compoundName":"Semaglutide","doseMg":0.25,"takenAtEpochSec":1760000000,"halfLifeHours":168,"doseAmount":0.25,"doseUnit":"MG","route":"SUBCUTANEOUS"}"#

    for (raw, expectedOrigin) in [
        (v1Omitted, DoseRouteOrigin.omitted),
        (nullRoute, .omitted),
        (blankRoute, .omitted),
        (unknownRoute, .unrecognized("bogus")),
        (explicitOral, .recorded(.oral)),
        (explicitSubq, .recorded(.subcutaneous)),
    ] {
        let fast = try #require(try BiohackJsonCodec.decodeDoseFast(raw))
        // Force the OrgJson full decoder by adding a nested object key that fast-path declines.
        let withNested = String(raw.dropLast()) + #","futureNested":{"v":1}}"#
        #expect(try BiohackJsonCodec.decodeDoseFast(withNested) == nil)
        let full = try BiohackJsonCodec.decodeDose(withNested)

        #expect(fast == full)
        #expect(fast.routeOrigin == expectedOrigin)
        #expect(fast.recordedRoute == expectedOrigin.recordedRoute)
        #expect(fast.route == (expectedOrigin.recordedRoute ?? .oral))

        let reencoded = try BiohackJsonCodec.encodeDose(fast)
        let reparsed = try OrgJson.parseObject(reencoded)
        switch expectedOrigin {
        case .omitted:
            #expect(!reparsed.has("route"))
        case .unrecognized(let code):
            #expect(try reparsed.getString("route") == code)
        case .recorded(let r):
            #expect(try reparsed.getString("route") == r.rawValue)
        }
        #expect(try BiohackJsonCodec.decodeDose(reencoded) == fast)
    }
}

@Test func wordedQuantityRoundTripsOmittedExplicitNonOralAndExplicitOralRoutes() throws {
    let words = try JournalQuantity(amount: "2", unit: "scoops")
    let omittedJson = #"{"id":"w-omit","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":1796562000,"halfLifeHours":6,"doseUnknown":true,"sourceKind":"MANUAL","userModified":false,"journalQuantity":{"amount":"2","unit":"scoops"}}"#
    let omitted = try BiohackJsonCodec.decodeDose(omittedJson)
    #expect(omitted.routeOrigin == .omitted && omitted.recordedRoute == nil && omitted.journalQuantity == words)
    #expect(!(try OrgJson.parseObject(BiohackJsonCodec.encodeDose(omitted))).has("route"))

    var sublingual = omitted
    sublingual.route = .sublingual
    let sublingualJson = try BiohackJsonCodec.encodeDose(sublingual)
    #expect(try OrgJson.parseObject(sublingualJson).getString("route") == "SUBLINGUAL")
    let decodedSublingual = try BiohackJsonCodec.decodeDose(sublingualJson)
    #expect(decodedSublingual.routeOrigin == .recorded(.sublingual) && decodedSublingual.recordedRoute == .sublingual)
    #expect(decodedSublingual.journalQuantity == words)

    var explicitOral = omitted
    explicitOral.route = .oral
    let oralJson = try BiohackJsonCodec.encodeDose(explicitOral)
    #expect(try OrgJson.parseObject(oralJson).getString("route") == "ORAL")
    let decodedOral = try BiohackJsonCodec.decodeDose(oralJson)
    #expect(decodedOral.routeOrigin == .recorded(.oral) && decodedOral.recordedRoute == .oral)
    #expect(decodedOral.journalQuantity == words)
    #expect(decodedOral != omitted)
}

@Test func noteOnlyEditsPreserveOmittedAndUnrecognizedRoutesWhileExplicitCorrectionWritesRoute() async throws {
    try await withScratch { dir in
        let path = dir.path("route_origin.sqlite")
        let q = try DatabaseQueue(path: path)
        let omittedRaw = #"{"id":"d-omit","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5}"#
        let bogusRaw = #"{"id":"d-bogus","compoundId":"caffeine","compoundName":"Caffeine","doseMg":80,"takenAtEpochSec":1760000600,"halfLifeHours":5.5,"route":"bogus"}"#
        let wordedRaw = #"{"id":"d-words","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":1760001200,"halfLifeHours":6,"doseUnknown":true,"sourceKind":"MANUAL","userModified":false,"journalQuantity":{"amount":"1.5","unit":"cups"}}"#
        try await q.write { db in
            try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('d-omit', 1760000000, ?)", arguments: [omittedRaw])
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('d-bogus', 1760000600, ?)", arguments: [bogusRaw])
            try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload) VALUES ('d-words', 1760001200, ?)", arguments: [wordedRaw])
            try db.execute(sql: "PRAGMA user_version = 1")
        }
        try q.close()

        let store = try SqliteBiohackStore(path: path, zone: storeZone, clock: fixedClock)
        let expectedCups = try JournalQuantity(amount: "1.5", unit: "cups")
        let readOmit = try #require(try await store.getDoseById("d-omit"))
        let readBogus = try #require(try await store.getDoseById("d-bogus"))
        let readWords = try #require(try await store.getDoseById("d-words"))
        #expect(readOmit.routeOrigin == .omitted && readOmit.recordedRoute == nil && readOmit.doseAmount == 120)
        #expect(readBogus.routeOrigin == .unrecognized("bogus") && readBogus.recordedRoute == nil && readBogus.doseAmount == 80)
        #expect(readWords.routeOrigin == .omitted && readWords.journalQuantity == expectedCups)

        // 1. Direct Swift note-only edit on omitted route keeps "route" absent.
        var notedOmit = readOmit
        notedOmit.note = "morning black"
        try await store.updateDose(notedOmit)

        // 2. Partial-form note-only edit (`presentKeys` without "route") on unrecognized route preserves `"route":"bogus"`.
        let incomingForBogus = try BiohackJsonCodec.decodeDose(#"{"id":"d-bogus","compoundId":"caffeine","compoundName":"Caffeine","doseMg":80,"takenAtEpochSec":1760000600,"halfLifeHours":5.5,"note":"kept raw code"}"#)
        #expect(incomingForBogus.routeOrigin == .omitted)
        _ = try await store.updateDose(incomingForBogus, presentKeys: ["id", "compoundId", "compoundName", "doseMg", "takenAtEpochSec", "halfLifeHours", "note"])

        // 3. Note-only edit on worded quantity keeps "route" absent and `journalQuantity` intact.
        let wordedNoteJson = #"{"id":"d-words","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":1760001200,"halfLifeHours":6,"doseUnknown":true,"note":"before sleep","journalQuantity":{"amount":"1.5","unit":"cups"}}"#
        _ = try await store.updateDose(try BiohackJsonCodec.decodeDose(wordedNoteJson),
                                       presentKeys: ["id", "compoundId", "compoundName", "doseMg", "takenAtEpochSec", "halfLifeHours", "doseUnknown", "note", "journalQuantity"])

        let payloadsAfterNotes = try await scalars(store.writer, [
            "omit": "SELECT payload FROM dose_logs WHERE id = 'd-omit'",
            "bogus": "SELECT payload FROM dose_logs WHERE id = 'd-bogus'",
            "words": "SELECT payload FROM dose_logs WHERE id = 'd-words'",
        ])
        let omitObj = try OrgJson.parseObject(try #require(payloadsAfterNotes["omit"] ?? nil))
        let bogusObj = try OrgJson.parseObject(try #require(payloadsAfterNotes["bogus"] ?? nil))
        let wordsObj = try OrgJson.parseObject(try #require(payloadsAfterNotes["words"] ?? nil))
        #expect(!omitObj.has("route") && omitObj.optString("note") == "morning black")
        #expect(bogusObj.optString("route") == "bogus" && bogusObj.optString("note") == "kept raw code")
        #expect(!wordsObj.has("route") && wordsObj.optString("note") == "before sleep")
        #expect(wordsObj.optJSONObject("journalQuantity")?.optString("amount") == "1.5")

        // 4. Explicit non-oral route correction on worded quantity writes `"route":"SUBLINGUAL"` and keeps `journalQuantity`.
        var correctedWords = try #require(try await store.getDoseById("d-words"))
        correctedWords.route = .sublingual
        _ = try await store.updateDose(correctedWords, presentKeys: ["route", "note"])
        let afterSublingual = try #require(try await store.getDoseById("d-words"))
        #expect(afterSublingual.routeOrigin == .recorded(.sublingual) && afterSublingual.recordedRoute == .sublingual)
        #expect(afterSublingual.journalQuantity == expectedCups)
        let sublingualPayload = try OrgJson.parseObject(try #require(try await scalars(store.writer, ["p": "SELECT payload FROM dose_logs WHERE id = 'd-words'"])["p"] ?? nil))
        #expect(sublingualPayload.optString("route") == "SUBLINGUAL")
        #expect(sublingualPayload.optJSONObject("journalQuantity")?.optString("unit") == "cups")

        // 5. Explicit oral route correction on omitted dose writes `"route":"ORAL"`.
        var correctedOral = try #require(try await store.getDoseById("d-omit"))
        correctedOral.route = .oral
        _ = try await store.updateDose(correctedOral, presentKeys: ["route"])
        let afterOral = try #require(try await store.getDoseById("d-omit"))
        #expect(afterOral.routeOrigin == .recorded(.oral) && afterOral.recordedRoute == .oral)
        let oralPayload = try OrgJson.parseObject(try #require(try await scalars(store.writer, ["p": "SELECT payload FROM dose_logs WHERE id = 'd-omit'"])["p"] ?? nil))
        #expect(oralPayload.optString("route") == "ORAL")
    }
}

@Test func pkFormattingAndHabitRefuseToGuessRouteForUnrecordedDoses() throws {
    let takenAt: Int64 = 1_773_000_000
    let mealAt = takenAt - 600
    let omittedCaf = try BiohackJsonCodec.decodeDose(
        #"{"id":"c-omit","compoundId":"caffeine","compoundName":"Caffeine","doseMg":100,"takenAtEpochSec":1773000000,"halfLifeHours":5.5}"#
    )
    let bogusSema = try BiohackJsonCodec.decodeDose(
        #"{"id":"s-bogus","compoundId":"semaglutide_sc","compoundName":"Semaglutide","doseMg":0.25,"takenAtEpochSec":1773000000,"halfLifeHours":168,"doseAmount":0.25,"doseUnit":"MG","route":"bogus"}"#
    )
    let oralCaf = try DoseEvent("c-oral", "caffeine", "Caffeine", 100, takenAt, 5.5, doseAmount: 100, doseUnit: .mg, route: .oral)
    let subqSema = try DoseEvent("s-sc", "semaglutide_sc", "Semaglutide", 0.25, takenAt, 168, doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous)

    // Calculation: unrecorded and unrecognized routes produce no guessed route-specific kinetics.
    #expect(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, omittedCaf.toPkDoseInput(), mealEpochsSec: [mealAt]) == nil)
    #expect(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.semaglutideSC, bogusSema.toPkDoseInput(), mealEpochsSec: [mealAt]) == nil)
    #expect(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, oralCaf.toPkDoseInput(), mealEpochsSec: [mealAt]) != nil)
    #expect(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.semaglutideSC, subqSema.toPkDoseInput(), mealEpochsSec: [mealAt]) != nil)

    // Bateman bedtime assessment: an unrecorded-route caffeine dose never fabricates a bedtime residual or 0 mg.
    let bedtime = takenAt + 6 * 3_600
    let unrecordedBed = try Pharmacokinetics.assessCaffeineAtBedtimeBateman([omittedCaf], bedtimeEpochSec: bedtime, mealEpochsSec: [mealAt])
    #expect(unrecordedBed.base == nil && unrecordedBed.depotMgAtBedtime == nil && unrecordedBed.totalBodyMgAtBedtime == nil)
    let recordedBed = try Pharmacokinetics.assessCaffeineAtBedtimeBateman([oralCaf], bedtimeEpochSec: bedtime, mealEpochsSec: [mealAt])
    #expect((recordedBed.base?.residualMgAtBedtime ?? 0) > 0)

    // Overlap notes: an unrecorded-route magnesium dose does not trigger an oral gastric-emptying overlap note against GLP-1.
    let omittedMag = try BiohackJsonCodec.decodeDose(
        #"{"id":"m-omit","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":400,"takenAtEpochSec":1773001800,"halfLifeHours":0}"#
    )
    let oralMag = try DoseEvent("m-oral", "magnesium_glycinate", "Magnesium Glycinate", 400, takenAt + 1_800, 0, doseAmount: 400, doseUnit: .mg, route: .oral)
    let semaCurve = try PkEngine.evaluateCurve(compound: PkCompoundCatalog.semaglutideSC, doses: [subqSema.toPkDoseInput()],
                                               startEpochSec: takenAt, endEpochSec: takenAt + 12 * 3_600)
    let overlapsOmitted = try PkOverlapNotes.findOverlapsFromCurves([subqSema, omittedMag],
                                                                    curvesByCompoundId: [(PkCompoundCatalog.semaglutideSC.id, semaCurve)])
    let overlapsOral = try PkOverlapNotes.findOverlapsFromCurves([subqSema, oralMag],
                                                                 curvesByCompoundId: [(PkCompoundCatalog.semaglutideSC.id, semaCurve)])
    #expect(overlapsOmitted.isEmpty)
    #expect(overlapsOral.map(\.kind) == [.glp1OralAbsorptionTiming])

    // Habit memory: unrecorded route does not seed `lastRoute = .oral`.
    let habitFromOmitted = CompoundHabit(compoundId: "caffeine", doses: [DoseDueSlots.DoseEvidence(omittedCaf)], spec: PkCompoundCatalog.caffeine)
    #expect(habitFromOmitted.lastRoute == nil)
    let habitFromRecorded = CompoundHabit(compoundId: "caffeine", doses: [DoseDueSlots.DoseEvidence(oralCaf)], spec: PkCompoundCatalog.caffeine)
    #expect(habitFromRecorded.lastRoute == .oral)

    // Formatting: display copy states missing route honestly without forbidden internal words.
    let utc = PkZone.fixed(offsetSec: 0)
    let day = try #require(PkLocalDate(iso: "2026-03-08"))
    let nilRoute: Route? = nil
    #expect(GooseFormatter.route(nilRoute) == "Not recorded")
    #expect(GooseFormatter.routeAndSite(nilRoute, code: nil) == "Route not recorded")
    #expect(GooseFormatter.routeAndSite(nilRoute, code: "LEFT_QUAD") == "Route not recorded, left thigh")
    #expect(GooseFormatter.takenDetail(takenAt, route: nilRoute, hasVial: false, hasCurve: true, zone: utc) == "20:00, route not recorded")
    #expect(GooseFormatter.onBoardRow(route: nilRoute, halfLifeHours: 5.5, zone: utc, today: day) == "Half-life 5.5 h")
    let savedLines = GooseFormatter.savedSentence(
        [GooseSavedDose(amount: GooseFormatter.amount(120, unit: .mg), compound: "Caffeine", route: nil)],
        takenAt: nil, zone: utc, today: day
    )
    #expect(savedLines == ["120 mg Caffeine, route not recorded, now"])
}
