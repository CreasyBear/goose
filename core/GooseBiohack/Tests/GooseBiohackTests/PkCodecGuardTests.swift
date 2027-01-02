import Foundation
@testable import GooseBiohack
import Testing

// D33 F1 / F2 (review-R6-01b2): malformed custom-compound JSON must throw `DecodingError`, never trap or decode an
// invalid spec. Each case mutates one field of a valid caffeine entry.

private func caffeineJSON() throws -> [String: Any] {
    let data = try JSONEncoder().encode(PkCompoundCatalog.caffeine)
    return try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
}

private func decode(_ object: [String: Any]) throws -> PkCompoundSpec {
    try JSONDecoder().decode(PkCompoundSpec.self, from: JSONSerialization.data(withJSONObject: object))
}

private func expectDecodingError(_ label: String, sourceLocation: SourceLocation = #_sourceLocation, _ mutate: (inout [String: Any]) -> Void) throws {
    var object = try caffeineJSON()
    mutate(&object)
    #expect(throws: DecodingError.self, "\(label)", sourceLocation: sourceLocation) { _ = try decode(object) }
}

private func setModel(_ o: inout [String: Any], _ model: [String: Any]) { o["model"] = model }

@Test func validCatalogEntriesStillDecode() throws {
    #expect(try decode(caffeineJSON()) == PkCompoundCatalog.caffeine)
    for spec in PkCompoundCatalog.all { try spec.validate() }
}

@Test func f1ReversedRangesThrowInsteadOfTrapping() throws {
    try expectDecodingError("halfLifeRange 5 > 1") {
        var p = $0["provenance"] as! [String: Any]
        p["halfLifeRangeStart"] = 5.0
        p["halfLifeRangeEnd"] = 1.0
        $0["provenance"] = p
    }
    try expectDecodingError("tmaxRange 2 > 0.5") {
        var p = $0["provenance"] as! [String: Any]
        p["tmaxRangeStart"] = 2.0
        p["tmaxRangeEnd"] = 0.5
        $0["provenance"] = p
    }
    try expectDecodingError("absorptionWindow 3 > 1") {
        setModel(&$0, ["type": "HOMEOSTATIC_INTAKE", "absorptionWindowStart": 3.0, "absorptionWindowEnd": 1.0])
    }
    try expectDecodingError("steadyStateWeeks 12 > 8") {
        setModel(&$0, ["type": "TISSUE_STORE", "linkedBiomarkerKey": "vitamin_d_25oh", "steadyStateWeeksStart": 12,
                       "steadyStateWeeksEnd": 8, "washoutDays": 60])
    }
    // An equal pair is a valid single-point range, as in Kotlin.
    var ok = try caffeineJSON()
    var p = ok["provenance"] as! [String: Any]
    p["halfLifeRangeStart"] = 4.0
    p["halfLifeRangeEnd"] = 4.0
    ok["provenance"] = p
    #expect(try decode(ok).provenance.halfLifeRangeHours == 4.0...4.0)
}

@Test func f2KotlinRequireInvariantsThrowDecodingError() throws {
    try expectDecodingError("blank id") { $0["id"] = "  " }
    try expectDecodingError("blank name") { $0["name"] = "" }
    try expectDecodingError("negative default dose") { $0["defaultDoseAmount"] = -1.0 }
    try expectDecodingError("blank citation") {
        var p = $0["provenance"] as! [String: Any]
        p["citation"] = " "
        $0["provenance"] = p
    }
    let bateman: [String: Any] = ["type": "BATEMAN_1COMP", "halfLifeHours": 5.5, "timeToPeakHours": 0.75, "bioavailability": 0.99]
    for (key, value) in [("halfLifeHours", 0.0), ("halfLifeHours", -1.0), ("timeToPeakHours", -0.1), ("bioavailability", 0.0),
                         ("bioavailability", 1.01), ("typicalIntervalHours", 0.0)] {
        try expectDecodingError("Bateman \(key)=\(value)") { var m = bateman; m[key] = value; setModel(&$0, m) }
    }
    try expectDecodingError("fed tmaxMultiplier 0") {
        var m = bateman
        m["fedEffect"] = ["tmaxMultiplier": 0.0, "lagHours": 0.25]
        setModel(&$0, m)
    }
    try expectDecodingError("fed lag < 0") {
        var m = bateman
        m["fedEffect"] = ["tmaxMultiplier": 2.0, "lagHours": -0.25]
        setModel(&$0, m)
    }
    let bimodal: [String: Any] = ["type": "BIMODAL_RELEASE", "halfLifeHours": 0.8, "irTimeToPeakHours": 0.5, "bioavailability": 0.15,
                                  "immediateFraction": 0.4, "erLagHours": 1.0, "erDurationHours": 3.5]
    for (key, value) in [("halfLifeHours", 0.0), ("immediateFraction", 1.5), ("erLagHours", -1.0), ("erDurationHours", 0.0)] {
        try expectDecodingError("Bimodal \(key)=\(value)") { var m = bimodal; m[key] = value; setModel(&$0, m) }
    }
    try expectDecodingError("ethanol Km 0") { setModel(&$0, ["type": "SATURABLE_ETHANOL", "michaelisKmGdL": 0.0]) }
    try expectDecodingError("saturation washout 0") {
        setModel(&$0, ["type": "TISSUE_SATURATION", "maintenanceDaysToSaturation": 28, "loadingDoseGramsPerDay": 20.0,
                       "loadingDaysToSaturation": 6, "washoutDays": 0])
    }
    try expectDecodingError("tissue store blank biomarker") {
        setModel(&$0, ["type": "TISSUE_STORE", "linkedBiomarkerKey": " ", "steadyStateWeeksStart": 8, "steadyStateWeeksEnd": 12, "washoutDays": 60])
    }
    try expectDecodingError("phase envelope total < onset") {
        setModel(&$0, ["type": "PHASE_ENVELOPE", "onsetMinMin": 30.0, "onsetMaxMin": 60.0, "comeupMinMin": 0.0, "comeupMaxMin": 0.0,
                       "peakMinMin": 0.0, "peakMaxMin": 0.0, "offsetMinMin": 0.0, "offsetMaxMin": 0.0, "totalMinMin": 20.0, "totalMaxMin": 90.0])
    }
    for (key, value) in [("intervalHours", 0.0), ("durationDays", 0.0), ("stepIndex", -1.0), ("doseAmount", -2.0)] {
        try expectDecodingError("titration \(key)=\(value)") {
            var step: [String: Any] = ["stepIndex": 0, "doseAmount": 100.0, "doseUnit": "MG", "intervalHours": 24.0, "durationDays": 7]
            step[key] = key == "intervalHours" || key == "doseAmount" ? value : Int(value)
            $0["titrationCadence"] = [step]
        }
    }
}

@Test func f2ModelValidateMirrorsKotlinInitRequires() throws {
    expectInvalid { try KineticModel.bateman1Comp(.init(halfLifeHours: .nan, timeToPeakHours: 1)).validate() }
    expectInvalid { try KineticModel.tissueSaturation(.init(maintenanceDaysToSaturation: 0, loadingDoseGramsPerDay: 20, loadingDaysToSaturation: 6, washoutDays: 30)).validate() }
    expectInvalid { try DoseQuantity(.infinity, .mg).validate() }
    try KineticModel.homeostaticIntake(.init()).validate()
}

@Test func dosewikiParserKeepsKotlinFiniteAndPositiveChecks() {
    let header = "slug\tname\taliases\tclass\troute\tunit\tdose\tonset_min\tonset_max\tcomeup_min\tcomeup_max\tpeak_min\tpeak_max\toffset_min\toffset_max\ttotal_min\ttotal_max\tafter_min\tafter_max"
    let good = "good\tGood\t\tStim\toral\tmg\t10\t10\t20\t10\t20\t60\t90\t30\t60\t120\t180"
    let rows = [
        good,
        "zero_dose\tZero Dose\t\tStim\toral\tmg\t0\t10\t20\t10\t20\t60\t90\t30\t60\t120\t180",
        "inf_dose\tInf Dose\t\tStim\toral\tmg\tinf\t10\t20\t10\t20\t60\t90\t30\t60\t120\t180",
        "nan_phase\tNaN Phase\t\tStim\toral\tmg\t10\tnan\t20\t10\t20\t60\t90\t30\t60\t120\t180",
        "neg_total\tNeg Total\t\tStim\toral\tmg\t10\t10\t20\t10\t20\t60\t90\t30\t60\t-1\t180",
        "bad_after\tBad After\t\tStim\toral\tmg\t10\t10\t20\t10\t20\t60\t90\t30\t60\t120\t180\tinf\t-5",
    ]
    let parsed = DoseWikiCatalogParser.parseTsv(([header] + rows).joined(separator: "\n"))
    #expect(parsed.map(\.id) == ["good", "bad_after"])
    if case .phaseEnvelope(let m) = parsed.last?.model { #expect(m.afterEffectsMinMin == 0 && m.afterEffectsMaxMin == 0) }
    for spec in parsed { #expect(throws: Never.self) { try spec.validate() } }
}
