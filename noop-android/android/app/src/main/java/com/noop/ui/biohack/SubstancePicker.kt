package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenanceTier
import java.util.Locale

internal fun resolveCanonicalPkCompoundId(
    rawId: String?,
    catalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
): String? {
    val resolved = com.noop.ui.glossary.GooseGlossary.resolveCanonicalCompoundId(rawId, catalog) ?: return null
    val key = resolved.lowercase(Locale.US)
    if (catalog.any { it.id.equals(key, ignoreCase = true) } || PkCompoundCatalog.findByIdOrAlias(key) != null) {
        return resolved
    }
    return everydayDoseNames.entries.firstOrNull { key in it.value }?.key ?: resolved
}

/**
 * Splits a merged compound catalog into Tier 1 clinical + user custom profiles vs.
 * CC0 `dose.wiki` phase-envelope reference entries so clinical and reference provenance
 * are never conflated in ledger headers or pickers.
 */
internal fun splitLedgerCompounds(
    allCompounds: List<PkCompoundSpec>,
): Pair<List<PkCompoundSpec>, List<PkCompoundSpec>> {
    val clinicalAndCustom = mutableListOf<PkCompoundSpec>()
    val doseWikiRef = mutableListOf<PkCompoundSpec>()
    for (spec in allCompounds) {
        if (spec.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0) {
            doseWikiRef.add(spec)
        } else {
            clinicalAndCustom.add(spec)
        }
    }
    return clinicalAndCustom to doseWikiRef
}

internal val PICKER_NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

internal val everydayDoseNames = mapOf(
    PkCompoundCatalog.CAFFEINE.id to setOf("coffee", "espresso", "tea", "energy drink"),
    PkCompoundCatalog.ETHANOL.id to setOf("beer", "wine", "cider", "spirits"),
)

internal fun PkCompoundSpec.matchesDoseAlias(name: String): Boolean =
    everydayDoseNames[id]?.contains(name.lowercase(Locale.ROOT)) == true || aliases.any { it.equals(name, true) }

/**
 * Filters compounds for compact searchable pickers:
 * - When [query] is blank, returns Tier 1 clinical + user custom profiles plus any recently
 *   logged or currently selected reference compounds so the default chip bar stays lean.
 * - When [query] is non-blank, searches across all 443+ compounds by name, ID, and alias,
 *   ranking exact/prefix and Tier 1 clinical matches first and capping at [maxResults].
 */
internal fun filterCompoundsForPicker(
    allCompounds: List<PkCompoundSpec>,
    query: String,
    recentlyLoggedIds: Set<String> = emptySet(),
    selectedCompoundId: String? = null,
    maxResults: Int = 40,
): List<PkCompoundSpec> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        val recentCanonical = recentlyLoggedIds.mapNotNullTo(mutableSetOf()) {
            resolveCanonicalPkCompoundId(it, allCompounds)?.lowercase(Locale.US)
        }
        val selectedCanonical = resolveCanonicalPkCompoundId(selectedCompoundId, allCompounds)?.lowercase(Locale.US)
        return allCompounds.filter { spec ->
            val idLower = spec.id.lowercase(Locale.US)
            spec.provenance.sourceTier != PkProvenanceTier.DOSEWIKI_CC0 ||
                idLower in recentCanonical ||
                idLower == selectedCanonical
        }
    }

    val qLower = trimmed.lowercase(Locale.US)
    val qNorm = PICKER_NON_ALNUM_REGEX.replace(qLower, "_").trim('_')
    val scored = mutableListOf<Pair<Int, PkCompoundSpec>>()
    for (spec in allCompounds) {
        val nameLower = spec.name.lowercase(Locale.US)
        val idLower = spec.id.lowercase(Locale.US)
        val nameNorm = PICKER_NON_ALNUM_REGEX.replace(nameLower, "_").trim('_')
        val idNorm = PICKER_NON_ALNUM_REGEX.replace(idLower, "_").trim('_')
        val pickerAliases = spec.aliases + everydayDoseNames[spec.id].orEmpty()
        val tierBias = if (spec.provenance.sourceTier != PkProvenanceTier.DOSEWIKI_CC0) 0 else 10
        val matchRank = when {
            idLower == qLower || nameLower == qLower || (qNorm.isNotEmpty() && (idNorm == qNorm || nameNorm == qNorm)) -> 0
            spec.matchesDoseAlias(trimmed) -> 0
            nameLower.startsWith(qLower) || idLower.startsWith(qLower) -> 1
            pickerAliases.any { alias ->
                val al = alias.lowercase(Locale.US)
                al == qLower || al.startsWith(qLower) ||
                    (qNorm.isNotEmpty() && PICKER_NON_ALNUM_REGEX.replace(al, "_").trim('_') == qNorm)
            } -> 2
            nameLower.contains(qLower) || idLower.contains(qLower) ||
                (qNorm.isNotEmpty() && (nameNorm.contains(qNorm) || idNorm.contains(qNorm))) -> 3
            pickerAliases.any { alias ->
                val al = alias.lowercase(Locale.US)
                al.contains(qLower) ||
                    (qNorm.isNotEmpty() && PICKER_NON_ALNUM_REGEX.replace(al, "_").trim('_').contains(qNorm))
            } -> 4
            else -> -1
        }
        if (matchRank >= 0) {
            scored.add((matchRank * 20 + tierBias) to spec)
        }
    }
    return scored
        .sortedBy { it.first }
        .take(maxResults.coerceAtLeast(1))
        .map { it.second }
}

/**
 * Resolves the canonical set of compound IDs that have `>= 1` logged dose in [allDoses].
 */
internal fun resolveLoggedCompoundIds(
    allDoses: List<DoseEvent>,
    catalog: List<PkCompoundSpec>,
): Set<String> = allDoses
    .asSequence()
    .mapNotNull { resolveCanonicalPkCompoundId(it.compoundId, catalog) }
    .toSet()

/**
 * Selects only compounds the wearer has actually logged (`>= 1` dose) for the `30D–90D` overlay,
 * prioritizing GLP-1/incretins and long-acting regimens first so unlogged compounds never render
 * flat `0 µg` noise charts.
 */
internal fun selectLoggedOverlayCompounds(
    allCompounds: List<PkCompoundSpec>,
    allDoses: List<DoseEvent>,
): List<PkCompoundSpec> {
    if (allDoses.isEmpty()) return emptyList()
    val loggedIds = resolveLoggedCompoundIds(allDoses, allCompounds)
    if (loggedIds.isEmpty()) return emptyList()
    val loggedSpecs = allCompounds.filter { it.id in loggedIds }
    val glp1 = loggedSpecs.filter { it.category == PkCompoundCategory.GLP1_INCRETIN }
    val longActing = loggedSpecs.filter {
        it.category != PkCompoundCategory.GLP1_INCRETIN && (it.halfLifeHours ?: 0.0) > 24.0
    }
    val other = loggedSpecs.filter {
        it.category != PkCompoundCategory.GLP1_INCRETIN && (it.halfLifeHours ?: 0.0) <= 24.0
    }
    return (glp1 + longActing + other).distinctBy { it.id }
}
