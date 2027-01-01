import Foundation
import WhoopStore

/// How healthy the week's eating was, 0 to 100, after the Alternate Healthy Eating Index 2010 with the owner's
/// choices of 2026-11-08 (`backlog/research/nutrition-score/README.md`): no alcohol scores full, sodium on fixed
/// limits instead of study deciles, trans fat left out for lack of data, fixed portion sizes, highly processed
/// food shown beside the score instead of inside it, and no score below five logged days of seven.
///
/// The index describes habitual eating, so it is computed over the last seven days, never for one day, and
/// averaged over the days that carry a log. It is read at view time; nothing is stored.
public enum FoodScore {
    public enum Component: String, CaseIterable, Sendable, Codable {
        case vegetables, fruit, wholeGrains, sugaryDrinks, nutsLegumes, redMeat, fishOmega3, polyFats, sodium, alcohol

        /// A part where less is better: it starts full and loses points as the amount rises, so a screen shows what
        /// it costs rather than what it adds.
        public var isLimit: Bool { [.sugaryDrinks, .redMeat, .sodium, .alcohol].contains(self) }
    }

    public struct Part: Equatable, Sendable, Codable {
        public var component: Component
        /// 0 to 10.
        public var points: Double
        /// The daily amount the points came from, in the component's own unit (portions, grams, mg, % energy).
        public var amountPerDay: Double
    }

    public struct Result: Equatable, Sendable, Codable {
        /// 0 to 100.
        public var score: Double
        public var parts: [Part]
        public var loggedDays: Int
        /// Share of the week's calories from highly processed foods (NOVA 4), when any logged food knew its class.
        public var processedShare: Double?
    }

    /// What the score needs to know about a food beyond its entry: its stored group and NOVA class.
    public struct FoodFacts: Equatable, Sendable {
        public var group: String?
        public var nova: Int?
        public init(group: String? = nil, nova: Int? = nil) { self.group = group; self.nova = nova }
    }

    public static let window = 7
    public static let minimumDays = 5
    /// The Lab switch: the score shows only after the wearer turns it on (decision 2026-11-08).
    public static let enabledKey = "food.score.enabled"

    /// Portion sizes in grams (or millilitres for drinks).
    public enum Portion {
        public static let vegetables = 80.0, fruit = 80.0, nuts = 28.0, legumes = 80.0, meat = 85.0, drink = 250.0
    }

    /// Nil when fewer than `minimumDays` of the `window` days ending on `lastDay` carry a log.
    /// `facts` maps a food id to what the entry itself does not say; BLS ids carry their group in the code.
    public static func week(entries: [FoodLogEntry], lastDay: String, facts: [String: FoodFacts] = [:],
                            male: Bool?, calendar: Calendar = HostTimeZone.calendar) -> Result? {
        evaluateWeek(entries: entries, lastDay: lastDay, facts: facts, male: male, calendar: calendar).result
    }

    /// Typed weekly diet-quality evaluation preserving `nil` score below 5 logged days (never `0`),
    /// exact logged-day denominator inside `[lastDay - 6 ... lastDay]`, NOVA-4 processed share, and missing reasons (`DC-P3FBW-120`).
    public struct Evaluation: Equatable, Sendable, Codable {
        public var result: Result?
        public var loggedDays: Int
        public var processedShare: Double?
        public var missingReasons: [String]

        public init(result: Result?, loggedDays: Int, processedShare: Double?, missingReasons: [String]) {
            self.result = result
            self.loggedDays = loggedDays
            self.processedShare = processedShare
            self.missingReasons = missingReasons
        }
    }

    public static func evaluateWeek(
        entries: [FoodLogEntry],
        lastDay: String,
        facts: [String: FoodFacts] = [:],
        male: Bool?,
        calendar: Calendar = HostTimeZone.calendar
    ) -> Evaluation {
        let selected = selectedWeek(entries, ending: lastDay, calendar: calendar)
        return evaluate(selected, facts: facts, male: male)
    }

    private static func selectedWeek(_ entries: [FoodLogEntry], ending lastDay: String,
                                     calendar: Calendar) -> [FoodLogEntry]? {
        guard let end = HostTimeZone.noon(forDayKey: lastDay, calendar: calendar),
              let start = calendar.date(byAdding: .day, value: -(window - 1), to: end) else { return nil }
        let comps = calendar.dateComponents([.year, .month, .day], from: start)
        guard let y = comps.year, let m = comps.month, let d = comps.day else { return nil }
        let first = String(format: "%04d-%02d-%02d", y, m, d)
        return entries.filter { $0.day >= first && $0.day <= lastDay }
    }

    private static func evaluate(_ selected: [FoodLogEntry]?, facts: [String: FoodFacts], male: Bool?) -> Evaluation {
        guard let weekEntries = selected else {
            return Evaluation(result: nil, loggedDays: 0, processedShare: nil, missingReasons: ["invalid_day"])
        }
        let days = Set(weekEntries.map(\.day)).count

        var processedKcal = 0.0
        var novaKnownKcal = 0.0
        for entry in weekEntries {
            let kcal = NutrientAmounts(stored: entry.totals)[.energyKcal] ?? 0
            if let nova = entry.foodId.flatMap({ facts[$0]?.nova }) {
                novaKnownKcal += kcal
                if nova == 4 { processedKcal += kcal }
            }
        }
        let share = novaKnownKcal > 0 ? processedKcal / novaKnownKcal : nil

        var reasons: [String] = []
        if male == nil {
            reasons.append("sex_unspecified")
        }
        guard days >= minimumDays else {
            reasons.insert("too_few_days:\(days):\(minimumDays)", at: 0)
            return Evaluation(result: nil, loggedDays: days, processedShare: share, missingReasons: reasons)
        }
        let scored = score(weekEntries, days: Double(days), facts: facts, male: male)
        return Evaluation(result: scored, loggedDays: days, processedShare: scored.processedShare, missingReasons: reasons)
    }

    static func score(_ entries: [FoodLogEntry], days: Double, facts: [String: FoodFacts], male: Bool?) -> Result {
        var grams: [Component: Double] = [:]
        var nuts = 0.0, legumes = 0.0, sugaryDrinks = 0.0
        var total = NutrientAmounts()
        var processedKcal = 0.0, novaKnownKcal = 0.0
        for entry in entries {
            let amounts = NutrientAmounts(stored: entry.totals)
            total = total + amounts
            let kcal = amounts[.energyKcal] ?? 0
            let info = entry.foodId.flatMap { facts[$0] }
            if let nova = info?.nova {
                novaKnownKcal += kcal
                if nova == 4 { processedKcal += kcal }
            }
            guard let g = entry.grams, g > 0 else { continue }
            let name = entry.name.lowercased()
            switch kind(of: entry, group: info?.group, name: name) {
            case .vegetables: grams[.vegetables, default: 0] += g
            case .fruit: grams[.fruit, default: 0] += g
            case .nuts: nuts += g
            case .legumes: legumes += g
            case .redMeat: grams[.redMeat, default: 0] += g
            case .drink:
                // A drink counts as sugary from 2.5 g sugar per 100 ml (sweetened drinks and juices, not water or tea).
                if let per100 = entry.per100g?["sugar_g"], per100 >= 2.5 { sugaryDrinks += g }
            case nil: break
            }
            if wholeGrainWords.contains(where: name.contains) { grams[.wholeGrains, default: 0] += g }
        }
        let kcal = max(1, total[.energyKcal] ?? 0)
        let sodium = total[.sodiumMg] ?? (total[.saltG].map { $0 * 400 } ?? 0)
        let omega3Mg = ((total[.epaG] ?? 0) + (total[.dhaG] ?? 0)) * 1_000
        let polyShare = (total[.polyFatG] ?? 0) * 9 / kcal * 100
        let wholeGrainGoal = male == true ? 90.0 : 75.0
        let drinksUpper = male == true ? 3.5 : 2.5

        let perDay: [(Component, Double)] = [
            (.vegetables, grams[.vegetables, default: 0] / Portion.vegetables / days),
            (.fruit, grams[.fruit, default: 0] / Portion.fruit / days),
            (.wholeGrains, grams[.wholeGrains, default: 0] / days),
            (.sugaryDrinks, sugaryDrinks / Portion.drink / days),
            (.nutsLegumes, (nuts / Portion.nuts + legumes / Portion.legumes) / days),
            (.redMeat, grams[.redMeat, default: 0] / Portion.meat / days),
            (.fishOmega3, omega3Mg / days),
            (.polyFats, polyShare),
            (.sodium, sodium / days),
            (.alcohol, (total[.alcoholG] ?? 0) / 14 / days),
        ]
        let parts = perDay.map { component, amount -> Part in
            let points: Double
            switch component {
            case .vegetables: points = more(amount, full: 5)
            case .fruit: points = more(amount, full: 4)
            case .wholeGrains: points = more(amount, full: wholeGrainGoal)
            case .sugaryDrinks: points = less(amount, best: 0, worst: 1)
            case .nutsLegumes: points = more(amount, full: 1)
            case .redMeat: points = less(amount, best: 0, worst: 1.5)
            case .fishOmega3: points = more(amount, full: 250)
            case .polyFats: points = between(amount, zeroAt: 2, fullAt: 10)
            case .sodium: points = less(amount, best: 1_500, worst: 4_000)
            case .alcohol: points = less(amount, best: 0, worst: drinksUpper)
            }
            return Part(component: component, points: points, amountPerDay: amount)
        }
        let score = parts.reduce(0) { $0 + $1.points } / Double(parts.count * 10) * 100
        return Result(score: score, parts: parts, loggedDays: Int(days),
                      processedShare: novaKnownKcal > 0 ? processedKcal / novaKnownKcal : nil)
    }

    /// 10 points at `full` or more, linear down to 0 at none.
    static func more(_ value: Double, full: Double) -> Double { min(10, max(0, value / full * 10)) }
    /// 10 points at `best` or less, linear down to 0 at `worst` or more.
    static func less(_ value: Double, best: Double, worst: Double) -> Double {
        guard value > best else { return 10 }
        return max(0, 10 * (worst - value) / (worst - best))
    }
    /// 0 points at `zeroAt` or less, 10 at `fullAt` or more.
    static func between(_ value: Double, zeroAt: Double, fullAt: Double) -> Double {
        min(10, max(0, (value - zeroAt) / (fullAt - zeroAt) * 10))
    }

    enum Kind { case vegetables, fruit, nuts, legumes, redMeat, drink }

    static let wholeGrainWords = ["vollkorn", "whole grain", "wholegrain", "whole wheat", "wholemeal"]
    static let juiceWords = ["saft", "juice", "nektar", "nectar", "smoothie"]
    static let nutWords = ["nuss", "nüsse", "mandel", "nut", "almond", "kern", "seed", "samen", "pistazie", "pistachio"]

    /// Which component group a food falls in: BLS letters first (potatoes are not vegetables, juice is a drink and
    /// not fruit, poultry is not red meat), then single-letter BLS-compatible group codes from USDA (`fdc:*`) and
    /// curated (`en:*`) catalogs, then Open Food Facts group strings.
    static func kind(of entry: FoodLogEntry, group: String?, name: String) -> Kind? {
        if let id = entry.foodId, id.hasPrefix("bls:"), let letter = id.dropFirst(4).first.map({ String($0).lowercased() }) {
            return singleLetterKind(letter, name: name)
        }
        guard let raw = group?.trimmingCharacters(in: .whitespaces).lowercased(), !raw.isEmpty else { return nil }
        if raw.count == 1 { return singleLetterKind(raw, name: name) }
        if ["juice", "nectar", "beverage"].contains(where: raw.contains) { return .drink }
        if raw.contains("vegetable") { return .vegetables }
        if raw.contains("fruit") && !raw.contains("dried") { return .fruit }
        if raw.contains("nut") { return .nuts }
        if raw.contains("legume") { return .legumes }
        if raw.contains("processed-meat") || (raw.contains("meat") && !poultryWords.contains(where: name.contains)) { return .redMeat }
        return nil
    }

    private static func singleLetterKind(_ letter: String, name: String) -> Kind? {
        switch letter {
        case "g": return .vegetables
        case "f": return juiceWords.contains(where: name.contains) ? .drink : .fruit
        case "h": return nutWords.contains(where: name.contains) ? .nuts : .legumes
        case "u", "w": return poultryWords.contains(where: name.contains) ? nil : .redMeat
        case "n": return .drink
        default: return nil
        }
    }

    static let poultryWords = ["huhn", "hähnchen", "hühn", "pute", "truthahn", "geflügel", "ente", "gans", "chicken", "turkey", "poultry", "duck"]
}

extension FoodScore {
    public enum Evidence: String, Codable, Sendable {
        case missing, partial, complete
    }

    public struct QualityPart: Codable, Equatable, Sendable {
        public let component: Component
        public let evidence: Evidence
        public let amountPerDay: Double?
        public let points: Double?
    }

    public struct Quality: Codable, Equatable, Sendable {
        public let figure: Double?
        public let usesDefaults: Bool
        public let loggedDays: Int
        public let processedShare: Double?
        public let missingReasons: [String]
        public let parts: [QualityPart]
    }

    /// Display evidence for the same entries and curves used by the weekly score.
    /// Partial inputs keep their original contribution, without reweighting the index.
    public static func qualityWeek(entries: [FoodLogEntry], lastDay: String, facts: [String: FoodFacts] = [:],
                                   male: Bool?, calendar: Calendar = HostTimeZone.calendar) -> Quality {
        let selected = selectedWeek(entries, ending: lastDay, calendar: calendar)
        let evaluation = evaluate(selected, facts: facts, male: male)
        let evidence = componentEvidence(selected ?? [], facts: facts)
        let parts = Component.allCases.map { component in
            let input = evidence[component] ?? .missing
            let part = input == .missing ? nil : evaluation.result?.parts.first { $0.component == component }
            return QualityPart(component: component, evidence: input, amountPerDay: part?.amountPerDay, points: part?.points)
        }
        let figure = parts.contains { $0.points != nil } ? evaluation.result?.score : nil
        let defaults = figure != nil && (male == nil || parts.contains { $0.evidence != .complete })
        return Quality(figure: figure, usesDefaults: defaults, loggedDays: evaluation.loggedDays,
                       processedShare: evaluation.processedShare, missingReasons: evaluation.missingReasons, parts: parts)
    }

    private static func componentEvidence(_ entries: [FoodLogEntry], facts: [String: FoodFacts]) -> [Component: Evidence] {
        var classified = 0, weighed = 0, drinks = 0, analysedDrinks = 0
        var sodium = 0, salt = 0, alcohol = 0, omegaInputs = 0, polyInputs = 0
        for entry in entries {
            let amounts = NutrientAmounts(stored: entry.totals)
            if amounts[.sodiumMg] != nil { sodium += 1 }
            if amounts[.saltG] != nil { salt += 1 }
            if amounts[.alcoholG] != nil { alcohol += 1 }
            if amounts[.epaG] != nil { omegaInputs += 1 }
            if amounts[.dhaG] != nil { omegaInputs += 1 }
            if amounts[.polyFatG] != nil, amounts[.energyKcal] != nil { polyInputs += 1 }

            let group = entry.foodId.flatMap { facts[$0]?.group }?.trimmingCharacters(in: .whitespacesAndNewlines)
            let hasGroup = group?.isEmpty == false || (entry.foodId?.hasPrefix("bls:") == true && (entry.foodId?.count ?? 0) > 4)
            let hasPortion = (entry.grams ?? 0) > 0
            if hasPortion && !entry.name.isEmpty { weighed += 1 }
            if hasPortion && hasGroup { classified += 1 }
            if kind(of: entry, group: group, name: entry.name.lowercased()) == .drink {
                drinks += 1
                if hasPortion, entry.per100g?["sugar_g"] != nil { analysedDrinks += 1 }
            }
        }
        func coverage(_ count: Int, perEntry: Int = 1) -> Evidence {
            if count == 0 { return .missing }
            return count == entries.count * perEntry ? .complete : .partial
        }
        let grouped = coverage(classified)
        // Known non-drinks cannot supply the sugar analysis of a recorded drink.
        let sugar: Evidence
        if drinks == 0 { sugar = grouped }
        else if analysedDrinks == 0 { sugar = .missing }
        else { sugar = analysedDrinks == drinks && grouped == .complete ? .complete : .partial }
        return [
            .vegetables: grouped, .fruit: grouped, .nutsLegumes: grouped, .redMeat: grouped,
            .wholeGrains: coverage(weighed), .sugaryDrinks: sugar,
            .fishOmega3: coverage(omegaInputs, perEntry: 2), .polyFats: coverage(polyInputs),
            // The original curve uses salt only when sodium is absent for the whole week.
            .sodium: coverage(sodium > 0 ? sodium : salt), .alcohol: coverage(alcohol)
        ]
    }
}
