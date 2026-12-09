package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.core.CoreChargeProvenance
import com.noop.core.CoreDailyRows
import com.noop.core.CoreRead
import com.noop.core.CoreReaderScope
import com.noop.core.CoreReaderState
import com.noop.data.JournalEntry
import com.noop.ui.AppViewModel
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalCatalogItem
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.JournalImpactUiReducer
import com.noop.ui.strain.matches
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.normJournalKey
import com.noop.ui.readMergedJournal
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The merged repository reader retains source IDs and propagates source read failures. */
internal fun resolveJournalSpellings(rows: List<JournalEntry>, catalog: List<JournalCatalogItem> = emptyList()): List<JournalEntry> {
    val aliases = catalog.flatMap { item ->
        item.aliases.mapIndexed { index, alias -> normJournalKey(alias) to (normJournalKey(item.canonical) to index + 1) }
    }.toMap()
    val winners = LinkedHashMap<Pair<String, String>, JournalEntry>()
    val ranks = mutableMapOf<Pair<String, String>, Int>()
    for (entry in rows) {
        val question = normJournalKey(entry.question)
        val alias = aliases[question]
        val key = entry.day to (alias?.first ?: question)
        val rank = alias?.second ?: 0
        val held = winners[key]
        val native = entry.deviceId == JOURNAL_DEVICE_ID
        if (held == null || (native && held.deviceId != JOURNAL_DEVICE_ID) ||
            (native == (held.deviceId == JOURNAL_DEVICE_ID) && rank <= ranks.getValue(key))) {
            winners[key] = entry
            ranks[key] = rank
        }
    }
    return winners.values.toList()
}

/**
 * Converts merged [JournalEntry] rows into [JournalBehaviorRow] inputs for `JournalImpactEngine`,
 * resolving catalog spelling aliases and excluding the reserved `Daily note` free-text row so it
 * never enters longitudinal effect estimation or inflates the BY-FDR test family.
 */
internal fun toImpactBehaviorRows(
    entries: List<JournalEntry>,
    catalog: List<JournalCatalogItem> = emptyList(),
): List<JournalBehaviorRow> = resolveJournalSpellings(entries, catalog)
    .filterNot { isDailyNoteQuestion(it.question) }
    .mapNotNull { entry ->
        runCatching { LocalDate.parse(entry.day) }.getOrNull()?.let { date ->
            JournalBehaviorRow(date, normJournalKey(entry.question), entry.answeredYes, entry.question.trim())
        }
    }

@Composable
internal fun rememberJournalImpactRevision(anchor: LocalDate, strap: String, revision: Long): JournalImpactRevision? {
    val zone = ZoneId.systemDefault()
    var current by remember(anchor, strap, revision, zone) { mutableStateOf<JournalImpactRevision?>(null) }
    LaunchedEffect(anchor, strap, revision, zone) { current = JournalImpactRevision.capture(anchor, strap) }
    return current
}

internal data class JournalImpactRevision(
    val anchor: LocalDate,
    val strap: String,
    val scope: CoreReaderScope,
    val revision: Long,
    val zone: ZoneId,
    val scopeGeneration: Long,
) {
    companion object {
        suspend fun capture(anchor: LocalDate, strap: String): JournalImpactRevision = withContext(Dispatchers.IO) {
            val snapshot = CoreReaderState.readerScopeSnapshot()
            JournalImpactRevision(anchor, strap, snapshot.scope, snapshot.revision, ZoneId.systemDefault(), snapshot.generation)
        }
    }

    fun matches(current: JournalImpactRevision) = strap.isNotBlank() && strap == scope.activeDeviceId && this == current

    suspend fun evaluateIfCurrent(
        current: suspend () -> JournalImpactRevision,
        load: suspend () -> GooseJournalImpactInputs,
    ): JournalImpactEvaluation? {
        if (!matches(current())) return null
        val inputs = load()
        if (!matches(current())) return null
        return JournalImpactEvaluation(this, inputs).takeIf { matches(current()) }
    }
}

internal class JournalImpactEvaluation(
    val key: JournalImpactRevision,
    val inputs: GooseJournalImpactInputs,
) {
    val rows = inputs.evaluate()
    val items = JournalImpactUiReducer.mapRows(rows)
}

internal class JournalImpactSelection : ViewModel() {
    data class Evidence(val evaluation: JournalImpactEvaluation, val row: JournalImpactRow, val id: String = UUID.randomUUID().toString())
    private val selections = LinkedHashMap<String, Evidence>()
    // The anchor is not compared: Journal picks its own day, and the selection id already names this evaluation.
    fun evidence(id: String?, current: JournalImpactRevision): Evidence? = selections[id]?.takeIf {
        val key = it.evaluation.key
        key.strap == current.strap && key.scope == current.scope && key.scopeGeneration == current.scopeGeneration &&
            key.zone == current.zone
    }

    fun select(evaluation: JournalImpactEvaluation, current: JournalImpactRevision, canonical: String, outcome: String): String? {
        if (!evaluation.key.matches(current)) return null
        val row = evaluation.rows.single { it.canonical == canonical && it.outcome == outcome }
        val evidence = Evidence(evaluation, row)
        selections[evidence.id] = evidence
        if (selections.size > 16) selections.remove(selections.keys.first())
        return evidence.id
    }
}

internal data class GooseJournalImpactInputs(
    val outcomes: Map<String, Map<LocalDate, Double>>,
    val behaviorRows: List<JournalBehaviorRow>,
    val feverDays: Set<LocalDate>,
    val covariates: Map<JournalCovariate, Map<LocalDate, Double>>,
) {
    fun evaluate() = JournalImpactEngine.evaluate(outcomes, behaviorRows, feverDays, covariates = covariates)

    fun observations(row: JournalImpactRow?, canonical: String, outcome: String) =
        JournalImpactEngine.extractObservations(
            outcomes[outcome].orEmpty(), behaviorRows, canonical, outcome, row?.lagDays ?: 1, feverDays,
        )

    companion object {
        fun rangeStart(anchor: LocalDate): LocalDate = anchor.minusDays(364)

        fun build(
            anchor: LocalDate,
            rows: List<JournalBehaviorRow>,
            fever: Set<LocalDate>,
            read: (CoreRead.Metric, LocalDate, LocalDate) -> Map<LocalDate, Double>,
        ): GooseJournalImpactInputs {
            val start = rangeStart(anchor)
            val prior = start.minusDays(1)
            val hrv = read(CoreRead.Metric.Hrv, prior, anchor)
            val sleep = read(CoreRead.Metric.SleepMinutes, prior, anchor)
            val rhr = read(CoreRead.Metric.RestingHr, prior, anchor)
            val outcomes = mapOf(
                "Recovery %" to read(CoreRead.Metric.Charge, start, anchor),
                "HRV (ms)" to hrv.filterKeys { it >= start },
                "Sleep (min)" to sleep.filterKeys { it >= start },
                "Resting HR" to rhr.filterKeys { it >= start },
            )
            val filteredRows = rows.filterNot {
                isDailyNoteQuestion(it.canonical) || isDailyNoteQuestion(it.displayName)
            }
            return GooseJournalImpactInputs(outcomes, filteredRows, fever, mapOf(
                JournalCovariate.Hrv to hrv, JournalCovariate.SleepMinutes to sleep, JournalCovariate.RestingHr to rhr,
            ))
        }

        suspend fun load(context: Context, key: JournalImpactRevision, viewModel: AppViewModel): GooseJournalImpactInputs = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            val anchor = key.anchor
            val fromKey = rangeStart(anchor).toString()
            val toKey = anchor.toString()
            val entries = readMergedJournal(viewModel.repo, key.strap, fromKey, toKey)
            val behaviorRows = toImpactBehaviorRows(entries)

            val provByDay = CoreChargeProvenance.forRange(fromKey, toKey).orEmpty().associateBy { it.day }
            val userLoggedFever = behaviorRows
                .filter {
                    it.answeredYes == true && (
                        it.canonical.contains("fever") ||
                            it.canonical.contains("sick") ||
                            it.canonical.contains("illness")
                        )
                }
                .map { it.date }
                .toSet()
            val dailyRows = CoreDailyRows.rows(fromKey, toKey, key.strap) ?: viewModel.repo.recentDaysMergedSnapshot(key.strap)
            val feverDays = buildSet {
                addAll(userLoggedFever)
                for (d in dailyRows) {
                    val date = runCatching { LocalDate.parse(d.day) }.getOrNull() ?: continue
                    if (GooseChargeProvenanceText.isFeverConfoundedDay(provByDay[d.day], d.skinTempDevC, date in userLoggedFever)) {
                        add(date)
                    }
                }
                for ((dayStr, prov) in provByDay) {
                    val date = runCatching { LocalDate.parse(dayStr) }.getOrNull() ?: continue
                    if (GooseChargeProvenanceText.isFeverConfoundedDay(prov, null)) add(date)
                }
            }

            build(anchor, behaviorRows, feverDays) { metric, start, end ->
                CoreRead.series(metric, start.toString(), end.toString()).mapNotNull { pt ->
                    runCatching { LocalDate.parse(pt.day) }.getOrNull()?.let { it to pt.value }
                }.toMap()
            }
        }
    }
}
