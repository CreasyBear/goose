package com.noop.ui.glossary

import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.prefs.TemperatureUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One human term and one formatter per concept (END-STATE §2.1). Pure Kotlin. */
object GooseGlossary {
    const val RECOVERY = "Recovery"
    const val RECOVERY_PRIMED = "Primed"
    const val RECOVERY_STEADY = "Moderate"
    const val RECOVERY_LOW = "Low"
    const val PRIOR_SEVEN_DAY_LINE = "Prior 7d line"
    const val BREATHS_PER_MIN_UNIT = "br/min"
    const val STRAIN = "Strain"
    const val SLEEP = "Sleep"
    const val DOSES = "Doses"
    const val ON_BOARD = "On board"
    const val OVERNIGHT_IMPACT = "Overnight impact"
    const val SEVEN_DAY_LABEL = "vs prior 7d"

    const val HRV = "HRV"
    const val HRV_SHORT = "HRV"
    const val RESTING_HR = "Resting HR"
    const val RESTING_HR_SHORT = "RHR"
    const val RESPIRATORY_RATE = "Respiratory rate"
    const val RESPIRATORY_RATE_SHORT = "Resp rate"
    const val SKIN_TEMP = "Skin temp"
    const val SKIN_TEMP_SHORT = "Skin temp"
    const val SPO2 = "SpO₂"
    const val SPO2_SHORT = "SpO₂"
    const val STEPS = "Steps"
    const val STEPS_SHORT = "Steps"
    const val CALORIES = "Calories"
    const val CALORIES_SHORT = "Calories"
    const val DISTANCE = "Distance"
    const val DISTANCE_SHORT = "Distance"
    const val DAYTIME_STRESS = "Daytime stress"
    const val DAYTIME_STRESS_SHORT = "Stress"
    const val SLEEP_CONSISTENCY = "Sleep consistency"
    const val SLEEP_CONSISTENCY_SHORT = "Consistency"
    const val SLEEP_DEBT = "Sleep debt"
    const val SLEEP_DEBT_SHORT = "Debt"
    const val SLEEP_NEED = "Sleep need"
    const val SLEEP_NEED_SHORT = "Need"

    const val STAGE_AWAKE = "Awake"
    const val STAGE_REM = "REM"
    const val STAGE_LIGHT = "Light"
    const val STAGE_DEEP = "Deep"

    const val SLEEP_ASLEEP = "Time asleep"
    const val SLEEP_IN_BED = "In bed"
    const val SLEEP_EFFICIENCY = "Efficiency"

    /** Tier word for a 0–100 Recovery score; null when there is no score to describe. */
    fun recoveryTierWord(score: Int?): String? = when {
        score == null -> null
        score >= 67 -> RECOVERY_PRIMED
        score >= 34 -> RECOVERY_STEADY
        else -> RECOVERY_LOW
    }

    fun formatSleepDebt(debtMinutes: Int): String =
        if (debtMinutes <= 0) "On target" else "${hoursMinutes(debtMinutes)} debt"

    /** Rounded integer percentage of sleep need met, or null when need is unknown (`<= 0`). */
    fun sleepSufficiencyPercent(asleepMinutes: Int, needMinutes: Int): Int? =
        if (needMinutes <= 0) null else (asleepMinutes.coerceAtLeast(0) * 100.0 / needMinutes).roundToInt()

    /** Resolves sleep need in minutes from the ledger when positive, else inferred from (asleep, restPct). */
    fun resolveSleepNeedMinutes(asleepMin: Double?, restPct: Double?, ledgerNeedMin: Double?): Double? =
        ledgerNeedMin?.takeIf { it.isFinite() && it > 0.0 }
            ?: if (asleepMin != null && asleepMin > 0.0 && restPct != null && restPct > 0.0) asleepMin * 100.0 / restPct else null

    /** e.g. "94% of 7h 50m need"; "—" when the need is unknown (zero or negative). */
    fun formatSleepSufficiency(asleepMinutes: Int, needMinutes: Int): String {
        val pct = sleepSufficiencyPercent(asleepMinutes, needMinutes) ?: return "—"
        return "$pct% of ${hoursMinutes(needMinutes)} need"
    }

    /** Short percentage prefix (e.g. "92%") derived strictly from [formatSleepSufficiency]. */
    fun formatSleepSufficiencyShort(asleepMinutes: Int, needMinutes: Int): String? {
        val full = formatSleepSufficiency(asleepMinutes, needMinutes)
        return full.substringBefore(" of ").takeIf { full != "—" }
    }

    /** Short sufficiency sub-label for stat strips, e.g. "92% of need" (single owner with [formatSleepSufficiency]). */
    fun formatSleepSufficiencyOfNeed(asleepMinutes: Int, needMinutes: Int): String? =
        formatSleepSufficiencyShort(asleepMinutes, needMinutes)?.let { "$it of need" }

    /** "+3 pp" -> "+3 pts vs prior 7d". Strips any existing "vs prior 7d" / "vs 7d" suffix; null or blank -> null. */
    fun formatVsSevenDay(deltaText: String?): String? {
        val delta = deltaText?.trim()?.replace(TRAILING_VS_7D, "")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return delta.replace(PP, "pts") + " " + SEVEN_DAY_LABEL
    }

    /** Canonical temperature unit label ("°C" or "°F"). */
    fun skinTempUnit(temp: TemperatureUnit): String =
        if (temp == TemperatureUnit.FAHRENHEIT) "°F" else "°C"

    /**
     * Converts a Celsius skin temperature value (>=20°C absolute) or deviation/spread (<20°C) into [temp].
     */
    fun skinTempMagnitude(value: Double, temp: TemperatureUnit): Double =
        if (temp == TemperatureUnit.FAHRENHEIT) {
            if (abs(value) >= 20.0) value * 9.0 / 5.0 + 32.0 else value * 9.0 / 5.0
        } else {
            value
        }

    /**Formats an estimated headline dose/level rounded to everyday glossary precision, e.g. "≈70 mg est.". */
    fun formatRoundedEstimate(amount: Double, unitSymbol: String): String {
        if (!amount.isFinite() || amount <= 0.0) return "0\u00A0$unitSymbol"
        val shown = when {
            amount >= 50.0 -> "${((amount / 5.0).roundToInt() * 5)}"
            amount >= 10.0 -> "${amount.roundToInt()}"
            amount >= 1.0 -> String.format(Locale.US, "%.1f", amount).trimEnd('0').trimEnd('.')
            else -> String.format(Locale.US, "%.2f", amount).trimEnd('0').trimEnd('.')
        }
        return "≈$shown\u00A0$unitSymbol est."
    }

    /** Resolves a compound ID or alias against [catalog] to its canonical ID. */
    fun resolveCanonicalCompoundId(
        rawId: String?,
        catalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
    ): String? {
        val trimmed = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return PkCompoundCatalog.findByIdOrAlias(trimmed)?.id
            ?: DoseWikiCatalogParser.findByIdOrAlias(catalog, trimmed)?.id
            ?: trimmed
    }

    /** Human-first compound name ("Alcohol" for Ethanol, strips parenthetical catalog qualifiers). */
    fun formatCompoundName(compoundId: String, rawName: String): String {
        if (compoundId.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) ||
            rawName.equals("Ethanol", ignoreCase = true) ||
            rawName.startsWith("Ethanol ", ignoreCase = true)
        ) {
            return "Alcohol"
        }
        return rawName.substringBefore(" (").trim().ifEmpty { rawName }
    }

    /** Human-first dose row title with non-breaking space between number and unit ("Tirzepatide · 5\u00A0mg"). */
    fun formatDoseTitle(dose: DoseEvent, spec: PkCompoundSpec? = null, nonBreakingUnit: Boolean = false): String {
        val cid = spec?.id ?: dose.compoundId
        val sp = if (nonBreakingUnit) "\u00A0" else " "
        dose.journalQuantity?.let { jq ->
            val q = if (nonBreakingUnit) jq.toString().replace(' ', '\u00A0') else jq.toString()
            return "${dose.compoundName} · $q"
        }
        val aliasMatch = EVERYDAY_DOSE_ALIASES[spec?.id]?.contains(dose.compoundName.lowercase(Locale.ROOT)) == true ||
            spec?.aliases?.any { it.equals(dose.compoundName, ignoreCase = true) } == true
        val displayName = if (aliasMatch) dose.compoundName else formatCompoundName(cid, spec?.name ?: dose.compoundName)
        val qtyRaw = if (dose.doseUnknown) "unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
        val qty = if (nonBreakingUnit && !dose.doseUnknown) qtyRaw.replace(' ', '\u00A0') else qtyRaw
        val isEthanol = cid.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) ||
            spec?.model is KineticModel.SaturableEthanol
        val cleanNote = dose.note.trim()
        return if (isEthanol && cleanNote.isNotEmpty() && !cleanNote.equals(displayName, ignoreCase = true)) {
            val beverage = cleanNote.substringBefore(" ·").trim().take(36)
            if (beverage.isNotEmpty()) "$displayName · $beverage ($qty)" else "$displayName · $qty"
        } else {
            "$displayName · $qty"
        }
    }

    private val EVERYDAY_DOSE_ALIASES = mapOf(
        PkCompoundCatalog.CAFFEINE.id to setOf("coffee", "espresso", "tea", "energy drink"),
        PkCompoundCatalog.ETHANOL.id to setOf("beer", "wine", "cider", "spirits"),
    )

    private val TRAILING_VS_7D = Regex("""(?:\s+vs\s+(?:prior\s+)?7\s*(?:d|days)(?:\s+baseline)?)+$""", RegexOption.IGNORE_CASE)
    private val PP = Regex("(?<![A-Za-z])pp(?![A-Za-z])")

    private fun hoursMinutes(minutes: Int): String = when {
        minutes < 60 -> "${minutes}m"
        minutes % 60 == 0 -> "${minutes / 60}h"
        else -> "${minutes / 60}h ${minutes % 60}m"
    }
}
