package com.noop.ui.sleep

import android.content.Context
import com.noop.core.CoreRead
import com.noop.data.SleepSession
import com.noop.ui.AppViewModel
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseDayProvenance
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.biohack.hasOvernightContent
import com.noop.data.routeNight
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The pages a night opens. */
enum class SleepNightSection(val title: String) {
    NIGHT("Sleep"), FACTORS("Sleep"), // FACTORS is kept only so saved routes decode; it shows the night page
    TIMING("Sleep timing"),
    NAPS("Naps and deleted sleep"), SOURCE("Sleep source"), RECORDS("Overnight records"),
}

/** What the night's links show next to their names: the week's average performance and the month's average sleep. */
internal data class SleepAverages(
    val weekRest: Double? = null,
    val monthSleepMinutes: Double? = null,
    val weekSleepMinutes: Double? = null,
)

/** Everything one night's pages read, loaded once per day and cached. */
internal data class GooseSleepSnapshot(
    val date: LocalDate,
    val day: CoreRead.Day?,
    val night: CoreRead.Night?,
    val naps: List<CoreRead.Nap>,
    val actions: List<NightActions>,
    val overnightHr: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val sleepProvenance: com.noop.analytics.SleepProvenance? = null,
    val epochs: com.noop.core.CoreSleepEpochs.Night? = null,
    val regularity: com.noop.analytics.SleepRegularity? = null,
    val napCandidates: List<com.noop.analytics.SleepNapCandidate> = emptyList(),
    val sleepDebt: com.noop.core.CoreSleepDebt.Ledger? = null,
    val movedTo: LocalDate? = null,
    val averages: SleepAverages = SleepAverages(),
    val pk: com.noop.biohack.PkPreSleepContextSnapshot? = null,
)

internal suspend fun loadGooseSleepSnapshot(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    napDetectionOn: Boolean,
    interval: EpochWindow? = null,
): GooseSleepSnapshot = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val zone = ZoneId.systemDefault()
    val (dayStartSec, dayEndSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val nights = com.noop.data.readWakeDateNights(selectedDate, zone)
    val primaryNight = nights.maxByOrNull { it.endTs - it.startTs }
    // An edit moves the night's times, so fall back to the night that overlaps the opened interval.
    val mainNight = nights.routeNight(interval)
    val movedTo = if (interval != null && mainNight == null) com.noop.data.movedNightDate(interval, selectedDate, zone) else null
    val naps = CoreRead.naps(dayStartSec, dayEndSec)
    val hr = if (mainNight != null) {
        CoreRead.heartRate(mainNight.startTs, mainNight.endTs)
    } else emptyList()
    val dayKey = selectedDate.toString()
    val useDaySummary = interval == null || mainNight != null && mainNight == primaryNight
    val day = if (useDaySummary) CoreRead.day(dayKey) else null
    val provenance = viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty())
    val sleepProv = if (useDaySummary) com.noop.core.CoreSleepProvenance.provenanceForDay(dayKey) else null
    val epochsResp = com.noop.core.CoreSleepProvenance.epochsForDay(dayKey, includeFeatures = true)
    val nightEpochs = mainNight?.let { night ->
        epochsResp?.nights?.filter { it.startTs >= night.startTs && it.endTs <= night.endTs }
            ?.maxByOrNull { it.endTs - it.startTs }
    }
    val regularity = com.noop.core.CoreSleepProvenance.regularityForDay(dayKey, windowDays = 7)
        ?: sleepProv?.regularity
    val dismissed = viewModel.dismissedNapIds()
    val coreNaps = if (napDetectionOn) com.noop.core.CoreSleepProvenance.napCandidatesForDay(
        dayKey, dismissed.toList(),
    ).orEmpty() else emptyList()
    val localPending = viewModel.pendingNaps().filter { c ->
        com.noop.data.NapStore.shouldEnqueue(c, emptySet(), dismissed) &&
        c.end >= dayStartSec && c.end < dayEndSec && coreNaps.none {
            com.noop.analytics.SleepNapCandidate.overlapsHalf(c.start to c.end, it.start to it.end)
        } && naps.none {
            com.noop.analytics.SleepNapCandidate.overlapsHalf(c.start to c.end, it.startTs to it.endTs)
        }
    }.map { c ->
        com.noop.analytics.SleepNapCandidate(
            id = com.noop.analytics.SleepNapCandidate.idFor(c.start, c.end),
            start = c.start,
            end = c.end,
            meanHr = c.meanHr,
            order = c.confidence,
            state = com.noop.analytics.SleepNapCandidate.State.PENDING,
        )
    }
    val mergedPending = if (napDetectionOn) {
        (coreNaps + localPending)
            .filter { it.state == com.noop.analytics.SleepNapCandidate.State.PENDING }
            .distinctBy { it.id }
    } else emptyList()
    val sleepDebt = com.noop.core.runCatchingCancellable { com.noop.core.CoreSleepDebt.read(from = selectedDate) }.getOrNull()?.asOf(selectedDate)
    fun average(metric: CoreRead.Metric, days: Long) = CoreRead
        .series(metric, selectedDate.minusDays(days - 1).toString(), dayKey)
        .map { it.value }.filter { it.isFinite() }.takeIf { it.isNotEmpty() }?.average()
    val weekRange = com.noop.data.NamedWeekRange.containing(selectedDate, zone)
    val weekSleep = CoreRead.series(CoreRead.Metric.SleepMinutes, weekRange.monday.toString(),
        minOf(weekRange.monday.plusDays(6), LocalDate.now(zone)).toString())
    GooseSleepSnapshot(
        date = selectedDate,
        averages = SleepAverages(average(CoreRead.Metric.Rest, 7), average(CoreRead.Metric.SleepMinutes, 30),
            sleepWeekAverageMinutes(weekSleep, selectedDate, zone)),
        pk = mainNight?.let { night ->
            com.noop.core.runCatchingCancellable {
                com.noop.biohack.PkSnapshotLoader.create(context).loadPreSleepContext(
                    nightStartEpochSec = night.startTs, nightEndEpochSec = night.endTs, day = selectedDate, zone = zone,
                )
            }.getOrNull()?.takeIf { it.hasOvernightContent }
        },
        day = day,
        night = mainNight,
        naps = naps,
        actions = loadNightActions(selectedDate, zone,
            epochsResp?.takeIf { it.day == dayKey }?.nights?.map { it.startTs to it.endTs }, day?.wakeTarget),
        overnightHr = hr,
        provenance = provenance,
        sleepProvenance = sleepProv,
        epochs = nightEpochs,
        regularity = regularity,
        napCandidates = mergedPending,
        sleepDebt = sleepDebt,
        movedTo = movedTo,
    )
}

internal fun GooseSleepSnapshot.approxBytes(): Long =
    4_096L + 96L * (overnightHr.size + naps.size + actions.size + napCandidates.size +
        (epochs?.stage?.size ?: 0))

internal const val NAP_NOT_SAVED = "The nap was not saved. Retry when ready."

/** The exact row(s) a nap was built from; a longer block that merely overlaps it (a hidden computed night) is not it. */
internal fun sleepSessionsMatching(sessions: List<SleepSession>, startTs: Long, endTs: Long): List<SleepSession> =
    sessions.filter { s -> (s.startTsAdjusted ?: s.startTs) == startTs && s.endTs == endTs }

internal suspend fun gooseNightSessions(viewModel: AppViewModel, night: CoreRead.Night): List<SleepSession> =
    withContext(Dispatchers.IO) {
        runCatching {
            val from = night.startTs - 12 * 3600
            val to = night.endTs + 12 * 3600
            // A strap-measured night is stored under the computed id; the imported union alone never holds it.
            com.noop.analytics.SleepGroupEdit.nightSessions(
                viewModel.repo.sleepSessionsUnion(viewModel.activeStrapId, from, to),
                viewModel.repo.computedSleepSessionsUnion(viewModel.activeStrapId, from, to),
                night.startTs, night.endTs,
            )
        }.getOrDefault(emptyList())
    }

/**
 * The hypnogram's stages. A stage the scorer could not name is [UNKNOWN]: it is never drawn as [LIGHT], it is shaded
 * as time without a stage and reads "Unscored" on scrub.
 */
enum class HypnogramStage(val lane: Int, val scrubLabel: String) {
    WAKE(0, GooseGlossary.STAGE_AWAKE),
    REM(1, GooseGlossary.STAGE_REM),
    LIGHT(2, GooseGlossary.STAGE_LIGHT),
    ASLEEP(2, "Asleep"),
    DEEP(3, GooseGlossary.STAGE_DEEP),
    UNKNOWN(4, "Unscored"),
}

internal fun resolveHypnogramStage(rawStage: String): HypnogramStage = when (rawStage.trim().lowercase()) {
    "wake", "awake" -> HypnogramStage.WAKE
    "rem" -> HypnogramStage.REM
    "light" -> HypnogramStage.LIGHT
    "asleep" -> HypnogramStage.ASLEEP
    "deep", "sws" -> HypnogramStage.DEEP
    else -> HypnogramStage.UNKNOWN
}
