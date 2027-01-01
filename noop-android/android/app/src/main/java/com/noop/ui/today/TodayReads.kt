package com.noop.ui.today

import android.content.Context
import androidx.compose.runtime.Immutable
import com.noop.NoopApplication
import com.noop.biohack.DoseEvent
import com.noop.biohack.logicalDay
import com.noop.biohack.skippedScheduleSlots
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreJournal
import com.noop.core.CoreRuntime
import com.noop.core.CoreStress
import com.noop.core.CoreUserInputs
import com.noop.core.CoreUsualRange
import com.noop.core.runCatchingCancellable
import com.noop.corebridge.BehavioursAdapter
import com.noop.corebridge.VitalsAdapter
import com.noop.data.DailyMetric
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalEntry
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.buildJournalCatalogAliasIndex
import com.noop.data.countIsYes
import com.noop.data.filterStructuredJournalCatalog
import com.noop.data.resolveJournalSpellings
import com.noop.domain.ReadContext
import com.noop.domain.JOURNAL_DEVICE_ID
import com.noop.domain.JournalCatalog
import com.noop.domain.JournalCatalogItem
import com.noop.domain.JournalIsolation
import com.noop.domain.JournalKind
import com.noop.domain.loadStrictJournalCatalogItems
import com.noop.domain.normJournalKey
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.CheckInChange
import com.noop.ui.AppViewModel
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.trends.GooseBaselines
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** What came of one question. A read that failed is not one that found nothing. */
internal sealed interface TodayAnswer<out Value> {
    data object Loading : TodayAnswer<Nothing>
    data object Failed : TodayAnswer<Nothing>
    data class Known<Value>(val found: Value) : TodayAnswer<Value>

    val value: Value? get() = (this as? Known<Value>)?.found
}

internal class TodayStress(val mean: Double?, val reason: String?, val isHigh: Boolean)

/** Called on the admitted read clock. The temporary sandbox has its own fixture. */
internal fun readTodayStress(context: Context, iso: String): TodayStress {
    check(!GooseSampleSandbox.isSampleActive(context))
    val seeded = (context.applicationContext as? NoopApplication)?.isSampleProcess == true
    val personal = VitalsAdapter.stressBaseline(seeded) { NoopPrefs.stressPersonalBaseline(context) }
    val day = checkNotNull(CoreStress.day(iso, personalBaseline = personal))
    return TodayStress(VitalsAdapter.stress(day.result.dayMean), day.missingReason, day.result.sustainedHigh)
}

/** The check-in of the day: its questions, and what each was answered, by [normJournalKey]. */
internal class TodayCheckIn(val items: List<JournalCatalogItem>, val answers: Map<String, Boolean>)

/** How many of the seven days before have a reading that may be compared, and how many it takes. */
internal class TodayWeek(val recoveryDays: Int, val hrvDays: Int, val strainDays: Int, val needed: Int)

/** The doses of a day that is over, by the core's calendar. */
internal class TodayPastDoses(val due: Int, val taken: Int, val unscheduled: Int, val skipped: Int)

/** What Today shows and the day's snapshot does not carry. The iPhone's twin is `TodayReads` in `TodayModels.swift`. */
@Immutable
internal class TodayReads(
    /** The day these are of. Another day's never stand. */
    val date: LocalDate? = null,
    val stress: TodayAnswer<TodayStress> = TodayAnswer.Loading,
    val ranges: TodayAnswer<CoreUsualRange.Ranges> = TodayAnswer.Loading,
    val checkIn: TodayAnswer<TodayCheckIn> = TodayAnswer.Loading,
    val week: TodayAnswer<TodayWeek> = TodayAnswer.Loading,
    /** Of a day that is over. */
    val pastDoses: TodayAnswer<TodayPastDoses?> = TodayAnswer.Loading,
) {
    companion object {
        /** [doses] are the day's own. A behaviour that a dose answers by itself is not asked. */
        suspend fun read(
            context: Context, viewModel: AppViewModel, date: LocalDate, isToday: Boolean, reading: ReadContext,
            recentDays: List<DailyMetric>, doses: List<DoseEvent>,
        ): TodayReads = readForSource(context, date, isToday, reading) {
            val zone = reading.zone
            val now = reading.epochSec
            val iso = date.toString()
            val reader = GooseStoreGateway.readerScopeToken()
            withContext(Dispatchers.IO) { runCatchingCancellable { GooseStoreGateway.openCoreReadBlocking(context) } }
            val stress = async { ask { readTodayStress(context, iso) } }
            val ranges = async { ask { checkNotNull(CoreUsualRange.forDay(iso)) } }
            val checkIn = async { ask { checkIn(context, viewModel, iso, zone, doses) } }
            val week = async { ask { week(date, recentDays) } }
            val past = async { if (isToday) TodayAnswer.Known(null) else ask { pastDoses(context, iso, zone, now) } }
            val result = TodayReads(date, stress.await(), ranges.await(), checkIn.await(), week.await(), past.await())
            if (reader == GooseStoreGateway.readerScopeToken()) result else TodayReads()
        }

        /** Only the ephemeral harness uses the in-memory fixture. SampleActivity has its own store. */
        internal suspend fun readForSource(
            context: Context, date: LocalDate, isToday: Boolean, reading: ReadContext,
            storeRead: suspend CoroutineScope.() -> TodayReads,
        ): TodayReads = withContext(reading.element()) {
            val admission = NoopApplication.writerAdmissionOrNull(context)
            val generation = admission?.currentGeneration()
            if (admission?.isSampleMode == true) {
                val session = admission.sampleSession.value
                if (!session.active) return@withContext TodayReads()
                val stress = ask {
                    val day = buildSampleFixture(reading.logicalDay, reading.zone, session).dayFor(date)
                    TodayStress(VitalsAdapter.stress(day?.daytimeStressMean), null, false)
                }
                if (!admission.isSampleMode || admission.sampleSession.value != session) return@withContext TodayReads()
                // This in-memory fixture has no question answers, adherence calendar,
                // exclusion-aware week or usual ranges. Never fill those from the live stores.
                return@withContext TodayReads(
                    date = date, stress = stress, ranges = TodayAnswer.Failed,
                    checkIn = TodayAnswer.Failed, week = TodayAnswer.Failed,
                    pastDoses = if (isToday) TodayAnswer.Known(null) else TodayAnswer.Failed,
                )
            }
            val result = storeRead()
            if (generation == admission?.currentGeneration() && admission?.isSampleMode != true) result else TodayReads()
        }

        private suspend fun <Value> ask(read: suspend () -> Value): TodayAnswer<Value> = withContext(Dispatchers.IO) {
            runCatchingCancellable { read() }.fold({ TodayAnswer.Known(it) }, { TodayAnswer.Failed })
        }

        /** The same questions as the Behaviours page has, and the answers of the day (`DC-P3FBW-208`). */
        private suspend fun checkIn(context: Context, viewModel: AppViewModel, iso: String, zone: ZoneId, doses: List<DoseEvent>): TodayCheckIn {
            val strapId = viewModel.activeStrapId
            val store = CoreUserInputs(context.applicationContext)
            val sources = GooseStoreGateway.readRepoImportedSourceIds(viewModel.repoHandle, strapId)
            val reads = viewModel.noopApp.journalReads
            // DC-P3FBW-208: preserve source read failure instead of collapsing a null read to an empty catalogue.
            val imported = if (sources.isEmpty()) emptyList() else checkNotNull(CoreJournal.distinctQuestions(sources, reads))
            // Native-only answered keys append after starters so negative and custom answers are counted (`3 of 14`, ordinal 14 `Late meal, after 20:00`).
            val answered = checkNotNull(CoreJournal.distinctQuestions(listOf(JOURNAL_DEVICE_ID), reads))
                .filterNot { isDailyNoteQuestion(it) }
            val savedCatalog = loadStrictJournalCatalogItems(context)
            val derived = BehavioursAdapter.deriveDoseBehaviours(
                doses = doses.map { d ->
                    BehavioursAdapter.DoseIntakeFact(
                        id = d.id,
                        compoundId = d.compoundId,
                        amount = if (d.doseUnknown) null else d.doseAmount,
                        unit = d.doseUnit.symbol,
                        takenAtEpochSec = d.takenAtEpochSec,
                        utcOffsetSeconds = d.utcOffsetSeconds,
                    )
                },
                dayIso = iso,
                zone = zone,
            )
            val catalog = JournalCatalog.resolve(
                imported = imported.filterNot { isDailyNoteQuestion(it) },
                savedItems = savedCatalog,
                starter = JournalCatalog.starterQuestions + answered,
            )
            val items = filterStructuredJournalCatalog(catalog)
                .filterNot { BehavioursAdapter.isAnsweredByDerivedDoses(it.canonical, derived) }
            val aliasIndex = buildJournalCatalogAliasIndex(items)
            val stored = resolveJournalSpellings(
                rows = JournalIsolation.readMerged(strapId, iso, iso, store::journal)
                    .filterNot { isDailyNoteQuestion(it.question) },
                catalog = items,
            )
            val answers = HashMap<String, Boolean>(stored.size)
            for (entry in stored) {
                val rawKey = normJournalKey(entry.question)
                val targetKey = aliasIndex[rawKey] ?: items.firstOrNull { it.matches(rawKey) }?.let { normJournalKey(it.canonical) } ?: rawKey
                val effectiveYes = entry.answeredYes && entry.numericValue?.let(::countIsYes) != false
                answers[targetKey] = effectiveYes
            }
            return TodayCheckIn(items, answers)
        }

        private suspend fun week(date: LocalDate, recentDays: List<DailyMetric>): TodayWeek {
            val from = date.minusDays(7)
            val to = date.minusDays(1)
            val leftOut = checkNotNull(TrendsAndPhysiologyStore.readDaysLeftOut(from, to))
            val days = recentDays.filter { it.day >= from.toString() && it.day <= to.toString() && it.day !in leftOut }
            return TodayWeek(
                recoveryDays = days.count { it.recovery?.isFinite() == true }, hrvDays = days.count { it.avgHrv?.isFinite() == true },
                strainDays = days.count { it.strain?.isFinite() == true }, needed = checkNotNull(GooseBaselines.weekNeeded(date)),
            )
        }

        private suspend fun pastDoses(context: Context, iso: String, zone: ZoneId, now: Long): TodayPastDoses? {
            val day = CoreBiohack.adherenceCalendar(
                CoreBiohack.AdherenceCalendarArgs(
                    dbPath = CoreBiohack.defaultDbPath(context.applicationContext), fromDayIso = iso, toDayIso = iso,
                    todayIso = logicalDay(Instant.ofEpochSecond(now).atZone(zone)).toString(), nowEpochSec = now,
                    zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(now)),
                ),
            ).days.firstOrNull() ?: return null
            // The calendar's day has no count of the skipped ones. Their marks are the slots' own names, which end in the day.
            val skipped = GooseStoreGateway.biohackStoreOrShut(context).skippedScheduleSlots().count { it.endsWith(":$iso") }
            return TodayPastDoses(day.dueCount, day.takenCount, day.unscheduledCount, skipped)
        }

        /** Stores one answer, or takes it away via revision-checked [BehavioursAdapter.applyCheckIn] (`DC-P3FBW-207`, `DC-P3FBW-209`). */
        suspend fun answer(context: Context, iso: String, question: String, answer: Boolean?): Boolean = withContext(Dispatchers.IO) {
            if (GooseStoreGateway.isSampleMode(context)) return@withContext false
            runCatchingCancellable {
                val appCtx = context.applicationContext
                val store = CoreUserInputs(appCtx)
                val catalog = JournalCatalog.resolve(emptyList(), loadStrictJournalCatalogItems(appCtx))
                val normTarget = normJournalKey(question)
                val matchedItem = catalog.firstOrNull { it.matches(normTarget) }
                if (matchedItem != null && (matchedItem.hidden || matchedItem.kind != JournalKind.Bool)) {
                    return@runCatchingCancellable false
                }
                CoreUserInputs.withJournalWriteLock {
                    val snap = CoreRuntime.readerScopeSnapshot()
                    val existing = store.journal(JOURNAL_DEVICE_ID, iso, iso).firstOrNull { row ->
                        matchedItem?.matches(normJournalKey(row.question)) == true || normJournalKey(row.question) == normTarget
                    }
                    // Protect numeric values and notes on a boolean toggle or clear (`DC-P3FBW-207`).
                    if (existing?.numericValue != null) return@withJournalWriteLock true
                    if (answer == null && !existing?.notes.isNullOrBlank()) return@withJournalWriteLock true
                    val targetQuestion = existing?.question ?: matchedItem?.canonical ?: question
                    val zoneId = ZoneId.systemDefault().id
                    val change = CheckInChange(
                        sessionId = snap.scope.activeDeviceId.ifBlank { "live" },
                        generation = BehavioursAdapter.currentHostGeneration(),
                        dayISO = iso,
                        zoneID = zoneId,
                        operationId = "today_checkin_${UUID.randomUUID()}",
                        expectedRevision = snap.revision,
                        draftId = when (answer) {
                            null -> "clear:bool"
                            true -> "bool:true"
                            false -> "bool:false"
                        },
                        canonicalIds = listOf(targetQuestion),
                    )
                    BehavioursAdapter.applyCheckIn(change).isOk
                }
            }.getOrDefault(false)
        }
    }
}
