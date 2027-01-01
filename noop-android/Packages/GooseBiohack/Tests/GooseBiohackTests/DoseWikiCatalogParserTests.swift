import Foundation
@testable import GooseBiohack
import Testing

// Ports of `biohack-core` `DoseWikiCatalogParserTest.kt`, plus the merge numbers `PkCompoundCatalogJsonTest.kt` pins on
// the Kotlin side (`doseWikiTsvMergeNumbersSharedWithSwift`).

private let bundledTsv = noopAndroidRoot.appendingPathComponent("android/app/src/main/assets/pk-dosewiki-cc0.tsv")
private let header = "slug\tname\taliases\tpsychoactive_class\troute\tdose_unit\ttypical_dose\tonset_min_min\tonset_max_min\tcomeup_min_min\tcomeup_max_min\tpeak_min_min\tpeak_max_min\toffset_min_min\toffset_max_min\ttotal_min_min\ttotal_max_min\tafter_min_min\tafter_max_min"

private func tsv(_ rows: String...) -> String { ([header] + rows).joined(separator: "\n") }
private func bundled() throws -> [PkCompoundSpec] { DoseWikiCatalogParser.parseTsv(try String(contentsOf: bundledTsv, encoding: .utf8)) }

@Test func parsesAll423BundledRowsWithTheirSlugs() throws {
    let text = try String(contentsOf: bundledTsv, encoding: .utf8)
    let slugs = text.split(separator: "\n").dropFirst().map { String($0.split(separator: "\t", omittingEmptySubsequences: false)[0]) }
    let parsed = try bundled()
    #expect(parsed.count == 423)
    #expect(parsed.map(\.id) == slugs)
    #expect(parsed.map(\.id) == parsed.map(\.id).sorted())

    var routes: [Route: Int] = [:], units: [DoseUnit: Int] = [:]
    for spec in parsed {
        routes[spec.defaultRoute, default: 0] += 1
        units[spec.defaultDose.unit, default: 0] += 1
        #expect(spec.provenance.sourceTier == .dosewikiCC0)
        #expect(spec.category == .referenceCatalog)
        #expect(spec.qualitativeNotes == DoseWikiCatalogParser.qualitativeNote)
        #expect(spec.halfLifeHours == nil && spec.provenance.halfLifeRangeHours == nil)
        #expect(spec.unitFamily == spec.defaultDose.family && spec.defaultDose.amount > 0)
        guard case .phaseEnvelope(let env) = spec.model else { Issue.record("\(spec.id) is not a PhaseEnvelope"); continue }
        #expect(env.isValid)
    }
    #expect(routes == [.oral: 395, .sublingual: 11, .insufflated: 9, .inhaled: 8])
    #expect(units == [.mg: 366, .mcg: 47, .g: 7, .ml: 3])

    let first = try #require(parsed.first)
    #expect(first.id == "1-4-butanediol" && first.name == "1,4-Butanediol")
    #expect(first.defaultDose == DoseQuantity(0.75, .ml))
    #expect(first.provenance.citation == "dose.wiki CC0 1.0 (1-4-butanediol · Depressant)")
    #expect(first.aliases == ["BD", "BDO", "1,4-B", "1,4-BD", "Butylene glycol", "Tetramethylene glycol", "One Comma Four", "Liquid Fantasy"])
    #expect(first.model == .phaseEnvelope(.init(onsetMinMin: 10, onsetMaxMin: 45, comeupMinMin: 20, comeupMaxMin: 60,
                                                peakMinMin: 60, peakMaxMin: 120, offsetMinMin: 90, offsetMaxMin: 120,
                                                totalMinMin: 180, totalMaxMin: 300, afterEffectsMinMin: 120, afterEffectsMaxMin: 240)))
}

@Test func mergeKeepsClinicalFirstAndDropsTheSameRowsAsKotlin() throws {
    let parsed = try bundled()
    let merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(clinical: PkCompoundCatalog.all, doseWiki: parsed)
    #expect(Array(merged.prefix(20)) == PkCompoundCatalog.all)
    let kept = Set(merged.dropFirst(20).map(\.id))
    #expect(parsed.map(\.id).filter { !kept.contains($0) } == ["lean", "methallylescaline", "methoxyketamine", "propoxyphene"])
    let original = Dictionary(uniqueKeysWithValues: parsed.map { ($0.id, $0.aliases.count) })
    #expect(merged.dropFirst(20).reduce(0) { $0 + original[$1.id]! - $1.aliases.count } == 11)
}

@Test func clinicalWinsAllEightAdversarialCollisions() throws {
    let adversarial = DoseWikiCatalogParser.parseTsv(tsv(
        "caffeine\tCaffeine Fake\tCoffee\tStimulant\tORAL\tmg\t100\t10\t20\t10\t20\t60\t120\t60\t120\t180\t300\t0\t0",
        "alcohol\tAlcohol Fake\tEthanol\tDepressant\tORAL\tg\t14\t10\t20\t10\t20\t30\t60\t60\t120\t120\t240\t0\t0",
        "semaglutide-sc\tSemaglutide Fake\tOzempic|Wegovy\tPeptide\tSUBCUTANEOUS\tmg\t0.5\t60\t120\t60\t120\t240\t480\t240\t480\t720\t1440\t0\t0",
        "tirzepatide\tTirzepatide Fake\tMounjaro\tPeptide\tSUBCUTANEOUS\tmg\t2.5\t60\t120\t60\t120\t240\t480\t240\t480\t720\t1440\t0\t0",
        "l-theanine\tL-Theanine Fake\tTheanine\tNootropic\tORAL\tmg\t200\t15\t30\t15\t30\t60\t120\t60\t120\t180\t300\t0\t0",
        "melatonin\tMelatonin Fake\tMelatonin IR\tSedative\tORAL\tmg\t1\t15\t30\t15\t30\t60\t120\t60\t120\t180\t300\t0\t0",
        "nicotine\tNicotine Fake\tNicotine Pouch\tStimulant\tBUCCAL\tmg\t4\t2\t5\t5\t10\t15\t30\t15\t30\t45\t90\t0\t0",
        "creatine\tCreatine Fake\tCreatine Monohydrate\tSupplement\tORAL\tg\t5\t15\t30\t0\t0\t0\t0\t0\t0\t120\t240\t0\t0"))
    #expect(adversarial.count == 8)

    let parsed = try bundled()
    let merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(clinical: PkCompoundCatalog.all, doseWiki: adversarial + parsed)
    #expect(Array(merged.prefix(20)) == PkCompoundCatalog.all)
    let survivors = Set(merged.map(\.id))
    #expect(adversarial.allSatisfy { !survivors.contains($0.id) || PkCompoundCatalog.findByIdOrAlias($0.id) != nil })
    #expect(!merged.dropFirst(20).contains { $0.name.hasSuffix("Fake") })
    #expect(merged.count == 20 + 423 - 4)

    let protected: [(String, PkCompoundSpec)] = [
        ("caffeine", PkCompoundCatalog.caffeine), ("ethanol", PkCompoundCatalog.ethanol), ("alcohol", PkCompoundCatalog.ethanol),
        ("semaglutide_sc", PkCompoundCatalog.semaglutideSC), ("ozempic", PkCompoundCatalog.semaglutideSC),
        ("tirzepatide_sc", PkCompoundCatalog.tirzepatideSC), ("mounjaro", PkCompoundCatalog.tirzepatideSC),
        ("l_theanine", PkCompoundCatalog.lTheanine), ("melatonin_ir", PkCompoundCatalog.melatoninIR),
        ("melatonin", PkCompoundCatalog.melatoninIR), ("nicotine_buccal", PkCompoundCatalog.nicotineBuccal),
        ("nicotine", PkCompoundCatalog.nicotineBuccal), ("creatine_monohydrate", PkCompoundCatalog.creatineMonohydrate),
        ("vitamin_d3", PkCompoundCatalog.vitaminD3), ("omega_3", PkCompoundCatalog.omega3),
    ]
    for (query, expected) in protected {
        #expect(DoseWikiCatalogParser.findByIdOrAlias(merged, query) == expected, "\(query)")
    }
}

@Test func malformedRowsAreSkipped() {
    let parsed = DoseWikiCatalogParser.parseTsv(tsv(
        "broken-short\tShortRow",
        "bad-unit\tBad Unit\t\tStimulant\tORAL\tseeds\t5\t10\t20\t0\t0\t0\t0\t0\t0\t60\t120\t0\t0",
        "bad-order\tBad Order\t\tStimulant\tORAL\tmg\t10\t60\t30\t0\t0\t0\t0\t0\t0\t120\t180\t0\t0",
        "bad-zero-total\tZero Total\t\tStimulant\tORAL\tmg\t10\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0\t0",
        "valid-compound\tValid Compound\tAliasA|AliasB\tNootropic\tORAL\tmg\t50\t15\t30\t15\t30\t60\t120\t60\t120\t180\t360\t60\t120"))
    #expect(parsed.map(\.id) == ["valid-compound"])
    #expect(parsed.first?.aliases == ["AliasA", "AliasB"])
    #expect(parsed.first?.defaultDose == DoseQuantity(50, .mg))
}

@Test func crlfDuplicatesAndAliasEchoesFollowKotlin() {
    let parsed = DoseWikiCatalogParser.parseTsv(
        tsv("Dup\tDup One\tdup|DUP ONE|Other\t\tsmoked\tμg\t5\t1\t2\t0\t0\t0\t0\t0\t0\t10\t20",
            "dup\tDup Two\t\t\tORAL\tmg\t5\t1\t2\t0\t0\t0\t0\t0\t0\t10\t20\t5\t1").replacingOccurrences(of: "\n", with: "\r\n"))
    #expect(parsed.count == 1)
    let spec = parsed[0]
    #expect(spec.id == "dup" && spec.name == "Dup One")
    #expect(spec.aliases == ["Other"])
    #expect(spec.defaultRoute == .inhaled && spec.defaultDose == DoseQuantity(5, .mcg))
    #expect(spec.provenance.citation == "dose.wiki CC0 1.0 (dup · Reference)")
}

@Test func normalizedLookup() {
    #expect(DoseWikiCatalogParser.normalizeKey("  --Alpha--GPC!! ") == "alpha_gpc")
    #expect(DoseWikiCatalogParser.matchesSpec(PkCompoundCatalog.alphaGPC, "Alpha-GPC"))
    #expect(!DoseWikiCatalogParser.matchesSpec(PkCompoundCatalog.alphaGPC, "--"))
    #expect(DoseWikiCatalogParser.findByIdOrAlias(PkCompoundCatalog.all, "   ") == nil)
}
