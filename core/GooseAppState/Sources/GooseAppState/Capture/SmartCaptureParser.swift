import Foundation
import GooseBiohack
import StrandCore

public struct CaptureDose: Codable, Hashable, Sendable {
    public let compoundId: String
    public let amount: CanonicalDoseAmount
    package var quantity: DoseQuantity? {
        switch amount {
        case .milligrams(let value): DoseQuantity(value.value, .mg)
        case .milliliters(let value): DoseQuantity(value.value, .ml)
        case .internationalUnits(let value): DoseQuantity(value.value, .iu)
        case .activity: nil // Raw activity has no IU conversion.
        }
    }

    public init(compoundId: String, amount: CanonicalDoseAmount) {
        self.compoundId = compoundId
        self.amount = amount
    }
}

public struct CaptureMealItem: Codable, Hashable, Sendable {
    public let name: String
    public let foodId: String?
    public let grams: Double?
    public let count: Double?
    public let per100g: [String: Double]?
    public let totals: [String: Double]?
    public let portionLabel: String?

    public init(name: String, foodId: String? = nil, grams: Double? = nil, count: Double? = nil,
                per100g: [String: Double]? = nil, totals: [String: Double]? = nil, portionLabel: String? = nil) {
        self.name = name
        self.foodId = foodId
        self.grams = grams
        self.count = count
        self.per100g = per100g
        self.totals = totals
        self.portionLabel = portionLabel
    }
}

package enum SmartCaptureParser {
    package enum Reason: String, Equatable, Sendable {
        case invalidLine, invalidTime, invalidAmount, missingOrUnknownUnit, incompatibleUnit, unknownCompound, ambiguousEntry
    }

    package enum Result: Equatable, Sendable {
        case dose(CaptureDose, at: CaptureInstant)
        case meal([CaptureMealItem], at: CaptureInstant)
        case needsDisambiguation(reason: Reason)

        package var logicalDay: LogicalDay? {
            switch self {
            case .dose(_, let at), .meal(_, let at): at.logicalDay()
            case .needsDisambiguation: nil
            }
        }
    }

    /// Structured multi-item Quick Note preview supporting doses, meals, unused context phrases (`"Not used"`),
    /// and explicit disambiguation reasons (`DC-P3FBW-007`).
    package struct QuickNoteItem: Equatable, Sendable, Codable {
        package enum Kind: String, Equatable, Sendable, Codable {
            case dose
            case meal
        }

        package let id: String
        package let kind: Kind
        package let label: String
        package let dose: CaptureDose?
        package let meal: CaptureMealItem?
        package let at: CaptureInstant

        package init(
            id: String,
            kind: Kind,
            label: String,
            dose: CaptureDose? = nil,
            meal: CaptureMealItem? = nil,
            at: CaptureInstant
        ) {
            self.id = id
            self.kind = kind
            self.label = label
            self.dose = dose
            self.meal = meal
            self.at = at
        }
    }

    package struct QuickNotePreview: Equatable, Sendable {
        package let items: [QuickNoteItem]
        package let unusedPhrases: [String]
        package let missingReasons: [String]

        package var canSubmit: Bool { !items.isEmpty && missingReasons.isEmpty }

        package init(items: [QuickNoteItem], unusedPhrases: [String], missingReasons: [String]) {
            self.items = items
            self.unusedPhrases = unusedPhrases
            self.missingReasons = missingReasons
        }
    }

    private static let trailingContextPrefixes = [
        "after dinner", "before dinner", "with dinner",
        "after lunch", "before lunch", "with lunch",
        "after breakfast", "before breakfast", "with breakfast",
        "before bed", "at bed", "on waking",
    ]

    package static func previewQuickNote(_ rawText: String, now: CaptureInstant) -> QuickNotePreview {
        let trimmed = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            return QuickNotePreview(items: [], unusedPhrases: [], missingReasons: ["empty_input"])
        }
        guard trimmed.utf8.count <= 1_024 else {
            return QuickNotePreview(items: [], unusedPhrases: [], missingReasons: [Reason.invalidLine.rawValue])
        }

        let segments = trimmed
            .components(separatedBy: CharacterSet(charactersIn: "\n;"))
            .flatMap { $0.components(separatedBy: ", ") }
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }

        var items: [QuickNoteItem] = []
        var unused: [String] = []
        var reasons: [String] = []

        for (segIndex, rawSegment) in segments.enumerated() {
            var working = rawSegment
            let lower = working.lowercased()
            if trailingContextPrefixes.contains(lower) {
                unused.append(rawSegment)
                continue
            }
            for phrase in trailingContextPrefixes {
                if let range = working.range(of: phrase, options: [.caseInsensitive, .backwards]),
                   range.upperBound == working.endIndex {
                    let prefixPart = String(working[..<range.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !prefixPart.isEmpty {
                        unused.append(String(working[range]))
                        working = prefixPart
                    }
                }
            }

            switch parse(working, now: now) {
            case .dose(let dose, let at):
                guard let quantity = dose.quantity else {
                    reasons.append(Reason.incompatibleUnit.rawValue)
                    continue
                }
                let specName = PkCompoundCatalog.findByIdOrAlias(dose.compoundId)?.name ?? dose.compoundId
                let label = "\(quantity.exactText) \(specName)"
                items.append(QuickNoteItem(
                    id: "note-dose-\(segIndex)-\(dose.compoundId)",
                    kind: .dose,
                    label: label,
                    dose: dose,
                    meal: nil,
                    at: at
                ))
            case .meal(let mealItems, let at):
                for (mIdx, meal) in mealItems.enumerated() {
                    let portionPrefix: String
                    if let g = meal.grams {
                        portionPrefix = "\(Int(g.rounded())) g "
                    } else if let c = meal.count {
                        portionPrefix = c == c.rounded() ? "\(Int(c)) " : "\(c) "
                    } else {
                        portionPrefix = ""
                    }
                    items.append(QuickNoteItem(
                        id: "note-meal-\(segIndex)-\(mIdx)",
                        kind: .meal,
                        label: "\(portionPrefix)\(meal.name)",
                        dose: nil,
                        meal: meal,
                        at: at
                    ))
                }
            case .needsDisambiguation(let reason):
                reasons.append(reason.rawValue)
            }
        }

        return QuickNotePreview(items: items, unusedPhrases: unused, missingReasons: reasons)
    }

    private static let units: [Substring: DoseUnit] = [
        "mg": .mg, "g": .g, "mcg": .mcg, "µg": .mcg, "μg": .mcg, "ug": .mcg, "ml": .ml, "iu": .iu,
    ]
    private static let aliases = [
        "caff": "caffeine", "espresso": "caffeine", "mag glycinate": "magnesium_glycinate",
        "vit d": "vitamin_d3", "vitamin d": "vitamin_d3", "vitamin d3": "vitamin_d3",
    ]
    private static let number = try! NSRegularExpression(
        pattern: #"^(?:([+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:e[+-]?[0-9]+)?|[+-]?(?:inf(?:inity)?|nan)))(.*)$"#)

    /// A fixed-offset parse in the capture zone. A clock without a date refers to the current civil date.
    package static func parse(_ line: String, now: CaptureInstant) -> Result {
        guard line.utf8.count <= 256, !line.contains(where: \.isNewline) else { return .needsDisambiguation(reason: .invalidLine) }
        var words = line.lowercased().split(whereSeparator: \.isWhitespace)
        guard !words.isEmpty else { return .needsDisambiguation(reason: .invalidLine) }
        guard let at = takeTime(&words, now: now) else { return .needsDisambiguation(reason: .invalidTime) }
        guard !words.isEmpty else { return .needsDisambiguation(reason: .invalidLine) }

        let text = words.joined(separator: " ")
        if compound(text) != nil { return .needsDisambiguation(reason: .invalidAmount) }
        if !words.contains("+") {
            if let index = words.firstIndex(where: { quantity($0) != nil }), let (value, suffix) = quantity(words[index]) {
                let following = index + 1
                let unit = suffix.isEmpty && following < words.count ? units[words[following]] : units[suffix]
                let end = suffix.isEmpty && unit != nil ? following + 1 : following
                let name = (words[..<index] + words[end...]).joined(separator: " ")
                // Treat a missing or unknown separated unit as such when the rest still names a compound.
                let withoutUnit = suffix.isEmpty && following < words.count
                    ? (words[..<index] + words[(following + 1)...]).joined(separator: " ") : ""
                if let spec = compound(name) ?? (unit == nil ? compound(withoutUnit) : nil) {
                    guard let value, value.isFinite, value > 0 else { return .needsDisambiguation(reason: .invalidAmount) }
                    guard let unit else { return .needsDisambiguation(reason: .missingOrUnknownUnit) }
                    guard unit.family == spec.unitFamily else { return .needsDisambiguation(reason: .incompatibleUnit) }
                    guard let amount = CanonicalDoseAmount(amount: value, unit: unit), value * unit.toCanonicalFactor > 0 else {
                        return .needsDisambiguation(reason: .invalidAmount)
                    }
                    return .dose(CaptureDose(compoundId: spec.id, amount: amount), at: at)
                }
                if unit != nil && (unit != .g || index == 0) {
                    return .needsDisambiguation(reason: .unknownCompound)
                }
            }
        }

        let parts = text.split(separator: "+", omittingEmptySubsequences: false)
        var items: [CaptureMealItem] = []
        for part in parts {
            var item = part.split(whereSeparator: \.isWhitespace)
            var count: Double?
            var grams: Double?
            if let first = item.first, let (value, suffix) = quantity(first), suffix.isEmpty {
                guard let value, value.isFinite, value > 0 else { return .needsDisambiguation(reason: .invalidAmount) }
                count = value
                item.removeFirst()
            }
            if let last = item.last, let (value, suffix) = quantity(last), suffix == "g" {
                guard let value, value.isFinite, value > 0 else { return .needsDisambiguation(reason: .invalidAmount) }
                grams = value
                item.removeLast()
            } else if item.last == "g", item.count >= 3, let (value, suffix) = quantity(item[item.count - 2]), suffix.isEmpty {
                guard let value, value.isFinite, value > 0 else { return .needsDisambiguation(reason: .invalidAmount) }
                grams = value
                item.removeLast(2)
            }
            let name = item.joined(separator: " ")
            guard !name.isEmpty, count == nil || grams == nil, compound(name) == nil,
                  item.allSatisfy({ quantity($0) == nil && !$0.contains(":") && !$0.hasPrefix("-") }) else {
                return .needsDisambiguation(reason: .ambiguousEntry)
            }
            items.append(CaptureMealItem(name: name, grams: grams, count: count))
        }
        return .meal(items, at: at)
    }

    private static func compound(_ name: String) -> PkCompoundSpec? {
        PkCompoundCatalog.findByIdOrAlias(aliases[name] ?? name)
            ?? PkCompoundCatalog.findByIdOrAlias(name.replacingOccurrences(of: " ", with: "_"))
    }

    private static func quantity(_ word: Substring) -> (Double?, Substring)? {
        guard let first = word.utf8.first, (48...57).contains(first) || [43, 45, 46, 105, 110].contains(first) else { return nil }
        let token = String(word)
        guard let match = number.firstMatch(in: token, range: NSRange(token.startIndex..., in: token)),
              let numeric = Range(match.range(at: 1), in: token), let suffix = Range(match.range(at: 2), in: token) else { return nil }
        // Avoid consuming words such as "naan" or "infusion" as non-finite amounts.
        let amount = Double(token[numeric])
        if let amount, !amount.isFinite, !token[suffix].isEmpty, units[token[suffix]] == nil { return nil }
        return (amount, token[suffix])
    }

    private static func takeTime(_ words: inout [Substring], now: CaptureInstant) -> CaptureInstant? {
        guard var tail = words.last else { return nil }
        if tail == "now" { words.removeLast(); return now }
        if tail.hasPrefix("-"), let unit = tail.last, unit == "m" || unit == "h" {
            guard let count = Int(tail.dropFirst().dropLast()), count > 0 else { return nil }
            let (seconds, overflow) = count.multipliedReportingOverflow(by: unit == "m" ? 60 : 3_600)
            guard !overflow, seconds <= now.utcSeconds else { return nil }
            words.removeLast()
            return CaptureInstant(utcSeconds: now.utcSeconds - seconds, tzOffsetMinutes: now.tzOffsetMinutes)
        }
        guard tail.contains(":") else { return words.contains("yesterday") ? nil : now }
        var meridiem: Substring?
        if tail.hasSuffix("am") || tail.hasSuffix("pm") {
            meridiem = tail.suffix(2)
            tail = tail.dropLast(2)
        }
        let clock = tail.split(separator: ":", omittingEmptySubsequences: false)
        guard clock.count == 2, (1...2).contains(clock[0].count), clock[1].count == 2,
              clock.allSatisfy({ $0.utf8.allSatisfy { (48...57).contains($0) } }),
              var hour = Int(clock[0]), let minute = Int(clock[1]), (0..<60).contains(minute) else { return nil }
        if let meridiem {
            guard (1...12).contains(hour) else { return nil }
            hour = hour % 12 + (meridiem == "pm" ? 12 : 0)
        } else if !(0..<24).contains(hour) { return nil }
        words.removeLast()
        var day: CivilDate? = now.civilDate
        if words.last == "yesterday" {
            words.removeLast()
            day = day?.addingDays(-1)
        }
        guard let day else { return nil }
        return CaptureInstant(utcSeconds: day.utcMidnightEpochSeconds + hour * 3_600 + minute * 60 - now.tzOffsetSeconds,
                              tzOffsetMinutes: now.tzOffsetMinutes)
    }
}
