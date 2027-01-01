package com.noop.ui.trends

import androidx.compose.ui.graphics.Color
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.CompositePlotSpec
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTokens
import java.util.Locale

/**
 * How every Door 3 instrument names, orders and colours a compound (the Trends exposure ribbon and its legend, the sleep
 * night, Recovery, Stress and the substance overlay). The colour is the compound's place, from [GooseCompoundColors], as on
 * every other page. Two compounds can share one, so each chip, readout and caption also prints the name.
 */
internal object TrendsCompounds {
    /** The key a compound is coloured and de-duplicated by: its catalogue id when known, else its normalised id. */
    fun key(id: String): String = GooseCompoundColors.canonicalKey(id)

    /** Unique compound keys in first-seen order. Nothing is capped and nothing is dropped. */
    fun unique(ids: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        ids.map(::key).filter { it.isNotEmpty() }.forEach { seen.add(it) }
        return seen.toList()
    }

    /** The colour of each of [ids], by [key]. */
    fun hues(ids: List<String>, tokens: GooseTokens): Map<String, Color> =
        unique(ids).associateWith { GooseCompoundColors.forCompound(it, tokens) }

    /** [lane] with each series in its compound's colour. */
    fun tinted(lane: CompositeLaneSpec, tokens: GooseTokens): CompositeLaneSpec =
        lane.copy(series = lane.series.map { it.copy(colorOverride = GooseCompoundColors.forCompound(it.id, tokens)) })

    /** [spec] with every lane whose id is in [laneIds] coloured by [tinted]. */
    fun tinted(spec: CompositePlotSpec, laneIds: Set<String>, tokens: GooseTokens): CompositePlotSpec =
        spec.copy(lanes = spec.lanes.map { if (it.id in laneIds) tinted(it, tokens) else it })

    /** The short display name: never a raw `snake_case` id. Route and formulation pairs stay told apart. */
    fun name(id: String): String {
        val key = key(id)
        val raw = ClinicalCatalog.findByIdOrAlias(key)?.name ?: titled(key)
        return formatPkChipLabel(key, raw).ifBlank { titled(key) }
    }

    private fun titled(key: String): String {
        val words = key.split('_').filter { it.isNotEmpty() }
        val first = words.firstOrNull() ?: return key
        return (listOf(first.replaceFirstChar { it.titlecase(Locale.US) }) + words.drop(1)).joinToString(" ")
    }
}
