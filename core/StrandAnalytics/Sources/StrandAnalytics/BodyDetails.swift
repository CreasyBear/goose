import Foundation

// BodyDetails.swift: what the wearer has told Goose about their body, and nothing else.
//
// One record for both phones. A detail nobody entered is missing here, and it stays missing: a score that needs it
// is not given (`MaxHeartRate`, `StrainScorer.Refusal`). The one exception is energy burned, which may stand on the
// assumed body below, and then `EnergyBody.assumed` names every detail it stood in for, so the page can say so.
//
// The way from this record to the formulas is one-way. `forEnergy` makes a whole `UserProfile` for the energy
// formulas; nothing turns a `UserProfile` back into details, so an assumed number cannot be stored as the wearer's.

/// One detail of the wearer's body. The order is the order a page names them in.
public enum BodyDetail: String, Codable, Sendable, CaseIterable {
    case weight, height, birthDate, sex
}

/// The body as the wearer entered it.
///
/// Invariant: a property is either a real value or nil. 0, a number that is not finite, and an empty text mean
/// "not entered" wherever this app stores a body, so the initialiser reads them as nil.
public struct BodyDetails: Codable, Sendable, Equatable {
    public var weightKg: Double?, heightCm: Double?, ageYears: Int?, sex: String?, maxHeartRate: Int?

    public init(weightKg: Double? = nil, heightCm: Double? = nil, ageYears: Int? = nil, sex: String? = nil,
                maxHeartRate: Int? = nil) {
        self.weightKg = Self.entered(weightKg)
        self.heightCm = Self.entered(heightCm)
        self.ageYears = Self.entered(ageYears)
        self.sex = Self.entered(sex)
        self.maxHeartRate = Self.entered(maxHeartRate)
    }

    public init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        self.init(weightKg: try values.decodeIfPresent(Double.self, forKey: .weightKg),
                  heightCm: try values.decodeIfPresent(Double.self, forKey: .heightCm),
                  ageYears: try values.decodeIfPresent(Int.self, forKey: .ageYears),
                  sex: try values.decodeIfPresent(String.self, forKey: .sex),
                  maxHeartRate: try values.decodeIfPresent(Int.self, forKey: .maxHeartRate))
    }

    /// The details nobody entered, in the order of `BodyDetail`. The highest heart rate is not one of them: it can be
    /// measured or worked out from the age, so leaving it out is a choice and not a gap.
    public var missing: [BodyDetail] {
        BodyDetail.allCases.filter { detail in
            switch detail {
            case .weight: return Self.entered(weightKg) == nil
            case .height: return Self.entered(heightCm) == nil
            case .birthDate: return Self.entered(ageYears) == nil
            case .sex: return Self.entered(sex) == nil
            }
        }
    }

    /// The one body the whole app assumes, for energy burned only (goose-ui, "Estimates").
    public static let assumedWeightKg = 70.0, assumedHeightCm = 170.0, assumedAgeYears = 30

    /// A whole body for the energy formulas, and the details that were assumed to make it whole.
    ///
    /// No sex is not assumed to be one: the formulas have a neutral form for it (`BasalRate`, `Calories`), so it is
    /// never in `assumed`. `maxHR` is the day's resolved maximum heart rate, nil when there is none; the profile then
    /// carries the wearer's own setting, or nil.
    package func forEnergy(basalFormula: BasalFormula, maxHR: Double?) -> EnergyBody {
        let weight = Self.entered(weightKg), height = Self.entered(heightCm), age = Self.entered(ageYears)
        var assumed: [BodyDetail] = []
        if weight == nil { assumed.append(.weight) }
        if height == nil { assumed.append(.height) }
        if age == nil { assumed.append(.birthDate) }
        let profile = UserProfile(weightKg: weight ?? Self.assumedWeightKg, heightCm: height ?? Self.assumedHeightCm,
                                  age: Double(age ?? Self.assumedAgeYears), sex: Self.entered(sex) ?? Self.neutralSex,
                                  maxHR: Self.entered(maxHR) ?? Self.entered(maxHeartRate).map(Double.init),
                                  basalFormula: basalFormula)
        return EnergyBody(profile: profile, assumed: assumed)
    }

    /// The word the energy formulas use for a body whose sex is not given.
    static let neutralSex = "nonbinary"

    private static func entered(_ value: Double?) -> Double? { value.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
    private static func entered(_ value: Int?) -> Int? { value.flatMap { $0 > 0 ? $0 : nil } }
    private static func entered(_ value: String?) -> String? {
        let text = value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return text.isEmpty ? nil : text
    }
}

/// A body the energy formulas can use, and which of its details nobody entered. For energy burned only: `profile.age`
/// may be the assumed one, so no maximum heart rate, zone or strain may be worked out from it.
package struct EnergyBody: Sendable {
    package let profile: UserProfile
    package let assumed: [BodyDetail]
}
