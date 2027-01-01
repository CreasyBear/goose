import Foundation
@testable import GooseBiohack
import Testing

// `PkBodyContext.resolved`: the one place a profile's weight and sex become the ethanol model's body, and the hand
// computation of PK parity spec §1.1 for a 92 kg man.

@Test func resolvedBodyFallsBackToSeventyFiveKiloForAnUnusableWeight() {
    for weight: Double? in [nil, 0.0, -0.0, -70.0, .nan, .infinity, -.infinity] {
        #expect(PkBodyContext.resolved(weightKg: weight, sex: nil) == .standard)
        // The fallbacks are independent (Kotlin `readBodyContext`): a known sex survives an unusable weight.
        let female = PkBodyContext.resolved(weightKg: weight, sex: "female")
        #expect(female.weightKg == 75.0 && female.sex == "female")
    }
}

@Test func resolvedBodyReadsUnspecifiedForAMissingOrBlankSexAndNeverGuessesMale() {
    for sex: String? in [nil, "", "   ", "\t\n"] {
        let body = PkBodyContext.resolved(weightKg: 92.0, sex: sex)
        #expect(body.weightKg == 92.0)
        #expect(body.sex == "unspecified")
        #expect(PkEthanolModel.widmarkFactor(body.sex) == 0.615)
    }
}

@Test func resolvedBodyKeepsARealWeightAndSex() {
    let male = PkBodyContext.resolved(weightKg: 92.0, sex: "male")
    #expect(male.weightKg == 92.0 && male.sex == "male")
    let female = PkBodyContext.resolved(weightKg: 60.0, sex: " female ")
    #expect(female.weightKg == 60.0 && female.sex == "female")
    #expect(PkEthanolModel.widmarkFactor(female.sex) == 0.55)
    // Both absent is exactly the body every caller used before the resolver existed.
    #expect(PkBodyContext.resolved(weightKg: nil, sex: nil) == PkBodyContext.standard)
    #expect(PkBodyContext.standard.weightKg == 75.0 && PkBodyContext.standard.sex == "unspecified")
}

/// PK parity spec §1.1, computed by hand on fixture `01`'s clock (bedtime 1773007200 = 22:00 UTC): two 14 g drinks at
/// 19:00 and 20:30. 92 kg male: peak 0.0290 g/dL, 0.0110 at bedtime. 75 kg "unspecified": peak 0.0407, 0.0183.
@Test func ethanolPeakForANinetyTwoKiloManMatchesTheSpecHandComputation() throws {
    let bedtime: Int64 = 1_773_007_200
    let t1900 = bedtime - 3 * 3_600
    let t2030 = bedtime - 90 * 60
    let drinks = [try dose("e1", "ethanol", 14, .g, t1900), try dose("e2", "ethanol", 14, .g, t2030)]
    let body = PkBodyContext.resolved(weightKg: 92.0, sex: "male")

    let male = try #require(try PkEngine.evaluateCurve(compound: PkCompoundCatalog.ethanol, doses: drinks,
                                                       startEpochSec: t1900, endEpochSec: bedtime, stepSec: 900,
                                                       bodyContext: body).ethanol)
    #expect(near(male.peakMichaelisMentenBacGdL, 0.028971, 1e-5))
    #expect((male.peakMichaelisMentenBacGdL * 10_000).rounded() / 10_000 == 0.0290)
    #expect(near(try #require(male.points.last).michaelisMentenGdL, 0.010946, 1e-5))

    let standard = try #require(try PkEngine.evaluateCurve(compound: PkCompoundCatalog.ethanol, doses: drinks,
                                                           startEpochSec: t1900, endEpochSec: bedtime, stepSec: 900).ethanol)
    #expect(near(standard.peakMichaelisMentenBacGdL, 0.040739, 1e-5))
    #expect(near(try #require(standard.points.last).michaelisMentenGdL, 0.018317, 1e-5))
    // The heavier body also clears sooner: "cleared by" 2.23 h after the last drink against 2.77 h.
    let maleClear = try #require(male.michaelisMentenClearedByEpochSec)
    let standardClear = try #require(standard.michaelisMentenClearedByEpochSec)
    #expect(near(Double(maleClear - t2030) / 3_600.0, 2.2278, 1e-3))
    #expect(near(Double(standardClear - t2030) / 3_600.0, 2.7663, 1e-3))
}
