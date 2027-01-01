import Foundation

/// How much sleep tonight needs, and what that is made of. The parts add up to the total: base, plus strain, plus the part
/// of the debt that is paid back tonight, less the naps.
public struct TonightNeed: Codable, Sendable, Equatable {
    public let baseMinutes: Double
    /// What a hard day adds. Nil: how much that is has not been decided (SLEEP-033).
    public let strainMinutes: Double?
    /// Nil when there is no debt figure yet, because too few nights are known. That is not a debt of 0.
    public let debtPartMinutes: Double?
    /// What of the day's naps comes off tonight.
    public let napMinutes: Double
    public let totalMinutes: Double
    /// The base is the usual one for everybody, because too few nights are known.
    public let baseIsDefault: Bool
    /// The nights the debt rests on.
    public let nights: Int

    /// A night is never set shorter or longer than this.
    static let range = 6 * 60.0...11 * 60.0
    /// A smaller debt is left alone.
    static let smallestDebt = 20.0
    /// A third of the debt is paid back in one night, within these limits.
    static let debtPart = 15.0...45.0

    /// `debtMinutes` is what is owed, 0 for none and nil for unknown.
    public static func resolve(baseMinutes: Double, baseIsDefault: Bool, strainMinutes: Double? = nil, debtMinutes: Double?,
                               napMinutes: Double, nights: Int) -> TonightNeed {
        let base = min(max(baseMinutes, range.lowerBound), range.upperBound)
        let strain = strainMinutes.map { min(max($0, 0), range.upperBound - base) }
        let room = range.upperBound - base - (strain ?? 0)
        let debt = debtMinutes.map { owed in
            owed < smallestDebt ? 0 : min(min(max(owed / 3, debtPart.lowerBound), debtPart.upperBound), room)
        }
        let whole = base + (strain ?? 0) + (debt ?? 0)
        let naps = min(max(napMinutes, 0), whole - range.lowerBound)
        return TonightNeed(baseMinutes: base, strainMinutes: strain, debtPartMinutes: debt, napMinutes: naps,
                           totalMinutes: whole - naps, baseIsDefault: baseIsDefault, nights: nights)
    }
}

extension TonightNeed {
    /// The two parts that can be missing are written as `null`, so that a page sees that they exist.
    public func encode(to encoder: Encoder) throws {
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(baseMinutes, forKey: .baseMinutes)
        try fields.encode(strainMinutes, forKey: .strainMinutes)
        try fields.encode(debtPartMinutes, forKey: .debtPartMinutes)
        try fields.encode(napMinutes, forKey: .napMinutes)
        try fields.encode(totalMinutes, forKey: .totalMinutes)
        try fields.encode(baseIsDefault, forKey: .baseIsDefault)
        try fields.encode(nights, forKey: .nights)
    }
}
