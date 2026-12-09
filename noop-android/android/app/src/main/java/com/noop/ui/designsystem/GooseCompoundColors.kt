package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.noop.biohack.pk.PkCompoundCatalog
import java.util.Locale

/**
 * The one resolver every substance surface reads: a compound has one colour, the same on Today, the substance
 * day, the dose page, Trends, charts and widgets. Ids, aliases, brand names and display names ("Ozempic",
 * "Vitamin D3", "vitamin_d") all land on the same colour; a compound the catalog does not know is placed by a
 * stable hash of its normalised name, so it never changes between pages or launches.
 *
 * The palette is [GooseTokens.compoundPalette]: hues no signal role uses (strain, sleep, recovery tiers, warning).
 */
object GooseCompoundColors {

    /** Fixed palette slots for the compounds people see most, so they never collide with one another. */
    internal val fixedSlots: Map<String, Int> = linkedMapOf(
        PkCompoundCatalog.TIRZEPATIDE_SC.id to 0,
        PkCompoundCatalog.CAFFEINE.id to 1,
        PkCompoundCatalog.ETHANOL.id to 2,
        PkCompoundCatalog.MAGNESIUM_GLYCINATE.id to 3,
        PkCompoundCatalog.VITAMIN_D3.id to 4,
        PkCompoundCatalog.CREATINE_MONOHYDRATE.id to 5,
        PkCompoundCatalog.SEMAGLUTIDE_SC.id to 6,
        PkCompoundCatalog.MELATONIN_IR.id to 7,
        PkCompoundCatalog.L_THEANINE.id to 8,
        PkCompoundCatalog.NICOTINE_BUCCAL.id to 9,
        PkCompoundCatalog.OMEGA_3.id to 10,
        PkCompoundCatalog.ASHWAGANDHA.id to 11,
    )

    private fun normalise(text: String): String =
        text.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')

    /** Display names of the catalog ("Semaglutide (Oral Daily)") by their normalised form. */
    private val idByDisplayName: Map<String, String> by lazy {
        PkCompoundCatalog.ALL.associate { normalise(it.name) to it.id }
    }

    /** The canonical key a compound is coloured by: the catalog id when known, else the normalised name. */
    internal fun canonicalKey(idOrName: String): String {
        val normalised = normalise(idOrName)
        PkCompoundCatalog.findByIdOrAlias(normalised)?.let { return it.id }
        PkCompoundCatalog.findByIdOrAlias(idOrName)?.let { return it.id }
        idByDisplayName[normalised]?.let { return it }
        // "Tirzepatide 5 mg" style names: try the leading word.
        val head = normalised.substringBefore('_')
        if (head.isNotEmpty() && head != normalised) PkCompoundCatalog.findByIdOrAlias(head)?.let { return it.id }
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

    fun isWeeklyBackgroundCompound(idOrName: String): Boolean {
        val key = canonicalKey(idOrName)
        val spec = PkCompoundCatalog.findByIdOrAlias(key) ?: return false
        return (spec.halfLifeHours ?: 0.0) > 48.0
    }

    fun forCompound(idOrName: String, tokens: GooseTokens): Color =
        tokens.compoundPalette[slotFor(idOrName, tokens.compoundPalette.size)]

    @Composable
    fun forCompound(idOrName: String): Color = forCompound(idOrName, GooseTheme.tokens)
}
