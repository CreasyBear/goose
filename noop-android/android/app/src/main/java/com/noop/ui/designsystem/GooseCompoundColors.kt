package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreCompoundPlaces
import java.util.Locale

/**
 * The one resolver every substance surface reads: a compound has one colour, the same on Today, the substance day, the dose
 * page, Trends, charts and widgets. The colour is the compound's place ([CoreCompoundPlaces]), which the core gives it when
 * it is first logged and never changes. Ids, aliases, brand names and display names ("Ozempic", "Vitamin D3", "vitamin_d")
 * all land on the same compound.
 *
 * [GooseTokens.compoundPalette] holds the colour of each place.
 */
object GooseCompoundColors {

    /**
     * The old slot of a name, by table and by hash. No page uses it: [slotFor] and this table are only what the token
     * generator's fixture checks the Swift copy against, and both go with that fixture. The generator wants one entry for
     * each entry of the palette.
     */
    internal val fixedSlots: Map<String, Int> = linkedMapOf(
        ClinicalCatalog.TIRZEPATIDE_SC.id to 0,
        ClinicalCatalog.CAFFEINE.id to 1,
        ClinicalCatalog.ETHANOL.id to 2,
        ClinicalCatalog.MAGNESIUM_GLYCINATE.id to 3,
        ClinicalCatalog.VITAMIN_D3.id to 4,
        ClinicalCatalog.CREATINE_MONOHYDRATE.id to 5,
        ClinicalCatalog.SEMAGLUTIDE_SC.id to 6,
        ClinicalCatalog.MELATONIN_IR.id to 7,
        ClinicalCatalog.L_THEANINE.id to 8,
        ClinicalCatalog.NICOTINE_BUCCAL.id to 9,
        ClinicalCatalog.OMEGA_3.id to 10,
        ClinicalCatalog.ASHWAGANDHA.id to 11,
        ClinicalCatalog.SEMAGLUTIDE_ORAL.id to 12,
        ClinicalCatalog.MELATONIN_ER.id to 13,
        ClinicalCatalog.ALPHA_GPC.id to 14,
        ClinicalCatalog.RHODIOLA_ROSEA.id to 15,
    )

    private fun normalise(text: String): String =
        text.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')

    /** Display names of the catalog ("Semaglutide (Oral Daily)") by their normalised form. */
    private val idByDisplayName: Map<String, String> by lazy {
        ClinicalCatalog.ALL.associate { normalise(it.name) to it.id }
    }

    /** The canonical key a compound is coloured by: the catalog id when known, else the normalised name. */
    internal fun canonicalKey(idOrName: String): String {
        val normalised = normalise(idOrName)
        ClinicalCatalog.findByIdOrAlias(normalised)?.let { return it.id }
        ClinicalCatalog.findByIdOrAlias(idOrName)?.let { return it.id }
        idByDisplayName[normalised]?.let { return it }
        // "Tirzepatide 5 mg" style names: try the leading word.
        val head = normalised.substringBefore('_')
        if (head.isNotEmpty() && head != normalised) ClinicalCatalog.findByIdOrAlias(head)?.let { return it.id }
        return normalised
    }

    internal fun slotFor(idOrName: String, paletteSize: Int): Int {
        require(paletteSize > 0)
        val key = canonicalKey(idOrName)
        fixedSlots[key]?.let { return it % paletteSize }
        var h = -0x7ee3623b // FNV-1a 32-bit
        for (ch in key) {
            h = (h xor ch.code) * 0x01000193
        }
        return (h and Int.MAX_VALUE) % paletteSize
    }

    /** Places with a mark of their own: four colours in four marks. Place 16 looks like place 0. */
    const val PALETTE_SLOTS: Int = 16

    /** The compound's place, or null when it has none: no curve, or never logged. */
    private fun placeOf(idOrName: String, places: Map<String, Int> = this.places): Int? {
        val key = canonicalKey(idOrName)
        // The wearer's own compound is stored under its id as typed, which its canonical key may differ from.
        return places[key] ?: places[idOrName] ?: places.entries.firstOrNull { canonicalKey(it.key) == key }?.value
    }

    /** Every place there is. Key a remembered drawing by it, or a compound logged for the first time keeps its grey. */
    val places: Map<String, Int> get() = CoreCompoundPlaces.current

    /**
     * The compound's place, for a row that is coloured by one. With no place the row's mark is white: a row has no tint for
     * tertiary grey.
     */
    fun tint(idOrName: String): SeriesTint = SeriesTint(Signal.Neutral, placeOf(idOrName)?.let { it % PALETTE_SLOTS })

    /**
     * The palette slot of each of [idsOrNames] that has a place, by [canonicalKey]. It depends on nothing but the compound:
     * not on the set, its order or the page. A compound with no place is left out.
     */
    fun distinctSlots(idsOrNames: Collection<String>, paletteSize: Int = PALETTE_SLOTS): Map<String, Int> {
        require(paletteSize > 0)
        val out = LinkedHashMap<String, Int>()
        val snapshot = places
        for (id in idsOrNames) placeOf(id, snapshot)?.let { out[canonicalKey(id)] = it % paletteSize }
        return out
    }

    /** [distinctSlots] resolved to colours of [tokens]' palette, keyed by [canonicalKey]. */
    fun distinct(idsOrNames: Collection<String>, tokens: GooseTokens): Map<String, Color> =
        distinctSlots(idsOrNames, tokens.compoundPalette.size).mapValues { tokens.compoundPalette[it.value] }

    fun isWeeklyBackgroundCompound(idOrName: String): Boolean {
        val key = canonicalKey(idOrName)
        val spec = ClinicalCatalog.findByIdOrAlias(key) ?: return false
        return (spec.halfLifeHours ?: 0.0) > 48.0
    }

    /** The colour of the compound's place. One with no place has no colour of its own and is drawn in tertiary grey. */
    fun forCompound(idOrName: String, tokens: GooseTokens): Color =
        placeOf(idOrName)?.let { tokens.compoundPalette[it % tokens.compoundPalette.size] } ?: tokens.core21.textTertiary

    @Composable
    fun forCompound(idOrName: String): Color = forCompound(idOrName, GooseTheme.tokens)

    /** The colour of a curve. The same as [forCompound] for every compound. */
    fun forPkDisplay(idOrName: String, tokens: GooseTokens): Color = forCompound(idOrName, tokens)

    @Composable
    fun forPkDisplay(idOrName: String): Color = forPkDisplay(idOrName, GooseTheme.tokens)
}
