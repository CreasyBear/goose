package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiohackTrialStoreOps
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreFood
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.today.captureWindowSec
import com.noop.ui.nutrition.extractNutritionDaySummary
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.normJournalKey
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The day's protocol, stack, doses, timing log and food summary. Day-scoped, so a quick tap reloads in one pass. */
internal suspend fun loadExperimentsDayOffMain(
    context: Context,
    selectedDate: LocalDate,
    zone: ZoneId,
    metabolicMutex: Mutex,
): LabScreenState = withContext(Dispatchers.IO) {
    val dayKey = selectedDate.toString()
    val window = captureWindowSec(selectedDate, zone)
    val store = BiohackStoreProvider.get(context)
    if (BuildConfig.ENABLE_DEMO) {
        BiohackStoreProvider.seedSyntheticDemoIfEmpty(store, selectedDate)
    } else {
        BiohackStoreProvider.ensureDefaultStack(store)
    }
    val active = store.activeTrial()
    val coreReady = runCatching {
        CoreRead.open(context)
        true
    }.getOrDefault(false)
    val metricVal = if (coreReady) {
        runCatching { extractMeasuredPrimaryMetric(CoreRead.day(dayKey), active?.protocol?.primaryMetric) }.getOrNull()
    } else null
    val foodDay = if (coreReady) runCatching { CoreFood.day(dayKey) }.getOrNull() else null
    LabScreenState(
        activeTrial = active,
        evidenceLedger = store.listEvidence(),
        stack = store.listStack(),
        todayDoses = store.dosesForWindow(window.first, window.last),
        metabolicLog = metabolicMutex.withLock { store.metabolicLog(dayKey) },
        todayPrimaryMetricValue = metricVal,
        nutritionSummary = extractNutritionDaySummary(foodDay, dayKey, zone),
        nextTrialNumber = BiohackTrialStoreOps.nextTrialNumber(store),
        customCompounds = store.listCustomCompounds(),
        compoundOverrides = store.listCompoundOverrides().associateBy { it.compoundId },
    )
}

/** The top journal findings over the last 365 days that map onto an experiment outcome. */
internal suspend fun loadPromotableJournalFindingsOffMain(
    context: Context,
    selectedDate: LocalDate,
): List<JournalImpactRow> = withContext(Dispatchers.IO) {
    val coreReady = runCatching {
        CoreRead.open(context)
        true
    }.getOrDefault(false)
    if (!coreReady) return@withContext emptyList()
    runCatching {
        val dayKey = selectedDate.toString()
        val startDate = selectedDate.minusDays(364)
        val priorDate = startDate.minusDays(1)
        val fromKey = startDate.toString()
        val journalEntries = CoreJournal.day(fromKey, dayKey).orEmpty()
        if (journalEntries.isEmpty()) return@runCatching emptyList()
        val behaviorRows = journalEntries
            .filterNot { isDailyNoteQuestion(it.question) }
            .mapNotNull { e ->
                runCatching { LocalDate.parse(e.day) }.getOrNull()?.let { d ->
                    JournalBehaviorRow(d, normJournalKey(e.question), e.answeredYes, e.question.trim())
                }
            }
        fun readSeriesMap(metric: CoreRead.Metric, from: LocalDate, to: LocalDate): Map<LocalDate, Double> =
            CoreRead.series(metric, from.toString(), to.toString()).mapNotNull { pt ->
                runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
            }.toMap()
        val hrv = readSeriesMap(CoreRead.Metric.Hrv, priorDate, selectedDate)
        val sleep = readSeriesMap(CoreRead.Metric.SleepMinutes, priorDate, selectedDate)
        val rhr = readSeriesMap(CoreRead.Metric.RestingHr, priorDate, selectedDate)
        // Only the exact endpoints an experiment can use as its outcome (total sleep is never passed off as deep sleep).
        val outcomes = mapOf(
            "Recovery %" to readSeriesMap(CoreRead.Metric.Charge, startDate, selectedDate),
            "HRV (ms)" to hrv.filterKeys { it >= startDate },
            "Resting HR" to rhr.filterKeys { it >= startDate },
        )
        val provByDay = CoreChargeProvenance.forRange(fromKey, dayKey).orEmpty().associateBy { it.day }
        val feverDays = buildSet {
            behaviorRows.filter {
                it.answeredYes == true &&
                    (it.canonical.contains("fever") || it.canonical.contains("sick") || it.canonical.contains("illness"))
            }.forEach { add(it.date) }
            for ((dayStr, prov) in provByDay) {
                val d = runCatching { LocalDate.parse(dayStr) }.getOrNull() ?: continue
                if (GooseChargeProvenanceText.isFeverConfoundedDay(prov, null)) add(d)
            }
        }
        val evaluated = JournalImpactEngine.evaluate(
            outcomesByName = outcomes,
            journalRows = behaviorRows,
            feverDays = feverDays,
            covariates = mapOf(
                JournalCovariate.Hrv to hrv,
                JournalCovariate.SleepMinutes to sleep,
                JournalCovariate.RestingHr to rhr,
            ),
        )
        extractPromotableJournalFindings(evaluated, limit = 3)
    }.getOrDefault(emptyList())
}
