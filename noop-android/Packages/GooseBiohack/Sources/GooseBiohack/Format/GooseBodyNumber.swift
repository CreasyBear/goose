// The one owner of what a number on the Profile page may be, how it is read, and how it is kept. The Kotlin twin is
// `GooseBodyNumber.kt`, and the table of `GooseFormatter` holds the two together. Titles, field names and button words never change,
// so the page has them.

/// A number of the body that the user types.
public enum GooseBodyNumber: String, Hashable, Sendable, CaseIterable {
    case weight, height, heartRate

    static let poundsPerKilogram = 2.20462
    static let centimetresPerInch = 2.54

    /// In kg, cm or bpm.
    public var limits: ClosedRange<Double> {
        switch self {
        case .weight: 30...250
        case .height: 120...230
        case .heartRate: 100...230
        }
    }

    /// The unit of each field: `kg`, or `ft` and `in`.
    public func fields(_ units: GooseBodyUnits) -> [String] {
        switch self {
        case .weight: units == .metric ? ["kg"] : ["lb"]
        case .height: units == .metric ? ["cm"] : ["ft", "in"]
        case .heartRate: ["bpm"]
        }
    }

    // MARK: - What the user types

    /// What was typed in the fields, or the sentence that says how to put it right. It asks for a number at all, then for less than
    /// 12 inches, then for the limits, and last for the digits.
    public func read(_ typed: [String], units: GooseBodyUnits) -> GooseBodyEntry { check(typed, units).entry }

    /// The field that the sentence of `read` stands under: 1 for the inches, else 0. Out of the limits it is the first field.
    public func wrongField(_ typed: [String], units: GooseBodyUnits) -> Int { check(typed, units).field }

    private func check(_ typed: [String], _ units: GooseBodyUnits) -> (entry: GooseBodyEntry, field: Int) {
        var digits: [String] = []
        for index in fields(units).indices {
            let text = index < typed.count ? typed[index] : ""
            // Feet alone are whole feet.
            guard let number = Self.digits(index > 0 && text.kotlinTrimmed.isEmpty ? "0" : text) else {
                return (.refused(GooseFormatter.enter(self, units: units)), index)
            }
            digits.append(number)
        }
        if digits.count > 1, (Double(digits[1]) ?? 12) >= 12 { return (.refused("Enter less than 12 inches"), 1) }
        let body = GooseBodyValue(number: self, digits: digits, units: units)
        guard limits.contains(body.value) else { return (.refused(GooseFormatter.enter(self, units: units)), 0) }
        for (index, most) in decimals(units).enumerated() where Self.decimalCount(digits[index]) > most {
            let sentence = most == 0 ? "Enter a whole number" : most == 1 ? "Enter one decimal at most" : "Enter two decimals at most"
            return (.refused(sentence), index)
        }
        return (.typed(body), 0)
    }

    /// The digits of a typed number, `60.25` for ` 060,250 `: a comma is a decimal point, and no zero is kept that says nothing.
    /// `nil` when it is not a number.
    private static func digits(_ text: String) -> String? {
        let plain = String(text.kotlinTrimmed.map { $0 == "," ? "." : $0 })
        let pieces = plain.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard pieces.count <= 2, pieces.contains(where: { !$0.isEmpty }),
              pieces.allSatisfy({ $0.utf8.allSatisfy { (0x30...0x39).contains($0) } }) else { return nil }
        let whole = String(pieces[0].drop { $0 == "0" })
        let fraction = pieces.count == 2 ? pieces[1].kotlinTrimEnd("0") : ""
        return (whole.isEmpty ? "0" : whole) + (fraction.isEmpty ? "" : "." + fraction)
    }

    private static func decimalCount(_ digits: String) -> Int {
        guard let point = digits.firstIndex(of: ".") else { return 0 }
        return digits.distance(from: point, to: digits.endIndex) - 1
    }

    /// The decimals each field may have.
    private func decimals(_ units: GooseBodyUnits) -> [Int] {
        self == .height && units == .imperial ? [0, typedDecimals] : [typedDecimals]
    }

    /// The decimals a typed number may have, of inches and not of feet.
    var typedDecimals: Int {
        switch self {
        case .weight: 2
        case .height: 1
        case .heartRate: 0
        }
    }

    // MARK: - What a phone keeps

    /// What a phone kept: `value`, the one number the core takes, and `typed`, the `typedText` that stood beside it when it was
    /// typed. The text counts only while it gives exactly that number. Whatever wrote another number since, such as a restore or
    /// Health Connect, needs to know of no text: that number then stands alone. `nil` with no number.
    public func kept(typed: String?, value: Double?) -> GooseBodyValue? {
        guard let value else { return nil }
        if let body = typed.flatMap({ parsed($0) }), body.value == value { return body }
        return GooseBodyValue(self, value: value)
    }

    /// `127.89 lb`, `5 ft 10.5 in`. `nil` for a text that is not a number a field takes.
    private func parsed(_ text: String) -> GooseBodyValue? {
        let words = text.split(separator: " ").map(String.init)
        for units in GooseBodyUnits.allCases {
            let names = fields(units)
            guard words.count == names.count * 2, names.indices.allSatisfy({ words[$0 * 2 + 1] == names[$0] }) else { continue }
            if case .typed(let body) = read(names.indices.map { words[$0 * 2] }, units: units) { return body }
        }
        return nil
    }

    // MARK: - From one unit to the other

    /// A stored number in `units`. A height in feet is in inches.
    func size(_ value: Double, _ units: GooseBodyUnits) -> Double {
        if units == .metric { return value }
        switch self {
        case .weight: return value * Self.poundsPerKilogram
        case .height: return value / Self.centimetresPerInch
        case .heartRate: return value
        }
    }

    /// The other way round.
    func value(_ size: Double, _ units: GooseBodyUnits) -> Double {
        if units == .metric { return size }
        switch self {
        case .weight: return size / Self.poundsPerKilogram
        case .height: return size * Self.centimetresPerInch
        case .heartRate: return size
        }
    }
}

/// A number of the body: what the user typed, its digits and its unit, or a number alone that another build or another source
/// stored. Nothing here guesses the unit.
public struct GooseBodyValue: Hashable, Sendable {
    public let number: GooseBodyNumber
    /// What the core takes: kg, cm or bpm. Of a typed number it is worked out from its digits, so it is the same on both phones.
    public let value: Double
    /// The digits of each field and their unit. `nil` for a number alone.
    let typed: Typed?

    struct Typed: Hashable, Sendable {
        let digits: [String]
        let units: GooseBodyUnits
    }

    /// A number alone.
    public init(_ number: GooseBodyNumber, value: Double) {
        self.number = number
        self.value = value
        typed = nil
    }

    init(number: GooseBodyNumber, digits: [String], units: GooseBodyUnits) {
        self.number = number
        let sizes = digits.map { Double($0) ?? 0 }
        value = number.value(sizes.count > 1 ? sizes[0] * 12 + sizes[1] : sizes[0], units)
        typed = Typed(digits: digits, units: units)
    }

    /// What a phone keeps beside the number: `127.89 lb`, `175.5 cm`, `5 ft 10.5 in`. `nil` for a number alone.
    public var typedText: String? {
        typed.map { typed in zip(typed.digits, number.fields(typed.units)).map { "\($0) \($1)" }.joined(separator: " ") }
    }

    /// The digits of each field in `units`, with no comma: what the fields open with, and what `GooseFormatter.body` shows. In the
    /// unit it was typed in they are the digits that were typed. In the other they are rounded: a weight to one decimal, a height to
    /// a whole centimetre or inch. A number alone keeps two decimals of a weight and one of a height when it stands on them, to
    /// within 0.0001, and is rounded the same way when it does not. Empty when it is no size at all.
    public func digits(_ units: GooseBodyUnits) -> [String] {
        if let typed, typed.units == units { return typed.digits }
        let size = number.size(value, units)
        guard value >= 0, size.isFinite else { return number.fields(units).map { _ in "" } }
        let most = number.typedDecimals
        let nearest = Double(javaFormatFixed(size, most)) ?? size
        let isExact = typed == nil && abs(size - nearest) <= 0.0001
        let shown = javaFormatTrimmed(abs(size), isExact ? most : max(0, most - 1))
        guard number.fields(units).count > 1 else { return [shown] }
        // The inches are rounded before they are split, so 71.96 in is 6 ft.
        let tenths = ((Double(shown) ?? 0) * 10).rounded(.toNearestOrAwayFromZero).kotlinToLong
        let rest = tenths % 120
        return [String(tenths / 120), rest % 10 == 0 ? String(rest / 10) : "\(rest / 10).\(rest % 10)"]
    }
}

/// What the fields came to: the number, or the line under the field.
public enum GooseBodyEntry: Hashable, Sendable {
    case typed(GooseBodyValue)
    case refused(String)
}

public enum GooseAge {
    /// The ages the scores can be worked out for.
    public static let allowed = 13...100

    /// Whole years between two days. A birthday still to come this year does not count.
    public static func years(from: PkLocalDate, to: PkLocalDate) -> Int {
        let born = from.components, day = to.components
        return day.year - born.year - ((day.month, day.day) < (born.month, born.day) ? 1 : 0)
    }
}
