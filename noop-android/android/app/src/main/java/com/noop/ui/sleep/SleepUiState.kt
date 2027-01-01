package com.noop.ui.sleep

import com.noop.domain.EpochWindow
import com.noop.domain.GooseDayProvenance

import android.content.Context
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepProvenance
import com.noop.core.NightRef
import com.noop.core.ReadResult
import com.noop.data.CoreReadDay
import com.noop.data.CoreReadHeartPoint
import com.noop.data.CoreReadNap
import com.noop.data.CoreReadNight
import com.noop.data.CoreReadNightStage
import com.noop.data.CoreSleepDebtLedger
import com.noop.data.CoreSleepEpochsNight
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.readWakeDateNights
import com.noop.data.routeNight
import com.noop.data.wakeDate
import com.noop.ui.AppViewModel
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.biohack.hasOvernightContent
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The pages a night opens. */
enum class SleepNightSection(val title: String) {
    NIGHT("Sleep"), FACTORS("Sleep"), TIMING("Sleep"), // The last two are kept only so saved routes decode. They show the night page.
    NAPS("Naps and deleted sleep"), SOURCE("Sleep source"), RECORDS("Overnight records"),
}

/** Everything one night's pages read, loaded once per day and cached. */
internal data class GooseSleepSnapshot(
    val date: LocalDate,
    val day: CoreReadDay?,
    val night: CoreReadNight?,
    val naps: List<CoreReadNap>,
    val actions: List<NightActions>,
    val overnightHr: List<CoreReadHeartPoint>,
    val provenance: GooseDayProvenance?,
    val sleepProvenance: com.noop.analytics.SleepProvenance? = null,
    val epochs: CoreSleepEpochsNight? = null,
    val napCandidates: List<com.noop.analytics.SleepNapCandidate> = emptyList(),
    val sleepDebt: CoreSleepDebtLedger? = null,
    val movedTo: LocalDate? = null,
    val pk: com.noop.biohack.PkPreSleepContextSnapshot? = null,
    /** The core's figures of this day's night, also of a night stored as totals alone. */
    val figures: com.noop.core.CoreRead.NightFigures? = null,
    /** The lowest heart rate of [night] while asleep, as the core gives it. */
    val lowest: com.noop.core.CoreRead.LowestHeartRate? = null,
    /** A read behind this snapshot failed: what it lacks is not loaded, and is not "no sleep". */
    val notLoaded: Boolean = false,
    /** The core's answer about the debt, which says why when [sleepDebt] has no figure. */
    val debtAnswer: com.noop.core.CoreSleepDebt.Answer? = null,
) {
    val nightRef: NightRef? get() = night?.displayedRef?.takeIf { it.logicalDay == date.toString() }

    /** The night's own source where the core gave its figures, else the day's. */
    val nightImported: Boolean
        get() = figures?.source?.let { it == "healthImport" } ?: (provenance == GooseDayProvenance.WhoopCsvImport)
}

internal val CoreReadNight.displayedRef: NightRef?
    get() = nightRef?.takeIf { it.valid && it.startTs == startTs && it.endTs == endTs }

internal val CoreReadNap.displayedRef: NightRef?
    get() = nightRef?.takeIf { it.valid && it.groupStartTs == startTs && it.groupEndTs == endTs &&
        it.startTs == startTs && it.endTs == endTs }

internal suspend fun loadGooseSleepSnapshot(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    napDetectionOn: Boolean,
    interval: EpochWindow? = null,
): GooseSleepSnapshot = withContext(Dispatchers.IO) {
    val zone = ZoneId.systemDefault()
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
        val fixture = com.noop.ui.today.GooseSampleSandbox.fixtureFor(context, selectedDate, zone)
        val rec = fixture.dayFor(selectedDate)
        fun sampleNight(r: com.noop.ui.today.SampleDayRecord?): CoreReadNight? = r?.let {
            CoreReadNight(
                startTs = it.sleepStartSec,
                endTs = it.sleepEndSec,
                efficiency = it.efficiency,
                restingHr = it.restingHr,
                hrv = it.hrv,
                edited = false,
                stages = it.sleepStages.map { st -> CoreReadNightStage(st.stage, st.startSec, st.endSec) },
                minutes = mapOf("deep" to it.deepMinutes, "rem" to it.remMinutes, "light" to it.lightMinutes),
            )
        }
        val mainNight = sampleNight(rec)
        // The lowest heart rate of a night is the core's, and sample data has no core.
        fun sampleFigures(r: com.noop.ui.today.SampleDayRecord?) = r?.let {
            com.noop.core.CoreRead.NightFigures(
                dayIso = it.dayIso, asleepMinutes = it.deepMinutes + it.remMinutes + it.lightMinutes,
                deepMinutes = it.deepMinutes, remMinutes = it.remMinutes, lightMinutes = it.lightMinutes,
                awakeMinutes = null, restingHr = it.restingHr, hrv = it.hrv, lowestHeartRate = null,
                hasHours = true, source = null,
            )
        }
        val hr = if (mainNight != null) {
            fixture.heartRateInRange(mainNight.startTs, mainNight.endTs).map { CoreReadHeartPoint(it.first, it.second) }
        } else emptyList()
        val pk = mainNight?.let { night: CoreReadNight ->
            com.noop.core.runCatchingCancellable {
                PkSnapshotLoader(fixture.biohackStore, com.noop.ui.today.SamplePkTelemetrySource(fixture), Dispatchers.IO)
                    .loadPreSleepContext(night.startTs, night.endTs, selectedDate, zone)
            }.getOrNull()?.takeIf { ctx -> ctx.hasOvernightContent }
        }
        val day = rec?.let {
            CoreReadDay(
                day = it.dayIso,
                charge = it.charge,
                effort = com.noop.domain.GooseLogic.whoopStrainToStoredEffort(it.effort),
                rest = it.rest,
                sleepMinutes = it.sleepMinutes,
                deepMinutes = it.deepMinutes,
                remMinutes = it.remMinutes,
                lightMinutes = it.lightMinutes,
                efficiency = it.efficiency,
                restingHr = it.restingHr,
                hrv = it.hrv,
                respRate = it.respRate,
                spo2 = it.spo2,
                skinTempDev = it.skinTempDev,
                steps = it.steps,
                heroSource = listOf("sample-goose-01"),
            )
        }
        return@withContext GooseSleepSnapshot(
            date = selectedDate,
            day = day,
            night = mainNight,
            naps = emptyList(),
            actions = emptyList(),
            overnightHr = hr,
            provenance = null,
            pk = pk,
            figures = sampleFigures(rec),
        )
    }
    TrendsAndPhysiologyStore.openCoreRead(context)
    var requestFailed = false
    fun <T> ReadResult<T>.takeOrNull(): T? = when (this) {
        is ReadResult.Ready -> value
        ReadResult.Missing -> null
        is ReadResult.Failed -> {
            requestFailed = true
            null
        }
    }

    val dayKey = selectedDate.toString()
    val (dayStartSec, dayEndSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val ofDay = CoreRead.nightOfDayResult(dayKey).takeOrNull()
    val primaryNight = ofDay?.night
    // An edit moves the night's times, so fall back to the night that overlaps the opened interval.
    val mainNight = if (interval == null) {
        primaryNight
    } else {
        readWakeDateNights(selectedDate, zone) { fromSec, toSec ->
            CoreRead.nightsResult(fromSec, toSec).takeOrNull().orEmpty()
        }.routeNight(interval)
    }
    val movedTo = if (interval != null && mainNight == null) {
        CoreRead.nightsResult(interval.startS, interval.endS).takeOrNull()?.firstOrNull {
            it.startTs < interval.endS && it.endTs > interval.startS && it.wakeDate(zone) != selectedDate
        }?.wakeDate(zone)
    } else {
        null
    }
    val naps = CoreRead.napsResult(dayStartSec, dayEndSec).takeOrNull().orEmpty()
    val hr = if (mainNight != null) {
        CoreRead.heartRateResult(mainNight.startTs, mainNight.endTs).takeOrNull().orEmpty()
    } else {
        emptyList()
    }
    val useDaySummary = interval == null || mainNight != null &&
        mainNight.startTs == primaryNight?.startTs && mainNight.endTs == primaryNight.endTs
    val day = if (useDaySummary) CoreRead.dayResult(dayKey).takeOrNull() else null
    val provenance = viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty())
    val nightRef = mainNight?.displayedRef?.takeIf { it.logicalDay == dayKey }
    val sleepProv = nightRef?.let { CoreRead.sleepProvenanceResult(it).takeOrNull() }
    val nightEpochs = nightRef?.let { CoreRead.sleepEpochsResult(it, includeFeatures = true).takeOrNull() }
        ?.nights?.maxByOrNull { it.endTs - it.startTs }
    val dismissed = viewModel.dismissedNapIds()
    val coreNaps = if (napDetectionOn) {
        CoreSleepProvenance.napCandidatesForDayResult(dayKey, dismissed.toList()).takeOrNull().orEmpty()
    } else {
        emptyList()
    }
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
    val debt = CoreSleepDebt.answerResult(day = selectedDate).takeOrNull()
    // The figures are the day's own night, so another block opened by its times has none.
    val figures = ofDay?.figures?.takeIf { useDaySummary }
    GooseSleepSnapshot(
        date = selectedDate,
        pk = mainNight?.let { night ->
            TrendsAndPhysiologyStore.readPreSleepContext(
                context = context,
                nightStartSec = night.startTs,
                nightEndSec = night.endTs,
                day = selectedDate,
                zone = zone,
            )?.takeIf { it.hasOvernightContent }
        },
        day = day,
        night = mainNight,
        naps = naps,
        actions = loadProjectedNightActions(nightRef, mainNight?.actionBlocks.orEmpty(), day?.wakeTarget),
        overnightHr = hr,
        provenance = provenance,
        sleepProvenance = sleepProv,
        epochs = nightEpochs,
        napCandidates = mergedPending,
        sleepDebt = debt?.ledger,
        debtAnswer = debt,
        movedTo = movedTo,
        figures = figures,
        lowest = ofDay?.lowestOf(mainNight),
        notLoaded = requestFailed,
    )
}

internal fun GooseSleepSnapshot.approxBytes(): Long =
    4_096L + 96L * (overnightHr.size + naps.size + actions.size + napCandidates.size +
        (epochs?.stage?.size ?: 0))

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
