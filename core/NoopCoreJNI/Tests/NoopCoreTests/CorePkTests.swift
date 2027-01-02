import Foundation
import GooseAppState
import GooseBiohack
import NoopCore
import XCTest

/// Comprehensive verification of the pure `pk.*` JNI seam (`CorePk`, `Bridge.call`, `CoreCall.run`, ADR-002)
/// and all pharmacokinetic reference vectors (`V01`–`V12`), solver/property laws (`PK-F01`–`PK-F10`),
/// late-caffeine parser arithmetic, ribbon envelopes, DST-safe biometric overlays, and `DosesLeftOut`
/// contracts migrated from `:biohack-core`.
///
/// Every `pk.*` call here executes with no store opened and no `ShadowSession` active.
final class CorePkTests: XCTestCase {
    private let baseEpoch: Int64 = 1_760_000_000

    private static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.nonConformingFloatEncodingStrategy = .convertToString(
            positiveInfinity: "Infinity", negativeInfinity: "-Infinity", nan: "NaN")
        return e
    }()

    private func jsonString<T: Encodable>(_ value: T) throws -> String {
        String(decoding: try Self.encoder.encode(value), as: UTF8.self)
    }

    private func callJson(_ op: String, _ payload: [String: Any], viaBridge: Bool = true) throws -> [String: Any] {
        let data = try JSONSerialization.data(withJSONObject: payload)
        let args = String(decoding: data, as: UTF8.self)
        let raw = viaBridge ? Bridge.call(op, args) : CorePk.run(op, args)
        let parsed = try JSONSerialization.jsonObject(with: Data(raw.utf8))
        return try XCTUnwrap(parsed as? [String: Any], "Expected JSON object from \(op), got: \(raw)")
    }

    private func int64(_ any: Any?, file: StaticString = #filePath, line: UInt = #line) throws -> Int64 {
        if let v = any as? Int64 { return v }
        if let v = any as? Int { return Int64(v) }
        if let n = any as? NSNumber { return n.int64Value }
        XCTFail("Expected Int64, got \(String(describing: any))", file: file, line: line)
        throw NSError(domain: "CorePkTests", code: 2)
    }

    private func evalG(_ u: Double) -> Double {
        if abs(u) < 1e-4 {
            let u2 = u * u
            return 1.0 - 0.5 * u + u2 / 12.0 - (u2 * u2) / 720.0
        }
        if u > 0.0 {
            let eNeg = exp(-u)
            return (u * eNeg) / (-expm1(-u))
        }
        return u / expm1(u)
    }

    private func locateBundledDoseWikiTsv() throws -> URL {
        var dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        for _ in 0..<8 {
            let candidate = dir.appendingPathComponent("android/app/src/main/assets/pk-dosewiki-cc0.tsv")
            if FileManager.default.fileExists(atPath: candidate.path) { return candidate }
            let candidate2 = dir.appendingPathComponent("noop-android/android/app/src/main/assets/pk-dosewiki-cc0.tsv")
            if FileManager.default.fileExists(atPath: candidate2.path) { return candidate2 }
            dir.deleteLastPathComponent()
        }
        throw NSError(domain: "CorePkTests", code: 1, userInfo: [NSLocalizedDescriptionKey: "pk-dosewiki-cc0.tsv not found"])
    }

    private func catalog(_ tsv: String? = nil) throws -> [PkCompoundSpec] {
        var args = ["revision": "fixture"]
        args["tsv"] = tsv
        let response = try callJson("pk.catalog", args)
        XCTAssertEqual(response["revision"] as? String, "fixture")
        XCTAssertEqual(response["clinicalCount"] as? Int, 20)
        let specs = try XCTUnwrap(response["specs"] as? [[String: Any]])
        return try JSONDecoder().decode([PkCompoundSpec].self, from: JSONSerialization.data(withJSONObject: specs))
    }

    func testCatalogClinicalPrecedenceAndReferenceProvenanceAcrossBridge() throws {
        let clinical = PkCompoundCatalog.all
        XCTAssertEqual(try catalog(), clinical)
        let tsv = try String(contentsOf: locateBundledDoseWikiTsv(), encoding: .utf8)
        let parsed = DoseWikiCatalogParser.parseTsv(tsv)
        XCTAssertEqual(parsed.count, 423)
        XCTAssertEqual(parsed.map(\.id), parsed.map(\.id).sorted())
        XCTAssertEqual(Set(parsed.map(\.id)).count, parsed.count)
        for spec in parsed {
            XCTAssertEqual(spec.provenance.sourceTier, .dosewikiCC0)
            XCTAssertEqual(spec.provenance.sourceTier.label, "dose.wiki (CC0)")
            guard case .phaseEnvelope = spec.model else { return XCTFail(spec.id) }
            XCTAssertNil(spec.halfLifeHours)
            XCTAssertNil(spec.provenance.halfLifeRangeHours)
            XCTAssertEqual(spec.qualitativeNotes, DoseWikiCatalogParser.qualitativeNote)
            XCTAssertGreaterThan(spec.defaultDose.amount, 0)
            XCTAssertEqual(spec.defaultDose.family, spec.unitFamily)
            XCTAssertThrowsError(try spec.withUserOverrideHalfLife(5))
        }
        let merged = try catalog(tsv)
        XCTAssertEqual(Array(merged.prefix(20)), clinical)
        let reference = merged.dropFirst(20)
        XCTAssertEqual(reference.count, 419)
        let kept = Set(reference.map(\.id))
        XCTAssertEqual(parsed.map(\.id).filter { !kept.contains($0) },
                       ["lean", "methallylescaline", "methoxyketamine", "propoxyphene"])
        XCTAssertEqual(reference.map(\.id), parsed.map(\.id).filter(kept.contains))
        let original = Dictionary(uniqueKeysWithValues: parsed.map { ($0.id, $0) })
        XCTAssertEqual(reference.reduce(0) { $0 + (original[$1.id]?.aliases.count ?? 0) - $1.aliases.count }, 11)

        let collisions = """
            slug\tname\taliases\tpsychoactive_class\troute\tdose_unit\ttypical_dose\tonset_min_min\tonset_max_min\tcomeup_min_min\tcomeup_max_min\tpeak_min_min\tpeak_max_min\toffset_min_min\toffset_max_min\ttotal_min_min\ttotal_max_min\tafter_min_min\tafter_max_min
            caffeine\tCaffeine Fake\tCoffee\tStimulant\tORAL\tmg\t100\t10\t20\t10\t20\t60\t120\t60\t120\t180\t300\t0\t0
            alcohol\tAlcohol Fake\tEthanol\tDepressant\tORAL\tg\t14\t10\t20\t10\t20\t30\t60\t60\t120\t120\t240\t0\t0
            semaglutide-sc\tSemaglutide Fake\tOzempic|Wegovy\tPeptide\tSUBCUTANEOUS\tmg\t0.5\t60\t120\t60\t120\t240\t480\t240\t480\t720\t1440\t0\t0
            tirzepatide\tTirzepatide Fake\tMounjaro\tPeptide\tSUBCUTANEOUS\tmg\t2.5\t60\t120\t60\t120\t240\t480\t240\t480\t720\t1440\t0\t0
            l-theanine\tL-Theanine Fake\tTheanine\tNootropic\tORAL\tmg\t200\t15\t30\t15\t30\t60\t120\t60\t120\t180\t300\t0\t0
            melatonin\tMelatonin Fake\tMelatonin IR\tSedative\tORAL\tmg\t1\t15\t30\t15\t30\t60\t120\t60\t120\t180\t300\t0\t0
            nicotine\tNicotine Fake\tNicotine Pouch\tStimulant\tBUCCAL\tmg\t4\t2\t5\t5\t10\t15\t30\t15\t30\t45\t90\t0\t0
            creatine\tCreatine Fake\tCreatine Monohydrate\tSupplement\tORAL\tg\t5\t15\t30\t0\t0\t0\t0\t0\t0\t120\t240\t0\t0
            """
        XCTAssertEqual(DoseWikiCatalogParser.parseTsv(collisions).count, 8)
        let challenged = try catalog(collisions + "\n" + tsv)
        XCTAssertEqual(challenged, merged)
        for (query, expected) in [
            ("caffeine", "caffeine"), ("ethanol", "ethanol"), ("alcohol", "ethanol"),
            ("semaglutide_sc", "semaglutide_sc"), ("ozempic", "semaglutide_sc"), ("wegovy", "semaglutide_sc"),
            ("tirzepatide_sc", "tirzepatide_sc"), ("mounjaro", "tirzepatide_sc"), ("l_theanine", "l_theanine"),
            ("melatonin_ir", "melatonin_ir"), ("melatonin", "melatonin_ir"), ("nicotine_buccal", "nicotine_buccal"),
            ("nicotine", "nicotine_buccal"), ("creatine_monohydrate", "creatine_monohydrate"),
            ("vitamin_d3", "vitamin_d3"), ("omega_3", "omega_3")
        ] {
            let found = try XCTUnwrap(DoseWikiCatalogParser.findByIdOrAlias(challenged, query))
            XCTAssertEqual(found, clinical.first { $0.id == expected }, query)
            XCTAssertNotEqual(found.provenance.sourceTier, .dosewikiCC0)
        }
    }

    func testCatalogRejectsMalformedRowsAndUnknownUnitsWithoutLosingSiblings() throws {
        let tsv = """
            slug\tname\taliases\tpsychoactive_class\troute\tdose_unit\ttypical_dose\tonset_min_min\tonset_max_min\tcomeup_min_min\tcomeup_max_min\tpeak_min_min\tpeak_max_min\toffset_min_min\toffset_max_min\ttotal_min_min\ttotal_max_min\tafter_min_min\tafter_max_min
            broken-short\tShortRow
            bad-unit\tBad Unit\t\tStimulant\tORAL\tseeds\t5\t10\t20\t0\t0\t0\t0\t0\t0\t60\t120\t0\t0
            bad-order\tBad Order\t\tStimulant\tORAL\tmg\t10\t60\t30\t0\t0\t0\t0\t0\t0\t120\t180\t0\t0
            bad-zero-total\tZero Total\t\tStimulant\tORAL\tmg\t10\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0
            valid-compound\tValid Compound\tAliasA|AliasB\tNootropic\tORAL\tmg\t50\t15\t30\t15\t30\t60\t120\t60\t120\t180\t360\t60\t120
            """
        let parsed = DoseWikiCatalogParser.parseTsv(tsv)
        XCTAssertEqual(parsed.count, 1)
        let item = try XCTUnwrap(parsed.first)
        XCTAssertEqual(item.id, "valid-compound")
        XCTAssertEqual(item.name, "Valid Compound")
        XCTAssertEqual(item.aliases, ["AliasA", "AliasB"])
        XCTAssertEqual(item.defaultDose, DoseQuantity(50, .mg))
        XCTAssertEqual(try catalog(tsv), PkCompoundCatalog.all + [item])
    }

    func testCurveWindowKeepsFoldEpochsAndSeparatesMissingFromZero() throws {
        let start: Int64 = 1_793_511_000
        let end = start + 3_601
        var args: [String: Any] = [
            "spec": ["compoundId": "caffeine"], "startEpochSec": start, "endEpochSec": end, "stepSec": 3_600,
            "window": ["start": start, "end": start + 1_800],
            "doses": [["id": "one", "compoundId": "caffeine", "amount": 100, "unit": "MG", "takenAtEpochSec": start]]
        ]
        let reply = try callJson("pk.curve", args)
        let curve = try XCTUnwrap(reply["systemicMass"] as? [String: Any])
        let points = try XCTUnwrap(curve["points"] as? [[String: Any]])
        XCTAssertEqual(try points.map { try int64($0["epochSec"]) }, [start, start + 3_600, end])
        let window = try XCTUnwrap(reply["window"] as? [String: Any])
        let first = try XCTUnwrap(window["start"] as? [String: Any])
        let mid = try XCTUnwrap(window["end"] as? [String: Any])
        XCTAssertEqual(first["unitLabel"] as? String, "mg")
        XCTAssertEqual(first["nominal"] as? Double, 0)
        let next = try XCTUnwrap(points[1]["centralCanonical"] as? Double)
        XCTAssertGreaterThan(next, 0)
        XCTAssertEqual(try XCTUnwrap(mid["nominal"] as? Double), next / 2, accuracy: 1e-10)
        args["doses"] = [["id": "unknown", "compoundId": "caffeine", "amount": 0, "unit": "MG",
                           "takenAtEpochSec": start, "doseUnknown": true]]
        let unknown = try callJson("pk.curve", args)
        XCTAssertNil(unknown["error"])
        XCTAssertNil(unknown["window"])
        XCTAssertNotNil(unknown["dosesLeftOut"])
    }

    // MARK: - 1. Pure Seam Contract (All 12 pk.* Ops Without Any Store or Session)

    func testAllTwelvePureOpsAnswerThroughBridgeAndCoreCallWithoutASessionOrDbPath() async throws {
        XCTAssertEqual(CorePk.ops.count, 12)

        let dose: [String: Any] = [
            "id": "c1",
            "compoundId": "caffeine",
            "amount": 150.0,
            "unit": "MG",
            "takenAtEpochSec": baseEpoch,
            "route": "ORAL",
            "formulation": "IMMEDIATE_RELEASE",
            "fedState": "FASTED",
        ]
        let spec: [String: Any] = ["compoundId": "caffeine"]

        // 1. pk.caffeineAtBedtime (bateman & instantaneous)
        let bedBateman = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [dose],
            "bedtimeEpochSec": baseEpoch + 8 * 3_600,
        ])
        XCTAssertNil(bedBateman["error"])
        XCTAssertEqual(try XCTUnwrap(bedBateman["residualMgAtBedtime"] as? Double), 55.5711826, accuracy: 0.25)

        let bedInstArgs = #"{"model":"instantaneous","doses":[{"id":"c1","compoundId":"caffeine","amount":200,"unit":"MG","takenAtEpochSec":1760000000}],"bedtimeEpochSec":1760019800}"#
        let bedInstRaw = await CoreCall.run("pk.caffeineAtBedtime", bedInstArgs)
        let bedInst = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(bedInstRaw.utf8)) as? [String: Any])
        XCTAssertEqual(try XCTUnwrap(bedInst["residualMgAtBedtime"] as? Double), 100.0, accuracy: 1e-6)

        // 2. pk.caffeineOnBoard
        let cob = try callJson("pk.caffeineOnBoard", [
            "spec": spec,
            "doses": [dose],
            "atEpochSec": baseEpoch + 3_600,
        ])
        XCTAssertGreaterThan(try XCTUnwrap(cob["activeMg"] as? Double), 120.0)

        // 3. pk.levels (+ historyPeak)
        let lv = try callJson("pk.levels", [
            "spec": spec,
            "doses": [dose],
            "epochsSec": [baseEpoch, baseEpoch + 2_700, baseEpoch + 7_200],
            "historyStartEpochSec": baseEpoch,
            "historyEndEpochSec": baseEpoch + 14_400,
        ])
        let central = try XCTUnwrap(lv["central"] as? [Double])
        XCTAssertEqual(central.count, 3)
        XCTAssertEqual(central[0], 0.0, accuracy: 1e-9)
        XCTAssertGreaterThan(central[1], central[2])
        XCTAssertGreaterThan(try XCTUnwrap(lv["historyPeak"] as? Double), 130.0)

        // 4. pk.curve + D34 B2 ClearBelow three-way distinction (absent vs false vs numeric)
        let curveDefault = try callJson("pk.curve", [
            "spec": spec,
            "doses": [dose],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 12 * 3_600,
            "stepSec": 1_800,
        ])
        let smDefault = try XCTUnwrap(curveDefault["systemicMass"] as? [String: Any])
        let clear50 = try int64(smDefault["clearBelowThresholdEpochSec"])
        XCTAssertGreaterThan(clear50, baseEpoch)

        let curveNone = try callJson("pk.curve", [
            "spec": spec,
            "doses": [dose],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 12 * 3_600,
            "stepSec": 1_800,
            "clearBelowThresholdCanonical": false,
        ])
        let smNone = try XCTUnwrap(curveNone["systemicMass"] as? [String: Any])
        XCTAssertTrue(smNone["clearBelowThresholdEpochSec"] == nil || smNone["clearBelowThresholdEpochSec"] is NSNull)

        let curveCustomThr = try callJson("pk.curve", [
            "spec": spec,
            "doses": [dose],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 12 * 3_600,
            "stepSec": 1_800,
            "clearBelowThresholdCanonical": 10.0,
        ])
        let smCustom = try XCTUnwrap(curveCustomThr["systemicMass"] as? [String: Any])
        let clear10 = try int64(smCustom["clearBelowThresholdEpochSec"])
        XCTAssertGreaterThan(clear10, clear50)

        // 5. pk.dosePreview
        let preview = try callJson("pk.dosePreview", [
            "spec": spec,
            "existingDoses": [],
            "proposedDose": dose,
            "startEpochSec": baseEpoch,
            "bedtimeEpochSec": baseEpoch + 12 * 3_600,
            "steps": 24,
        ])
        XCTAssertEqual(preview["isKinetic"] as? Bool, true)
        XCTAssertEqual((preview["projected"] as? [Double])?.count, 25)

        // 6. pk.steadyState
        let ss = try callJson("pk.steadyState", [
            "doseCanonical": 0.5,
            "bioavailability": 0.89,
            "halfLifeHours": 168.0,
            "timeToPeakHours": 48.0,
            "intervalHours": 168.0,
        ])
        XCTAssertEqual(try XCTUnwrap(ss["accumulationRatio"] as? Double), 2.0, accuracy: 1e-5)

        // 7. pk.trialProtocolAdvice
        let advice = try callJson("pk.trialProtocolAdvice", ["compoundId": "semaglutide_sc"])
        XCTAssertEqual(advice["recommendedWashoutDays"] as? Int, 37)

        // 8. pk.biometricOverlay
        let overlay = try callJson("pk.biometricOverlay", [
            "spec": spec,
            "confirmedDoses": [dose],
            "windowStartDayIso": "2025-10-09",
            "windowEndDayIso": "2025-10-10",
            "zone": ["offsetSec": 0],
        ])
        XCTAssertEqual((overlay["days"] as? [[String: Any]])?.count, 2)

        // 9. pk.multiCompound24h
        let mc24 = try callJson("pk.multiCompound24h", [
            "compounds": [["spec": spec, "doses": [dose]]],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 86_400,
            "stepSec": 3_600,
        ])
        let chart = try XCTUnwrap(mc24["chart"] as? [String: Any])
        XCTAssertEqual(chart["yAxisMode"] as? String, "EXACT_SINGLE_COMPOUND")

        // 10. pk.multiCompoundSeries
        let mcs = try callJson("pk.multiCompoundSeries", [
            "evaluated": [
                [
                    "compoundId": "caffeine",
                    "compoundName": "Caffeine",
                    "kind": "systemicMass",
                    "displayUnit": "MG",
                    "peak": 120.0,
                    "points": [["epochSec": baseEpoch, "value": 60.0], ["epochSec": baseEpoch + 3_600, "value": 120.0]],
                ],
                [
                    "compoundId": "ethanol",
                    "compoundName": "Ethanol",
                    "kind": "ethanolBac",
                    "peak": 0.04,
                    "points": [["epochSec": baseEpoch, "value": 0.04], ["epochSec": baseEpoch + 3_600, "value": 0.02]],
                ],
            ],
        ])
        XCTAssertEqual(mcs["yAxisMode"] as? String, "NORMALIZED_PCT_OF_PEAK")

        // 11. pk.recommendedLookback
        let lookback = try callJson("pk.recommendedLookback", ["maxHalfLifeHours": 200.0])
        XCTAssertEqual(try int64(lookback["lookbackSec"]), 6 * 200 * 3_600)

        XCTAssertEqual(try catalog(), PkCompoundCatalog.all)

        // Refusal contracts: unknown op, malformed JSON, non-finite NaN/Infinity
        let unknown = try callJson("pk.bogus", [:])
        XCTAssertNotNil(unknown["error"])

        let badJson = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Bridge.call("pk.curve", "{bad").utf8)) as? [String: Any])
        XCTAssertNotNil(badJson["error"])

        let nanLookback = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(Bridge.call("pk.recommendedLookback", #"{"maxHalfLifeHours":"NaN"}"#).utf8)) as? [String: Any])
        XCTAssertNotNil(nanLookback["error"])

        let infLookback = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(Bridge.call("pk.recommendedLookback", #"{"maxHalfLifeHours":"Infinity"}"#).utf8)) as? [String: Any])
        XCTAssertNotNil(infLookback["error"])
    }

    // MARK: - 2. doses-124 DosesLeftOut, Volume heldMg, and Unknown-Dose Honesty over CorePk Wire

    func testDosesLeftOutMeasuredVolumeHeldMgAndUnknownDoseHonestyAcrossPureOps() throws {
        let spec: [String: Any] = ["compoundId": "caffeine"]
        let unmeasuredMl: [String: Any] = [
            "id": "ml_unmeasured",
            "compoundId": "caffeine",
            "amount": 2.0,
            "unit": "ML",
            "takenAtEpochSec": baseEpoch,
        ]
        let wrongIu: [String: Any] = [
            "id": "iu_wrong",
            "compoundId": "caffeine",
            "amount": 1000.0,
            "unit": "IU",
            "takenAtEpochSec": baseEpoch,
        ]
        let measuredMl: [String: Any] = [
            "id": "ml_measured",
            "compoundId": "caffeine",
            "amount": 2.0,
            "unit": "ML",
            "takenAtEpochSec": baseEpoch,
            "heldMg": 200.0,
            "fedState": "FASTED",
        ]
        let unknownDose: [String: Any] = [
            "id": "unk_1",
            "compoundId": "caffeine",
            "amount": 0.0,
            "unit": "MG",
            "takenAtEpochSec": baseEpoch,
            "doseUnknown": true,
        ]

        // Unmeasured mL + IU caffeine doses do not crash pk.caffeineAtBedtime; residual is nil and dosesLeftOut names 2 doses
        let leftOutOnly = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [unmeasuredMl, wrongIu],
            "bedtimeEpochSec": baseEpoch + 5 * 3_600,
        ])
        XCTAssertTrue(leftOutOnly["residualMgAtBedtime"] == nil || leftOutOnly["residualMgAtBedtime"] is NSNull)
        let loDict = try XCTUnwrap(leftOutOnly["dosesLeftOut"] as? [String: Any])
        XCTAssertEqual(loDict["count"] as? Int, 2)

        // Measured mL dose with heldMg=200 mg evaluates identically to 200 mg oral caffeine
        let measuredBed = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [measuredMl],
            "bedtimeEpochSec": baseEpoch + Int64(5.5 * 3_600.0),
        ])
        XCTAssertEqual(try XCTUnwrap(measuredBed["residualMgAtBedtime"] as? Double), 101.5360, accuracy: 1e-3)
        XCTAssertEqual(try XCTUnwrap(measuredBed["totalDailyMg"] as? Double), 200.0, accuracy: 1e-6)

        // Unknown dose preserves hasUnknownDose == true on pk.curve without fabricating mass
        let unknownCurve = try callJson("pk.curve", [
            "spec": spec,
            "doses": [unknownDose],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 6 * 3_600,
        ])
        let smUnk = try XCTUnwrap(unknownCurve["systemicMass"] as? [String: Any])
        XCTAssertEqual(smUnk["hasUnknownDose"] as? Bool, true)
        XCTAssertEqual(try XCTUnwrap(smUnk["peakCanonical"] as? Double), 0.0, accuracy: 1e-12)
    }

    // MARK: - 3. Late-Caffeine Parser & Instantaneous Decay Arithmetic (Migrated from PharmacokineticsTest & ConciergeTwentyFixtureTest)

    func testInstantaneousCaffeineDecayMultiDoseRiskTiersAndLateCaffeine300MgScenario() throws {
        let t0 = baseEpoch
        let halfLifeSec = Int64(5.5 * 3_600.0)

        XCTAssertEqual(try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200.0, takenAtEpochSec: t0, targetEpochSec: t0 - 60, halfLifeHours: 5.5), 0.0, accuracy: 1e-9)
        XCTAssertEqual(try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200.0, takenAtEpochSec: t0, targetEpochSec: t0, halfLifeHours: 5.5), 200.0, accuracy: 1e-9)
        XCTAssertEqual(try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200.0, takenAtEpochSec: t0, targetEpochSec: t0 + halfLifeSec, halfLifeHours: 5.5), 100.0, accuracy: 1e-6)
        XCTAssertEqual(try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200.0, takenAtEpochSec: t0, targetEpochSec: t0 + 2 * halfLifeSec, halfLifeHours: 5.5), 50.0, accuracy: 1e-6)
        XCTAssertEqual(try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200.0, takenAtEpochSec: t0, targetEpochSec: t0 + 3 * halfLifeSec, halfLifeHours: 5.5), 25.0, accuracy: 1e-6)

        // ConciergeTwentyFixtureTest / JournalSentenceParserTest late-caffeine case: 300 mg at 08:00, bedtime at 20:15 (12.25 h)
        // 300 * 0.5^(12.25 / 5.5) = 64.08 mg instantaneous; Bateman oral 300 mg @ 08:00 -> ~65.07 mg (>= 50 mg MODERATE)
        let morning8am = baseEpoch
        let bedtime2015 = morning8am + Int64(12.25 * 3_600.0)
        let dose300: [String: Any] = [
            "id": "caf300",
            "compoundId": "caffeine",
            "amount": 300.0,
            "unit": "MG",
            "takenAtEpochSec": morning8am,
            "fedState": "FASTED",
        ]
        let inst300 = try callJson("pk.caffeineAtBedtime", [
            "model": "instantaneous",
            "doses": [dose300],
            "bedtimeEpochSec": bedtime2015,
        ])
        XCTAssertEqual(inst300["riskTier"] as? String, "MODERATE")
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(inst300["residualMgAtBedtime"] as? Double), 50.0)

        let bateman300 = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [dose300],
            "bedtimeEpochSec": bedtime2015,
        ])
        XCTAssertEqual(bateman300["riskTier"] as? String, "MODERATE")
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(bateman300["residualMgAtBedtime"] as? Double), 50.0)

        // Multi-dose LOW / MODERATE / HIGH risk tiers + monotonic post-dose decay
        let afternoon2pm = morning8am + 6 * 3_600
        let late5pm = morning8am + 9 * 3_600
        let bedtime1030pm = morning8am + Int64(14.5 * 3_600.0)

        let d1: [String: Any] = ["id": "c1", "compoundId": "caffeine", "amount": 150.0, "unit": "MG", "takenAtEpochSec": morning8am]
        let d2: [String: Any] = ["id": "c2", "compoundId": "caffeine", "amount": 120.0, "unit": "MG", "takenAtEpochSec": afternoon2pm]
        let d3: [String: Any] = ["id": "c3", "compoundId": "caffeine", "amount": 120.0, "unit": "MG", "takenAtEpochSec": late5pm]

        let low = try callJson("pk.caffeineAtBedtime", ["model": "instantaneous", "doses": [d1], "bedtimeEpochSec": bedtime1030pm])
        XCTAssertEqual(low["riskTier"] as? String, "LOW")
        XCTAssertLessThan(try XCTUnwrap(low["residualMgAtBedtime"] as? Double), 50.0)

        let mod = try callJson("pk.caffeineAtBedtime", ["model": "instantaneous", "doses": [d1, d2], "bedtimeEpochSec": bedtime1030pm])
        XCTAssertEqual(mod["riskTier"] as? String, "MODERATE")
        let modMg = try XCTUnwrap(mod["residualMgAtBedtime"] as? Double)
        XCTAssertTrue((50.0...100.0).contains(modMg))

        let high = try callJson("pk.caffeineAtBedtime", ["model": "instantaneous", "doses": [d1, d2, d3], "bedtimeEpochSec": bedtime1030pm])
        XCTAssertEqual(high["riskTier"] as? String, "HIGH")
        XCTAssertGreaterThanOrEqual(try XCTUnwrap(high["residualMgAtBedtime"] as? Double), 100.0)

        // Post-absorption Bateman tail (from late5pm + 2h to bedtime1030pm) is strictly non-increasing
        var grid: [Int64] = []
        var t = late5pm + 2 * 3_600
        while t <= bedtime1030pm {
            grid.append(t)
            t += 1_800
        }
        let tail = try callJson("pk.levels", [
            "spec": ["compoundId": "caffeine"],
            "doses": [d1, d2, d3],
            "epochsSec": grid,
        ])
        let tailCentral = try XCTUnwrap(tail["central"] as? [Double])
        XCTAssertGreaterThanOrEqual(tailCentral.count, 7)
        for i in 1..<tailCentral.count {
            XCTAssertLessThanOrEqual(tailCentral[i], tailCentral[i - 1] + 1e-9)
        }
    }

    // MARK: - 4. Numerical Reference Vectors V01–V12 (Migrated from PkReferenceVectorsTest)

    func testV01AndV02OralCaffeineBatemanReferenceVectorsAndBedtimeClearance() throws {
        let solved = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 0.75, halfLifeHours: 5.5)
        XCTAssertEqual(solved.kePerHour, 0.12602676, accuracy: 1e-6)
        XCTAssertEqual(solved.kaPerHour, 5.04577698, accuracy: 1e-6)
        XCTAssertEqual(solved.regime, .normalAbsorption)
        XCTAssertLessThanOrEqual(solved.iterations, 8)

        let expectedRows: [(Double, Double, Double, Double, Double)] = [
            (0.00, 0.0000, 198.0000, 198.0000, 200.0000),
            (0.25, 139.2546, 195.3370, 56.0824, 193.7969),
            (0.75, 180.1423, 184.6416, 4.4994, 181.9619),
            (2.00, 157.8198, 157.8280, 0.0082, 155.4406),
            (5.50, 101.5360, 101.5360, 0.0000, 100.0000),
            (12.00, 44.7566, 44.7566, 0.0000, 44.0796),
            (27.50, 6.3460, 6.3460, 0.0000, 6.2500),
        ]
        for (t, expC, expT, expD, expLegacy) in expectedRows {
            let c = PkSolver.batemanCentral(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: t)
            let tot = PkSolver.batemanTotal(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: t)
            let dep = PkSolver.batemanDepot(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: solved.kaPerHour, elapsedHours: t)
            let leg = try Pharmacokinetics.instantaneousDecayFromSingleDose(
                doseMg: 200.0, takenAtEpochSec: baseEpoch, targetEpochSec: baseEpoch + Int64(t * 3_600.0), halfLifeHours: 5.5)
            XCTAssertEqual(c, expC, accuracy: 1e-4)
            XCTAssertEqual(tot, expT, accuracy: 1e-4)
            XCTAssertEqual(dep, expD, accuracy: 1e-4)
            XCTAssertEqual(leg, expLegacy, accuracy: 1e-4)
        }

        // PK-F01: dA_central/dt == 0 at t = Tmax
        let h = 1e-6
        let cPlus = PkSolver.batemanCentral(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: 0.75 + h)
        let cMinus = PkSolver.batemanCentral(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: 0.75 - h)
        XCTAssertEqual((cPlus - cMinus) / (2.0 * h), 0.0, accuracy: 1e-6)

        // V02: Stacked multi-dose oral caffeine & bedtime clearance via CorePk
        let t0800 = baseEpoch
        let t1400 = t0800 + 6 * 3_600
        let t1445 = t0800 + Int64(6.75 * 3_600.0)
        let t2300 = t0800 + 15 * 3_600
        let doses = [
            try PkDoseInput(id: "c1", compoundId: "caffeine", quantity: DoseQuantity(150.0, .mg), takenAtEpochSec: t0800, fedState: .fasted),
            try PkDoseInput(id: "c2", compoundId: "caffeine", quantity: DoseQuantity(120.0, .mg), takenAtEpochSec: t1400, fedState: .fasted),
        ]
        let resolved = try doses.compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, $0, mealEpochsSec: []) }

        let pre2 = try PkSolver.evaluateSuperpositionAt(Array(resolved.prefix(1)), t1400)
        XCTAssertEqual(pre2.central, 71.5015, accuracy: 1e-4)
        XCTAssertEqual(pre2.total, 71.5015, accuracy: 1e-4)

        let post2 = try PkSolver.evaluateSuperpositionAt(resolved, t1400)
        XCTAssertEqual(post2.central, 71.5015, accuracy: 1e-4)
        XCTAssertEqual(post2.total, 190.3015, accuracy: 1e-4)

        let peak2 = try PkSolver.evaluateSuperpositionAt(resolved, t1445)
        XCTAssertEqual(peak2.central, 173.1381, accuracy: 1e-4)
        XCTAssertEqual(peak2.total, 175.8377, accuracy: 1e-4)

        let clear50 = try XCTUnwrap(PkSolver.findClearBelowEpochSec(resolved, thresholdCanonical: 50.0, referenceEpochSec: t0800))
        let clear10 = try XCTUnwrap(PkSolver.findClearBelowEpochSec(resolved, thresholdCanonical: 10.0, referenceEpochSec: t0800))
        XCTAssertEqual(Double(clear50 - t0800) / 3_600.0, 16.7315, accuracy: 1e-3)
        XCTAssertEqual(Double(clear10 - t0800) / 3_600.0, 29.5021, accuracy: 1e-3)

        let wireBed = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [
                ["id": "c1", "compoundId": "caffeine", "amount": 150.0, "unit": "MG", "takenAtEpochSec": t0800, "fedState": "FASTED"],
                ["id": "c2", "compoundId": "caffeine", "amount": 120.0, "unit": "MG", "takenAtEpochSec": t1400, "fedState": "FASTED"],
            ],
            "bedtimeEpochSec": t2300,
        ])
        XCTAssertEqual(try XCTUnwrap(wireBed["residualMgAtBedtime"] as? Double), 62.1925, accuracy: 1e-4)
        XCTAssertEqual(wireBed["riskTier"] as? String, "MODERATE")
        XCTAssertEqual(try XCTUnwrap(wireBed["totalDailyMg"] as? Double), 270.0, accuracy: 1e-6)
        let wireClear50 = try int64(wireBed["clearBelowCautionEpochSec"])
        XCTAssertEqual(Double(wireClear50 - t0800) / 3_600.0, 16.7315, accuracy: 1e-3)
    }

    func testV03V04V05Glp1AccumulationTitrationAndSteadyState() throws {
        // V03: Semaglutide SC
        let semaSolved = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 48.0, halfLifeHours: 168.0)
        XCTAssertEqual(semaSolved.kePerHour, 0.00412588, accuracy: 1e-6)
        XCTAssertEqual(semaSolved.kaPerHour, 0.05984377, accuracy: 1e-6)

        let semaSsWire = try callJson("pk.steadyState", [
            "doseCanonical": 0.5,
            "bioavailability": 0.89,
            "halfLifeHours": 168.0,
            "timeToPeakHours": 48.0,
            "intervalHours": 168.0,
        ])
        let semaTmaxSs = try XCTUnwrap(semaSsWire["steadyStateTmaxHours"] as? Double)
        let semaTroughSs = try XCTUnwrap(semaSsWire["steadyStateTroughCanonical"] as? Double)
        let semaPeakSs = try XCTUnwrap(semaSsWire["steadyStatePeakCanonical"] as? Double)
        XCTAssertEqual(try XCTUnwrap(semaSsWire["accumulationRatio"] as? Double), 2.000000, accuracy: 1e-5)
        XCTAssertEqual(semaTmaxSs, 35.5605, accuracy: 1e-4)
        XCTAssertEqual(semaTroughSs, 0.477931, accuracy: 1e-4)
        XCTAssertEqual(semaPeakSs, 0.768548, accuracy: 1e-4)
        XCTAssertEqual(try XCTUnwrap(semaSsWire["hoursTo90Pct"] as? Double) / 24.0, 23.3, accuracy: 0.1)
        XCTAssertEqual(try XCTUnwrap(semaSsWire["hoursTo95Pct"] as? Double) / 24.0, 30.3, accuracy: 0.1)
        XCTAssertEqual(try XCTUnwrap(semaSsWire["hoursTo97Pct"] as? Double) / 24.0, 35.4, accuracy: 0.1)

        let semaDoses = try (0..<10).map { w in
            try PkDoseInput(id: "sema_w\(w + 1)", compoundId: "semaglutide_sc", quantity: DoseQuantity(0.5, .mg),
                            takenAtEpochSec: baseEpoch + Int64(w) * 168 * 3_600, route: .subcutaneous)
        }
        let semaResolved = try semaDoses.compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.semaglutideSC, $0, mealEpochsSec: []) }
        func evalSema(_ hours: Double, excludeBoundary: Bool = false) throws -> (central: Double, total: Double) {
            let evalSec = baseEpoch + Int64((hours * 3_600.0).rounded())
            let active = excludeBoundary ? semaResolved.filter { $0.dose.takenAtEpochSec < evalSec } : semaResolved
            return try PkSolver.evaluateSuperpositionAt(active, evalSec)
        }
        XCTAssertEqual(try evalSema(48.0).central, 0.365049, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(48.0).total, 0.390217, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(168.0, excludeBoundary: true).central, 0.238955, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(504.0, excludeBoundary: true).central, 0.418187, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(504.0 + semaTmaxSs).central, 0.716957, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(552.0).central, 0.708119, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(840.0, excludeBoundary: true).central, 0.462995, accuracy: 1e-4)
        XCTAssertEqual(try evalSema(840.0 + semaTmaxSs).central, 0.755650, accuracy: 1e-4)
        XCTAssertLessThan(abs(try evalSema(1_344.0, excludeBoundary: true).central - semaTroughSs) / semaTroughSs, 0.005)
        XCTAssertLessThan(abs(try evalSema(1_344.0 + semaTmaxSs).central - semaPeakSs) / semaPeakSs, 0.005)

        // V04: Tirzepatide SC 2.5 -> 5.0 mg step
        let tirzSs = try PkSteadyState.evaluateSteadyState(doseCanonical: 5.0, bioavailability: 0.80, halfLifeHours: 120.0, timeToPeakHours: 24.0, intervalHours: 168.0)
        XCTAssertEqual(tirzSs.accumulationRatio, 1.610122, accuracy: 1e-5)
        XCTAssertEqual(tirzSs.steadyStateTmaxHours, 20.3979, accuracy: 1e-4)
        XCTAssertEqual(tirzSs.steadyStateTroughCanonical, 2.547096, accuracy: 1e-4)
        XCTAssertEqual(tirzSs.steadyStatePeakCanonical, 5.724650, accuracy: 1e-4)

        let tirzDoses = try (0..<8).map { w in
            try PkDoseInput(id: "tirz_w\(w + 1)", compoundId: "tirzepatide_sc", quantity: DoseQuantity(w < 4 ? 2.5 : 5.0, .mg),
                            takenAtEpochSec: baseEpoch + Int64(w) * 168 * 3_600, route: .subcutaneous)
        }
        let tirzResolved = try tirzDoses.compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.tirzepatideSC, $0, mealEpochsSec: []) }
        func evalTirz(_ hours: Double, excludeBoundary: Bool = false) throws -> (central: Double, total: Double) {
            let evalSec = baseEpoch + Int64((hours * 3_600.0).rounded())
            let active = excludeBoundary ? tirzResolved.filter { $0.dose.takenAtEpochSec < evalSec } : tirzResolved
            return try PkSolver.evaluateSuperpositionAt(active, evalSec)
        }
        XCTAssertEqual(try evalTirz(24.0).central, 1.741101, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(168.0, excludeBoundary: true).central, 0.790964, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(672.0, excludeBoundary: true).central, 1.247291, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(672.0 + tirzSs.steadyStateTmaxHours).central, 4.569314, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(696.0).central, 4.568032, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(1_176.0, excludeBoundary: true).central, 2.476374, accuracy: 1e-4)
        XCTAssertEqual(try evalTirz(1_176.0 + tirzSs.steadyStateTmaxHours).central, 5.661789, accuracy: 1e-4)

        // V05: Daily Liraglutide SC
        let liraSs = try PkSteadyState.evaluateSteadyState(doseCanonical: 1.8, bioavailability: 0.55, halfLifeHours: 13.0, timeToPeakHours: 10.0, intervalHours: 24.0)
        XCTAssertEqual(liraSs.accumulationRatio, 1.385296, accuracy: 1e-5)
        XCTAssertEqual(liraSs.steadyStateTmaxHours, 7.3183, accuracy: 1e-4)
        XCTAssertEqual(liraSs.steadyStateTroughCanonical, 0.532421, accuracy: 1e-4)
        XCTAssertEqual(liraSs.steadyStatePeakCanonical, 0.928355, accuracy: 1e-4)

        let liraDoses = try (0..<6).map { d in
            try PkDoseInput(id: "lira_d\(d + 1)", compoundId: "liraglutide_sc", quantity: DoseQuantity(1.8, .mg),
                            takenAtEpochSec: baseEpoch + Int64(d) * 24 * 3_600, route: .subcutaneous)
        }
        let liraResolved = try liraDoses.compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.liraglutideSC, $0, mealEpochsSec: []) }
        let d6Peak = try PkSolver.evaluateSuperpositionAt(liraResolved, baseEpoch + Int64(((120.0 + liraSs.steadyStateTmaxHours) * 3_600.0).rounded())).central
        XCTAssertLessThan(abs(d6Peak - liraSs.steadyStatePeakCanonical) / liraSs.steadyStatePeakCanonical, 0.005)
    }

    func testV06V07V08V09V10V11V12VectorsAcrossSolverAndPureWire() throws {
        // V06: L'Hopital singular limit ka == ke & C1 seam continuity
        let ke4 = try PkSolver.eliminationRateKe(4.0)
        let tmax4 = 1.0 / ke4
        let singular = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax4, halfLifeHours: 4.0)
        XCTAssertEqual(singular.regime, .singularLhopital)
        XCTAssertEqual(singular.kaPerHour, ke4, accuracy: 1e-12)
        XCTAssertEqual(PkSolver.batemanCentral(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke4, kePerHour: ke4, elapsedHours: tmax4), 100.0 * exp(-1.0), accuracy: 1e-10)
        XCTAssertEqual(PkSolver.batemanTotal(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke4, kePerHour: ke4, elapsedHours: tmax4), 200.0 * exp(-1.0), accuracy: 1e-10)

        let below4 = PkSolver.batemanCentral(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke4 + 0.999e-6, kePerHour: ke4, elapsedHours: tmax4)
        let above4 = PkSolver.batemanCentral(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke4 + 1.001e-6, kePerHour: ke4, elapsedHours: tmax4)
        XCTAssertLessThan(abs(below4 - above4), 1e-5)

        let ke168 = try PkSolver.eliminationRateKe(168.0)
        let tmax168 = 1.0 / ke168
        let below168 = PkSolver.batemanCentral(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke168 + 0.999e-6, kePerHour: ke168, elapsedHours: tmax168)
        let above168 = PkSolver.batemanCentral(doseCanonical: 100.0, bioavailability: 1.0, kaPerHour: ke168 + 1.001e-6, kePerHour: ke168, elapsedHours: tmax168)
        XCTAssertLessThan(abs(below168 - above168), 1e-4)

        // V07 + PK-F05: Ethanol 75 kg male & 60 kg female via pk.curve + 2x sequential non-linear clearance
        let twoDrinks: [[String: Any]] = [["id": "e1", "compoundId": "ethanol", "amount": 28.0, "unit": "G", "takenAtEpochSec": baseEpoch]]
        let maleWire = try callJson("pk.curve", [
            "spec": ["compoundId": "ethanol"],
            "doses": twoDrinks,
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 6 * 3_600,
            "stepSec": 3_600,
            "bodyWeightKg": 75.0,
            "bodySex": "male",
        ])
        let maleEth = try XCTUnwrap(maleWire["ethanolBac"] as? [String: Any])
        let malePts = try XCTUnwrap(maleEth["points"] as? [[String: Any]])
        XCTAssertEqual(try XCTUnwrap(malePts[0]["zeroOrderGdL"] as? Double), 0.05490, accuracy: 1e-4)
        XCTAssertEqual(try XCTUnwrap(malePts[3]["michaelisMentenGdL"] as? Double), 0.01377, accuracy: 1e-4)
        XCTAssertEqual(Double(try int64(maleEth["zeroOrderClearedByEpochSec"]) - baseEpoch) / 3_600.0, 3.66, accuracy: 0.01)
        XCTAssertEqual(Double(try int64(maleEth["clearedByEpochSec"]) - baseEpoch) / 3_600.0, 4.00, accuracy: 0.01)

        let femaleWire = try callJson("pk.curve", [
            "spec": ["compoundId": "ethanol"],
            "doses": twoDrinks,
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 6 * 3_600,
            "stepSec": 3_600,
            "bodyWeightKg": 60.0,
            "bodySex": "female",
        ])
        let femaleEth = try XCTUnwrap(femaleWire["ethanolBac"] as? [String: Any])
        XCTAssertEqual(Double(try int64(femaleEth["clearedByEpochSec"]) - baseEpoch) / 3_600.0, 5.66, accuracy: 0.01)

        let male75 = try PkBodyContext(weightKg: 75.0, sex: "male")
        let oneDrinkCurve = try PkEthanolModel.evaluateTimeline(
            doses: [try PkDoseInput(id: "e1", compoundId: "ethanol", quantity: DoseQuantity(14.0, .g), takenAtEpochSec: baseEpoch)],
            startEpochSec: baseEpoch, endEpochSec: baseEpoch + 6 * 3_600, body: male75)
        let twoSimCurve = try PkEthanolModel.evaluateTimeline(
            doses: [
                try PkDoseInput(id: "e1", compoundId: "ethanol", quantity: DoseQuantity(14.0, .g), takenAtEpochSec: baseEpoch),
                try PkDoseInput(id: "e2", compoundId: "ethanol", quantity: DoseQuantity(14.0, .g), takenAtEpochSec: baseEpoch),
            ],
            startEpochSec: baseEpoch, endEpochSec: baseEpoch + 6 * 3_600, body: male75)
        let oneZo = Double(try XCTUnwrap(oneDrinkCurve.zeroOrderClearedByEpochSec) - baseEpoch)
        let twoZo = Double(try XCTUnwrap(twoSimCurve.zeroOrderClearedByEpochSec) - baseEpoch)
        XCTAssertEqual(twoZo / oneZo, 2.0, accuracy: 1e-3)

        // V08: IR vs Bimodal ER Melatonin nocturnal plateau > 55 mcg across 1.0..4.5 h
        guard case .bimodalRelease(let erModel) = PkCompoundCatalog.melatoninER.model else {
            return XCTFail("Expected bimodalRelease on melatonin_er")
        }
        for step in 10...45 {
            let t = Double(step) / 10.0
            let erMcg = try PkSolver.bimodalCentral(doseCanonical: 2.0, model: erModel, elapsedHours: t) * 1_000.0
            XCTAssertGreaterThan(erMcg, 55.0)
        }

        // V09: Fed vs Fasted caffeine absorption lag & AUC conservation (D * F / ke = 1571.0949 mg*h)
        let mealMinus30 = baseEpoch - 1_800
        let fastedDose = try PkDoseInput(id: "f1", compoundId: "caffeine", quantity: DoseQuantity(200.0, .mg), takenAtEpochSec: baseEpoch, fedState: .fasted)
        let autoFedDose = try PkDoseInput(id: "f2", compoundId: "caffeine", quantity: DoseQuantity(200.0, .mg), takenAtEpochSec: baseEpoch, fedState: .auto)
        let fastedK = try XCTUnwrap(PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, fastedDose, mealEpochsSec: []))
        let fedK = try XCTUnwrap(PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, autoFedDose, mealEpochsSec: [mealMinus30]))
        XCTAssertEqual(fastedK.kaPerHour, 5.045777, accuracy: 1e-5)
        XCTAssertEqual(fedK.kaPerHour, 1.953170, accuracy: 1e-5)
        XCTAssertEqual(fedK.lagHours, 0.25, accuracy: 1e-9)

        let analyticAuc = (200.0 * 0.99) / fastedK.kePerHour
        XCTAssertEqual(analyticAuc, 1_571.0949, accuracy: 1e-4)
        let dt = 0.01
        let steps = Int(160.0 / dt)
        var fastedAuc = 0.0, fedAuc = 0.0, prevF = 0.0, prevFed = 0.0
        for i in 1...steps {
            let t = Double(i) * dt
            let curF = PkSolver.batemanCentral(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: fastedK.kaPerHour, kePerHour: fastedK.kePerHour, elapsedHours: t, lagHours: 0.0)
            let curFed = PkSolver.batemanCentral(doseCanonical: 200.0, bioavailability: 0.99, kaPerHour: fedK.kaPerHour, kePerHour: fedK.kePerHour, elapsedHours: t, lagHours: fedK.lagHours)
            fastedAuc += 0.5 * (prevF + curF) * dt
            fedAuc += 0.5 * (prevFed + curFed) * dt
            prevF = curF
            prevFed = curFed
        }
        XCTAssertEqual(fastedAuc, analyticAuc, accuracy: 0.05)
        XCTAssertEqual(fedAuc, analyticAuc, accuracy: 0.05)

        // V10: Exact Bateman washout & N-of-1 trial advice over pk.trialProtocolAdvice
        XCTAssertEqual(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 5.5, timeToPeakHours: 0.75), 28.0, accuracy: 0.15)
        XCTAssertEqual(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 13.0, timeToPeakHours: 10.0), 72.9, accuracy: 0.15)
        XCTAssertEqual(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 120.0, timeToPeakHours: 24.0), 614.5, accuracy: 0.25)
        XCTAssertEqual(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 168.0, timeToPeakHours: 48.0), 867.2, accuracy: 0.25)
        XCTAssertEqual((try callJson("pk.trialProtocolAdvice", ["compoundId": "caffeine"]))["recommendedWashoutDays"] as? Int, 2)
        XCTAssertEqual((try callJson("pk.trialProtocolAdvice", ["compoundId": "liraglutide_sc"]))["recommendedWashoutDays"] as? Int, 4)
        XCTAssertEqual((try callJson("pk.trialProtocolAdvice", ["compoundId": "tirzepatide_sc"]))["recommendedWashoutDays"] as? Int, 26)
        XCTAssertEqual((try callJson("pk.trialProtocolAdvice", ["compoundId": "semaglutide_sc"]))["recommendedWashoutDays"] as? Int, 37)
        let creatineAdv = try callJson("pk.trialProtocolAdvice", ["compoundId": "creatine"])
        XCTAssertEqual(creatineAdv["recommendedWashoutDays"] as? Int, 30)
        XCTAssertEqual(creatineAdv["steadyStateRampDays"] as? Int, 28)
        XCTAssertEqual(creatineAdv["isTissueStored"] as? Bool, true)

        // V11: Buccal nicotine repeated daytime dosing
        let nicDoses: [[String: Any]] = [0, 3, 6].enumerated().map { idx, h in
            ["id": "nic_\(idx)", "compoundId": "nicotine_buccal", "amount": 4.0, "unit": "MG",
             "takenAtEpochSec": baseEpoch + Int64(h) * 3_600, "route": "BUCCAL"]
        }
        let nicLevels = try callJson("pk.levels", [
            "spec": ["compoundId": "nicotine_buccal"],
            "doses": nicDoses,
            "epochsSec": [baseEpoch + 1_800, baseEpoch + Int64(3.5 * 3_600.0), baseEpoch + Int64(6.5 * 3_600.0), baseEpoch + 14 * 3_600],
        ])
        let nicC = try XCTUnwrap(nicLevels["central"] as? [Double])
        XCTAssertEqual(nicC[0], 1.6818, accuracy: 1e-4)
        XCTAssertEqual(nicC[1], 2.3124, accuracy: 1e-4)
        XCTAssertEqual(nicC[2], 2.5353, accuracy: 1e-4)
        XCTAssertEqual(nicC[3], 0.1960, accuracy: 1e-4)

        // V12: Unit-family mismatch on direct PkEngine throws, non-kinetic refusal & 28-day creatine saturation via pk.curve
        XCTAssertThrowsError(try PkEngine.evaluateCurve(
            compound: PkCompoundCatalog.caffeine,
            doses: [try PkDoseInput(id: "bad", compoundId: "caffeine", quantity: DoseQuantity(2_000.0, .iu), takenAtEpochSec: baseEpoch)],
            startEpochSec: baseEpoch, endEpochSec: baseEpoch + 3_600))

        for id in ["vitamin_d3", "omega_3", "electrolytes_sodium", "magnesium_glycinate", "magnesium_l_threonate", "ashwagandha"] {
            let nk = try callJson("pk.curve", [
                "spec": ["compoundId": id],
                "doses": [],
                "startEpochSec": baseEpoch,
                "endEpochSec": baseEpoch + 86_400,
            ])
            if id == "ashwagandha" {
                XCTAssertEqual(nk["kind"] as? String, "systemicMass")
            } else {
                XCTAssertEqual(nk["kind"] as? String, "nonKinetic")
            }
        }

        let crDoses: [[String: Any]] = (0..<28).map { d in
            ["id": "cr_\(d)", "compoundId": "creatine_monohydrate", "amount": 5.0, "unit": "G",
             "takenAtEpochSec": baseEpoch + Int64(d) * 86_400]
        }
        let crWire = try callJson("pk.curve", [
            "spec": ["compoundId": "creatine_monohydrate"],
            "doses": crDoses,
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 27 * 86_400,
        ])
        XCTAssertEqual(crWire["kind"] as? String, "saturationTimeline")
        let sat = try XCTUnwrap(crWire["saturationTimeline"] as? [String: Any])
        XCTAssertEqual(sat["estimatedWashoutDays"] as? Int, 30)
        XCTAssertEqual(try XCTUnwrap(sat["currentSaturationPct"] as? Double), 100.0, accuracy: 1e-6)
    }

    // MARK: - 5. Solver Convergence, Mass Conservation, Superposition Oracle, M1/M2/L1-L3 (Migrated from PkPropertyAndLedgerTest)

    func testPkF03NewtonBisectionConvergenceMassConservationAndSuperpositionOracle() throws {
        let halfLife = 10.0
        let ke = try PkSolver.eliminationRateKe(halfLife)
        let ratios = (0...59).map { i in 1e-4 * pow(5.0 / 1e-4, Double(i) / 59.0) }
            + [1.0 / PkSolver.ln2, 1.0 / PkSolver.ln2 + 1e-7, 1.0 / PkSolver.ln2 - 1e-7]
        for ratio in ratios {
            let tmax = ratio * halfLife
            let res = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax, halfLifeHours: halfLife)
            XCTAssertLessThanOrEqual(res.iterations, 12)
            XCTAssertTrue(res.kaPerHour.isFinite && res.kaPerHour > 0.0)
            let u = log(res.kaPerHour / ke)
            XCTAssertEqual(evalG(u), ke * tmax, accuracy: 1e-11)
            let reconstructed = abs(res.kaPerHour - ke) < 1e-9 ? (1.0 / ke) : (u / (res.kaPerHour - ke))
            XCTAssertEqual(reconstructed, tmax, accuracy: abs(res.kaPerHour - ke) < 1e-6 ? 1e-8 : 1e-10)
        }
        let iv = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 0.0, halfLifeHours: 5.5)
        XCTAssertEqual(iv.regime, .instantaneousIV)
        XCTAssertTrue(iv.kaPerHour.isInfinite)

        // L1: ultra-small alpha = 1e-12
        let ultraFastTmax = 1e-12 / ke
        let ultraRes = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: ultraFastTmax, halfLifeHours: halfLife)
        XCTAssertLessThanOrEqual(ultraRes.iterations, 12)
        let ultraRec = evalG(log(ultraRes.kaPerHour / ke)) / ke
        XCTAssertLessThan(abs(ultraRec - ultraFastTmax) / ultraFastTmax, 1e-12)

        // Mass conservation & monotonicity
        let scenarios: [(Double, Double, Double, Double, Double)] = [
            (200.0, 0.99, 0.75, 5.5, 0.0),
            (0.5, 0.89, 48.0, 168.0, 0.0),
            (100.0, 1.0, 1.0 / (try PkSolver.eliminationRateKe(4.0)), 4.0, 0.0),
            (100.0, 0.8, 15.0, 4.0, 0.5),
        ]
        for (d, f, tmax, th, lag) in scenarios {
            let df = d * f
            let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax, halfLifeHours: th)
            var prevTotal = df
            for step in 0...200 {
                let t = Double(step) * (th * 0.08)
                let c = PkSolver.batemanCentral(doseCanonical: d, bioavailability: f, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: t, lagHours: lag)
                let tot = PkSolver.batemanTotal(doseCanonical: d, bioavailability: f, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: t, lagHours: lag)
                let dep = PkSolver.batemanDepot(doseCanonical: d, bioavailability: f, kaPerHour: s.kaPerHour, elapsedHours: t, lagHours: lag)
                XCTAssertGreaterThanOrEqual(c, 0.0)
                XCTAssertLessThanOrEqual(c, tot + 1e-9)
                XCTAssertLessThanOrEqual(tot, df + 1e-9)
                XCTAssertEqual(tot, dep + c, accuracy: 1e-7)
                XCTAssertLessThanOrEqual(tot, prevTotal + 1e-9)
                prevTotal = tot
            }
        }

        // L3a/L3b/L3c
        let cSmallKm = PkEthanolModel.michaelisMentenConcentrationAfter(0.08, 1.0, vmaxGdLPerHour: 0.05, kmGdL: 1e-5)
        XCTAssertEqual(cSmallKm, 0.0300098, accuracy: 1e-5)

        let male75 = try PkBodyContext(weightKg: 75.0, sex: "male")
        let drinkNow = try PkDoseInput(id: "e1", compoundId: "ethanol", quantity: DoseQuantity(14.0, .g), takenAtEpochSec: baseEpoch)
        let drinkFuture = try PkDoseInput(id: "e2", compoundId: "ethanol", quantity: DoseQuantity(28.0, .g), takenAtEpochSec: baseEpoch + 10 * 3_600)
        let ethSingle = try PkEthanolModel.evaluateTimeline(doses: [drinkNow], startEpochSec: baseEpoch, endEpochSec: baseEpoch + 6 * 3_600, body: male75)
        let ethWithFuture = try PkEthanolModel.evaluateTimeline(doses: [drinkNow, drinkFuture], startEpochSec: baseEpoch, endEpochSec: baseEpoch + 6 * 3_600, body: male75)
        XCTAssertEqual(ethSingle.clearedByEpochSec, ethWithFuture.clearedByEpochSec)

        let gramBed = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [["id": "g1", "compoundId": "caffeine", "amount": 0.2, "unit": "G", "takenAtEpochSec": baseEpoch, "fedState": "FASTED"]],
            "bedtimeEpochSec": baseEpoch + 6 * 3_600,
        ])
        XCTAssertEqual(try XCTUnwrap(gramBed["totalDailyMg"] as? Double), 200.0, accuracy: 1e-9)

        // M1: Mixed fed/fasted & large-then-small clearance finder
        let t0800 = baseEpoch
        let t1900 = t0800 + 11 * 3_600
        let t2000 = t0800 + 12 * 3_600
        let ceA = try callJson("pk.caffeineAtBedtime", [
            "model": "bateman",
            "doses": [
                ["id": "a1", "compoundId": "caffeine", "amount": 115.0, "unit": "MG", "takenAtEpochSec": t0800, "fedState": "FED"],
                ["id": "a2", "compoundId": "caffeine", "amount": 28.0, "unit": "MG", "takenAtEpochSec": t1900, "fedState": "FASTED"],
            ],
            "bedtimeEpochSec": t2000,
        ])
        XCTAssertEqual(ceA["riskTier"] as? String, "MODERATE")
        XCTAssertEqual(try XCTUnwrap(ceA["residualMgAtBedtime"] as? Double), 52.5623, accuracy: 1e-3)
        let ceAClear = try int64(ceA["clearBelowCautionEpochSec"])
        XCTAssertEqual(Double(ceAClear - t2000) / 60.0, 25.24, accuracy: 0.25)

        let ceBResolved = try [
            PkDoseInput(id: "b1", compoundId: "caffeine", quantity: DoseQuantity(200.0, .mg), takenAtEpochSec: t0800, fedState: .fasted),
            PkDoseInput(id: "b2", compoundId: "caffeine", quantity: DoseQuantity(10.0, .mg), takenAtEpochSec: t2000, fedState: .fasted),
        ].compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, $0, mealEpochsSec: []) }
        let ceBClear = try XCTUnwrap(PkSolver.findClearBelowEpochSec(ceBResolved, thresholdCanonical: 50.0, referenceEpochSec: t0800))
        XCTAssertEqual(Double(ceBClear - t0800) / 3_600.0, 12.6952, accuracy: 1e-2)

        let ceB5Resolved = try [
            PkDoseInput(id: "b5_1", compoundId: "caffeine", quantity: DoseQuantity(200.0, .mg), takenAtEpochSec: t0800, fedState: .fasted),
            PkDoseInput(id: "b5_2", compoundId: "caffeine", quantity: DoseQuantity(5.0, .mg), takenAtEpochSec: t2000, fedState: .fasted),
        ].compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, $0, mealEpochsSec: []) }
        let ceB5Clear = try XCTUnwrap(PkSolver.findClearBelowEpochSec(ceB5Resolved, thresholdCanonical: 50.0, referenceEpochSec: t0800))
        XCTAssertEqual(Double(ceB5Clear - t0800) / 3_600.0, 11.1210, accuracy: 1e-2)

        let lowResolved = try [
            PkDoseInput(id: "l1", compoundId: "caffeine", quantity: DoseQuantity(20.0, .mg), takenAtEpochSec: t0800, fedState: .fasted),
            PkDoseInput(id: "l2", compoundId: "caffeine", quantity: DoseQuantity(10.0, .mg), takenAtEpochSec: t1900, fedState: .fasted),
        ].compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, $0, mealEpochsSec: []) }
        XCTAssertNil(try PkSolver.findClearBelowEpochSec(lowResolved, thresholdCanonical: 50.0, referenceEpochSec: t0800))

        // Superposition series matches pointwise oracle + rejects unsorted epochs (even with empty doses)
        XCTAssertThrowsError(try PkSolver.evaluateSuperpositionSeries([], [2_000, 1_000]))
        let unsortedWire = try callJson("pk.levels", [
            "spec": ["compoundId": "caffeine"],
            "doses": [],
            "epochsSec": [2_000, 1_000],
        ])
        XCTAssertNotNil(unsortedWire["error"])

        let meals = [baseEpoch + 3_600, baseEpoch + 25_000, baseEpoch + 55_000]
        let grid = (0..<120).map { baseEpoch + Int64($0) * 900 }
        let kineticSpecs = PkCompoundCatalog.all.filter {
            switch $0.model { case .bateman1Comp, .bimodalRelease: true; default: false }
        }
        for spec in kineticSpecs {
            let doses = try (0..<6).map { k -> PkDoseInput in
                let route: Route = if k == 2, case .bateman1Comp = spec.model { .ivBolus } else { spec.defaultRoute }
                return try PkDoseInput(id: "\(spec.id)_\(k)", compoundId: spec.id, quantity: spec.defaultDose,
                                       takenAtEpochSec: baseEpoch + Int64(k) * 14_400, route: route,
                                       formulation: spec.defaultFormulation, fedState: .auto)
            }
            let resolved = try doses.compactMap { try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: meals) }
            let series = try PkSolver.evaluateSuperpositionSeries(resolved, grid)
            for idx in grid.indices {
                let oracle = try PkSolver.evaluateSuperpositionAt(resolved, grid[idx])
                XCTAssertEqual(series.central[idx], oracle.central, accuracy: 1e-10)
                XCTAssertEqual(series.total[idx], oracle.total, accuracy: 1e-10)
            }
        }
    }

    // MARK: - 6. Ribbon Envelopes, USER_OVERRIDE Collapse & PhaseEnvelope CC0 Curves (Migrated from PkRibbonEnvelopeTest & DoseWikiCatalogParserTest)

    func testPopulationRibbonNonCrossingUserOverrideCollapseAndPhaseEnvelopeMonotonicity() throws {
        // 1. All first-order catalog compounds produce non-crossing [low, high] ribbons via pk.curve
        let firstOrder = PkCompoundCatalog.all.filter {
            switch $0.model { case .bateman1Comp, .bimodalRelease: true; default: false }
        }
        XCTAssertGreaterThanOrEqual(firstOrder.count, 12)
        for spec in firstOrder {
            let tHalf = try XCTUnwrap(spec.halfLifeHours)
            let spanSec = min(max(Int64(tHalf * 4.0 * 3_600.0), 6 * 3_600), 14 * 86_400)
            let stepSec = max(spanSec / 48, 300)
            let ans = try callJson("pk.curve", [
                "spec": ["compoundId": spec.id],
                "doses": [
                    ["id": "d1", "compoundId": spec.id, "amount": spec.defaultDose.amount, "unit": spec.defaultDose.unit.rawValue,
                     "takenAtEpochSec": baseEpoch, "route": spec.defaultRoute.rawValue, "fedState": "FASTED"],
                    ["id": "d2", "compoundId": spec.id, "amount": spec.defaultDose.amount, "unit": spec.defaultDose.unit.rawValue,
                     "takenAtEpochSec": baseEpoch + max(Int64(tHalf * 0.5 * 3_600.0), 1_800), "route": spec.defaultRoute.rawValue, "fedState": "FED"],
                ],
                "startEpochSec": baseEpoch - stepSec,
                "endEpochSec": baseEpoch + spanSec,
                "stepSec": stepSec,
            ])
            let sm = try XCTUnwrap(ans["systemicMass"] as? [String: Any])
            XCTAssertEqual(sm["isRibbonCollapsed"] as? Bool, false)
            let pts = try XCTUnwrap(sm["points"] as? [[String: Any]])
            var sawSpread = false
            for pt in pts {
                let nom = try XCTUnwrap(pt["centralCanonical"] as? Double)
                let low = try XCTUnwrap(pt["centralLowCanonical"] as? Double)
                let high = try XCTUnwrap(pt["centralHighCanonical"] as? Double)
                XCTAssertTrue(low <= nom + 1e-12 && nom <= high + 1e-12)
                if high - low > 1e-6 { sawSpread = true }
            }
            XCTAssertTrue(sawSpread, "Expected positive ribbon spread for \(spec.id)")
        }

        // 2. Compound-level & dose-level USER_OVERRIDE collapse ribbon; clearance window ordering holds on population curve
        let popCurve = try callJson("pk.curve", [
            "spec": ["compoundId": "caffeine"],
            "doses": [
                ["id": "c1", "compoundId": "caffeine", "amount": 150.0, "unit": "MG", "takenAtEpochSec": baseEpoch, "fedState": "FASTED"],
                ["id": "c2", "compoundId": "caffeine", "amount": 120.0, "unit": "MG", "takenAtEpochSec": baseEpoch + 6 * 3_600, "fedState": "FASTED"],
            ],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 24 * 3_600,
            "clearBelowThresholdCanonical": 50.0,
        ])
        let popSm = try XCTUnwrap(popCurve["systemicMass"] as? [String: Any])
        let cLow = try int64(popSm["clearBelowLowEpochSec"])
        let cNom = try int64(popSm["clearBelowThresholdEpochSec"])
        let cHigh = try int64(popSm["clearBelowHighEpochSec"])
        XCTAssertTrue(cLow < cNom && cNom < cHigh)

        let ovrCurve = try callJson("pk.curve", [
            "spec": ["compoundId": "caffeine", "overrideHalfLifeHours": 7.5],
            "doses": [["id": "c1", "compoundId": "caffeine", "amount": 200.0, "unit": "MG", "takenAtEpochSec": baseEpoch, "fedState": "FASTED"]],
            "startEpochSec": baseEpoch,
            "endEpochSec": baseEpoch + 24 * 3_600,
        ])
        let ovrSm = try XCTUnwrap(ovrCurve["systemicMass"] as? [String: Any])
        XCTAssertEqual(ovrSm["isRibbonCollapsed"] as? Bool, true)
        XCTAssertEqual(ovrSm["provenanceTier"] as? String, "USER_OVERRIDE")
        XCTAssertEqual(try int64(ovrSm["clearBelowThresholdEpochSec"]), try int64(ovrSm["clearBelowLowEpochSec"]))
        XCTAssertEqual(try int64(ovrSm["clearBelowThresholdEpochSec"]), try int64(ovrSm["clearBelowHighEpochSec"]))

        // 3. Ethanol population ribbon fast < nominal < slow clearance ordering
        let ethCurve = try callJson("pk.curve", [
            "spec": ["compoundId": "ethanol"],
            "doses": [
                ["id": "e1", "compoundId": "ethanol", "amount": 14.0, "unit": "G", "takenAtEpochSec": baseEpoch],
                ["id": "e2", "compoundId": "ethanol", "amount": 14.0, "unit": "G", "takenAtEpochSec": baseEpoch + 3_600],
            ],
            "startEpochSec": baseEpoch - 900,
            "endEpochSec": baseEpoch + 8 * 3_600,
            "bodyWeightKg": 75.0,
            "bodySex": "male",
        ])
        let eth = try XCTUnwrap(ethCurve["ethanolBac"] as? [String: Any])
        let fClear = try int64(eth["clearedByFastEpochSec"])
        let nClear = try int64(eth["michaelisMentenClearedByEpochSec"])
        let sClear = try int64(eth["clearedBySlowEpochSec"])
        XCTAssertTrue(fClear < nClear && nClear < sClear)

        // 4. PhaseEnvelope bundled dose.wiki CC0 specs + L1 zero-duration fast-phase monotonicity via pk.curve
        let tsvText = try String(contentsOf: locateBundledDoseWikiTsv(), encoding: .utf8)
        let parsedCc0 = DoseWikiCatalogParser.parseTsv(tsvText)
        let bySlug = Dictionary(uniqueKeysWithValues: parsedCc0.map { ($0.id, $0) })
        let targets = ["armodafinil", "modafinil", "piracetam", "ketamine"].compactMap { bySlug[$0] }
        XCTAssertGreaterThanOrEqual(targets.count, 3)

        for cc0Spec in targets {
            guard case .phaseEnvelope(let env) = cc0Spec.model else { return XCTFail("Expected phaseEnvelope") }
            let customData = try Self.encoder.encode(cc0Spec)
            let customJson = try XCTUnwrap(JSONSerialization.jsonObject(with: customData) as? [String: Any])
            let spanSec = Int64((env.totalMaxMin + 120.0) * 60.0)
            let peAns = try callJson("pk.curve", [
                "spec": ["compoundId": cc0Spec.id, "customSpec": customJson],
                "doses": [["id": "p1", "compoundId": cc0Spec.id, "amount": cc0Spec.defaultDose.amount,
                           "unit": cc0Spec.defaultDose.unit.rawValue, "takenAtEpochSec": baseEpoch,
                           "route": cc0Spec.defaultRoute.rawValue]],
                "startEpochSec": baseEpoch - 1_800,
                "endEpochSec": baseEpoch + spanSec,
                "stepSec": 300,
            ])
            XCTAssertEqual(peAns["kind"] as? String, "phaseEnvelope")
            let pe = try XCTUnwrap(peAns["phaseEnvelope"] as? [String: Any])
            XCTAssertEqual(pe["disclaimer"] as? String, PkCurveResult.phaseEnvelopeDisclaimer,
                           "\(cc0Spec.id) phaseEnvelope wire disclaimer drifted")
            XCTAssertGreaterThanOrEqual(try XCTUnwrap(pe["peakIntensity"] as? Double), 0.99)
            let fastEnd = try int64(pe["offsetEndFastEpochSec"])
            let nomEnd = try int64(pe["offsetEndNominalEpochSec"])
            let slowEnd = try int64(pe["offsetEndSlowEpochSec"])
            XCTAssertTrue(fastEnd <= nomEnd && nomEnd <= slowEnd)
            let onsetNom = try int64(pe["onsetNominalEpochSec"])
            XCTAssertGreaterThanOrEqual(onsetNom, baseEpoch, "\(cc0Spec.id) onsetNominalEpochSec preceded dose")
            let peakStartNom = try int64(pe["peakStartNominalEpochSec"])
            XCTAssertGreaterThanOrEqual(peakStartNom, onsetNom,
                                        "\(cc0Spec.id) peakStartNominalEpochSec preceded onsetNominalEpochSec")
            let peakEndNom = try int64(pe["peakEndNominalEpochSec"])
            XCTAssertTrue(peakStartNom <= peakEndNom && peakEndNom <= nomEnd,
                          "\(cc0Spec.id) peakEndNominalEpochSec violated peakStart <= peakEnd <= offsetEndNominal")
            let pts = try XCTUnwrap(pe["points"] as? [[String: Any]])
            XCTAssertFalse(pts.isEmpty, "\(cc0Spec.id) phaseEnvelope points must not be empty")
            XCTAssertEqual(try XCTUnwrap(pts.first?["centralCanonical"] as? Double), 0.0, accuracy: 1e-12)
            XCTAssertEqual(try XCTUnwrap(pts.first?["centralLowCanonical"] as? Double), 0.0, accuracy: 1e-12,
                           "\(cc0Spec.id) pre-dose centralLowCanonical must be 0 within 1e-12")
            XCTAssertEqual(try XCTUnwrap(pts.first?["centralHighCanonical"] as? Double), 0.0, accuracy: 1e-12,
                           "\(cc0Spec.id) pre-dose centralHighCanonical must be 0 within 1e-12")
            XCTAssertEqual(try XCTUnwrap(pts.last?["centralCanonical"] as? Double), 0.0, accuracy: 1e-12)
            XCTAssertEqual(try XCTUnwrap(pts.last?["centralLowCanonical"] as? Double), 0.0, accuracy: 1e-12,
                           "\(cc0Spec.id) post-end centralLowCanonical must return to 0 within 1e-12")
            XCTAssertEqual(try XCTUnwrap(pts.last?["centralHighCanonical"] as? Double), 0.0, accuracy: 1e-12,
                           "\(cc0Spec.id) post-end centralHighCanonical must return to 0 within 1e-12")
            var sawSpread = false
            for pt in pts {
                let nom = try XCTUnwrap(pt["centralCanonical"] as? Double)
                let low = try XCTUnwrap(pt["centralLowCanonical"] as? Double)
                let high = try XCTUnwrap(pt["centralHighCanonical"] as? Double)
                let total = try XCTUnwrap(pt["totalCanonical"] as? Double)
                XCTAssertTrue((0.0...1.0).contains(low) && (0.0...1.0).contains(nom) && (0.0...1.0).contains(high))
                XCTAssertTrue(low <= nom + 1e-12 && nom <= high + 1e-12)
                XCTAssertEqual(total, nom, accuracy: 1e-12,
                               "\(cc0Spec.id) phaseEnvelope wire point must carry zero depot compartment (totalCanonical == centralCanonical)")
                if high - low > 1e-3 { sawSpread = true }
            }
            if env.totalMaxMin > env.totalMinMin {
                XCTAssertTrue(sawSpread, "\(cc0Spec.id) expected positive fast/slow ribbon spread (> 1e-3)")
            }
            let secondDoseOffset = max(Int64(600), Int64((env.totalMinMin * 0.4) * 60.0))
            let multiAns = try callJson("pk.curve", [
                "spec": ["compoundId": cc0Spec.id, "customSpec": customJson],
                "doses": [
                    ["id": "m1", "compoundId": cc0Spec.id, "amount": cc0Spec.defaultDose.amount,
                     "unit": cc0Spec.defaultDose.unit.rawValue, "takenAtEpochSec": baseEpoch,
                     "route": cc0Spec.defaultRoute.rawValue],
                    ["id": "m2", "compoundId": cc0Spec.id, "amount": cc0Spec.defaultDose.amount,
                     "unit": cc0Spec.defaultDose.unit.rawValue, "takenAtEpochSec": baseEpoch + secondDoseOffset,
                     "route": cc0Spec.defaultRoute.rawValue],
                ],
                "startEpochSec": baseEpoch,
                "endEpochSec": baseEpoch + spanSec + 7_200,
                "stepSec": 300,
            ])
            let multiPe = try XCTUnwrap(multiAns["phaseEnvelope"] as? [String: Any])
            let multiPts = try XCTUnwrap(multiPe["points"] as? [[String: Any]])
            XCTAssertFalse(multiPts.isEmpty, "\(cc0Spec.id) multi-dose phaseEnvelope points must not be empty")
            for mPt in multiPts {
                let mLow = try XCTUnwrap(mPt["centralLowCanonical"] as? Double)
                let mNom = try XCTUnwrap(mPt["centralCanonical"] as? Double)
                let mHigh = try XCTUnwrap(mPt["centralHighCanonical"] as? Double)
                XCTAssertTrue((0.0...1.0).contains(mLow) && (0.0...1.0).contains(mNom) && (0.0...1.0).contains(mHigh),
                              "\(cc0Spec.id) multi-dose bounds [0, 1] violated: low=\(mLow) nom=\(mNom) high=\(mHigh)")
                XCTAssertTrue(mLow <= mNom + 1e-12 && mNom <= mHigh + 1e-12,
                              "\(cc0Spec.id) multi-dose non-crossing violated: low=\(mLow) nom=\(mNom) high=\(mHigh)")
            }
            let peAdvice = try callJson("pk.trialProtocolAdvice", ["compoundId": cc0Spec.id, "customSpec": customJson])
            XCTAssertEqual(peAdvice["isNonKinetic"] as? Bool, true)
            XCTAssertTrue(peAdvice["exactWashoutHours"] == nil || peAdvice["exactWashoutHours"] is NSNull)
            XCTAssertGreaterThanOrEqual(try int64(peAdvice["recommendedWashoutDays"]), 1)
        }

        // L1 zero-duration fast phase edge cases
        let edgeEnvelopes = [
            KineticModel.PhaseEnvelope(onsetMinMin: 30, onsetMaxMin: 30, comeupMinMin: 15, comeupMaxMin: 15,
                                       peakMinMin: 0, peakMaxMin: 0, offsetMinMin: 0, offsetMaxMin: 0,
                                       totalMinMin: 30, totalMaxMin: 35),
            KineticModel.PhaseEnvelope(onsetMinMin: 30, onsetMaxMin: 30, comeupMinMin: 0, comeupMaxMin: 0,
                                       peakMinMin: 0, peakMaxMin: 0, offsetMinMin: 0, offsetMaxMin: 0,
                                       totalMinMin: 30, totalMaxMin: 30.5),
        ]
        for (idx, env) in edgeEnvelopes.enumerated() {
            let edgeSpec = PkCompoundSpec(
                id: "edge_fast_\(idx)", name: "Edge \(idx)", category: .referenceCatalog, defaultRoute: .oral,
                defaultFormulation: .immediateRelease, unitFamily: .mass, defaultDose: DoseQuantity(10.0, .mg),
                model: .phaseEnvelope(env),
                provenance: PkProvenance(sourceTier: .dosewikiCC0, citation: "dose.wiki CC0 1.0 test fixture"),
                qualitativeNotes: DoseWikiCatalogParser.qualitativeNote)
            guard case .phaseEnvelope(let curve) = try PkEngine.evaluateCurve(
                compound: edgeSpec,
                doses: [try PkDoseInput(id: "d1", compoundId: edgeSpec.id, quantity: edgeSpec.defaultDose, takenAtEpochSec: baseEpoch)],
                startEpochSec: baseEpoch, endEpochSec: baseEpoch + 3_600, stepSec: 60) else {
                return XCTFail("Expected phaseEnvelope")
            }
            let onset = try XCTUnwrap(curve.onsetNominalEpochSec)
            let pStart = try XCTUnwrap(curve.peakStartNominalEpochSec)
            let pEnd = try XCTUnwrap(curve.peakEndNominalEpochSec)
            let oFast = try XCTUnwrap(curve.offsetEndFastEpochSec)
            let oNom = try XCTUnwrap(curve.offsetEndNominalEpochSec)
            let oSlow = try XCTUnwrap(curve.offsetEndSlowEpochSec)
            XCTAssertTrue(onset <= pStart && pStart <= pEnd && pEnd <= oNom)
            XCTAssertTrue(oFast <= oNom && oNom <= oSlow)
            XCTAssertFalse(curve.points.isEmpty, "Case \(idx) zero-duration phaseEnvelope points must not be empty")
            for pt in curve.points {
                let low = try XCTUnwrap(pt.centralLowCanonical)
                let nom = pt.centralCanonical
                let high = try XCTUnwrap(pt.centralHighCanonical)
                XCTAssertTrue((0.0...1.0).contains(low) && (0.0...1.0).contains(nom) && (0.0...1.0).contains(high),
                              "Case \(idx) zero-duration fast-envelope bounds [0, 1] violated")
                XCTAssertTrue(low <= nom + 1e-12 && nom <= high + 1e-12,
                              "Case \(idx) zero-duration fast-envelope non-crossing violated: low=\(low) nom=\(nom) high=\(high)")
            }
        }
    }

    // MARK: - 7. DST-Safe Biometric Overlay, Local-TZ Anchoring & Capture-Offset Attribution (Migrated from PkD04ForecastAndTzTest & PkPropertyAndLedgerTest)

    func testBiometricOverlayDstTrapezoidWeightsLocalTzStepMarkersAndCaptureOffsetAttribution() throws {
        // 1. 42-day Semaglutide RHR (+4 bpm) & HRV (-6 ms) delta + automatic step marker + Vitamin D3 IU marker
        let startDay = try XCTUnwrap(PkLocalDate(iso: "2026-10-01"))
        let doseStart = startDay.plusDays(14)
        var rhrMap: [String: Double] = [:], hrvMap: [String: Double] = [:]
        for i in 0...41 {
            let iso = startDay.plusDays(Int64(i)).description
            rhrMap[iso] = i < 14 ? 52.0 : 56.0
            hrvMap[iso] = i < 14 ? 68.0 : 62.0
        }
        let semaDoses: [[String: Any]] = [0, 7, 14, 21].enumerated().map { idx, d in
            let day = doseStart.plusDays(Int64(d))
            let epoch = day.epochDay * 86_400 + 8 * 3_600
            return ["id": "s\(idx)", "compoundId": "semaglutide_sc", "amount": idx < 2 ? 0.25 : 0.50,
                    "unit": "MG", "takenAtEpochSec": epoch]
        }
        let semaOverlay = try callJson("pk.biometricOverlay", [
            "spec": ["compoundId": "semaglutide_sc"],
            "confirmedDoses": semaDoses,
            "dailyRhrBpm": rhrMap,
            "dailyHrvMs": hrvMap,
            "windowStartDayIso": startDay.description,
            "windowEndDayIso": startDay.plusDays(41).description,
            "zone": ["offsetSec": 0],
        ])
        XCTAssertEqual((semaOverlay["days"] as? [[String: Any]])?.count, 42)
        XCTAssertEqual(try XCTUnwrap(semaOverlay["deltaRhrBpm"] as? Double), 4.0, accuracy: 1e-6)
        XCTAssertEqual(try XCTUnwrap(semaOverlay["deltaHrvMs"] as? Double), -6.0, accuracy: 1e-6)
        let stepIso = doseStart.plusDays(14).description
        let stepRow = try XCTUnwrap((semaOverlay["days"] as? [[String: Any]])?.first { ($0["dayIso"] as? String) == stepIso })
        XCTAssertEqual(stepRow["titrationStepLabel"] as? String, "0.25 mg → 0.5 mg")

        // Vitamin D3 scheduled step preserves IU formatting ("2000 IU -> 4000 IU")
        let vdOverlay = try callJson("pk.biometricOverlay", [
            "spec": ["compoundId": "vitamin_d3"],
            "confirmedDoses": [
                ["id": "vd1", "compoundId": "vitamin_d3", "amount": 2_000.0, "unit": "IU",
                 "takenAtEpochSec": startDay.epochDay * 86_400 + 8 * 3_600, "scheduleId": "sched_vitd"],
                ["id": "vd2", "compoundId": "vitamin_d3", "amount": 4_000.0, "unit": "IU",
                 "takenAtEpochSec": startDay.plusDays(3).epochDay * 86_400 + 8 * 3_600, "scheduleId": "sched_vitd"],
            ],
            "windowStartDayIso": startDay.description,
            "windowEndDayIso": startDay.plusDays(3).description,
            "zone": ["offsetSec": 0],
        ])
        let vdStep = try XCTUnwrap((vdOverlay["days"] as? [[String: Any]])?.last)
        XCTAssertEqual(vdStep["titrationStepLabel"] as? String, "2000 IU → 4000 IU")

        // 2. DST 23h and 25h biological-day trapezoid weights (America/New_York & Europe/London explicit transition tables)
        let nyRecord = GooseZoneRecord(offsetSec: -18_000, transitions: [
            .init(epochSec: 1_772_953_200, offsetSec: -14_400), // 2026-03-08T07:00:00Z
            .init(epochSec: 1_793_512_800, offsetSec: -18_000), // 2026-11-01T06:00:00Z
        ])
        let londonRecord = GooseZoneRecord(offsetSec: 0, transitions: [
            .init(epochSec: 1_774_746_000, offsetSec: 3_600),   // 2026-03-29T01:00:00Z
            .init(epochSec: 1_792_890_000, offsetSec: 0),       // 2026-10-25T01:00:00Z
        ])

        for (zoneRec, iso, expectedDur) in [
            (nyRecord, "2026-03-07", Int64(82_800)),
            (nyRecord, "2026-10-31", Int64(90_000)),
            (londonRecord, "2026-03-28", Int64(82_800)),
            (londonRecord, "2026-10-24", Int64(90_000)),
        ] {
            let pkZone = zoneRec.pkZone
            let day = try XCTUnwrap(PkLocalDate(iso: iso))
            let win = DoseDueSlots.logicalDayWindow(day, zone: pkZone)
            XCTAssertEqual(win.end - win.start, expectedDur)
            let doses = [
                try PkDoseInput(id: "d_prev", compoundId: "caffeine", quantity: DoseQuantity(100.0, .mg), takenAtEpochSec: win.start - 8 * 3_600),
                try PkDoseInput(id: "d_cur", compoundId: "caffeine", quantity: DoseQuantity(120.0, .mg), takenAtEpochSec: win.start + 4 * 3_600),
            ]
            let zoneData = try Self.encoder.encode(zoneRec)
            let zoneDict = try XCTUnwrap(JSONSerialization.jsonObject(with: zoneData) as? [String: Any])
            let ov = try callJson("pk.biometricOverlay", [
                "spec": ["compoundId": "caffeine"],
                "confirmedDoses": doses.map { ["id": $0.id, "compoundId": $0.compoundId, "amount": $0.quantity.amount, "unit": "MG", "takenAtEpochSec": $0.takenAtEpochSec] },
                "windowStartDayIso": iso,
                "windowEndDayIso": iso,
                "zone": zoneDict,
            ])
            let dayRow = try XCTUnwrap((ov["days"] as? [[String: Any]])?.first)
            let actualMean = try XCTUnwrap(dayRow["pkMeanCanonical"] as? Double)

            var grid = [win.start]
            var t = win.start + 4 * 3_600
            while t < win.end { grid.append(t); t += 4 * 3_600 }
            grid.append(win.end)
            let resolved = try doses.compactMap { try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, $0, mealEpochsSec: []) }
            let central = try PkSolver.evaluateSuperpositionSeries(resolved, grid).central
            var area = 0.0
            for k in 0..<(central.count - 1) {
                area += 0.5 * (central[k] + central[k + 1]) * Double(grid[k + 1] - grid[k])
            }
            let expectedMean = area / Double(expectedDur)
            XCTAssertEqual(actualMean, expectedMean, accuracy: 1e-9)
            XCTAssertGreaterThan(abs(expectedMean - area / 86_400.0), 1e-3)
        }

        // 3. London BST (+01:00) local-TZ firstDoseDay & step markers (03:30 UTC == 04:30 BST -> June 15 in London, June 14 in UTC)
        let londonZoneDict = try XCTUnwrap(JSONSerialization.jsonObject(with: Self.encoder.encode(londonRecord)) as? [String: Any])
        let bstDose1: Int64 = 1_781_494_200 // 2026-06-15T03:30:00Z
        let bstDose2: Int64 = bstDose1 + 7 * 86_400 // 2026-06-22T03:30:00Z
        let londonOv = try callJson("pk.biometricOverlay", [
            "spec": ["compoundId": "semaglutide_sc"],
            "confirmedDoses": [
                ["id": "s1", "compoundId": "semaglutide_sc", "amount": 0.25, "unit": "MG", "takenAtEpochSec": bstDose1],
                ["id": "s2", "compoundId": "semaglutide_sc", "amount": 0.50, "unit": "MG", "takenAtEpochSec": bstDose2],
            ],
            "dailyRhrBpm": ["2026-06-14": 52.0, "2026-06-15": 56.0, "2026-06-22": 58.0],
            "windowStartDayIso": "2026-06-14",
            "windowEndDayIso": "2026-06-23",
            "zone": londonZoneDict,
        ])
        XCTAssertEqual(try XCTUnwrap(londonOv["preStartBaselineRhrBpm"] as? Double), 52.0, accuracy: 1e-6)
        let londonDays = try XCTUnwrap(londonOv["days"] as? [[String: Any]])
        let june22 = try XCTUnwrap(londonDays.first { ($0["dayIso"] as? String) == "2026-06-22" })
        XCTAssertEqual(june22["titrationStepLabel"] as? String, "0.25 mg → 0.5 mg")

        // 4. Unscheduled acute fluctuations never emit titrationStepLabel; westward capture-offset anchors to capture day
        let d1Epoch = startDay.epochDay * 86_400 + 8 * 3_600
        let unschedOv = try callJson("pk.biometricOverlay", [
            "spec": ["compoundId": "caffeine"],
            "confirmedDoses": [
                ["id": "c1", "compoundId": "caffeine", "amount": 100.0, "unit": "MG", "takenAtEpochSec": d1Epoch],
                ["id": "c2", "compoundId": "caffeine", "amount": 200.0, "unit": "MG", "takenAtEpochSec": d1Epoch + 86_400],
            ],
            "windowStartDayIso": "2026-10-01",
            "windowEndDayIso": "2026-10-02",
            "zone": ["offsetSec": 0],
        ])
        let unschedDays = try XCTUnwrap(unschedOv["days"] as? [[String: Any]])
        XCTAssertTrue(unschedDays.allSatisfy { $0["titrationStepLabel"] == nil || $0["titrationStepLabel"] is NSNull })

        let d10 = try XCTUnwrap(PkLocalDate(iso: "2026-10-10"))
        let d17 = try XCTUnwrap(PkLocalDate(iso: "2026-10-17"))
        let westOv = try callJson("pk.biometricOverlay", [
            "spec": ["compoundId": "semaglutide_sc"],
            "confirmedDoses": [
                ["id": "w1", "compoundId": "semaglutide_sc", "amount": 0.25, "unit": "MG",
                 "takenAtEpochSec": d10.epochDay * 86_400 + 6 * 3_600, "utcOffsetSeconds": 0],
                ["id": "w2", "compoundId": "semaglutide_sc", "amount": 0.50, "unit": "MG",
                 "takenAtEpochSec": d17.epochDay * 86_400 + 6 * 3_600, "utcOffsetSeconds": 0],
            ],
            "dailyRhrBpm": ["2026-10-09": 58.0, "2026-10-17": 61.0],
            "windowStartDayIso": "2026-10-08",
            "windowEndDayIso": "2026-10-17",
            "zone": ["offsetSec": -8 * 3_600],
        ])
        XCTAssertEqual(try XCTUnwrap(westOv["preStartBaselineRhrBpm"] as? Double), 58.0, accuracy: 1e-6)
        let westDays = try XCTUnwrap(westOv["days"] as? [[String: Any]])
        let oct17 = try XCTUnwrap(westDays.first { ($0["dayIso"] as? String) == "2026-10-17" })
        XCTAssertEqual(oct17["titrationStepLabel"] as? String, "0.25 mg → 0.5 mg")
    }
}
