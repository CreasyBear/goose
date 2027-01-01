import Foundation
@testable import GooseBiohack
import Testing

/// `noop-android/`, found from this file so the tests read the repo's own sources (no test bundle resources).
let noopAndroidRoot = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent()

private let toolsCatalog = noopAndroidRoot.appendingPathComponent("Tools/compounds.json")

private let expectedIds = [
    "caffeine", "ethanol", "electrolytes_sodium",
    "semaglutide_sc", "semaglutide_oral", "tirzepatide_sc", "liraglutide_sc",
    "l_theanine", "magnesium_glycinate", "magnesium_l_threonate", "melatonin_ir", "melatonin_er",
    "creatine_monohydrate", "alpha_gpc", "l_tyrosine", "rhodiola_rosea", "ashwagandha", "nicotine_buccal",
    "vitamin_d3", "omega_3",
]

@Test func compiledLiteralIsTheToolsFileByteForByte() throws {
    #expect(CompoundsJSON.utf8Data == Array(try Data(contentsOf: toolsCatalog)))
}

@Test func decodesAllTwentyInKotlinOrder() {
    #expect(PkCompoundCatalog.all.map(\.id) == expectedIds)
    #expect(PkCompoundCatalog.byCategory(.nutritionTiming).count == 3)
    #expect(PkCompoundCatalog.byCategory(.glp1Incretin).count == 4)
    #expect(PkCompoundCatalog.byCategory(.supplementNootropic).count == 13)
}

@Test func modelFamiliesAndFlagsMatchTheKotlinLedger() {
    let all = PkCompoundCatalog.all
    var types: [String: Int] = [:]
    for spec in all { types[spec.model.type, default: 0] += 1 }
    #expect(types == ["BATEMAN_1COMP": 12, "HOMEOSTATIC_INTAKE": 3, "TISSUE_STORE": 2, "BIMODAL_RELEASE": 1,
                      "SATURABLE_ETHANOL": 1, "TISSUE_SATURATION": 1])
    #expect(all.filter { !$0.titrationCadence.isEmpty }.map(\.id)
        == ["semaglutide_sc", "semaglutide_oral", "tirzepatide_sc", "liraglutide_sc"])
    #expect(all.filter(\.provenance.isProxyKinetic).map(\.id) == ["alpha_gpc", "l_tyrosine", "rhodiola_rosea", "ashwagandha"])
    #expect(all.filter {
        if case .bateman1Comp(let m) = $0.model { return m.fedEffect != nil } else { return false }
    }.map(\.id) == ["caffeine"])
    #expect(all.filter { $0.halfLifeHours == nil }.count == 7)
}

@Test func exactParameters() {
    let caffeine = PkCompoundCatalog.caffeine
    #expect(caffeine.defaultDose == DoseQuantity(100, .mg))
    #expect(caffeine.model == .bateman1Comp(.init(
        halfLifeHours: 5.5, timeToPeakHours: 0.75, bioavailability: 0.99,
        fedEffect: FedEffectSpec(tmaxMultiplier: 2.0, lagHours: 0.25,
                                 note: "Recent meal slows gastric emptying, delaying peak concentration while conserving total exposure."))))
    #expect(caffeine.provenance.sourceTier == .peerReviewedClinical)
    #expect(caffeine.provenance.halfLifeRangeHours == 2.5...10.0)
    #expect(caffeine.provenance.tmaxRangeHours == 0.25...2.0)
    #expect(caffeine.bedtimeCautionCanonicalMg == 50 && caffeine.bedtimeHighRiskCanonicalMg == 100)
    #expect(caffeine.clearanceThresholdCanonical == 50)

    #expect(PkCompoundCatalog.ethanol.model == .saturableEthanol(.init()))
    #expect(PkCompoundCatalog.ethanol.defaultDose == DoseQuantity(14, .g))
    #expect(PkCompoundCatalog.ethanol.provenance.halfLifeRangeHours == nil)

    #expect(PkCompoundCatalog.melatoninER.defaultFormulation == .extendedBimodal)
    #expect(PkCompoundCatalog.melatoninER.model == .bimodalRelease(.init(
        halfLifeHours: 0.75, irTimeToPeakHours: 0.5, bioavailability: 0.15, immediateFraction: 0.25,
        erLagHours: 0.5, erDurationHours: 4.0)))
    #expect(PkCompoundCatalog.creatineMonohydrate.model == .tissueSaturation(.init(
        maintenanceDaysToSaturation: 28, loadingDoseGramsPerDay: 20, loadingDaysToSaturation: 7, washoutDays: 30)))
    #expect(PkCompoundCatalog.vitaminD3.defaultDose == DoseQuantity(2000, .iu))
    #expect(PkCompoundCatalog.vitaminD3.unitFamily == .activity)
    guard case .tissueStore(let d3) = PkCompoundCatalog.vitaminD3.model,
          case .homeostaticIntake(let na) = PkCompoundCatalog.electrolytesSodium.model,
          case .homeostaticIntake(let mg) = PkCompoundCatalog.magnesiumGlycinate.model,
          case .bateman1Comp(let sema) = PkCompoundCatalog.semaglutideOral.model else {
        Issue.record("unexpected model family"); return
    }
    #expect(d3.linkedBiomarkerKey == "Vitamin D" && d3.steadyStateWeeks == 8...12 && d3.washoutDays == 60)
    #expect(na.absorptionWindowHours == nil && na.linkedTelemetry == "SailingTelemetryEngine.estimatedSodiumLossMg")
    #expect(mg.absorptionWindowHours == 1.5...3.0 && mg.linkedTelemetry == nil)
    #expect(sema.bioavailability == 0.008 && sema.typicalIntervalHours == 24)
    #expect(PkCompoundCatalog.nicotineBuccal.defaultRoute == .buccal)
    #expect(PkCompoundCatalog.semaglutideSC.defaultRoute == .subcutaneous)

    let tirz = PkCompoundCatalog.tirzepatideSC.titrationCadence
    #expect(tirz.map(\.stepIndex) == Array(0...5))
    #expect(tirz.map(\.doseQuantity.amount) == [2.5, 5.0, 7.5, 10.0, 12.5, 15.0])
    #expect(tirz.allSatisfy { $0.intervalHours == 168 && $0.durationDays == 28 && $0.doseQuantity.unit == .mg })
    #expect(tirz.last?.label == "15.0 mg weekly")
}

@Test func aliasesAndLookup() {
    let aliases = Dictionary(uniqueKeysWithValues: PkCompoundCatalog.all.filter { !$0.aliases.isEmpty }.map { ($0.id, $0.aliases) })
    #expect(aliases == [
        "ethanol": ["alcohol"], "electrolytes_sodium": ["electrolytes", "sodium"],
        "semaglutide_sc": ["semaglutide", "ozempic", "wegovy"], "semaglutide_oral": ["rybelsus"],
        "tirzepatide_sc": ["tirzepatide", "mounjaro", "zepbound"], "liraglutide_sc": ["liraglutide", "victoza", "saxenda"],
        "magnesium_glycinate": ["magnesium_bisglycinate"], "melatonin_ir": ["melatonin"],
        "creatine_monohydrate": ["creatine"], "rhodiola_rosea": ["rhodiola"],
        "nicotine_buccal": ["nicotine", "nicotine_pouch"], "vitamin_d3": ["vitamin_d", "cholecalciferol"],
        "omega_3": ["fish_oil", "epa_dha"],
    ])
    #expect(PkCompoundCatalog.findByIdOrAlias("  ALCOHOL ")?.id == "ethanol")
    #expect(PkCompoundCatalog.findByIdOrAlias("Wegovy")?.id == "semaglutide_sc")
    #expect(PkCompoundCatalog.findByIdOrAlias("\tCAFFEINE\n")?.id == "caffeine")
    #expect(PkCompoundCatalog.findByIdOrAlias("fish oil") == nil)
    #expect(PkCompoundCatalog.findByIdOrAlias("") == nil)
    // Every id and alias resolves to its own spec: no key shadows another.
    for spec in PkCompoundCatalog.all {
        for key in [spec.id] + spec.aliases.sorted() { #expect(PkCompoundCatalog.findByIdOrAlias(key) == spec) }
    }
}

/// Decode then re-encode every entry and compare it, as a JSON value, with the file's entry: no field is dropped,
/// renamed, defaulted or reformatted by the Swift models.
@Test func everyEntryRoundTripsWithoutLosingAField() throws {
    let raw = try #require(try JSONSerialization.jsonObject(with: Data(CompoundsJSON.utf8Data)) as? [String: Any])
    let entries = try #require(raw["compounds"] as? [[String: Any]])
    #expect(entries.count == 20)
    for (entry, spec) in zip(entries, PkCompoundCatalog.all) {
        let reencoded = try JSONSerialization.jsonObject(with: JSONEncoder().encode(spec))
        #expect(NSDictionary(dictionary: entry).isEqual(reencoded), "\(spec.id)")
    }
}

@Test func rejectsAnotherCatalogFormat() {
    #expect(throws: DecodingError.self) { try PkCompoundCatalog.decode(Array(#"{"catalogFormat":2,"compounds":[]}"#.utf8)) }
}

@Test func catalogCrossesConcurrencyDomains() async {
    let ids = await Task.detached { PkCompoundCatalog.all.map(\.id) }.value
    #expect(ids == expectedIds)
}
