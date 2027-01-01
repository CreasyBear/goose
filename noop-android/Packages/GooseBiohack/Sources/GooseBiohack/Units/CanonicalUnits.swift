protocol CanonicalScalar {
    var value: Double { get }
    init?(_ value: Double)
}

extension CanonicalScalar {
    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.value < rhs.value }

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        guard let amount = Self(try container.decode(Double.self)) else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Value is out of range or not finite")
        }
        self = amount
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(value)
    }
}

public struct Milligrams: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    public let value: Double
    public init?(_ value: Double) {
        guard value.isFinite, value >= 0 else { return nil }
        self.value = value
    }
}

public struct Milliliters: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    public let value: Double
    public init?(_ value: Double) {
        guard value.isFinite, value >= 0 else { return nil }
        self.value = value
    }
}

public struct InternationalUnits: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    public let value: Double
    public init?(_ value: Double) {
        guard value.isFinite, value >= 0 else { return nil }
        self.value = value
    }
}

package struct Milliseconds: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    package let value: Double
    package init?(_ value: Double) {
        guard value.isFinite, value >= 0 else { return nil }
        self.value = value
    }
}

package struct BeatsPerMinute: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    package let value: Double
    package init?(_ value: Double) {
        guard value.isFinite, value >= 0 else { return nil }
        self.value = value
    }
}

package struct Percentage: Hashable, Sendable, Codable, Comparable, CanonicalScalar {
    package let value: Double
    package init?(_ value: Double) {
        guard (0...100).contains(value) else { return nil }
        self.value = value
    }
}

public enum CanonicalDoseAmount: Hashable, Sendable, Codable, Comparable {
    case milligrams(Milligrams)
    case milliliters(Milliliters)
    case internationalUnits(InternationalUnits)
    /// Raw activity without an IU conversion. Use `init(activity:)` for untrusted inputs.
    case activity(Double)

    public init?(activity: Double) {
        guard activity.isFinite, activity >= 0 else { return nil }
        self = .activity(activity)
    }

    public init?(amount: Double, unit: DoseUnit) {
        guard amount.isFinite, amount >= 0 else { return nil }
        switch unit.family {
        case .mass:
            guard let mass = Milligrams(amount * unit.toCanonicalFactor) else { return nil }
            self = .milligrams(mass)
        case .volume:
            guard let volume = Milliliters(amount) else { return nil }
            self = .milliliters(volume)
        case .activity:
            guard let units = InternationalUnits(amount) else { return nil }
            self = .internationalUnits(units)
        }
    }

    /// Sorts by case, then amount. This is not a physical comparison across unit families.
    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.orderingKey < rhs.orderingKey }

    private var orderingKey: (Int, Double) {
        switch self {
        case .milligrams(let amount): (0, amount.value)
        case .milliliters(let amount): (1, amount.value)
        case .internationalUnits(let amount): (2, amount.value)
        case .activity(let amount): (3, amount)
        }
    }

    private enum CodingKeys: String, CodingKey { case unit, value }
    private enum Unit: String, Codable { case milligrams, milliliters, internationalUnits, activity }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        switch try container.decode(Unit.self, forKey: .unit) {
        case .milligrams: self = .milligrams(try container.decode(Milligrams.self, forKey: .value))
        case .milliliters: self = .milliliters(try container.decode(Milliliters.self, forKey: .value))
        case .internationalUnits: self = .internationalUnits(try container.decode(InternationalUnits.self, forKey: .value))
        case .activity:
            guard let dose = Self(activity: try container.decode(Double.self, forKey: .value)) else {
                throw DecodingError.dataCorruptedError(forKey: .value, in: container, debugDescription: "Invalid activity amount")
            }
            self = dose
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        switch self {
        case .milligrams(let amount):
            try container.encode(Unit.milligrams, forKey: .unit)
            try container.encode(amount, forKey: .value)
        case .milliliters(let amount):
            try container.encode(Unit.milliliters, forKey: .unit)
            try container.encode(amount, forKey: .value)
        case .internationalUnits(let amount):
            try container.encode(Unit.internationalUnits, forKey: .unit)
            try container.encode(amount, forKey: .value)
        case .activity(let amount):
            guard amount.isFinite, amount >= 0 else {
                throw EncodingError.invalidValue(amount, .init(codingPath: container.codingPath, debugDescription: "Invalid activity amount"))
            }
            try container.encode(Unit.activity, forKey: .unit)
            try container.encode(amount, forKey: .value)
        }
    }
}

package enum CanonicalUnits {
    /// 10 grams of ethanol, expressed as mass rather than volume or number of drinks.
    package static let ethanolConfounderThreshold = Milligrams(10_000)!
}
