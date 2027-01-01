/// A compound the user adds: what the form asked, and nothing it made up. `BiohackStore.addCompound` is the one way in.
public struct NewCompound: Codable, Sendable, Hashable {
    /// Made once, when the form opens, and sent with every save from it. The compound's id is made from this and from nothing
    /// else, so the same form saved twice is one compound and two forms are two.
    public var requestId: String
    public var name: String
    public var unit: DoseUnit
    public var route: Route
    /// Nil when the user does not know it. The compound is then logged with no curve.
    public var halfLifeHours: Double?
    /// Nil when the user does not know it. The core then works one out and says so in the compound's `provenance`.
    public var timeToPeakHours: Double?
    /// The share that is absorbed, over 0 and up to 1. Nil when the user does not know it.
    public var bioavailability: Double?
    /// In `unit`. Nil when there is no usual dose.
    public var usualAmount: Double?

    public init(requestId: String, name: String, unit: DoseUnit, route: Route, halfLifeHours: Double? = nil,
                timeToPeakHours: Double? = nil, bioavailability: Double? = nil, usualAmount: Double? = nil) {
        self.requestId = requestId
        self.name = name
        self.unit = unit
        self.route = route
        self.halfLifeHours = halfLifeHours
        self.timeToPeakHours = timeToPeakHours
        self.bioavailability = bioavailability
        self.usualAmount = usualAmount
    }

    /// A year. The slowest depot injections have a half-life of some months, and a longer one is a slip of the finger.
    static let longestHours = 8_760.0

    /// The compound as it is kept. What it throws is said in words the form can show.
    public func spec() throws -> PkCompoundSpec {
        try pkRequire(!requestId.isKotlinBlank, "A compound is saved under the id that its form made when it opened.")
        try pkRequire(!name.isKotlinBlank, "Give the compound a name.", forTheUser: true)
        if let usualAmount { try pkRequire(usualAmount.isFinite && usualAmount > 0, "The usual dose must be more than 0.", forTheUser: true) }
        let (model, citation) = try curve()
        return PkCompoundSpec(
            // A hash, so that any request id is safe in a slot key and the id says nothing about the name.
            id: "custom_\(Sha256.hex(requestId).prefix(32))", name: name.kotlinTrimmed, category: .custom, defaultRoute: route,
            defaultFormulation: .immediateRelease, unitFamily: unit.family, defaultDose: DoseQuantity(usualAmount ?? 0, unit),
            model: model, provenance: PkProvenance(sourceTier: .userCustom, citation: citation), qualitativeNotes: "")
    }

    /// What Goose will take for the figures that are left open, for the form to print before it is saved. Nil when nothing is taken: every
    /// figure is there, there is no half-life and so no curve, or a figure cannot be right and the form says that first.
    public var assumes: String? { (try? curve()).flatMap { CompoundEstimate.note(model: $0.0, citation: $0.1) } }

    /// How the compound rises and falls, and which of its numbers are the user's own.
    private func curve() throws -> (KineticModel, String) {
        guard let halfLifeHours else {
            try pkRequire(timeToPeakHours == nil && bioavailability == nil, "Add the half-life too. The other two draw no curve without it.", forTheUser: true)
            let none = "No half-life was given, so there is no curve."
            return (.homeostaticIntake(.init(refusalReason: none)), none)
        }
        try pkRequire(halfLifeHours.isFinite && halfLifeHours >= 0.05 && halfLifeHours <= Self.longestHours,
                      "The half-life must be between 0.05 hours and a year.", forTheUser: true)
        if let timeToPeakHours {
            try pkRequire(timeToPeakHours.isFinite && timeToPeakHours >= 0 && timeToPeakHours <= Self.longestHours,
                          "The time to peak must be between 0 hours and a year.", forTheUser: true)
        }
        if let bioavailability {
            try pkRequire(bioavailability.isFinite && bioavailability > 0 && bioavailability <= 1, "The share absorbed must be over 0% and up to 100%.", forTheUser: true)
        }
        let peak = timeToPeakHours ?? max(0.5, min(halfLifeHours * 0.25, 2.0))
        func hours(_ value: Double) -> String { PendingDoseCommit.formatUnroundedAmount(value) + " h" }
        return (.bateman1Comp(.init(halfLifeHours: halfLifeHours, timeToPeakHours: peak, bioavailability: bioavailability ?? 1)), [
            "Half-life \(hours(halfLifeHours)), as you gave it.",
            timeToPeakHours == nil ? CompoundEstimate.timeToPeak.sentence(peak) : "Time to peak \(hours(peak)), as you gave it.",
            bioavailability == nil ? CompoundEstimate.shareAbsorbed.sentence(peak) : "The share absorbed is as you gave it.",
        ].joined(separator: " "))
    }
}

/// A figure of the user's own compound that nobody gave. A curve needs it, so Goose works one out, and every page that draws from it or
/// prints it says so (`PkCompoundSpec.estimates`).
public enum CompoundEstimate: String, Codable, Sendable, CaseIterable {
    case timeToPeak, shareAbsorbed

    private static let fromHalfLife = "worked out from the half-life."
    private static let allAbsorbed = "All of a dose is taken as absorbed."
    /// How the builds before `NewCompound` marked a compound. Their form asked for neither figure.
    private static let olderForm = "User custom half-life"

    /// What the compound keeps with it (`PkProvenance.citation`). It is stored, and read back here and nowhere else.
    func sentence(_ timeToPeakHours: Double) -> String {
        switch self {
        case .timeToPeak: "Time to peak \(PendingDoseCommit.formatUnroundedAmount(timeToPeakHours)) h, \(Self.fromHalfLife)"
        case .shareAbsorbed: Self.allAbsorbed
        }
    }

    static func made(in citation: String) -> [CompoundEstimate] {
        if citation.contains(olderForm) { return allCases }
        return allCases.filter { citation.contains($0 == .timeToPeak ? fromHalfLife : allAbsorbed) }
    }

    static func note(model: KineticModel, citation: String) -> String? {
        guard case .bateman1Comp(let curve) = model else { return nil }
        let sentences = made(in: citation).map { $0.sentence(curve.timeToPeakHours) }
        return sentences.isEmpty ? nil : sentences.joined(separator: " ")
    }
}

extension PkCompoundSpec {
    /// Which figures of its curve Goose worked out. Empty for a compound of Goose's own, and for one with every figure given.
    public var estimates: [CompoundEstimate] {
        if case .bateman1Comp = model, category == .custom { CompoundEstimate.made(in: provenance.citation) } else { [] }
    }

    /// The same in words, for every page that draws its curve: "Time to peak 1.5 h, worked out from the half-life." Nil when there is none.
    public var estimateNote: String? {
        estimates.isEmpty ? nil : CompoundEstimate.note(model: model, citation: provenance.citation)
    }
}

/// What became of a compound the user added. Either way it is the one to log with.
public enum CompoundAdded: Sendable, Hashable {
    case added(PkCompoundSpec)
    /// There is one of that name already, and nothing was written.
    case exists(PkCompoundSpec)

    public var compound: PkCompoundSpec {
        switch self {
        case .added(let spec), .exists(let spec): spec
        }
    }
}

/// The name of a compound, for a person to read. An id is never one.
public enum CompoundName {
    /// For a compound that nothing here has a name for.
    public static let unknown = "Unknown compound"

    /// `name`, or nil when it is blank or says nothing but the id.
    public static func given(_ name: String?, id: String) -> String? {
        guard let name, !name.isKotlinBlank, name != id, name != unknown else { return nil }
        return name
    }

    /// Two names are the same when they differ only in capitals and in spaces at the ends. `NAD` and `NAD+` are two.
    static func isSame(_ one: String, _ other: String) -> Bool {
        one.kotlinTrimmed.lowercasedUS == other.kotlinTrimmed.lowercasedUS
    }
}

extension PkCompoundSpec {
    /// Whether it goes by `name`, as its own or as one of its other names.
    package func goes(by name: String) -> Bool {
        CompoundName.isSame(self.name, name) || aliases.contains { CompoundName.isSame($0, name) }
    }
}
