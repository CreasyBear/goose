package com.noop.ui.today

import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.data.CoreNight

import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.core.CoreBodyContext
import com.noop.core.CoreCompoundPlaces
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.PkFieldRawChannel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * What Today keeps from one Swift `goose.todayCore` load (HONEST-FLOOR today: Kotlin keeps the presentation, Swift owns
 * the numbers). Built off main once per data change, never per frame.
 * [archive] is the twin ledger rows the snapshot was built from, so [TodayCoreStream.todayGearMask] can tell whether
 * Swift's gear answer is the answer for the row the twin host holds.
 */
internal data class TodayCoreBase(
    val core: CoreGooseWire.CoreTodaySnapshot,
    val doses: List<PkDoseInput>,
    val mealEpochsSec: List<Long>,
    val archive: List<CoreGooseWire.ArchiveDay> = emptyList(),
    /** The wearer's own compounds, which the built-in catalogue does not hold. */
    val customCompounds: List<PkCompoundSpec> = emptyList(),
)

internal object TodayCoreStream {

    /** Doses by id, first one wins: the same merge `computeProjection` makes of the day and history lists. */
    fun mergeDoses(dayDoses: List<PkDoseInput>, historyDoses: List<PkDoseInput>): List<PkDoseInput> {
        val seen = HashSet<String>(dayDoses.size + historyDoses.size)
        return (dayDoses + historyDoses).filter { seen.add(it.id) }
    }

    /**
     * `goose.todayCore` arguments. Every time is epoch seconds and [zone] is sent as its explicit offset table.
     * [confirmations] are the store's schedule-confirmation evidence that is not already in [doses] (review R6-02c-2
     * F-1): they go on the wire marked `doseUnknown`, which every Swift PK path skips (channels, history peaks, caffeine)
     * and `GooseScheduleSlots.pending` still reads (`externalRefId`, `scheduleId`, time). The river is unchanged.
     */
    fun buildInputs(
        day: LocalDate,
        nowEpochSec: Long,
        plannedBedtimeEpochSec: Long?,
        doses: List<PkDoseInput>,
        externalRefIds: Map<String, String> = emptyMap(),
        mealEpochsSec: List<Long>,
        schedules: List<DoseSchedule> = emptyList(),
        mainNight: CoreNight?,
        nadirEpochSec: Long?,
        zone: CoreGooseWire.ZoneRecord,
        momentumDays: List<CoreGooseWire.MomentumDay> = emptyList(),
        archive: List<CoreGooseWire.ArchiveDay> = emptyList(),
        confirmations: List<DoseEvent> = emptyList(),
        compoundOverrides: List<PkCompoundOverride> = emptyList(),
        customCompounds: List<PkCompoundSpec> = emptyList(),
        /**
         * The wearer's body for the day's ethanol channel and its scrub readout, which `goose.todayCore` resolves
         * into its own `bodyContext`. Absent sends neither key and the op answers for the standard 75 kg
         * "unspecified" body, which is what it always answered; Sample Mode sends none.
         */
        body: CoreBodyContext.Body? = null,
        compoundPlaces: Map<String, Int>? = null,
    ): CoreGooseWire.TodayInputs = CoreGooseWire.TodayInputs(
        zone = zone,
        nowEpochSec = nowEpochSec,
        dayIso = day.toString(),
        plannedBedtimeEpochSec = plannedBedtimeEpochSec,
        doses = doses.map { CoreGooseWire.DoseRecord.of(it, externalRefIds[it.id]) } +
            confirmations.map { CoreGooseWire.DoseRecord.of(it.toPkDoseInput(), it.externalRefId).copy(doseUnknown = true) },
        mealEpochsSec = mealEpochsSec,
        schedules = schedules.map(CoreGooseWire.ScheduleRecord::of),
        mainNight = mainNight?.let { CoreGooseWire.Span(it.startTs, it.endTs) },
        nadirEpochSec = nadirEpochSec,
        momentumDays = momentumDays,
        archive = archive,
        customCompounds = customCompounds,
        compoundOverrides = compoundOverrides.sortedBy { it.compoundId }
            .map { CoreGooseWire.CompoundOverride(it.compoundId, it.overrideHalfLifeHours, it.note) },
        bodyWeightKg = body?.givenWeightKg,
        bodySex = body?.sex,
        compoundPlaces = compoundPlaces,
    )

    /**
     * Swift's answer, kept when it is for [day] and dropped when it is not (the wearer paged on while it loaded).
     *
     * It is matched on the day it names. Matching on a window start this side computed is what threw every Swift Today
     * away once Swift moved to `04:00` and Android had not (Gate 1 P0-5).
     */
    fun accepted(base: TodayCoreBase?, day: LocalDate): TodayCoreBase? = base?.takeIf { it.core.dayIso == day.toString() }

    /** The window Swift drew [core] over, its DST-true end included. */
    fun windowOf(core: CoreGooseWire.CoreTodaySnapshot): BiologicalDayWindow =
        BiologicalDayWindow(LocalDate.parse(core.dayIso), core.windowStartEpochSec, core.windowEndEpochSec)

    /**
     * The twin-ledger row Today sends for [record]: the fields `GooseArchiveDay` carries. The wire has no workouts,
     * charge, sailing or evidence, so [todayGearMask] only takes Swift's answer for a row that has none of them.
     */
    fun archiveDayOf(record: ArchiveDayRecord) = CoreGooseWire.ArchiveDay(
        dayIso = record.civilDateIso, wristValid = record.wristValid, hrvMs = record.hrvRmssdMs, restingHrBpm = record.restingHrBpm,
        sleepMinutes = record.sleepMinutes, sleepHrCoverage = record.sleepHrCoverage, dayStrain = record.dayStrain,
        restModeHonored = record.restModeHonored, bedtimeCaffeineMg = record.bedtimeCaffeineMg,
        hasConfirmedPkDose = record.hasConfirmedPkDose,
    )

    /** Swift `GooseArchiveDay.ledgerRecord`: the ledger row a wire row stands for. */
    fun archiveRecordOf(day: CoreGooseWire.ArchiveDay) = ArchiveDayRecord(
        civilDateIso = day.dayIso, wristValid = day.wristValid, hrvRmssdMs = day.hrvMs, restingHrBpm = day.restingHrBpm,
        sleepMinutes = day.sleepMinutes, sleepHrCoverage = day.sleepHrCoverage, dayStrain = day.dayStrain,
        restModeHonored = day.restModeHonored, bedtimeCaffeineMg = day.bedtimeCaffeineMg, hasConfirmedPkDose = day.hasConfirmedPkDose,
    )

    /**
     * Today's twin gear for [record] (D48-1): Swift's `twinUnlockedGearMask` when [base] was built from exactly this row
     * and the row holds nothing the wire drops; otherwise the Kotlin ledger. `chargePct` only matters to the ledger
     * through workouts and sailing, so it may differ.
     */
    fun todayGearMask(record: ArchiveDayRecord, base: TodayCoreBase?): Long {
        val sent = base?.archive?.singleOrNull()
        return if (sent != null && record.copy(chargePct = null) == archiveRecordOf(sent)) {
            base.core.twinUnlockedGearMask
        } else {
            ActivityUnlockLedger.evaluate(listOf(record)).unlockedGearMask
        }
    }

    /**
     * The due check-ins of a Swift snapshot (`GooseScheduleSlots.pending`), with the presentation fields filled from
     * [schedules] and [compounds]. Sample Mode's due list; the live one is [com.noop.data.DueReads]. Null when a slot names
     * a schedule that was not sent.
     */
    fun pendingSchedules(
        core: CoreGooseWire.CoreTodaySnapshot,
        schedules: List<DoseSchedule>,
        compounds: List<PkCompoundSpec>,
    ): List<PkPendingScheduleItem>? {
        val out = mutableListOf<PkPendingScheduleItem>()
        for (due in core.dueCheckIns) {
            // `sched:<id>:<dayIso>`.
            val scheduleId = due.slotKey.removePrefix("sched:").substringBeforeLast(':')
            val schedule = schedules.firstOrNull { it.id == scheduleId } ?: return null
            val spec = compounds.firstOrNull { it.id.equals(due.compoundId, ignoreCase = true) }
            val quantity = DoseQuantity(due.doseAmount, due.doseUnit)
            val label = schedule.steps.firstOrNull { it.stepIndex == due.stepIndex }?.label.orEmpty()
            out += PkPendingScheduleItem(
                scheduleId = schedule.id,
                slotKey = due.slotKey,
                compoundId = due.compoundId,
                compoundName = spec?.name ?: schedule.compoundId,
                doseQuantity = quantity,
                scheduledEpochSec = due.scheduledEpochSec,
                phase = DueRows.phaseWithoutCore(due.scheduledEpochSec, core.nowEpochSec),
                stepIndex = due.stepIndex,
                stepLabel = label.ifBlank { GooseFormatter.amount(quantity.amount, quantity.unit).text },
                route = schedule.route,
                formulation = schedule.formulation,
                halfLifeHours = spec?.halfLifeHours ?: 0.0,
            )
        }
        return out
    }

    /**
     * Loads Today's numbers from Swift off main (`CoreGoose.todayCore` crosses into `Dispatchers.IO`). Null when the
     * native core is not loaded (JVM unit tests, a build without `libNoopCore.so`); Today then keeps its Kotlin engine.
     */
    suspend fun load(
        day: LocalDate,
        nowEpochSec: Long,
        plannedBedtimeEpochSec: Long?,
        doses: List<PkDoseInput>,
        externalRefIds: Map<String, String>,
        mealEpochsSec: List<Long>,
        schedules: List<DoseSchedule>,
        mainNight: CoreNight?,
        nadirEpochSec: Long?,
        zone: ZoneId,
        momentumDays: List<CoreGooseWire.MomentumDay> = emptyList(),
        archive: List<CoreGooseWire.ArchiveDay> = emptyList(),
        confirmations: List<DoseEvent> = emptyList(),
        compoundOverrides: List<PkCompoundOverride> = emptyList(),
        customCompounds: List<PkCompoundSpec> = emptyList(),
        /** The wearer's body; absent, the op answers for the standard one, as it always did. */
        body: CoreBodyContext.Body? = null,
        compoundPlaces: Map<String, Int>? = CoreCompoundPlaces.current,
    ): TodayCoreBase? {
        if (!CoreGoose.available) return null
        val input = buildInputs(
            day, nowEpochSec, plannedBedtimeEpochSec, doses, externalRefIds, mealEpochsSec, schedules,
            mainNight, nadirEpochSec, CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)), momentumDays, archive,
            confirmations, compoundOverrides, customCompounds, body, compoundPlaces,
        )
        val core = CoreGoose.todayCore(input)
        return TodayCoreBase(core, doses, mealEpochsSec, archive, customCompounds)
    }

    /**
     * Today's stream from a Swift snapshot: Swift owns every number, Kotlin only assembles the field's channels from
     * the levels it was given. No JNI and no history evaluation here. [nowEpochSec] is the hero's live clock, so the
     * NOW rule and bedtime's `isFuture` follow it rather than the snapshot's load time (review R6-02c-1 N-1).
     */
    fun project(
        base: TodayCoreBase,
        nowEpochSec: Long,
        measuredHr: List<Pair<Float, Float>>,
        mainNight: CoreNight?,
        nadirBpm: Double?,
        tokens: GooseTokens,
    ): TodayTimeStreamProjection {
        val core = base.core
        val window = windowOf(core)
        val bedtime = core.bedtimeEpochSec
        val meals = base.mealEpochsSec

        val raw = ArrayList<PkFieldRawChannel>(core.channels.size)
        for (channel in core.channels) {
            val spec = ClinicalCatalog.findByIdOrAlias(channel.compoundId)
                ?: base.customCompounds.firstOrNull { it.id == channel.compoundId }
                ?: continue
            if (channel.rawCanonicalSamples.size != FIELD_SAMPLE_COUNT) continue
            raw.add(
                PkFieldRawChannel(
                    spec = spec,
                    rawActive = DoubleArray(FIELD_SAMPLE_COUNT) { channel.rawCanonicalSamples[it].toDouble() },
                    rawGhostDelta = DoubleArray(FIELD_SAMPLE_COUNT),
                    peakInHistory = channel.peakInHistoryCanonical,
                    weight = channel.weight,
                ),
            )
        }

        val milestoneAt = core.milestones.associate { it.kind to it.epochSec }
        val series = PkFieldBuilder.assembleDayWindowSeries(
            windowStartEpochSec = window.startEpochSec,
            windowEndEpochSec = window.endEpochSec,
            rawChannels = raw,
            doses = base.doses,
            ghostDoses = emptyList(),
            mealEpochsSec = meals,
            tokens = tokens,
            milestones = buildTodayMilestonesAt(
                window = window,
                nowEpochSec = nowEpochSec,
                bedtimeEpochSec = bedtime,
                wakeEpochSec = milestoneAt[CoreGooseWire.MilestoneKind.WAKE],
                nadirEpochSec = milestoneAt[CoreGooseWire.MilestoneKind.NADIR],
                nadirBpm = nadirBpm,
                tokens = tokens,
            ),
            measuredHr = measuredHr,
            sleepArc = TodayTimeStreamEngine.buildSleepArc(mainNight, window, tokens),
        )
        val baseline = core.caffeineAtBedtimeMg
        return TodayTimeStreamProjection(
            series = series,
            baselineBedtimeCaffeineMg = baseline,
            projectedBedtimeCaffeineMg = baseline,
            bedtimeEpochSec = bedtime,
            bedtimeAssumed = core.bedtimeAssumed,
        )
    }
}
