import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

@Test func pkSamplingLoadsCustomCompoundsOverridesAndLongLookback() throws {
    let customSpec = PkCompoundSpec(
        id: "bpc157_sc", name: "BPC-157", category: .custom, defaultRoute: .subcutaneous,
        defaultFormulation: .immediateRelease, unitFamily: .mass, defaultDose: DoseQuantity(250, .mcg),
        model: .bateman1Comp(.init(halfLifeHours: 6.0, timeToPeakHours: 0.75, bioavailability: 0.88)),
        provenance: PkProvenance(sourceTier: .userCustom, citation: "Custom profile"),
        qualitativeNotes: "Custom peptide")
    let sema = PkCompoundCatalog.semaglutideSC
    let lookbackStart = GoosePkSampling.recommendedWindowLookbackStart(
        specs: [customSpec, sema], windowStart: 1_800_000_000)
    // semaglutide_sc t½ = 168h -> lookback must be at least 45 days (3_888_000 s), never truncated to 7d.
    #expect(1_800_000_000 - lookbackStart >= 45 * 86_400)

    let resolved = try #require(GoosePkSampling.resolveSpec(
        "bpc157_sc", customCompounds: [customSpec],
        compoundOverrides: [try PkCompoundOverride(compoundId: "bpc157_sc", overrideHalfLifeHours: 9.5)]))
    #expect(resolved.halfLifeHours == 9.5)
    #expect(resolved.provenance.sourceTier == PkProvenanceTier.userOverride)

    // Negative control: unknown id returns nil cleanly.
    #expect(GoosePkSampling.resolveSpec("nonexistent_compound_xyz", customCompounds: [customSpec]) == nil)
}

@Test func trendsScoredLanesCollapseBlankSpo2AndPreserveAll5InLanes() throws {
    let start = try #require(PkLocalDate(iso: "2026-11-01"))
    let days: [TrendsInputs.Day] = (0..<21).map { i in
        TrendsInputs.Day(
            dayIso: start.plusDays(Int64(i)).description,
            hrvMs: 60.0 + Double(i % 4),
            restingHrBpm: 52.0,
            sleepMinutes: 450.0,
            recoveryPct: 78.0,
            spo2Pct: nil
        )
    }
    let snap = try TrendsSnapshot.build(TrendsInputs(
        zone: .utc, endDayIso: start.plusDays(20).description, days: days))
    #expect(snap.lanes(days: 21).map(\.lane) == [.recovery, .sleep, .hrv, .restingHr, .spo2])
    #expect(snap.scoredLanes(days: 21).map(\.lane) == [.recovery, .sleep, .hrv, .restingHr])
    let spo2Lane = try #require(snap.lanes(days: 21).first { $0.lane == .spo2 })
    #expect(spo2Lane.scoredDays == 0 && !spo2Lane.hasAnyData)
}

@Test func phaseLockSupportsGenericCompoundTriggerSplitComparisonAndDemoHrSamples() throws {
    let demo = GooseDemoScenario()
    let trends = try TrendsSnapshot.build(demo.trends)
    let today = try TodaySnapshot.build(demo.today)
    let nights = GoosePhaseLockEngine.demoAlignedNights(
        trends: trends, days: 21, today: today, doses: demo.today.doses,
        mealEpochsSec: demo.today.mealEpochsSec, zone: demo.today.zone.pkZone)
    #expect(nights.count == 21)
    #expect(nights.allSatisfy { !$0.hrSamples.isEmpty })

    // Test generic .lastDose(compoundId:) target & splitComparison.
    let target = PhaseLockTarget.lastDose(compoundId: "magnesium_glycinate")
    let dayBase = try #require(PkLocalDate(iso: "2026-11-01"))
    var testNights: [PhaseLockNight] = []
    var exposedMap: [String: Bool] = [:]
    for i in 0..<8 {
        let day = dayBase.plusDays(Int64(i))
        let mid = day.atStartOfDay(.utc)
        let exposed = i >= 4
        exposedMap[day.description] = exposed
        let anchor = mid + 21 * 3_600
        let nadir = anchor + (exposed ? 5 * 3_600 : 4 * 3_600)
        var samples: [(Int64, Double)] = []
        for b in -8...28 {
            let ts = anchor + Int64(b) * 900
            let dist = abs(Double(ts - nadir)) / 3_600.0
            samples.append((ts, (exposed ? 54.0 : 50.0) + dist * 2.5))
        }
        testNights.append(PhaseLockNight(
            dayIso: day.description,
            triggerEpochs: [.chrono: mid, .sleepOnset: anchor + 3_600],
            nadirEpochSec: nadir,
            hrSamples: samples,
            compoundLastDoseEpochs: ["magnesium_glycinate": anchor]))
    }

    let aligned = GoosePhaseLockEngine.align(nights: testNights, target: target)
    #expect(aligned.validNightCount == 8)
    let split = try #require(GoosePhaseLockEngine.splitComparison(
        nights: testNights, target: target, exposedByDay: exposedMap))
    #expect(split.nExposed == 4 && split.nBaseline == 4)
    #expect(split.nadirDeltaMin == 60)

    // Negative control: empty nights yields 0 valid nights and nil split.
    #expect(GoosePhaseLockEngine.splitComparison(nights: [], target: target, exposedByDay: [:]) == nil)
}

@Test func biomarkerBridgeMergesWhoopLabMarkersUnitSafelyAndPairsIntervalExposure() throws {
    let basePanels = [
        BiomarkerPanel(panelId: "p1", date: "2026-08-01", labName: "Quest", readings: [
            BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 32.0, unit: "ng/mL", date: "2026-08-01")
        ])
    ]
    let labMarkers = [
        LabMarkerBridgeInput(id: "lm-2", markerKey: "vitamin_d", dayIso: "2026-10-01", value: 48.0, unit: "ng/mL", source: "lab-book")
    ]
    let sepMid = try #require(PkLocalDate(iso: "2026-09-01")).atStartOfDay(.utc)
    let doses = [
        try DoseEvent("vitd-1", "vitamin_d3", "Vitamin D3", 0.0, sepMid + 8 * 3_600, 0.0,
                      doseAmount: 4_000, doseUnit: .iu)
    ]
    let deltas = try BiomarkerBridge.computeIntervalDeltas(
        panels: basePanels, labMarkers: labMarkers, doses: doses, specs: PkCompoundCatalog.all, zone: .utc)
    let vitD = try #require(deltas.first { $0.markerKey == "vitamin_d" })
    #expect(vitD.previousValue == 32.0 && vitD.latestValue == 48.0)
    #expect(vitD.absoluteDelta == 16.0)
    #expect(vitD.linkedCompoundId == "vitamin_d3")
    #expect(vitD.provenanceNote.lowercased().contains("observational"))
}
