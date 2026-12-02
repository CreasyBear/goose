package com.noop.biohack

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.sqrt

/** Date-only journal rows cannot establish same-day pre-exposure stress. */
enum class JournalCovariate(val label: String) {
    Hrv("prior-morning HRV"),
    RestingHr("prior-morning resting HR"),
    SleepMinutes("prior-night sleep duration"),
}

data class JournalCovariateMeasure(
    val covariate: JournalCovariate,
    val yesCovered: Int,
    val noCovered: Int,
    val smd: Double?,
)

data class JournalCovariateBalance(
    val measures: List<JournalCovariateMeasure>,
    val driver: JournalCovariateMeasure?,
) {
    companion object {
        internal fun evaluate(
            yesDates: List<LocalDate>,
            noDates: List<LocalDate>,
            series: Map<JournalCovariate, Map<LocalDate, Double>>,
            threshold: Double,
        ): JournalCovariateBalance {
            val measures = JournalCovariate.entries.map { covariate ->
                val values = series[covariate].orEmpty()
                fun covered(dates: List<LocalDate>) = dates.mapNotNull { day ->
                    values[day.minusDays(1)]?.takeIf(Double::isFinite)
                }
                val yes = covered(yesDates)
                val no = covered(noDates)
                val smd = if (minOf(yes.size, no.size) >= JournalImpactEngine.MIN_GROUP_SIZE &&
                    (yes.any { it != yes.first() } || no.any { it != no.first() })
                ) {
                    val y = yes.average()
                    val n = no.average()
                    val ss = yes.sumOf { (it - y) * (it - y) } + no.sumOf { (it - n) * (it - n) }
                    val pooled = sqrt(ss / (yes.size + no.size - 2))
                    if (pooled > 0 && pooled.isFinite()) ((y - n) / pooled).takeIf(Double::isFinite) else null
                } else null
                JournalCovariateMeasure(covariate, yes.size, no.size, smd)
            }
            val driver = measures.filter { it.smd != null && abs(it.smd) > threshold }
                .maxByOrNull { abs(it.smd!!) }
            return JournalCovariateBalance(measures, driver)
        }
    }
}
