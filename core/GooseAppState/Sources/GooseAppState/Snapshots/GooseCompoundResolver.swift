import GooseBiohack

/// The wearer's compounds as one lookup: their own (`pk_custom_compounds`) first, then the catalog, each with the
/// wearer's half-life override applied. A screen or reader that resolves ids through it can neither drop a custom
/// compound nor plot an overridden one at its catalog half-life.
public struct GooseCompoundResolver: Sendable {
    public let customCompounds: [PkCompoundSpec]
    public let overrides: [PkCompoundOverride]

    /// An override the engine refuses (a non-positive or non-finite half-life) is left out: the compound keeps its own.
    public init(customCompounds: [PkCompoundSpec] = [], compoundOverrides: [GooseCompoundOverrideRecord] = []) {
        self.customCompounds = customCompounds
        overrides = compoundOverrides.compactMap {
            try? PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
    }

    public func spec(_ idOrAlias: String) -> PkCompoundSpec? {
        PkCompoundCatalog.spec(idOrAlias, customCompounds: customCompounds, overrides: overrides)
    }

    /// The compound that goes by a name the user typed, by the rule that `BiohackStore.addCompound` holds.
    public func spec(named name: String) -> PkCompoundSpec? { allSpecs.first { $0.goes(by: name) } }

    /// The resolved compound's id, or the text itself for a compound nobody knows.
    public func canonicalId(_ idOrAlias: String) -> String { spec(idOrAlias)?.id ?? idOrAlias }

    /// A level read from a snapshot, in the unit the wearer doses that compound in (`GoosePkSampling.doseUnitLevel`);
    /// `nil` for a compound nobody knows.
    public func doseUnitLevel(_ level: Double, compoundId: String) -> (value: Double, unitLabel: String)? {
        spec(compoundId).map { GoosePkSampling.doseUnitLevel(level, $0) }
    }

    /// Every compound a logged dose may name, overrides applied; for the dose lookback a window needs.
    public var allSpecs: [PkCompoundSpec] {
        PkCompoundCatalog.specs(customCompounds: customCompounds, overrides: overrides)
    }
}
