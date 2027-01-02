package com.noop.ui.glossary

import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.TermQuality
import com.noop.prefs.TemperatureUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The statistical working behind a finding, as plain key-value rows for an expandable footer (END-STATE §2.1).
 * A primary row states the effect; everything here sits one tap below it. Pure Kotlin.
 */
data class GooseMethodWorking(
    val title: String = "How this is calculated",
    val summary: String,
    val rows: List<Pair<String, String>>,
) {
    companion object {
        /** N-of-1 / Journal Impact. [fdrP] is the p-value after correction for multiple comparisons. */
        fun journalImpact(
            effect: Double?,
            ciLow: Double?,
            ciHigh: Double?,
            nWith: Int,
            nWithout: Int,
            fdrP: Double?,
            lagDays: Int,
            unit: String,
            isAutocorrelationAdjusted: Boolean = false,
            holmMetricCount: Int = 1,
            minPoweredNights: Int = 14,
        ): GooseMethodWorking {
            val e = effect.finite()
            val lo = ciLow.finite()
            val hi = ciHigh.finite()
            val p = fdrP.finite()
            val adjustments = buildList {
                if (isAutocorrelationAdjusted) add("day-to-day autocorrelation")
                if (holmMetricCount > 1) add("$holmMetricCount metrics")
            }
            val adjustmentNote = if (adjustments.isNotEmpty()) {
                " Adjusted for ${adjustments.joinToString(" and across ")}; needs at least $minPoweredNights logged nights."
            } else {
                ""
            }
            return GooseMethodWorking(
                summary = "Observational association comparing recent similar-dose nights against eligible baseline nights over the last 90 days.$adjustmentNote",
                rows = listOfNotNull(
                    e?.let { "Average difference" to withUnit(signed(it), unit) },
                    if (lo != null && hi != null) {
                        "95% confidence range" to withUnit("${signed(lo)} to ${signed(hi)}", unit)
                    } else {
                        null
                    },
                    "Sample size" to "${days(nWith)} with · ${days(nWithout)} without",
                    "Timing" to timing(lagDays),
                    p?.let { "Adjusted p-value" to "${pValue(it)} (corrected for multiple comparisons)" },
                ),
            )
        }

        /** Cross-metric correlation; [r] is the correlation coefficient in -1..1. */
        fun correlation(r: Double?, nDays: Int, lagDays: Int): GooseMethodWorking = GooseMethodWorking(
            summary = "Shows how closely these two metrics move together across your days.",
            rows = listOf(
                "Correlation" to correlationWords(r.finite()),
                "Sample size" to days(nDays),
                "Timing" to timing(lagDays),
            ),
        )

        /** One Recovery driver. A temperature baseline prints in [temp] through the glossary's one conversion rule. */
        fun recoveryDriver(term: ChargeTermProvenance, temp: TemperatureUnit): GooseMethodWorking {
            val isSkin = term.unit == "degC"
            val unit = if (isSkin) GooseGlossary.skinTempUnit(temp) else term.unit
            fun shown(value: Double): Double = if (isSkin) GooseGlossary.skinTempMagnitude(value, temp) else value
            val decimals = if (term.id == "hrv" || term.id == "rhr") 0 else 1
            val baseline = term.baseline
                ?.takeIf { it.nightsUsed > 0 && it.meanDisplay.isFinite() && it.sigmaDisplayPlus.isFinite() }
            val z = term.rawZ.finite()
            val weight = term.effectiveWeight.finite()
            return GooseMethodWorking(
                summary = "Compares last night with your own baseline, then weights the result into Recovery.",
                rows = listOfNotNull(
                    "Input" to inputWords(term.quality),
                    baseline?.let {
                        val mean = String.format(Locale.US, "%.${decimals}f", shown(it.meanDisplay))
                        val spread = String.format(Locale.US, "%.${decimals}f", shown(it.sigmaDisplayPlus))
                        "Your baseline" to "$mean ± $spread $unit · ${it.nightsUsed} nights"
                    },
                    z?.let { "Distance from baseline" to distanceWords(it) },
                    weight?.let { "Weight in Recovery" to "${(it * 100.0).roundToInt()}%" },
                ),
            )
        }

        private fun Double?.finite(): Double? = this?.takeIf { it.isFinite() }

        /** One decimal at most, explicit sign, true minus: "+4", "−2.5", "0". */
        private fun signed(value: Double): String {
            val tenths = (value * 10.0).roundToInt()
            if (tenths == 0) return "0"
            val magnitude = abs(tenths)
            val digits = if (magnitude % 10 == 0) "${magnitude / 10}" else "${magnitude / 10}.${magnitude % 10}"
            return (if (tenths > 0) "+" else "−") + digits
        }

        private fun withUnit(text: String, unit: String): String =
            if (unit.isBlank()) text else if (unit == "%") "$text%" else "$text ${unit.trim()}"

        private fun days(n: Int): String = if (n == 1) "1 day" else "${n.coerceAtLeast(0)} days"

        private fun timing(lagDays: Int): String = when {
            lagDays == 0 -> "Same day"
            lagDays == 1 -> "Next day"
            lagDays > 1 -> "$lagDays days later"
            else -> "${days(-lagDays)} earlier"
        }

        private fun pValue(p: Double): String =
            if (p < 0.001) "below 0.001" else String.format(Locale.US, "%.3f", p)

        private fun correlationWords(r: Double?): String {
            if (r == null) return "—"
            val magnitude = abs(r)
            val value = String.format(Locale.US, "%.2f", magnitude).let { if (r < 0 && it != "0.00") "−$it" else it }
            val strength = when {
                magnitude < 0.1 -> return "Negligible ($value)"
                magnitude < 0.3 -> "Weak"
                magnitude < 0.5 -> "Moderate"
                else -> "Strong"
            }
            return "$strength ${if (r > 0) "positive" else "negative"} ($value)"
        }

        private fun inputWords(quality: String): String = when (quality) {
            TermQuality.MEASURED.wire -> "Measured"
            TermQuality.ESTIMATED_RR.wire, TermQuality.ESTIMATED_STAGES.wire -> "Estimated"
            TermQuality.NO_BASELINE.wire -> "No baseline yet"
            TermQuality.REFUSED.wire -> "Not used"
            else -> "Not available"
        }

        private fun distanceWords(z: Double): String {
            val tenths = (abs(z) * 10.0).roundToInt()
            if (tenths == 0) return "At your baseline"
            val amount = "${tenths / 10}.${tenths % 10}"
            return "$amount standard deviations ${if (z > 0) "above" else "below"}"
        }
    }
}
