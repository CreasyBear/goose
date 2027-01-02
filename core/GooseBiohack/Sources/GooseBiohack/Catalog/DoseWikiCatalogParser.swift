/// Swift port of `biohack-core` `DoseWikiCatalogParser.kt`: parses the dose.wiki CC0 TSV (`pk-dosewiki-cc0.tsv`) into
/// `PhaseEnvelope` specs and merges them under the clinical catalog, clinical always winning.
///
/// Takes the TSV text from the caller: this package ships no resource bundle (SwiftPM resource bundles are unusable in
/// `libNoopCore.so`), so the host reads the asset (Android `assets/`, iOS app bundle) and passes it in.
package enum DoseWikiCatalogParser {
    package static let qualitativeNote = "Duration phase window (dose.wiki CC0) — not blood concentration."

    private static let expectedMinColumns = 17

    /// Malformed or incomplete rows are skipped, never thrown. Duplicate slugs keep the first row.
    package static func parseTsv(_ content: String) -> [PkCompoundSpec] {
        var result: [PkCompoundSpec] = []
        var seenIds = Set<String>()
        var headerSkipped = false

        // `Character.isNewline` treats "\r\n" as one break, like Kotlin `lineSequence()`.
        for rawLine in content.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline) {
            let line = String(rawLine)
            if line.isKotlinBlank { continue }
            if !headerSkipped {
                headerSkipped = true
                if line.hasPrefix("slug\t") { continue }
            }

            let cols = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            if cols.count < expectedMinColumns { continue }

            let slug = cols[0].kotlinTrimmed.lowercasedUS
            let name = cols[1].kotlinTrimmed
            if slug.isEmpty || name.isEmpty { continue }
            if !seenIds.insert(slug).inserted { continue }

            let aliases = Set(cols[2].split(separator: "|", omittingEmptySubsequences: false)
                .map { String($0).kotlinTrimmed }
                .filter { !$0.isEmpty && !$0.equalsIgnoreCase(slug) && !$0.equalsIgnoreCase(name) })

            let classParts = cols[3].split(separator: "|", omittingEmptySubsequences: false)
                .map { String($0).kotlinTrimmed }.filter { !$0.isEmpty }
            let classLabel = classParts.isEmpty ? "Reference" : classParts.joined(separator: " · ")

            let route = Route.fromCodeOrDefault(cols[4], default: .oral)
            guard let doseUnit = parseStrictDoseUnit(cols[5]),
                  let typicalDose = double(cols[6]), typicalDose.isFinite, typicalDose > 0,
                  let onsetMin = double(cols[7]), let onsetMax = double(cols[8]),
                  let comeupMin = double(cols[9]), let comeupMax = double(cols[10]),
                  let peakMin = double(cols[11]), let peakMax = double(cols[12]),
                  let offsetMin = double(cols[13]), let offsetMax = double(cols[14]),
                  let totalMin = double(cols[15]), let totalMax = double(cols[16])
            else { continue }
            let afterMin = (cols.count > 17 ? double(cols[17]) : nil).flatMap { $0.isFinite && $0 >= 0 ? $0 : nil } ?? 0.0
            let afterMax = (cols.count > 18 ? double(cols[18]) : nil).flatMap { $0.isFinite && $0 >= afterMin ? $0 : nil } ?? afterMin

            let envelope = KineticModel.PhaseEnvelope(
                onsetMinMin: onsetMin, onsetMaxMin: onsetMax, comeupMinMin: comeupMin, comeupMaxMin: comeupMax,
                peakMinMin: peakMin, peakMaxMin: peakMax, offsetMinMin: offsetMin, offsetMaxMin: offsetMax,
                totalMinMin: totalMin, totalMaxMin: totalMax, afterEffectsMinMin: afterMin, afterEffectsMaxMin: afterMax)
            guard envelope.isValid else { continue }

            result.append(PkCompoundSpec(
                id: slug,
                name: name,
                category: .referenceCatalog,
                defaultRoute: route,
                defaultFormulation: .immediateRelease,
                unitFamily: doseUnit.family,
                defaultDose: DoseQuantity(typicalDose, doseUnit),
                model: .phaseEnvelope(envelope),
                provenance: PkProvenance(sourceTier: .dosewikiCC0, citation: "dose.wiki CC0 1.0 (\(slug) · \(classLabel))"),
                qualitativeNotes: qualitativeNote,
                aliases: aliases))
        }
        return result
    }

    /// Clinical specs first and verbatim; a dose.wiki spec colliding with a clinical id, normalized slug, name or alias
    /// (or with an earlier dose.wiki id) is dropped, and aliases already claimed are stripped from the rest.
    package static func mergeWithClinicalCatalog(clinical: [PkCompoundSpec], doseWiki: [PkCompoundSpec]) -> [PkCompoundSpec] {
        var reservedKeys = Set<String>()
        for spec in clinical {
            reservedKeys.formUnion(candidateKeys(spec.id))
            reservedKeys.formUnion(candidateKeys(spec.name))
            for alias in spec.aliases { reservedKeys.formUnion(candidateKeys(alias)) }
        }

        var merged = clinical
        var claimedKeys = reservedKeys
        for candidate in doseWiki {
            let idKeys = candidateKeys(candidate.id)
            let nameKeys = candidateKeys(candidate.name)
            let aliasKeys = candidate.aliases.reduce(into: Set<String>()) { $0.formUnion(candidateKeys($1)) }
            if !idKeys.isDisjoint(with: claimedKeys) || !nameKeys.isDisjoint(with: reservedKeys)
                || !aliasKeys.isDisjoint(with: reservedKeys) {
                continue
            }

            var clean = candidate
            clean.aliases = candidate.aliases.filter { candidateKeys($0).isDisjoint(with: claimedKeys) }
            merged.append(clean)
            claimedKeys.formUnion(idKeys)
            claimedKeys.formUnion(nameKeys)
            for alias in clean.aliases { claimedKeys.formUnion(candidateKeys(alias)) }
        }
        return merged
    }

    /// Exact case-insensitive or normalized-key match of `idOrAlias` against `spec.id` or an alias.
    static func matchesSpec(_ spec: PkCompoundSpec, _ idOrAlias: String) -> Bool {
        let rawLower = idOrAlias.kotlinTrimmed.lowercasedUS
        if rawLower.isEmpty { return false }
        let norm = normalizeKey(rawLower)
        if spec.id.equalsIgnoreCase(rawLower) || (!norm.isEmpty && normalizeKey(spec.id) == norm) { return true }
        return spec.aliases.contains { $0.equalsIgnoreCase(rawLower) || (!norm.isEmpty && normalizeKey($0) == norm) }
    }

    package static func findByIdOrAlias(_ catalog: [PkCompoundSpec], _ idOrAlias: String) -> PkCompoundSpec? {
        if idOrAlias.isKotlinBlank { return nil }
        return catalog.first { matchesSpec($0, idOrAlias) }
    }

    private static func double(_ raw: String) -> Double? { Double(raw.kotlinTrimmed) }

    private static func parseStrictDoseUnit(_ raw: String) -> DoseUnit? {
        switch raw.kotlinTrimmed.lowercasedUS {
        case "mcg", "ug", "\u{00B5}g", "\u{03BC}g": .mcg
        case "mg": .mg
        case "g", "gm": .g
        case "ml": .ml
        case "iu": .iu
        default: nil
        }
    }

    /// Kotlin `Regex("[^a-z0-9]+").replace(lower, "_").trim('_')`.
    static func normalizeKey(_ raw: String) -> String {
        var out = ""
        var inRun = false
        for scalar in raw.kotlinTrimmed.lowercasedUS.unicodeScalars {
            if ("a"..."z").contains(scalar) || ("0"..."9").contains(scalar) {
                out.unicodeScalars.append(scalar)
                inRun = false
            } else if !inRun {
                out.append("_")
                inRun = true
            }
        }
        return out.trimmingCharacters(in: ["_"])
    }

    private static func candidateKeys(_ raw: String) -> Set<String> {
        let lower = raw.kotlinTrimmed.lowercasedUS
        if lower.isEmpty { return [] }
        let norm = normalizeKey(lower)
        return norm.isEmpty || norm == lower ? [lower] : [lower, norm]
    }
}
