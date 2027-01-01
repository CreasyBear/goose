import Foundation

/// Neutral food-entry metadata bridged from the food log (`CoreFood.Entry`).
public struct FoodLogEntryInput: Sendable, Hashable {
    public var entryId: String
    public var loggedAtEpochSec: Int64
    public var name: String
    public var brand: String?
    public var grams: Double?
    public var alcoholGrams: Double?

    public init(entryId: String, loggedAtEpochSec: Int64, name: String, brand: String? = nil, grams: Double? = nil,
                alcoholGrams: Double? = nil) throws {
        try pkRequire(!entryId.isKotlinBlank, "entryId must not be blank")
        self.entryId = entryId
        self.loggedAtEpochSec = loggedAtEpochSec
        self.name = name
        self.brand = brand
        self.grams = grams
        self.alcoholGrams = alcoholGrams
    }
}

/// A PK dose derived from a logged food or beverage.
package struct FoodDerivedDose: Sendable, Hashable {
    package var compoundId: String
    package var compoundName: String
    package var quantity: DoseQuantity
    package var takenAtEpochSec: Int64
    package var sourceKind: DoseSourceKind
    package var externalRefId: String
    package var matchedRuleLabel: String

    /// This derived entry as a persisted-shape `DoseEvent`.
    func toDoseEvent(id: String? = nil) throws -> DoseEvent {
        let spec = PkCompoundCatalog.findByIdOrAlias(compoundId)
        let canonicalMg = quantity.family == .mass ? quantity.toCanonical() : 0.0
        return try DoseEvent(id ?? externalRefId, compoundId, spec?.name ?? compoundName, canonicalMg, takenAtEpochSec,
                             spec?.halfLifeHours ?? 0.0, doseAmount: quantity.amount, doseUnit: quantity.unit,
                             route: spec?.defaultRoute ?? .oral, formulation: spec?.defaultFormulation ?? .immediateRelease,
                             fedState: .auto, scheduleId: nil, doseUnknown: false, note: matchedRuleLabel,
                             overrideHalfLifeHours: nil, sourceKind: sourceKind, externalRefId: externalRefId, userModified: false)
    }
}

/// Swift port of `biohack-core` `CoreFoodPkExtractor` (`PkFoodBridge.kt`): 0-tap Food -> PK from measured `alcohol_g`
/// and USDA reference beverage caffeine. Ethanol (`FOOD_LOG_MEASURED`, g) when `alcoholGrams >= 1`; caffeine
/// (`FOOD_LOG_ESTIMATED`, mg) from a specific-first lexicon after decaf/herbal/non-beverage exclusions, `0.5x` half-caff,
/// dry-vs-prepared matcha, clamped to `[10, 600] mg`.
package enum CoreFoodPkExtractor {
    package static let minAlcoholGrams = 1.0
    package static let minCaffeineMg = 10.0
    package static let maxCaffeineMg = 600.0
    package static let halfCaffMultiplier = 0.5
    package static let matchaDryPowderMaxGrams = 10.0
    package static let matchaDryMgPerGram = 32.0

    private struct CaffeineBeverageRule: Sendable {
        let label: String
        let pattern: NSRegularExpression
        let mgPer100g: Double
        let fallbackSingleServingMg: Double
        var isMatcha = false
    }

    /// Kotlin `Regex("(?<![\\p{L}\\p{N}])(?:a|b)(?![\\p{L}\\p{N}])", IGNORE_CASE)`. The patterns are literals, so a
    /// compile failure is a build defect caught by the tests on first use. `\\s` is rewritten to Java's ASCII set
    /// (`JavaRegex.asciiClasses`), so an NBSP or thin space never joins two words as it would under ICU (D34 B6).
    private static func wordBounded(_ alternatives: String...) -> NSRegularExpression {
        let pattern = JavaRegex.asciiClasses("(?<![\\p{L}\\p{N}])(?:\(alternatives.joined(separator: "|")))(?![\\p{L}\\p{N}])")
        do { return try NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) } catch {
            fatalError("invalid caffeine lexicon pattern \(pattern): \(error)")
        }
    }

    private static func containsMatch(_ re: NSRegularExpression, _ text: String) -> Bool {
        re.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil
    }

    /// Hard exclusions, checked first.
    private static let caffeineExclusion = wordBounded(
        "decaf", "decaffeinated", "caffeine[\\s-]+free", "without\\s+caffeine", "no\\s+caffeine", "koffeinfrei",
        "entkoffeiniert", "herbal", "rooibos", "chamomile", "peppermint", "hibiscus", "ginger\\s+tea", "barley\\s+tea",
        "tisane", "turmeric", "golden\\s+milk", "golden\\s+latte", "beetroot")

    /// Non-beverage foods, substitutes, creamers, desserts, confectionery and beers never emit caffeine.
    private static let nonBeverageExclusion = wordBounded(
        "coffee[\\s-]?cake", "coffee[\\s-]+creamer", "coffee[\\s-]+cream", "coffee[\\s-]+whiteners?", "creamer",
        "coffee[\\s-]+substitute", "kaffee[\\s-]?ersatz", "kaffeeersatzpulver", "zichorienkaffee", "zichorienkaffeepulver",
        "kaffeesahne", "kaffeegebäck", "kaffeecreme", "mokkacreme", "mokkasahne", "mokkabuttercreme", "mokkaflammeri",
        "speiseeis", "kaffeeeis", "mokkasahneeis", "ice[\\s-]+cream", "gelato", "cake", "torte", "cookies?", "muffins?",
        "pastry", "bread", "candy", "candies", "pralinen", "syrup", "sauce", "yogurt", "joghurt", "pudding", "bars?",
        "chocolate", "\\p{L}*schokolade", "tea[\\s-]+tree", "beer", "stout", "ale", "lager")

    private static let halfCaff = wordBounded(
        "half[\\s-]+caff", "half\\s+the\\s+caffeine", "50\\s*%\\s+less\\s+caffeine", "koffeinreduziert")

    /// USDA FoodData Central concentrations, most specific first: milk-diluted espresso drinks before pure espresso.
    private static let caffeineRules: [CaffeineBeverageRule] = [
        .init(label: "Estimated", pattern: wordBounded("cold[\\s-]+brew", "coldbrew", "nitro[\\s-]+(?:cold[\\s-]+brew|coldbrew|coffee|brew)"),
              mgPer100g: 85.0, fallbackSingleServingMg: 180.0),
        .init(label: "Estimated", pattern: wordBounded("matcha"), mgPer100g: 35.0, fallbackSingleServingMg: 70.0, isMatcha: true),
        .init(label: "Estimated",
              pattern: wordBounded("latte[\\s-]+macchiato", "caramel[\\s-]+macchiato", "vanilla[\\s-]+macchiato",
                                   "iced[\\s-]+macchiato", "latte", "cappuccino", "flat[\\s-]+white", "mocha"),
              mgPer100g: 32.0, fallbackSingleServingMg: 75.0),
        .init(label: "Estimated", pattern: wordBounded("espresso", "ristretto", "cortado", "macchiato"),
              mgPer100g: 212.0, fallbackSingleServingMg: 64.0),
        .init(label: "Estimated",
              pattern: wordBounded("coffee", "drip", "americano", "pour[\\s-]+over", "pourover", "kaffee", "filterkaffee", "eiskaffee"),
              mgPer100g: 40.0, fallbackSingleServingMg: 95.0),
        .init(label: "Estimated", pattern: wordBounded("energy[\\s-]+drink", "red[\\s-]+bull", "redbull", "monster", "celsius"),
              mgPer100g: 32.0, fallbackSingleServingMg: 80.0),
        .init(label: "Estimated", pattern: wordBounded("yerba[\\s-]+mate", "yerba", "mate[\\s-]+tee"),
              mgPer100g: 35.0, fallbackSingleServingMg: 80.0),
        .init(label: "Estimated",
              pattern: wordBounded("black[\\s-]+tea", "earl[\\s-]+grey", "earl[\\s-]+gray", "chai", "schwarztee",
                                   "tea\\s*,[^\\n]*?(?<![\\p{L}\\p{N}])black"),
              mgPer100g: 20.0, fallbackSingleServingMg: 48.0),
        .init(label: "Estimated",
              pattern: wordBounded("green[\\s-]+tea", "oolong", "sencha", "grüntee", "gruentee", "grüner[\\s-]+tee",
                                   "tea\\s*,[^\\n]*?(?<![\\p{L}\\p{N}])green"),
              mgPer100g: 12.0, fallbackSingleServingMg: 28.0),
        .init(label: "Estimated",
              pattern: wordBounded("cola", "colagetränk", "colagetraenk", "coke", "pepsi", "dr\\.?\\s*pepper",
                                   "mountain[\\s-]+dew", "mtn[\\s-]+dew"),
              mgPer100g: 10.0, fallbackSingleServingMg: 36.0),
    ]

    package static func externalRefId(entryId: String, compoundId: String) -> String { "food:\(entryId):\(compoundId)" }

    package static func extract(entryId: String, loggedAtEpochSec: Int64, name: String, brand: String? = nil,
                               grams: Double? = nil, alcoholGrams: Double? = nil) throws -> [FoodDerivedDose] {
        try extract(FoodLogEntryInput(entryId: entryId, loggedAtEpochSec: loggedAtEpochSec, name: name, brand: brand,
                                      grams: grams, alcoholGrams: alcoholGrams))
    }

    static func extractAll(_ entries: [FoodLogEntryInput]) -> [FoodDerivedDose] { entries.flatMap(extract) }

    package static func extract(_ entry: FoodLogEntryInput) -> [FoodDerivedDose] {
        var results: [FoodDerivedDose] = []
        if let alc = entry.alcoholGrams, alc.isFinite, alc >= minAlcoholGrams {
            let ethanol = PkCompoundCatalog.ethanol
            results.append(FoodDerivedDose(compoundId: ethanol.id, compoundName: ethanol.name, quantity: DoseQuantity(alc, .g),
                                           takenAtEpochSec: entry.loggedAtEpochSec, sourceKind: .foodLogMeasured,
                                           externalRefId: externalRefId(entryId: entry.entryId, compoundId: ethanol.id),
                                           matchedRuleLabel: "Imported"))
        }
        if let caffeine = extractCaffeine(entry) { results.append(caffeine) }
        return results
    }

    private static func extractCaffeine(_ entry: FoodLogEntryInput) -> FoodDerivedDose? {
        let searchText = [entry.name.kotlinTrimmed, entry.brand?.kotlinTrimmed ?? ""]
            .filter { !$0.isEmpty }.joined(separator: " ").lowercased(with: Locale(identifier: "en_US_POSIX"))
        if searchText.isEmpty { return nil }

        if containsMatch(caffeineExclusion, searchText) { return nil }
        if containsMatch(nonBeverageExclusion, searchText) { return nil }
        guard let rule = caffeineRules.first(where: { containsMatch($0.pattern, searchText) }) else { return nil }

        let validGrams = entry.grams.flatMap { $0.isFinite && $0 > 0.0 ? $0 : nil }
        let rawMg: Double
        if let g = validGrams {
            rawMg = rule.isMatcha && g <= matchaDryPowderMaxGrams ? g * matchaDryMgPerGram : (g / 100.0) * rule.mgPer100g
        } else {
            rawMg = rule.fallbackSingleServingMg
        }

        let isHalfCaff = containsMatch(halfCaff, searchText)
        let clampedMg = (isHalfCaff ? rawMg * halfCaffMultiplier : rawMg).coerceIn(minCaffeineMg, maxCaffeineMg)
        let caffeine = PkCompoundCatalog.caffeine
        return FoodDerivedDose(compoundId: caffeine.id, compoundName: caffeine.name, quantity: DoseQuantity(clampedMg, .mg),
                               takenAtEpochSec: entry.loggedAtEpochSec, sourceKind: .foodLogEstimated,
                               externalRefId: externalRefId(entryId: entry.entryId, compoundId: caffeine.id),
                               matchedRuleLabel: rule.label + (isHalfCaff ? " · half-caff" : ""))
    }
}
