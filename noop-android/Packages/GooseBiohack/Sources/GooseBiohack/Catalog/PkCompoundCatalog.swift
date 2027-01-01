import Foundation

/// The 20 curated clinical compound profiles, decoded from the compiled-in `Tools/compounds.json` ([CompoundsJSON]).
/// Swift port of `biohack-core` `PkCompoundCatalog.kt`, which loads the same bytes.
public enum PkCompoundCatalog {
    public static let catalogFormat = 1

    /// All 20 profiles in `compounds.json` order. The catalog is compiled in and pinned by tests, so a decode failure is
    /// a build defect, not a runtime condition.
    public static let all: [PkCompoundSpec] = {
        do { return try decode(CompoundsJSON.utf8Data) } catch { fatalError("compiled-in compounds.json is invalid: \(error)") }
    }()

    public static func decode(_ bytes: [UInt8]) throws -> [PkCompoundSpec] {
        struct File: Decodable {
            let catalogFormat: Int
            let compounds: [PkCompoundSpec]
        }
        let file = try JSONDecoder().decode(File.self, from: Data(bytes))
        guard file.catalogFormat == catalogFormat else {
            throw DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "unsupported catalogFormat \(file.catalogFormat)"))
        }
        return file.compounds
    }

    /// Keyed by UTF-16 units: Kotlin `String` keys compare by code unit, Swift `String` by canonical equivalence (H5).
    private static let byCanonicalOrAlias: [[UInt16]: PkCompoundSpec] = {
        var map: [[UInt16]: PkCompoundSpec] = [:]
        for spec in all {
            map[Array(spec.id.lowercasedUS.utf16)] = spec
            // Kotlin iterates a Set here; aliases never collide across specs, so order does not matter.
            for alias in spec.aliases { map[Array(alias.lowercasedUS.utf16)] = spec }
        }
        return map
    }()

    /// The one lookup of a compound that a dose, a program or a vial names, by its id or another name of it: the user's own compounds
    /// first, then Goose's, and either with the half-life that the user set for it. Whatever is worked out from a compound's half-life or
    /// curve asks this with both lists. An override that no model takes is left out, and the compound keeps its own.
    public static func spec(_ idOrAlias: String, customCompounds: [PkCompoundSpec], overrides: [PkCompoundOverride] = []) -> PkCompoundSpec? {
        let id = idOrAlias.kotlinTrimmed
        guard !id.isEmpty, let spec = customCompounds.first(where: {
            $0.id.equalsIgnoreCase(id) || $0.aliases.contains { $0.equalsIgnoreCase(id) }
        }) ?? findByIdOrAlias(id) else { return nil }
        return withOwnHalfLife(spec, overrides)
    }

    /// Every compound there is, as `spec` gives each: the user's own first, then Goose's, none twice.
    public static func specs(customCompounds: [PkCompoundSpec], overrides: [PkCompoundOverride] = []) -> [PkCompoundSpec] {
        var seen = Set<String>()
        return (customCompounds + all).filter { seen.insert($0.id.lowercasedUS).inserted }.map { withOwnHalfLife($0, overrides) }
    }

    private static func withOwnHalfLife(_ spec: PkCompoundSpec, _ overrides: [PkCompoundOverride]) -> PkCompoundSpec {
        guard spec.halfLifeHours != nil, let own = overrides.first(where: { $0.compoundId.equalsIgnoreCase(spec.id) }) else { return spec }
        return (try? spec.withUserOverrideHalfLife(own.overrideHalfLifeHours, overrideNote: own.note)) ?? spec
    }

    /// What Goose itself knows of a compound, by its id or another name of it: `trim()` then `lowercase(Locale.US)`, as in Kotlin. It has none of
    /// the user's own compounds and none of their half-lives, so it answers which compound a name means and no more. For a level, a
    /// time or a form, ask `spec`.
    public static func findByIdOrAlias(_ idOrAlias: String) -> PkCompoundSpec? {
        byCanonicalOrAlias[Array(idOrAlias.kotlinTrimmed.lowercasedUS.utf16)]
    }

    static func byCategory(_ category: PkCompoundCategory) -> [PkCompoundSpec] {
        all.filter { $0.category == category }
    }

    private static func byId(_ id: String) -> PkCompoundSpec {
        guard let spec = all.first(where: { $0.id == id }) else { fatalError("compounds.json lacks \(id)") }
        return spec
    }

    public static let caffeine = byId("caffeine")
    public static let ethanol = byId("ethanol")
    public static let electrolytesSodium = byId("electrolytes_sodium")
    public static let semaglutideSC = byId("semaglutide_sc")
    public static let semaglutideOral = byId("semaglutide_oral")
    public static let tirzepatideSC = byId("tirzepatide_sc")
    public static let liraglutideSC = byId("liraglutide_sc")
    public static let lTheanine = byId("l_theanine")
    public static let magnesiumGlycinate = byId("magnesium_glycinate")
    public static let magnesiumLThreonate = byId("magnesium_l_threonate")
    public static let melatoninIR = byId("melatonin_ir")
    public static let melatoninER = byId("melatonin_er")
    public static let creatineMonohydrate = byId("creatine_monohydrate")
    public static let alphaGPC = byId("alpha_gpc")
    public static let lTyrosine = byId("l_tyrosine")
    public static let rhodiolaRosea = byId("rhodiola_rosea")
    public static let ashwagandha = byId("ashwagandha")
    public static let nicotineBuccal = byId("nicotine_buccal")
    public static let vitaminD3 = byId("vitamin_d3")
    public static let omega3 = byId("omega_3")
}
