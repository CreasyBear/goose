package com.noop.biohack.pk

import java.util.Locale

/**
 * Pure-JVM parser for the bundled offline `dose.wiki` CC0 1.0 substance catalog TSV
 * (`assets/pk-dosewiki-cc0.tsv`) and Tier 1 clinical precedence merger.
 *
 * Epistemic & licence guarantees:
 * - Zero Android / network dependencies; reads only pre-built local CC0 1.0 structured numeric TSV rows.
 * - Every parsed record is tagged [PkProvenanceTier.DOSEWIKI_CC0], uses [KineticModel.PhaseEnvelope]
 *   with `halfLifeHours == null`, and carries the explicit disclaimer
 *   `"Duration phase window (dose.wiki CC0) — not blood concentration."`.
 * - [mergeWithClinicalCatalog] strictly enforces Tier 1 clinical priority: curated clinical profiles
 *   always win on any ID, normalized slug, name, or alias collision.
 */
object DoseWikiCatalogParser {

    const val QUALITATIVE_NOTE: String =
        "Duration phase window (dose.wiki CC0) — not blood concentration."

    private const val EXPECTED_MIN_COLUMNS: Int = 17
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    /**
     * Parses `pk-dosewiki-cc0.tsv` text into immutable [PkCompoundSpec] entries.
     * Malformed or incomplete rows are skipped defensively without throwing.
     */
    fun parseTsv(content: String): List<PkCompoundSpec> =
        parseTsv(content.lineSequence())

    /**
     * Streaming pure-JVM TSV parser for `pk-dosewiki-cc0.tsv` lines.
     */
    fun parseTsv(lines: Sequence<String>): List<PkCompoundSpec> {
        val result = mutableListOf<PkCompoundSpec>()
        val seenIds = mutableSetOf<String>()
        var headerSkipped = false

        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) continue
            if (!headerSkipped) {
                headerSkipped = true
                if (line.startsWith("slug\t")) continue
            }

            val cols = line.split('\t')
            if (cols.size < EXPECTED_MIN_COLUMNS) continue

            val slug = cols[0].trim().lowercase(Locale.US)
            val name = cols[1].trim()
            if (slug.isEmpty() || name.isEmpty()) continue
            if (!seenIds.add(slug)) continue

            val aliases = cols[2]
                .split('|')
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(slug, ignoreCase = true) && !it.equals(name, ignoreCase = true) }
                .toSet()

            val classLabel = cols[3]
                .split('|')
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
                .ifEmpty { "Reference" }

            val route = Route.fromCodeOrDefault(cols[4], default = Route.ORAL)
            val doseUnit = parseStrictDoseUnit(cols[5]) ?: continue
            val typicalDose = cols[6].trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: continue

            val onsetMin = cols[7].trim().toDoubleOrNull() ?: continue
            val onsetMax = cols[8].trim().toDoubleOrNull() ?: continue
            val comeupMin = cols[9].trim().toDoubleOrNull() ?: continue
            val comeupMax = cols[10].trim().toDoubleOrNull() ?: continue
            val peakMin = cols[11].trim().toDoubleOrNull() ?: continue
            val peakMax = cols[12].trim().toDoubleOrNull() ?: continue
            val offsetMin = cols[13].trim().toDoubleOrNull() ?: continue
            val offsetMax = cols[14].trim().toDoubleOrNull() ?: continue
            val totalMin = cols[15].trim().toDoubleOrNull() ?: continue
            val totalMax = cols[16].trim().toDoubleOrNull() ?: continue
            val afterMin = cols.getOrNull(17)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val afterMax = cols.getOrNull(18)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= afterMin } ?: afterMin

            val envelope = try {
                KineticModel.PhaseEnvelope(
                    onsetMinMin = onsetMin,
                    onsetMaxMin = onsetMax,
                    comeupMinMin = comeupMin,
                    comeupMaxMin = comeupMax,
                    peakMinMin = peakMin,
                    peakMaxMin = peakMax,
                    offsetMinMin = offsetMin,
                    offsetMaxMin = offsetMax,
                    totalMinMin = totalMin,
                    totalMaxMin = totalMax,
                    afterEffectsMinMin = afterMin,
                    afterEffectsMaxMin = afterMax,
                )
            } catch (_: IllegalArgumentException) {
                continue
            }

            result.add(
                PkCompoundSpec(
                    id = slug,
                    name = name,
                    category = PkCompoundCategory.REFERENCE_CATALOG,
                    defaultRoute = route,
                    defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                    unitFamily = doseUnit.family,
                    defaultDose = DoseQuantity(typicalDose, doseUnit),
                    model = envelope,
                    provenance = PkProvenance(
                        sourceTier = PkProvenanceTier.DOSEWIKI_CC0,
                        citation = "dose.wiki CC0 1.0 ($slug · $classLabel)",
                        halfLifeRangeHours = null,
                        tmaxRangeHours = null,
                    ),
                    qualitativeNotes = QUALITATIVE_NOTE,
                    aliases = aliases,
                ),
            )
        }

        return result
    }

    /**
     * Merges Tier 1 [clinical] compounds with CC0 [doseWiki] phase-envelope compounds.
     *
     * Tier 1 clinical compounds ALWAYS appear first and ALWAYS win on any ID, normalized slug,
     * canonical name, or alias collision (e.g., `caffeine`, `ethanol`/`alcohol`, `nicotine`,
     * `melatonin`, `l_theanine`, `semaglutide_sc`, `tirzepatide_sc`, `creatine_monohydrate`, etc.).
     */
    fun mergeWithClinicalCatalog(
        clinical: List<PkCompoundSpec>,
        doseWiki: List<PkCompoundSpec>,
    ): List<PkCompoundSpec> {
        val reservedKeys = mutableSetOf<String>()
        for (spec in clinical) {
            addNormalizedKeys(reservedKeys, spec.id)
            addNormalizedKeys(reservedKeys, spec.name)
            for (alias in spec.aliases) {
                addNormalizedKeys(reservedKeys, alias)
            }
        }

        val merged = ArrayList<PkCompoundSpec>(clinical.size + doseWiki.size)
        merged.addAll(clinical)

        val claimedKeys = reservedKeys.toMutableSet()
        for (candidate in doseWiki) {
            val idKeys = candidateKeys(candidate.id)
            val nameKeys = candidateKeys(candidate.name)
            val aliasKeys = candidate.aliases.flatMapTo(mutableSetOf()) { candidateKeys(it) }

            // Drop any dose.wiki record colliding with a Tier 1 clinical compound or an earlier ID.
            if (idKeys.any { it in claimedKeys } ||
                nameKeys.any { it in reservedKeys } ||
                aliasKeys.any { it in reservedKeys }
            ) {
                continue
            }

            // Strip any individual alias already claimed by an earlier reference compound.
            val nonCollidingAliases = candidate.aliases.filterTo(linkedSetOf()) { alias ->
                candidateKeys(alias).none { it in claimedKeys }
            }
            val cleanCandidate = if (nonCollidingAliases.size == candidate.aliases.size) {
                candidate
            } else {
                candidate.copy(aliases = nonCollidingAliases)
            }

            merged.add(cleanCandidate)
            claimedKeys.addAll(idKeys)
            claimedKeys.addAll(nameKeys)
            for (alias in cleanCandidate.aliases) {
                addNormalizedKeys(claimedKeys, alias)
            }
        }

        return merged
    }

    /**
     * Checks whether [idOrAlias] matches [spec] by exact case-insensitive or normalized-key
     * comparison against `spec.id` or any alias in `spec.aliases`.
     * Guards against punctuation-only queries whose normalized key is empty.
     */
    fun matchesSpec(spec: PkCompoundSpec, idOrAlias: String): Boolean {
        val rawLower = idOrAlias.trim().lowercase(Locale.US)
        if (rawLower.isEmpty()) return false
        val norm = normalizeKey(rawLower)
        if (spec.id.equals(rawLower, ignoreCase = true) ||
            (norm.isNotEmpty() && normalizeKey(spec.id) == norm)
        ) {
            return true
        }
        return spec.aliases.any { alias ->
            alias.equals(rawLower, ignoreCase = true) ||
                (norm.isNotEmpty() && normalizeKey(alias) == norm)
        }
    }

    /**
     * Deterministic lookup across a merged catalog by exact or normalized ID or alias.
     */
    fun findByIdOrAlias(catalog: List<PkCompoundSpec>, idOrAlias: String): PkCompoundSpec? {
        if (idOrAlias.isBlank()) return null
        return catalog.firstOrNull { matchesSpec(it, idOrAlias) }
    }

    private fun parseStrictDoseUnit(raw: String): DoseUnit? = when (raw.trim().lowercase(Locale.US)) {
        "mcg", "ug", "µg", "μg" -> DoseUnit.MCG
        "mg" -> DoseUnit.MG
        "g", "gm" -> DoseUnit.G
        "ml" -> DoseUnit.ML
        "iu" -> DoseUnit.IU
        else -> null
    }

    private fun normalizeKey(raw: String): String =
        NON_ALNUM_REGEX.replace(raw.trim().lowercase(Locale.US), "_").trim('_')

    private fun candidateKeys(raw: String): Set<String> {
        val lower = raw.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return emptySet()
        val norm = normalizeKey(lower)
        return if (norm.isEmpty() || norm == lower) setOf(lower) else setOf(lower, norm)
    }

    private fun addNormalizedKeys(target: MutableSet<String>, raw: String) {
        target.addAll(candidateKeys(raw))
    }
}
