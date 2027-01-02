import Foundation
@testable import GooseBiohack
import Testing

// Ports of `PkReferenceVectorsTest` V07/V10/V12, `PkRibbonEnvelopeTest`, and the engine half of
// `PkPropertyAndLedgerTest`, plus one dispatch test per kinetic model family.

private let baseEpoch: Int64 = 1_760_000_000

private func curve(_ spec: PkCompoundSpec, _ doses: [PkDoseInput], _ start: Int64, _ end: Int64, step: Int64 = 900,
                   body: PkBodyContext = .standard, threshold: PkThresholdOption = .catalogDefault) throws -> PkCurveResult {
    try PkEngine.evaluateCurve(compound: spec, doses: doses, startEpochSec: start, endEpochSec: end, stepSec: step,
                               bodyContext: body, clearBelowThresholdCanonical: threshold)
}

@Test func everyKineticModelFamilyDispatchesToItsOwnResult() throws {
    let day: Int64 = 86_400
    // BATEMAN_1COMP
    let caf = try curve(PkCompoundCatalog.caffeine, [dose("c", "caffeine", 100, .mg, baseEpoch)], baseEpoch, baseEpoch + day).systemic
    #expect(caf?.points.isEmpty == false && caf?.steadyStateEstimate == nil)
    // BIMODAL_RELEASE
    #expect(try curve(PkCompoundCatalog.melatoninER, [dose("m", "melatonin_er", 2, .mg, baseEpoch)], baseEpoch, baseEpoch + day).systemic != nil)
    // SATURABLE_ETHANOL
    #expect(try curve(PkCompoundCatalog.ethanol, [dose("e", "ethanol", 14, .g, baseEpoch)], baseEpoch, baseEpoch + day).ethanol != nil)
    // TISSUE_SATURATION
    #expect(try curve(PkCompoundCatalog.creatineMonohydrate, [dose("cr", "creatine_monohydrate", 5, .g, baseEpoch)], baseEpoch, baseEpoch + day).saturation != nil)
    // HOMEOSTATIC_INTAKE
    let sodium = try curve(PkCompoundCatalog.electrolytesSodium, [dose("na", "electrolytes_sodium", 500, .mg, baseEpoch)], baseEpoch, baseEpoch + day)
    #expect(sodium.nonKineticResult?.linkedBiomarkerKey == nil && sodium.nonKineticResult?.halfLifeHours == nil)
    // TISSUE_STORE
    let vitD = try curve(PkCompoundCatalog.vitaminD3, [dose("vd", "vitamin_d3", 4000, .iu, baseEpoch)], baseEpoch, baseEpoch + day)
    #expect(vitD.nonKineticResult?.linkedBiomarkerKey?.isEmpty == false)
    // PHASE_ENVELOPE (a dose.wiki-shaped spec)
    let phase = try curve(phaseSpec(), [dose("p", "phase_test", 10, .mg, baseEpoch)], baseEpoch - 600, baseEpoch + 8 * 3600, step: 300).phase
    let p = try #require(phase)
    #expect(p.disclaimer == PkCurveResult.phaseEnvelopeDisclaimer)
    #expect(p.peakIntensity == 1.0)
    for pt in p.points {
        let lo = try #require(pt.centralLowCanonical), hi = try #require(pt.centralHighCanonical)
        #expect(lo >= 0 && lo <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= hi + 1e-12 && hi <= 1)
    }
    let fast = try #require(p.offsetEndFastEpochSec), nom = try #require(p.offsetEndNominalEpochSec), slow = try #require(p.offsetEndSlowEpochSec)
    #expect(fast <= nom && nom <= slow)
    #expect((p.onsetNominalEpochSec ?? .max) <= (p.peakStartNominalEpochSec ?? .min))
}

/// onset 20-40, comeup 15-30, peak 60-120, offset 60-90, total 180-300 minutes.
private func phaseSpec() -> PkCompoundSpec {
    PkCompoundSpec(id: "phase_test", name: "Phase Test", category: .referenceCatalog, defaultRoute: .oral,
                   defaultFormulation: .immediateRelease, unitFamily: .mass, defaultDose: DoseQuantity(10, .mg),
                   model: .phaseEnvelope(.init(onsetMinMin: 20, onsetMaxMin: 40, comeupMinMin: 15, comeupMaxMin: 30,
                                               peakMinMin: 60, peakMaxMin: 120, offsetMinMin: 60, offsetMaxMin: 90,
                                               totalMinMin: 180, totalMaxMin: 300)),
                   provenance: PkProvenance(sourceTier: .dosewikiCC0, citation: "dose.wiki CC0 1.0 (phase_test · Test)"),
                   qualitativeNotes: DoseWikiCatalogParser.qualitativeNote)
}

@Test func v07EthanolWidmarkAndMichaelisMentenClearance() throws {
    let t1900 = baseEpoch
    let twoDrinks = [try dose("e1", "ethanol", 28, .g, t1900)]
    let male = try PkBodyContext(weightKg: 75, sex: "male")
    #expect(near(PkEthanolModel.distributionVolumeLiters(male), 51.0, 1e-6))
    let m = try #require(try curve(PkCompoundCatalog.ethanol, twoDrinks, t1900, t1900 + 6 * 3600, step: 3600, body: male).ethanol)
    let maleZo = [0.05490, 0.03990, 0.02490, 0.00990, 0.0], maleMm = [0.05490, 0.03991, 0.02594, 0.01377, 0.00501]
    for i in 0..<5 {
        #expect(near(m.points[i].zeroOrderGdL, maleZo[i], 1e-4) && near(m.points[i].michaelisMentenGdL, maleMm[i], 1e-4), "male h\(i)")
    }
    #expect(near(Double(try #require(m.zeroOrderClearedByEpochSec) - t1900) / 3600, 3.66, 0.01))
    #expect(near(Double(try #require(m.michaelisMentenClearedByEpochSec) - t1900) / 3600, 4.00, 0.01))
    #expect(near(Double(try #require(m.clearedByEpochSec) - t1900) / 3600, 4.00, 0.01))
    #expect(m.disclaimer.contains("not a sobriety or driving test"))

    let female = try PkBodyContext(weightKg: 60, sex: "female")
    #expect(near(PkEthanolModel.distributionVolumeLiters(female), 33.0, 1e-6))
    let f = try #require(try curve(PkCompoundCatalog.ethanol, twoDrinks, t1900, t1900 + 6 * 3600, step: 3600, body: female).ethanol)
    #expect(near(f.points[0].zeroOrderGdL, 0.08485, 1e-4))
    for (i, zo, mm) in [(1, 0.06985, 0.06515), (2, 0.05485, 0.04617), (3, 0.03985, 0.02845), (4, 0.02485, 0.01325)] {
        #expect(near(f.points[i].zeroOrderGdL, zo, 1e-4) && near(f.points[i].michaelisMentenGdL, mm, 1e-4), "female h\(i)")
    }
    #expect(near(Double(try #require(f.zeroOrderClearedByEpochSec) - t1900) / 3600, 5.66, 0.01))
    #expect(near(Double(try #require(f.michaelisMentenClearedByEpochSec) - t1900) / 3600, 4.77, 0.01))
    #expect(near(Double(try #require(f.clearedByEpochSec) - t1900) / 3600, 5.66, 0.01))

    // PK-F05: two simultaneous drinks clear sequentially (2x zero-order time), never in parallel.
    let one = try PkEthanolModel.evaluateTimeline(doses: [dose("e1", "ethanol", 14, .g, t1900)], startEpochSec: t1900,
                                                  endEpochSec: t1900 + 6 * 3600, body: male)
    let two = try PkEthanolModel.evaluateTimeline(doses: [dose("e1", "ethanol", 14, .g, t1900), dose("e2", "ethanol", 14, .g, t1900)],
                                                  startEpochSec: t1900, endEpochSec: t1900 + 6 * 3600, body: male)
    let oneZo = try #require(one.zeroOrderClearedByEpochSec) - t1900, twoZo = try #require(two.zeroOrderClearedByEpochSec) - t1900
    #expect(near(Double(twoZo) / Double(oneZo), 2.0, 1e-3))
    let oneMm = try #require(one.michaelisMentenClearedByEpochSec) - t1900, twoMm = try #require(two.michaelisMentenClearedByEpochSec) - t1900
    #expect(twoMm > (Double(oneMm) * 1.65).kotlinToLong)
    #expect(PkCompoundCatalog.ethanol.halfLifeHours == nil)
}

@Test func ethanolZeroOrderSaturationAndMichaelisMentenEdges() throws {
    // Zero order: a fixed beta per hour regardless of concentration, floored at 0.
    #expect(near(PkEthanolModel.zeroOrderConcentrationAfter(0.08, 2.0), 0.05, 1e-15))
    #expect(PkEthanolModel.zeroOrderConcentrationAfter(0.01, 2.0) == 0.0)
    #expect(PkEthanolModel.timeToZeroOrderClearHours(0.03) == 2.0)
    // L3a: a small Km where 700 * Km < target < C0 must not return 0 early.
    #expect(near(PkEthanolModel.michaelisMentenConcentrationAfter(0.08, 1.0, vmaxGdLPerHour: 0.05, kmGdL: 1e-5), 0.0300098, 1e-5))
    expectInvalid { _ = try PkEthanolModel.timeToMichaelisMentenTargetHours(initialBacGdL: 0.1, targetBacGdL: 0, vmaxGdLPerHour: 0.02) }
    // L3b: drinks after endEpochSec never move the clearance projection.
    let male = try PkBodyContext(weightKg: 75, sex: "male")
    let single = try PkEthanolModel.evaluateTimeline(doses: [dose("e1", "ethanol", 14, .g, baseEpoch)], startEpochSec: baseEpoch,
                                                     endEpochSec: baseEpoch + 6 * 3600, body: male)
    let future = try PkEthanolModel.evaluateTimeline(doses: [dose("e1", "ethanol", 14, .g, baseEpoch),
                                                             dose("e2", "ethanol", 28, .g, baseEpoch + 10 * 3600)],
                                                     startEpochSec: baseEpoch, endEpochSec: baseEpoch + 6 * 3600, body: male)
    #expect(single.clearedByEpochSec == future.clearedByEpochSec)
    expectInvalid("volume drink") {
        _ = try PkEthanolModel.evaluateTimeline(doses: [dose("e", "ethanol", 30, .ml, baseEpoch)], startEpochSec: baseEpoch, endEpochSec: baseEpoch + 3600)
    }
}

@Test func ethanolRibbonIsNonCrossingWithOrderedFastNominalSlowClearance() throws {
    let c = try #require(try curve(PkCompoundCatalog.ethanol, [dose("e1", "ethanol", 14, .g, baseEpoch), dose("e2", "ethanol", 14, .g, baseEpoch + 3600)],
                                   baseEpoch - 900, baseEpoch + 8 * 3600, body: try PkBodyContext(weightKg: 75, sex: "male")).ethanol)
    #expect(c.disclaimer == PkEthanolModel.epistemicDisclaimer)
    var spread = false
    for pt in c.points {
        let lo = try #require(pt.mmLowGdL), hi = try #require(pt.mmHighGdL)
        #expect(lo >= 0 && lo <= pt.michaelisMentenGdL + 1e-12 && pt.michaelisMentenGdL <= hi + 1e-12)
        if hi - lo > 1e-4 { spread = true }
    }
    #expect(spread)
    let fast = try #require(c.clearedByFastEpochSec), nom = try #require(c.michaelisMentenClearedByEpochSec), slow = try #require(c.clearedBySlowEpochSec)
    #expect(fast < nom && nom < slow)
}

@Test func v10ExactBatemanWashoutAndTrialAdvice() throws {
    #expect(near(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 5.5, timeToPeakHours: 0.75), 28.0, 0.15))
    #expect(near(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 13, timeToPeakHours: 10), 72.9, 0.15))
    #expect(near(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 120, timeToPeakHours: 24), 614.5, 0.25))
    #expect(near(try PkSteadyState.exactBatemanWashoutHours(halfLifeHours: 168, timeToPeakHours: 48), 867.2, 0.25))
    #expect(try PkEngine.adviseTrialProtocol("caffeine").recommendedWashoutDays == 2)
    #expect(try PkEngine.adviseTrialProtocol("liraglutide_sc").recommendedWashoutDays == 4)
    #expect(try PkEngine.adviseTrialProtocol("tirzepatide_sc").recommendedWashoutDays == 26)
    #expect(try PkEngine.adviseTrialProtocol("semaglutide_sc").recommendedWashoutDays == 37)
    let creatine = try PkEngine.adviseTrialProtocol("creatine")
    #expect(creatine.recommendedWashoutDays == 30 && creatine.steadyStateRampDays == 28 && creatine.isTissueStored)
    let unknown = try PkEngine.adviseTrialProtocol("unobtainium")
    #expect(unknown.recommendedWashoutDays == 7 && unknown.isNonKinetic && unknown.rationale == "Unmapped compound; using default 7-day washout floor.")
    let phase = try PkEngine.adviseTrialProtocol("phase_test", customSpec: phaseSpec())
    #expect(phase.recommendedWashoutDays == 7 && phase.exactWashoutHours == nil)
    let caffeine = try PkEngine.adviseTrialProtocol("caffeine")
    #expect(phase.isNonKinetic && phase.exactWashoutHours == nil && phase.recommendedWashoutDays >= 1)
    #expect(creatine.isNonKinetic && !caffeine.isNonKinetic)
    #expect(try PkEngine.adviseTrialProtocol("ethanol").recommendedWashoutDays == 1)
    #expect(try PkEngine.adviseTrialProtocol("caffeine").rationale.hasPrefix("Exact Bateman total-body washout (<3% remaining): 28.0 h (2 d)"))
}

@Test func v12UnitFamilySafetyAndNonKineticRefusal() throws {
    let sum = try DoseQuantity(500, .mcg).plus(DoseQuantity(0.5, .mg))
    #expect(sum.unit == .mcg && near(sum.amount, 1000, 1e-12) && near(sum.toCanonical(), 1.0, 1e-12))
    #expect(near(DoseQuantity(5, .g).toCanonical(), 5000, 1e-12))
    #expect(near(try DoseQuantity(500, .mcg).convertTo(.g).amount, 0.0005, 1e-12))
    #expect(throws: PkInvalidArgument.self) { try DoseQuantity(200, .mg).plus(DoseQuantity(4000, .iu)) }
    do {
        _ = try DoseQuantity(200, .mg).plus(DoseQuantity(4000, .iu))
    } catch let e as PkInvalidArgument {
        #expect(e.message.contains("Illegal cross-family dose sum"))
    }
    expectInvalid { _ = try DoseQuantity(100, .mg).plus(DoseQuantity(250, .ml)) }
    expectInvalid { _ = try curve(PkCompoundCatalog.caffeine, [dose("bad", "caffeine", 2000, .iu, baseEpoch)], baseEpoch, baseEpoch + 3600) }

    for spec in [PkCompoundCatalog.vitaminD3, PkCompoundCatalog.omega3, PkCompoundCatalog.electrolytesSodium,
                 PkCompoundCatalog.magnesiumGlycinate, PkCompoundCatalog.magnesiumLThreonate] {
        #expect(spec.halfLifeHours == nil, "\(spec.id)")
        let nk = try #require(try curve(spec, [PkDoseInput(id: "d1", compoundId: spec.id, quantity: spec.defaultDose, takenAtEpochSec: baseEpoch)],
                                        baseEpoch, baseEpoch + 86_400).nonKineticResult, "\(spec.id)")
        #expect(nk.halfLifeHours == nil && !nk.reason.isKotlinBlank)
    }
    #expect(PkCompoundCatalog.creatineMonohydrate.halfLifeHours == nil)
    let creatineDoses = try (0..<28).map { try dose("cr_\($0)", "creatine_monohydrate", 5, .g, baseEpoch + Int64($0) * 86_400) }
    let sat = try #require(try curve(PkCompoundCatalog.creatineMonohydrate, creatineDoses, baseEpoch, baseEpoch + 27 * 86_400).saturation)
    #expect(sat.estimatedWashoutDays == 30 && near(sat.currentSaturationPct, 100.0, 1e-6))
}

private var firstOrderSpecs: [PkCompoundSpec] {
    PkCompoundCatalog.all.filter { switch $0.model { case .bateman1Comp, .bimodalRelease: true; default: false } }
}

@Test func populationRibbonNeverCrossesForEveryFirstOrderCatalogCompound() throws {
    #expect(firstOrderSpecs.count >= 12)
    for spec in firstOrderSpecs {
        let tHalf = try #require(spec.halfLifeHours)
        let doses = [
            try PkDoseInput(id: "d1", compoundId: spec.id, quantity: spec.defaultDose, takenAtEpochSec: baseEpoch, route: spec.defaultRoute, fedState: .fasted),
            try PkDoseInput(id: "d2", compoundId: spec.id, quantity: spec.defaultDose,
                            takenAtEpochSec: baseEpoch + (tHalf * 0.5 * 3600).kotlinToLong.coerceAtLeast(1_800), route: spec.defaultRoute, fedState: .fed),
        ]
        let span = min(max((tHalf * 4 * 3600).kotlinToLong, 6 * 3600), 14 * 86_400)
        let step = (span / 96).coerceAtLeast(300)
        let r = try #require(try curve(spec, doses, baseEpoch - step, baseEpoch + span, step: step).systemic)
        #expect(!r.isRibbonCollapsed, "\(spec.id)")
        #expect(r.halfLifeRangeHoursUsed == spec.provenance.halfLifeRangeHours)
        var spread = false
        for pt in r.points {
            let lo = try #require(pt.centralLowCanonical), hi = try #require(pt.centralHighCanonical)
            #expect(lo >= 0 && lo <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= hi + 1e-12, "\(spec.id) @\(pt.epochSec)")
            if hi - lo > 1e-6 { spread = true }
        }
        #expect(spread, "\(spec.id)")
    }
}

@Test func earlyRiseAndBimodalReleaseStayInsideTheRibbon() throws {
    let caf = try #require(try curve(PkCompoundCatalog.caffeine, [dose("c1", "caffeine", 200, .mg, baseEpoch, fedState: .fasted)],
                                     baseEpoch, baseEpoch + 24 * 3600, step: 120).systemic)
    #expect(!caf.isRibbonCollapsed && caf.halfLifeRangeHoursUsed == 2.5...10.0)
    for pt in caf.points {
        #expect((pt.centralLowCanonical ?? .nan) <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= (pt.centralHighCanonical ?? .nan) + 1e-12)
    }
    let at10h = try #require(caf.points.first { $0.epochSec == baseEpoch + 10 * 3600 })
    #expect((at10h.centralHighCanonical ?? 0) - (at10h.centralLowCanonical ?? 0) > 60)

    let mel = try #require(try curve(PkCompoundCatalog.melatoninER, [dose("m1", "melatonin_er", 2, .mg, baseEpoch),
                                                                    dose("m2", "melatonin_er", 2, .mg, baseEpoch + 3 * 3600)],
                                     baseEpoch, baseEpoch + 10 * 3600, step: 300).systemic)
    #expect(!mel.isRibbonCollapsed && mel.halfLifeRangeHoursUsed == 0.65...1.0)
    for pt in mel.points {
        #expect((pt.centralLowCanonical ?? .nan) <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= (pt.centralHighCanonical ?? .nan) + 1e-12)
    }
}

@Test func userOverrideCollapsesTheRibbonToOneLine() throws {
    let d = try dose("c1", "caffeine", 200, .mg, baseEpoch, fedState: .fasted)
    func assertCollapsed(_ c: PkCurveResult.SystemicMassCurve) throws {
        #expect(c.isRibbonCollapsed && c.halfLifeRangeHoursUsed == nil)
        #expect(c.clearBelowLowEpochSec == c.clearBelowThresholdEpochSec && c.clearBelowHighEpochSec == c.clearBelowThresholdEpochSec)
        for pt in c.points {
            #expect(near((pt.centralLowCanonical) ?? .nan, pt.centralCanonical, 1e-12) && near((pt.centralHighCanonical) ?? .nan, pt.centralCanonical, 1e-12))
        }
    }
    let compound = try #require(try curve(PkCompoundCatalog.caffeine.withUserOverrideHalfLife(7.5), [d], baseEpoch, baseEpoch + 24 * 3600).systemic)
    #expect(compound.provenanceTier == .userOverride)
    try assertCollapsed(compound)
    var overridden = d
    overridden.overrideHalfLifeHours = 4.0
    let perDose = try #require(try curve(PkCompoundCatalog.caffeine, [overridden], baseEpoch, baseEpoch + 24 * 3600).systemic)
    #expect(perDose.provenanceTier == .userOverride)
    try assertCollapsed(perDose)

    let custom = PkCompoundSpec(id: "custom_no_range", name: "Custom Compound", category: .custom, defaultRoute: .oral,
                                defaultFormulation: .immediateRelease, unitFamily: .mass, defaultDose: DoseQuantity(100, .mg),
                                model: .bateman1Comp(.init(halfLifeHours: 4, timeToPeakHours: 1)),
                                provenance: PkProvenance(sourceTier: .userCustom, citation: "User supplied custom profile"),
                                qualitativeNotes: "Custom compound without population range.")
    try custom.validate()
    try assertCollapsed(try #require(try curve(custom, [dose("x1", "custom_no_range", 100, .mg, baseEpoch)], baseEpoch, baseEpoch + 12 * 3600).systemic))
}

@Test func clearanceWindowOrderingAndSubThresholdNulls() throws {
    let c = try #require(try curve(PkCompoundCatalog.caffeine, [dose("c1", "caffeine", 150, .mg, baseEpoch, fedState: .fasted),
                                                               dose("c2", "caffeine", 120, .mg, baseEpoch + 6 * 3600, fedState: .fasted)],
                                   baseEpoch, baseEpoch + 24 * 3600, threshold: .value(50.0)).systemic)
    let lo = try #require(c.clearBelowLowEpochSec), nom = try #require(c.clearBelowThresholdEpochSec), hi = try #require(c.clearBelowHighEpochSec)
    #expect(lo < nom && nom < hi)
    let tiny = try #require(try curve(PkCompoundCatalog.caffeine, [dose("tiny", "caffeine", 20, .mg, baseEpoch)], baseEpoch, baseEpoch + 12 * 3600,
                                      threshold: .value(50.0)).systemic)
    #expect(tiny.clearBelowLowEpochSec == nil && tiny.clearBelowThresholdEpochSec == nil && tiny.clearBelowHighEpochSec == nil)
    // An explicit nil threshold turns the clearance search off.
    let off = try #require(try curve(PkCompoundCatalog.caffeine, [dose("c", "caffeine", 200, .mg, baseEpoch)], baseEpoch, baseEpoch + 3600,
                                     threshold: .none).systemic)
    #expect(off.clearBelowThresholdEpochSec == nil)
}

@Test func personalOverrideTagsProvenanceAndRejectsNonKineticCompounds() throws {
    let personal = try PkCompoundCatalog.caffeine.withUserOverrideHalfLife(8.0)
    #expect(personal.halfLifeHours == 8.0 && personal.provenance.sourceTier == .userOverride && personal.isUserOverride)
    #expect(personal.provenance.citation.hasPrefix("Personal override (8.00 h) · Base: "))
    let d = [try dose("c1", "caffeine", 200, .mg, baseEpoch, fedState: .fasted)]
    let def = try #require(try curve(PkCompoundCatalog.caffeine, d, baseEpoch, baseEpoch + 12 * 3600, step: 3600).systemic)
    let slow = try #require(try curve(personal, d, baseEpoch, baseEpoch + 12 * 3600, step: 3600).systemic)
    #expect(slow.provenanceTier == .userOverride)
    #expect(slow.points[slow.points.count - 1].centralCanonical > def.points[def.points.count - 1].centralCanonical + 20)
    expectInvalid { _ = try PkCompoundCatalog.vitaminD3.withUserOverrideHalfLife(10) }
    expectInvalid { _ = try PkCompoundCatalog.ethanol.withUserOverrideHalfLife(2) }
}

@Test func multiCompound24hIsExactForOneAndNormalizedForMany() throws {
    let caf = [try dose("c1", "caffeine", 150, .mg, baseEpoch, fedState: .fasted)]
    let sema = [try dose("s1", "semaglutide_sc", 0.5, .mg, baseEpoch - 24 * 3600)]
    let vitD = [try dose("v1", "vitamin_d3", 4000, .iu, baseEpoch)]
    let single = try PkEngine.evaluateMultiCompound24h([(PkCompoundCatalog.caffeine, caf), (PkCompoundCatalog.vitaminD3, vitD)],
                                                       startEpochSec: baseEpoch, endEpochSec: baseEpoch + 24 * 3600, stepSec: 1_800)
    #expect(single.yAxisMode == .exactSingleCompound && single.series.count == 1)
    #expect(single.series[0].displayUnit == .mg && single.series[0].peakValue > 120)
    let multi = try PkEngine.evaluateMultiCompound24h([(PkCompoundCatalog.caffeine, caf), (PkCompoundCatalog.semaglutideSC, sema),
                                                       (PkCompoundCatalog.vitaminD3, vitD)],
                                                      startEpochSec: baseEpoch, endEpochSec: baseEpoch + 24 * 3600, stepSec: 1_800)
    #expect(multi.yAxisMode == .normalizedPctOfPeak && multi.series.count == 2)
    for s in multi.series {
        #expect(near(s.points.map(\.value).max() ?? 0, 100, 1e-6) && (s.points.map(\.value).min() ?? -1) >= 0)
    }
}

@Test func confirmedHistoryNeverInventsDosesAndForecastTailIsTagged() throws {
    let week: Int64 = 7 * 86_400
    let schedule = try DoseSchedule(id: "sched_tirz", compoundId: "tirzepatide_sc", startEpochSec: baseEpoch, active: true,
                                    steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 168, durationDays: 28, label: "2.5 mg"),
                                            TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(5.0, .mg), intervalHours: 168, durationDays: 28, label: "5.0 mg")],
                                    route: .subcutaneous)
    let confirmed = try (0..<4).map { try dose("c_w\($0)", "tirzepatide_sc", 2.5, .mg, baseEpoch + Int64($0) * week, route: .subcutaneous) }
    let asOf = baseEpoch + 4 * week - 3600
    let history = try #require(try curve(PkCompoundCatalog.tirzepatideSC, confirmed, asOf, asOf + 14 * 86_400, step: 6 * 3600).systemic)
    #expect(history.points.allSatisfy { !$0.isProjected })
    #expect(history.points[history.points.count - 1].centralCanonical < history.points[0].centralCanonical)

    let tail = try #require(try PkEngine.projectAdherentForecast(compound: PkCompoundCatalog.tirzepatideSC, confirmedDoses: confirmed,
                                                                 schedule: schedule, asOfEpochSec: asOf, horizonDays: 14, stepSec: 6 * 3600,
                                                                 zone: .utc))
    #expect(tail.label == PkForecast.projectedAdherentLabel)
    #expect(tail.plannedDoseEpochsSec.count == 2)
    #expect(tail.points.allSatisfy { $0.isProjected })
    #expect((tail.points.map(\.centralCanonical).max() ?? 0) > history.peakCanonical * 2)
    // In UTC a civil week is 7 * 86,400 s, so the planned doses land on exact 7-day multiples of the start.
    #expect(tail.plannedDoseEpochsSec == [baseEpoch + 4 * week, baseEpoch + 5 * week])
    let vitDSchedule = try DoseSchedule(id: "v", compoundId: "vitamin_d3", startEpochSec: baseEpoch,
                                        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(4000, .iu), intervalHours: 24, durationDays: 7)])
    #expect(try PkEngine.projectAdherentForecast(compound: PkCompoundCatalog.vitaminD3, confirmedDoses: [], schedule: vitDSchedule,
                                                 asOfEpochSec: baseEpoch, zone: .utc) == nil)
}

@Test func legacyPlannedDosesWalkFixedDayStepsAndClampIntervals() throws {
    let s = try DoseSchedule(id: "s", compoundId: "caffeine", startEpochSec: 0,
                             steps: [TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(200, .mg), intervalHours: 12, durationDays: 1),
                                     TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 0.001, durationDays: 1)])
    let planned = try PkForecast.legacyFixedStepPlannedDoses(schedule: s, asOfEpochSec: -1, horizonDays: 2)
    // Step 0 (sorted by stepIndex) fires every 60 s (3.6 s rounds up to the 60 s floor) through 86,399 s.
    let step0 = planned.filter { $0.quantity.amount == 100 }
    #expect(step0.count == 1_440 && step0.first?.takenAtEpochSec == 0 && step0.last?.takenAtEpochSec == 86_340)
    // The final step continues every 12 h up to the horizon, asOf + 2 * 86,400 s = 172,799 s (inclusive).
    #expect(planned.filter { $0.quantity.amount == 200 }.map(\.takenAtEpochSec) == [86_400, 129_600])
    #expect(planned.first?.id == "projected_s_1" && planned.allSatisfy { $0.fedState == .fasted && $0.scheduleId == "s" })
    expectInvalid { _ = try PkForecast.legacyFixedStepPlannedDoses(schedule: s, asOfEpochSec: 0, horizonDays: 0) }
    expectInvalid { _ = try PkForecast.generatePlannedDoses(schedule: s, asOfEpochSec: 0, horizonDays: 0, zone: .utc) }
}

@Test func biometricOverlayQuantifiesDeltasAndUnknownDoseHonesty() throws {
    #expect(try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: 5.5) >= 45 * 86_400)
    #expect(try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: 168) >= 45 * 86_400)
    #expect(try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: 200) == 6 * 200 * 3600)

    let unknown = try #require(try curve(PkCompoundCatalog.caffeine, [dose("u1", "caffeine", 0, .mg, baseEpoch, doseUnknown: true)],
                                         baseEpoch, baseEpoch + 6 * 3600).systemic)
    #expect(unknown.hasUnknownDose && unknown.peakCanonical == 0)

    let start = date(2026, 10, 1), doseStart = start.plusDays(14)
    let doses = try [(0, 0.25), (7, 0.25), (14, 0.5), (21, 0.5)].enumerated().map {
        try dose("s\($0.offset + 1)", "semaglutide_sc", $0.element.1, .mg, doseStart.plusDays(Int64($0.element.0)).at(8, 0, .utc))
    }
    var rhr: [String: Double] = [:], hrv: [String: Double] = [:]
    for i in 0...41 {
        let iso = start.plusDays(Int64(i)).description
        rhr[iso] = i < 14 ? 52 : 56
        hrv[iso] = i < 14 ? 68 : 62
    }
    let o = try PkEngine.evaluateBiometricOverlay(compound: PkCompoundCatalog.semaglutideSC, confirmedDoses: doses, dailyRhrBpm: rhr,
                                                  dailyHrvMs: hrv, windowStartDayIso: start.description,
                                                  windowEndDayIso: start.plusDays(41).description, zone: .utc)
    #expect(o.days.count == 42)
    #expect(near((o.preStartBaselineRhrBpm) ?? .nan, 52, 1e-6) && near((o.recent14dMeanRhrBpm) ?? .nan, 56, 1e-6))
    #expect(near((o.deltaRhrBpm) ?? .nan, 4, 1e-6) && near((o.deltaHrvMs) ?? .nan, -6, 1e-6))
    // The app says how many days a mean needs. Three days before the start have none then, and there is no change.
    let few = try PkEngine.evaluateBiometricOverlay(compound: PkCompoundCatalog.semaglutideSC, confirmedDoses: doses, dailyRhrBpm: rhr,
                                                    dailyHrvMs: hrv, windowStartDayIso: start.plusDays(11).description,
                                                    windowEndDayIso: start.plusDays(41).description, zone: .utc, daysNeeded: { _ in 4 })
    #expect(few.preStartBaselineRhrBpm == nil && few.deltaRhrBpm == nil && near(few.recent14dMeanRhrBpm ?? .nan, 56, 1e-6))
    #expect([few.preStartRhrDays, few.recentRhrDays, few.preStartHrvDays, few.recentHrvDays] == [3, 14, 3, 14] as [Int])
    let stepDay = try #require(o.days.first { $0.dayIso == doseStart.plusDays(14).description })
    #expect(stepDay.titrationStepLabel == "0.25 mg → 0.5 mg")
    expectInvalid("bad ISO day") {
        _ = try PkEngine.evaluateBiometricOverlay(compound: PkCompoundCatalog.caffeine, confirmedDoses: [], dailyRhrBpm: [:], dailyHrvMs: [:],
                                                  windowStartDayIso: "2026-10-1", windowEndDayIso: "2026-10-07", zone: .utc)
    }
}

@Test func m2UnitFamilyMismatchIsNeverSolved() throws {
    let badIu = try dose("bad_iu", "caffeine", 2000, .iu, baseEpoch)
    let badMl = try dose("bad_ml", "caffeine", 15, .ml, baseEpoch)
    expectInvalid { _ = try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, badIu, mealEpochsSec: []) }
    expectInvalid { _ = try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, badMl, mealEpochsSec: []) }
    let ok = try DoseSchedule(id: "sched_ok", compoundId: "caffeine", startEpochSec: baseEpoch,
                              steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 14)])
    let bad = try DoseSchedule(id: "sched_bad", compoundId: "caffeine", startEpochSec: baseEpoch,
                               steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2000, .iu), intervalHours: 24, durationDays: 14)])
    // A stored dose in a unit that the compound is not solved in is left out, as in every other level. The forecast is that of the others.
    let alone = try PkEngine.projectAdherentForecast(compound: PkCompoundCatalog.caffeine, confirmedDoses: [], schedule: ok, asOfEpochSec: baseEpoch + 3600, zone: .utc)
    let beside = try PkEngine.projectAdherentForecast(compound: PkCompoundCatalog.caffeine, confirmedDoses: [badIu], schedule: ok, asOfEpochSec: baseEpoch + 3600, zone: .utc)
    #expect(alone != nil && beside?.points.map(\.centralCanonical) == alone?.points.map(\.centralCanonical))
    expectInvalid { _ = try PkEngine.projectAdherentForecast(compound: PkCompoundCatalog.caffeine, confirmedDoses: [], schedule: bad, asOfEpochSec: baseEpoch + 3600, zone: .utc) }
    expectInvalid {
        _ = try PkEngine.evaluateBiometricOverlay(compound: PkCompoundCatalog.caffeine, confirmedDoses: [badMl], dailyRhrBpm: [:], dailyHrvMs: [:],
                                                  windowStartDayIso: "2026-10-01", windowEndDayIso: "2026-10-07", zone: .utc)
    }
    // A dose that was stored in such a unit is left out, and it stops no answer (DosesLeftOutTests).
    let stored = try [DoseEvent("bad_ev_iu", "caffeine", "Caffeine", 2000, baseEpoch, 5.5, doseAmount: 2000, doseUnit: .iu),
                      DoseEvent("bad_ev_ml", "caffeine", "Caffeine", 10, baseEpoch, 5.5, doseAmount: 10, doseUnit: .ml)]
    let atBed = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(stored, bedtimeEpochSec: baseEpoch + 3600)
    #expect(atBed.base == nil && atBed.totalBodyMgAtBedtime == nil && atBed.dosesLeftOut?.count == 2)
    let coffee = try DoseEvent("coffee", "caffeine", "Caffeine", 100, baseEpoch, 5.5, doseAmount: 100, doseUnit: .mg)
    let withStored = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(stored + [coffee], bedtimeEpochSec: baseEpoch + 3600).base
    let coffeeAlone = try Pharmacokinetics.assessCaffeineAtBedtimeBateman([coffee], bedtimeEpochSec: baseEpoch + 3600).base
    #expect(coffeeAlone != nil && withStored == coffeeAlone)
    let d1 = date(2026, 10, 1), d2 = date(2026, 10, 4)
    let vitD = try PkEngine.evaluateBiometricOverlay(
        compound: PkCompoundCatalog.vitaminD3,
        confirmedDoses: [dose("vd1", "vitamin_d3", 2000, .iu, d1.at(8, 0, .utc), scheduleId: "sched_vitd"),
                         dose("vd2", "vitamin_d3", 4000, .iu, d2.at(8, 0, .utc), scheduleId: "sched_vitd")],
        dailyRhrBpm: [:], dailyHrvMs: [:], windowStartDayIso: d1.description, windowEndDayIso: d2.description, zone: .utc)
    #expect(vitD.days.first { $0.dayIso == d2.description }?.titrationStepLabel == "2000 IU → 4000 IU")
}

@Test func l3FiniteGuardsOnModelsStepsAndLookback() throws {
    expectInvalid { try KineticModel.saturableEthanol(.init(zeroOrderBetaGdLPerHour: .infinity)).validate() }
    expectInvalid { try TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(1, .mg), intervalHours: .nan, durationDays: 7).validate() }
    expectInvalid { _ = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: .infinity) }
    expectInvalid { _ = try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: .nan) }
    let grams = try DoseEvent("g1", "caffeine", "Caffeine", 0, baseEpoch, 5.5, doseAmount: 0.2, doseUnit: .g, fedState: .fasted)
    let assessed = try #require(try Pharmacokinetics.assessCaffeineAtBedtimeBateman([grams], bedtimeEpochSec: baseEpoch + 6 * 3600).base)
    #expect(near(assessed.totalDailyMg, 200, 1e-9))
}

@Test func pkF09CatalogLedgerHasNoProhibitedClaims() throws {
    #expect(PkCompoundCatalog.all.count == 20 && Set(PkCompoundCatalog.all.map(\.id)).count == 20)
    for (alias, id) in [("creatine", "creatine_monohydrate"), ("melatonin", "melatonin_ir"), ("nicotine", "nicotine_buccal"),
                        ("vitamin_d", "vitamin_d3")] {
        #expect(PkCompoundCatalog.findByIdOrAlias(alias)?.id == id)
    }
    let forbidden = [#"\b0\.\d+\s*x\b"#, #"\b1\.[89]\d*\s*x\b"#, "safe to drive", "sober by", #"\btake \d+\s*(mg|mcg|g|iu)\b"#,
                     "increase your dose", "stop taking", "receptor occupancy"]
        .map { try! NSRegularExpression(pattern: $0, options: [.caseInsensitive]) }
    let texts = PkCompoundCatalog.all.flatMap { [$0.name, $0.qualitativeNotes, $0.provenance.citation] }
        + [PkEthanolModel.epistemicDisclaimer, PkForecast.projectedAdherentLabel]
    for spec in PkCompoundCatalog.all { #expect(!spec.provenance.citation.isKotlinBlank && !spec.qualitativeNotes.isKotlinBlank) }
    for text in texts {
        for re in forbidden { #expect(re.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) == nil, "\(re.pattern) in \(text)") }
    }
}
