@testable import GooseBiohack
import Testing

// Ports of `PharmacokineticsTest` and `PkReconstitutionMathTest`, plus the Kotlin numeric/format compat helpers.

@Test func legacyCaffeineDecayFollowsTheExactHalfLifeCurve() throws {
    let t0: Int64 = 1_700_000_000
    let hl = Int64(5.5 * 3600)
    #expect(try Pharmacokinetics.residualFromSingleDose(200, t0, t0 - 60, 5.5) == 0)
    #expect(near(try Pharmacokinetics.residualFromSingleDose(200, t0, t0, 5.5), 200, 1e-9))
    #expect(near(try Pharmacokinetics.residualFromSingleDose(200, t0, t0 + hl, 5.5), 100, 1e-6))
    #expect(near(try Pharmacokinetics.residualFromSingleDose(200, t0, t0 + 2 * hl, 5.5), 50, 1e-6))
    #expect(near(try Pharmacokinetics.residualFromSingleDose(200, t0, t0 + 3 * hl, 5.5), 25, 1e-6))
    expectInvalid { _ = try Pharmacokinetics.residualFromSingleDose(200, t0, t0, 0) }
}

@Test func legacyBedtimeAssessmentTiersAndMonotonicDecay() throws {
    let m8 = Int64(1_700_000_000), pm2 = m8 + 6 * 3600, pm5 = m8 + 9 * 3600, bed = m8 + Int64(14.5 * 3600)
    let morning = [try DoseEvent("c1", "caffeine", "Caffeine", 150, m8, Pharmacokinetics.caffeineHalfLifeHours)]
    let low = try Pharmacokinetics.assessCaffeineAtBedtime(morning, bedtimeEpochSec: bed)
    #expect(low.riskTier == .low && low.residualMgAtBedtime < 50)
    #expect(low.summary.hasSuffix(" mg residual at bedtime · below sleep-architecture threshold"))
    let stacked = morning + [try DoseEvent("c2", "caffeine", "Caffeine", 120, pm2, Pharmacokinetics.caffeineHalfLifeHours)]
    let mid = try Pharmacokinetics.assessCaffeineAtBedtime(stacked, bedtimeEpochSec: bed)
    #expect(mid.riskTier == .moderate && (50...100).contains(mid.residualMgAtBedtime))
    let late = stacked + [try DoseEvent("c3", "Caffeine", "Caffeine", 120, pm5, Pharmacokinetics.caffeineHalfLifeHours)]
    let high = try Pharmacokinetics.assessCaffeineAtBedtime(late, bedtimeEpochSec: bed)
    #expect(high.riskTier == .high && high.residualMgAtBedtime >= 100)
    let curve = try Pharmacokinetics.decayCurve(late, pm5, bed, stepMinutes: 30, compoundIdFilter: "caffeine")
    #expect(curve.count >= 10)
    for i in 1..<curve.count { #expect(curve[i].remainingMg <= curve[i - 1].remainingMg + 1e-9) }
    #expect(curve.last?.epochSec == bed)
}

@Test func batemanCaffeineMatchesTheCatalogModelNotTheLegacyDecay() throws {
    // H14: the Bateman path uses the compounds.json caffeine spec (Tmax 0.75 h, F 0.99), unlike the legacy curve.
    guard case .bateman1Comp(let m) = PkCompoundCatalog.caffeine.model else { Issue.record("caffeine model"); return }
    #expect(m.timeToPeakHours == 0.75 && m.bioavailability == 0.99 && m.halfLifeHours == 5.5)
    let t0: Int64 = 1_760_000_000
    let one = [try DoseEvent("c", "caffeine", "Caffeine", 200, t0, 5.5, fedState: .fasted)]
    let bateman = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(one, bedtimeEpochSec: t0 + 12 * 3600)
    let legacy = try Pharmacokinetics.assessCaffeineAtBedtime(one, bedtimeEpochSec: t0 + 12 * 3600)
    let atBed = try #require(bateman.base).residualMgAtBedtime
    #expect(near(atBed, 44.7566, 1e-4) && near(legacy.residualMgAtBedtime, 44.0796, 1e-4))
    #expect(bateman.provenanceTier == PkCompoundCatalog.caffeine.provenance.sourceTier)
    // A non-default stored half-life becomes a personal override.
    let personal = try Pharmacokinetics.assessCaffeineAtBedtimeBateman([DoseEvent("c", "caffeine", "Caffeine", 200, t0, 8.0)],
                                                                       bedtimeEpochSec: t0 + 12 * 3600)
    let personalAtBed = try #require(personal.base).residualMgAtBedtime
    #expect(personal.provenanceTier == .userOverride && personalAtBed > atBed)
}

@Test func mealTimingClassesAndNadirAlignment() {
    let bed: Int64 = 1_700_050_000
    let optimal = Pharmacokinetics.classifyMealTiming(lastMealEpochSec: bed - Int64(3.5 * 3600), bedtimeEpochSec: bed, rhrNadirOffsetHours: 3.2)
    #expect(optimal.classification == .optimalFasted && near(optimal.lastMealToBedtimeHours, 3.5, 0.01))
    #expect(!optimal.countsAsConfounder && optimal.nadirDelayed == false)
    #expect(optimal.summary == "3.5h fasted pre-bed · aligned with early RHR nadir (3.2h post-onset).")
    let borderline = Pharmacokinetics.classifyMealTiming(lastMealEpochSec: bed - Int64(2.4 * 3600), bedtimeEpochSec: bed)
    #expect(borderline.classification == .borderline && !borderline.countsAsConfounder)
    let late = Pharmacokinetics.classifyMealTiming(lastMealEpochSec: bed - Int64(1.2 * 3600), bedtimeEpochSec: bed, rhrNadirOffsetHours: 5.4)
    #expect(late.classification == .lateMeal && late.countsAsConfounder && late.nadirDelayed == true)
    #expect(late.summary == "1.2h pre-bed meal coincided with delayed RHR nadir (5.4h post-onset).")
    #expect(Pharmacokinetics.resolveMealTiming(foodLogLastMealEpochSec: nil, manualOverrideEpochSec: 0, bedtimeEpochSec: bed) == nil)
    #expect(Pharmacokinetics.resolveMealTiming(foodLogLastMealEpochSec: bed - 3600, manualOverrideEpochSec: bed - 7200,
                                               bedtimeEpochSec: bed)?.source == .manualOverride)
    #expect(Pharmacokinetics.resolveMealTiming(foodLogLastMealEpochSec: bed - 3600, manualOverrideEpochSec: nil,
                                               bedtimeEpochSec: bed)?.source == .foodLog)
}

@Test func doseEventAndJournalInvariants() throws {
    expectInvalid { _ = try DoseEvent("x", "caffeine", "Caffeine", -1, 0, 5.5) }
    expectInvalid { _ = try DoseEvent("x", "caffeine", "Caffeine", 1, 0, 5.5, utcOffsetSeconds: 64_801) }
    expectInvalid { _ = try DoseEvent("x", "caffeine", "Caffeine", 1, 0, 5.5, overrideHalfLifeHours: 0) }
    let jq = try JournalQuantity(amount: "1.50", unit: "cups")
    expectInvalid { _ = try DoseEvent("x", "caffeine", "Caffeine", 1, 0, 5.5, journalQuantity: jq) }
    #expect(try DoseEvent("x", "caffeine", "Caffeine", 0, 0, 5.5, doseUnknown: true, journalQuantity: jq).journalQuantity == jq)
    #expect(jq.times(2).amount == "3.00" && jq.times(1) == jq && jq.description == "1.50 cups")
    #expect(try JournalQuantity(amount: "007", unit: "x").times(2).amount == "14")
    #expect(try JournalQuantity(amount: ".5", unit: "x").times(3).amount == "1.5")
    for bad in ["", ".", "0", "0.00", "1.2.3", "-1", "1e3"] { #expect(!JournalQuantity.isValid(amount: bad, unit: "u"), "\(bad)") }
    #expect(!JournalQuantity.isValid(amount: "1", unit: " "))
    expectInvalid { _ = try DoseStack(recipe: StackRecipe(name: "AM", signature: "a|b"), version: 1, memberIds: ["a", "a"]) }
    #expect(try DoseStack(recipe: StackRecipe(name: "AM", signature: "a|b"), version: 1, memberIds: ["a", "b"]).id == "a")
}

@Test func vialReconstitutionArithmetic() throws {
    let r = try PkReconstitutionMath.computeVialReconstitution(vialTotalMg: 10, diluentMl: 2, targetDoseMg: 2.5)
    #expect(r.concentrationMgPerMl == 5 && r.drawMl == 0.5 && r.u100SyringeUnits == 50 && r.dosesPerVial == 4)
    #expect(r.wholeDosesPerVial == 4 && r.mgPerTenU100Units == 0.5)
    let micro = try PkReconstitutionMath.computeVialReconstitution(vialTotalMg: 5, diluentMl: 2.5, targetDoseMg: 0.25)
    #expect(near(micro.concentrationMgPerMl, 2, 1e-9) && near(micro.drawMl, 0.125, 1e-9) && near(micro.u100SyringeUnits, 12.5, 1e-9))
    #expect(near(micro.dosesPerVial, 20, 1e-9) && micro.wholeDosesPerVial == 20)
}

@Test func unitPresetArithmetic() throws {
    let caps = try PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg: 200, count: 2)
    #expect(caps.totalMg == 400 && caps.totalMcg == 400_000 && caps.totalG == 0.4)
    let tablet = try PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg: 0.3, count: 1)
    #expect(near(tablet.totalMcg, 300, 1e-9))
    #expect(near(try PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg: 0.05, count: 10).totalMg, 0.5, 1e-9))
    #expect(try PkReconstitutionMath.toCanonicalMg(250, .mcg) == 0.25)
    expectInvalid { _ = try PkReconstitutionMath.toCanonicalMg(1, .iu) }
}

@Test func reconstitutionRejectsZeroNegativeNanAndInfinity() throws {
    for bad in [0.0, -1.0, .nan, .infinity, -.infinity] {
        expectInvalid { _ = try PkReconstitutionMath.computeVialReconstitution(vialTotalMg: bad, diluentMl: 2, targetDoseMg: 2.5) }
        expectInvalid { _ = try PkReconstitutionMath.computeVialReconstitution(vialTotalMg: 10, diluentMl: bad, targetDoseMg: 2.5) }
        expectInvalid { _ = try PkReconstitutionMath.computeVialReconstitution(vialTotalMg: 10, diluentMl: 2, targetDoseMg: bad) }
        expectInvalid { _ = try PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg: bad, count: 2) }
        expectInvalid { _ = try PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg: 100, count: bad) }
        #expect(PkReconstitutionMath.computeVialReconstitutionOrNull(bad, 2, 2.5) == nil)
        #expect(PkReconstitutionMath.computeUnitPresetTotalOrNull(100, bad) == nil)
    }
    #expect(PkReconstitutionMath.arithmeticDisclaimer.contains("Arithmetic conversion only"))
    #expect(PkPresetMode.fromCodeOrDefault(" click_pen ") == .clickPen && PkPresetMode.fromCodeOrDefault("??") == .vialReconstitution)
}

@Test func javaFormatRoundsHalfUpOnTheShortestDecimal() {
    // Values checked against `String.format(Locale.US, ...)` on the host JVM (Java 11).
    let cases: [(Double, Int, String)] = [
        (0.15, 1, "0.2"), (0.25, 1, "0.3"), (1.005, 2, "1.01"), (2.5, 0, "3"), (0.35, 1, "0.4"), (1e-5, 2, "0.00"),
        (123456789.125, 2, "123456789.13"), (0.045, 2, "0.05"), (1e20, 0, "100000000000000000000"), (9.995, 2, "10.00"),
        (0.0, 2, "0.00"), (-0.5, 0, "-1"), (-2.5, 1, "-2.5"), (0.006, 2, "0.01"), (.nan, 1, "NaN"), (.infinity, 0, "Infinity"),
    ]
    for (v, d, s) in cases { #expect(javaFormatFixed(v, d) == s, "\(v) %.\(d)f") }
}

@Test func kotlinNumericConversionsTruncateAndRoundLikeTheJvm() {
    #expect((-2.7).kotlinToLong == -2 && 2.7.kotlinToLong == 2 && Double.nan.kotlinToLong == 0 && 1e300.kotlinToLong == .max)
    #expect(2.5.kotlinRoundToLong == 3 && (-2.5).kotlinRoundToLong == -2 && 0.49999999999999994.kotlinRoundToLong == 0)
    #expect((-0.5).kotlinRoundToLong == 0 && 1e300.kotlinRoundToLong == .max)
    #expect(Double.nan.coerceAtLeast(0).isNaN && (-1.0).coerceAtLeast(0) == 0)
    #expect(DoseUnit(code: " ug ") == .mcg && DoseUnit(code: "Gm") == .g && DoseUnit(code: "?") == nil && DoseUnit(code: " ") == nil)
    #expect(DoseSourceKind.fromCodeOrDefault("food_log_estimated") == .foodLogEstimated && DoseNoteMood.fromCodeOrNull("gi_upset") == .giUpset)
}
