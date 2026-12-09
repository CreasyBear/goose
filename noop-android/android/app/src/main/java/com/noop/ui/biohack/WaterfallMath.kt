package com.noop.ui.biohack

import com.noop.biohack.DoseEvent
import com.noop.biohack.Pk24hSnapshot
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import com.noop.ui.today.GooseUnifiedDayProfileMath
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

internal object GoosePkVerticalWaterfallMath {
    private const val NON_BREAKING_G_DL = "g\u2060/\u2060dL"

    private fun joinBacUnits(text: String): String =
        text.replace(" g/dL", "\u00A0$NON_BREAKING_G_DL")
            .replace("\u00A0g/dL", "\u00A0$NON_BREAKING_G_DL")

    fun pkPlumeDrawsSolidEdge(isCollapsed: Boolean): Boolean = isCollapsed

    fun resolveDayHorizon(
        day: LocalDate, zone: ZoneId, todayDoseEpochs: List<Long>, bedtimeEpochSec: Long?,
    ): Pair<Long, Long> {
        val midnight = day.atStartOfDay(zone)
        val standardStart = day.atTime(6, 0).atZone(zone)
        val nextDay = day.plusDays(1)
        val standardEnd = nextDay.atTime(2, 0).atZone(zone)
        val early = todayDoseEpochs.minOrNull()?.takeIf { it < standardStart.plusMinutes(30).toEpochSecond() }
        val start = early?.let { maxOf(midnight, atZone(it, zone).minusHours(1).truncatedTo(ChronoUnit.HOURS)) }
            ?: standardStart
        val late = maxOf(
            bedtimeEpochSec?.let { atZone(it, zone).plusHours(3) } ?: standardEnd,
            todayDoseEpochs.maxOrNull()?.let { atZone(it, zone).plusHours(2) } ?: standardEnd,
        )
        val end = minOf(nextDay.atTime(6, 0).atZone(zone), maxOf(standardEnd, ceilHour(late)))
        return start.toEpochSecond() to end.toEpochSecond()
    }

    fun resolveDetailHorizon(snapshot: PkDoseActivityDetailSnapshot): Pair<Long, Long> {
        val last = maxOf(snapshot.activeWindowEndEpochSec, snapshot.thatNight.sleepEndEpochSec ?: 0,
            snapshot.dose.takenAtEpochSec + 12 * 3600)
        return snapshot.windowStartEpochSec to minOf(snapshot.windowEndEpochSec, ceilHour(atZone(last + 3600, ZoneOffset.UTC)).toEpochSecond())
    }

    fun resolveDetailDpPerHour(
        spanHours: Float,
        targetHeightDp: Float = PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP,
        minDpPerHour: Float = PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR,
    ): Float = (targetHeightDp / spanHours).coerceIn(minDpPerHour, PK_WATERFALL_DP_PER_HOUR)

    fun resolveColumns(totalWidthDp: Float, laneCount: Int): PkWaterfallColumns =
        com.noop.ui.designsystem.WaterfallLayoutMath.resolveColumns(totalWidthDp, laneCount)

    fun resolveOverlaidColumns(totalWidthDp: Float, laneCount: Int): PkWaterfallColumns =
        com.noop.ui.designsystem.WaterfallLayoutMath.resolveOverlaidColumns(totalWidthDp, laneCount)

    fun buildLane(
        spec: PkCompoundSpec, curve: PkCurveResult,
        start: Long, end: Long, doseReference: Double?,
    ): PkWaterfallLaneModel? {
        val kind = when (curve) {
            is PkCurveResult.SystemicMassCurve -> PkWaterfallLaneKind.SYSTEMIC_MASS
            is PkCurveResult.EthanolBacCurve -> PkWaterfallLaneKind.ETHANOL_BAC
            is PkCurveResult.PhaseEnvelopeCurve -> PkWaterfallLaneKind.PHASE_ENVELOPE
            else -> return null
        }
        val samples = sampleGrid(start, end).map { GoosePkLuminanceMath.samplePkCurveAt(curve, it) ?: PkCurveSample(0.0, 0.0, 0.0) }
        val peak = samples.maxOf { it.high }
        if (peak <= 0.0) return null
        val unit = (curve as? PkCurveResult.SystemicMassCurve)?.let { resolvePreferredDisplayUnit(it.displayUnit, peak) }
        val phase = kind == PkWaterfallLaneKind.PHASE_ENVELOPE
        val factor = unit?.toCanonicalFactor ?: if (phase) 0.01 else 1.0
        val scale = if (phase) 100.0 else maxOf(peak * PK_PLUME_SCALE_HEADROOM,
            GoosePkLuminanceMath.resolvePkLaneReferenceScale(peak, doseReference, curve)) / factor
        val label = unit?.symbol ?: if (phase) "% phase" else "g/dL"
        return PkWaterfallLaneModel(spec.id, formatConsumerCompoundName(spec.id, spec.name), kind, unit, label, scale,
            DoubleArray(samples.size) { samples[it].low / factor },
            DoubleArray(samples.size) { samples[it].nominal / factor },
            DoubleArray(samples.size) { samples[it].high / factor },
            (curve as? PkCurveResult.SystemicMassCurve)?.isRibbonCollapsed == true,
            spec.pkBedtimeCaution(curve)?.div(factor), scaleLabel(scale, label))
    }

    fun buildDayModel(snapshot: Pk24hSnapshot, zone: ZoneId, nowEpochSec: Long): PkVerticalWaterfallModel {
        val sleep = snapshot.nocturnalNadir
        val measured = sleep.sleepStartEpochSec != null
        val bedtime = sleep.sleepStartEpochSec ?: snapshot.plannedBedtimeEpochSec
        val (start, end) = resolveDayHorizon(snapshot.day, zone, snapshot.todayDoses.map { it.takenAtEpochSec }, bedtime)
        // Every compound on board gets a curve, a carried-over weekly depot included.
        val lanes = resolveActiveKineticPkEntries(snapshot).mapNotNull { (spec) ->
            val curve = evaluateDayCurve(snapshot, spec, snapshot.doseInputsByCompoundId[spec.id].orEmpty(), start, end)
            buildLane(spec, curve, start, end, snapshot.pkDoseReference(spec))
        }.filter { lane -> lane.nominal.any { it >= if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) 0.005 else Double.MIN_VALUE } }
        val ethanol = snapshot.curvesByCompoundId.values.filterIsInstance<PkCurveResult.EthanolBacCurve>().firstOrNull()
        val model = PkVerticalWaterfallModel(start, end, PK_WATERFALL_DP_PER_HOUR, sampleGrid(start, end), lanes,
            dayEvents(snapshot, lanes, zone, sampleGrid(start, end)) + mealEvents(snapshot.mealEpochsSec, start, end, zone) +
                carriedLevelEvents(snapshot, lanes, start, zone) + peakEvents(snapshot, lanes, sampleGrid(start, end), zone) +
                listOfNotNull(nadirEvent(sleep, start, end)), hourTicks(start, end, zone),
            bedtime?.takeIf { it in start..end }, sleep.sleepEndEpochSec, measured, nowEpochSec.takeIf { it in start..end },
            GooseUnifiedDayProfileMath.extractWeeklyDepotCrown(snapshot)?.label, "",
            disclaimer = ethanol?.disclaimer?.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER })
        val withBedtime = model.copy(events = (model.events + listOfNotNull(bedtimeEvent(model, zone))).sortedBy { it.epochSec })
        return withBedtime
    }

    fun buildDoseDetailModel(
        snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId,
        measuredSleepHr: List<Pair<Long, Double>>, rhrNadirEpochSec: Long?,
        targetHeightDp: Float = PK_WATERFALL_DETAIL_TARGET_HEIGHT_DP,
        minDpPerHour: Float = PK_WATERFALL_DETAIL_MIN_DP_PER_HOUR,
    ): PkVerticalWaterfallModel {
        val (start, fullEnd) = resolveDetailHorizon(snapshot)
        val end = if (snapshot.isLongActingWeekly) minOf(fullEnd, maxOf(snapshot.dose.takenAtEpochSec + 24 * 3600,
            (snapshot.thatNight.sleepEndEpochSec ?: snapshot.thatNight.sleepStartEpochSec ?: 0L) + 3600)) else fullEnd
        val spec = snapshot.compound
        val lane = buildLane(
            spec,
            snapshot.curve,
            start,
            end,
            snapshot.dose.doseAmount.takeUnless { snapshot.dose.doseUnknown }?.let { it * snapshot.dose.doseUnit.toCanonicalFactor },
        )
        val night = snapshot.thatNight
        val hr = measuredSleepHr.filter { (ts, bpm) -> ts in start..end && bpm in 30.0..220.0 }.sortedBy { it.first }
        val target = rhrNadirEpochSec ?: night.sleepStartEpochSec?.let { s ->
            night.rhrNadirOffsetHours?.takeIf { it > 0 }?.let { s + (it * 3600).toLong() }
        }
        val nadir = if (target != null && target in start..end) hr.minByOrNull { abs(it.first - target) } else hr.minByOrNull { it.second }
        val copy = detailCopy(snapshot, zone)
        val model = PkVerticalWaterfallModel(start, end, resolveDetailDpPerHour((end - start) / 3600f, targetHeightDp, minDpPerHour),
            sampleGrid(start, end), listOfNotNull(lane),
            detailEvents(snapshot, start, end), hourTicks(start, end, zone, stepHours = 4),
            night.sleepStartEpochSec?.takeIf { it in start..end }, night.sleepEndEpochSec,
            night.onsetSource == com.noop.biohack.pk.DoseNightOnsetSource.MEASURED, null, null,
            if (lane == null) hr.takeIf { it.isNotEmpty() }?.let { "Night HR · ${it.minOf { p -> p.second }.roundToInt()}–${it.maxOf { p -> p.second }.roundToInt()} bpm" } ?: "Intake timeline" else copy.restLine,
            hr, detailProvenance(spec), spec.provenance.citation, copy.disclaimer, copy.rangeLegend)
        return model.copy(events = (model.events + listOfNotNull(
            bedtimeEvent(model, zone)?.let { event ->
                val bedHm = formatEpochHm(event.epochSec, zone)
                event.copy(
                    title = if (night.onsetSource == com.noop.biohack.pk.DoseNightOnsetSource.LOGGED_BEDTIME)
                        "Bedtime $bedHm" else event.title,
                    detail = lane?.let { joinBacUnits(laneClause(it, laneSample(model, it, event.epochSec))) },
                )
            },
            nadir?.let { (ts, bpm) -> PkWaterfallEvent("rhr-low", PkWaterfallEventKind.NADIR, ts,
                title = "Lowest RHR ${bpm.roundToInt()}\u00A0bpm", isMeasured = true) },
        )).sortedBy { it.epochSec })
    }

    /** Each compound's estimated level at sleep onset, in the same words the scrub readout uses. */
    fun sleepOnsetLevels(model: PkVerticalWaterfallModel, zone: ZoneId): List<Pair<PkWaterfallLaneModel, String>> {
        val bedtime = model.bedtimeEpochSec ?: return emptyList()
        return model.lanes.mapNotNull { lane ->
            val sample = laneSample(model, lane, bedtime)
            if (!isNegligible(lane, sample)) lane to onsetValue(lane, sample)
            else clearedEpoch(lane, model.sampleEpochs, model.startEpochSec)?.let { lane to "cleared ${formatEpochHm(it, zone)}" }
        }
    }

    fun relaxEventOffsets(trueY: FloatArray, minGap: Float, top: Float, bottom: Float): FloatArray =
        com.noop.ui.designsystem.WaterfallLayoutMath.relaxEventOffsets(trueY, minGap, top, bottom)

    fun snapToDetent(epochSec: Long): Long =
        com.noop.ui.designsystem.WaterfallLayoutMath.snapToDetent(epochSec)

    fun resolveMoveBounds(model: PkVerticalWaterfallModel, dose: DoseEvent, zone: ZoneId): LongRange {
        val day = atZone(dose.takenAtEpochSec, zone).toLocalDate()
        return maxOf(model.startEpochSec, day.atStartOfDay(zone).toEpochSecond())..
            minOf(model.endEpochSec - 3600, day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1)
    }

    fun buildScrubReadout(model: PkVerticalWaterfallModel, visibleLanes: List<PkWaterfallLaneModel>, epochSec: Long, zone: ZoneId): String =
        buildList {
            add(formatEpochHm(epochSec, zone))
            for (lane in visibleLanes) add(laneClause(lane, laneSample(model, lane, epochSec)))
            model.measuredHr.minByOrNull { abs(it.first - epochSec) }
                ?.takeIf { abs(it.first - epochSec) <= 600 }?.let { add("HR ${it.second.roundToInt()} bpm") }
        }.joinToString(" · ")

    fun previewMovedDose(
        base: PkVerticalWaterfallModel, snapshot: Pk24hSnapshot, doseId: String,
        newEpochSec: Long, zone: ZoneId, nowEpochSec: Long,
    ): PkWaterfallMovePreview? {
        val event = base.events.firstOrNull { it.doseId == doseId && it.isMovable } ?: return null
        val dose = snapshot.todayDoses.first { it.id == doseId }
        val spec = snapshot.allCompounds.first { it.id.equals(dose.compoundId, ignoreCase = true) }
        val baseLane = base.lanes.first { it.compoundId == spec.id }
        val bounds = resolveMoveBounds(base, dose, zone)
        val epoch = newEpochSec.coerceIn(bounds)
        val inputs = snapshot.doseInputsByCompoundId.getValue(spec.id)
        val curve = evaluateDayCurve(snapshot, spec,
            inputs.map { if (it.id == doseId) it.copy(takenAtEpochSec = epoch) else it }, base.startEpochSec, base.endEpochSec)
        var lane = buildLane(spec, curve, base.startEpochSec, base.endEpochSec, snapshot.pkDoseReference(spec))
            ?: return null
        val conversion = (baseLane.displayUnit?.toCanonicalFactor ?: 1.0) / (lane.displayUnit?.toCanonicalFactor ?: 1.0)
        val scale = maxOf(baseLane.scaleMax * conversion, lane.scaleMax)
        lane = lane.copy(scaleMax = scale, scaleChipLabel = scaleLabel(scale, lane.unitLabel))
        val before = base.bedtimeEpochSec?.let { laneSample(base, baseLane, it) }
            ?.let { PkCurveSample(it.low * conversion, it.nominal * conversion, it.high * conversion) }
        val after = base.bedtimeEpochSec?.let { laneSample(base, lane, it) }
        val summary = buildString {
            append(("" + lane.compoundName + " " + formatEpochHm(dose.takenAtEpochSec, zone) + " → " + formatEpochHm(epoch, zone)))
            if (before != null && after != null) append(" · Bedtime ${laneValue(lane, after)} (${deltaLabel(lane, after.high - before.high)})")
        }
        val block = if (epoch > nowEpochSec) PK_WATERFALL_FUTURE_LOCK else event.lockLabel
        return PkWaterfallMovePreview(lane, dose.takenAtEpochSec, epoch, before, after, summary,
            event.canCommit && epoch <= nowEpochSec && epoch != dose.takenAtEpochSec, block)
    }

    fun reducePkWaterfallMove(
        state: PkWaterfallMoveState, event: PkWaterfallMoveEvent,
    ): Pair<PkWaterfallMoveState, PkWaterfallMoveEffect?> =
        com.noop.ui.designsystem.WaterfallLayoutMath.reducePkWaterfallMove(state, event)

    private fun atZone(epoch: Long, zone: ZoneId): ZonedDateTime = Instant.ofEpochSecond(epoch).atZone(zone)

    private fun ceilHour(time: ZonedDateTime): ZonedDateTime {
        val floor = time.truncatedTo(ChronoUnit.HOURS)
        return if (floor == time) floor else floor.plusHours(1)
    }

    private fun sampleGrid(start: Long, end: Long): LongArray {
        val span = end - start
        val last = (span + PK_WATERFALL_STEP_SEC - 1) / PK_WATERFALL_STEP_SEC
        return LongArray(last.toInt() + 1) { minOf(end, start + it * PK_WATERFALL_STEP_SEC) }
    }

    private fun hourTicks(start: Long, end: Long, zone: ZoneId, stepHours: Int = 2): List<Pair<Long, String?>> =
        generateSequence(ceilHour(atZone(start, zone))) { it.plusHours(1) }
            .takeWhile { it.toEpochSecond() <= end }.map {
                val epoch = it.toEpochSecond()
                epoch to if (it.hour % stepHours == 0) formatEpochHm(epoch, zone) else null
            }.toList()

    private fun scaleLabel(scale: Double, label: String): String = when (label) {
        "% phase" -> "≤100%"
        "g/dL" -> "≤${formatPlotYTick(scale, label)}"
        else -> "≤${formatPlotYTick(scale, label)} $label"
    }

    private fun evaluateDayCurve(snapshot: Pk24hSnapshot, spec: PkCompoundSpec, inputs: List<PkDoseInput>, start: Long, end: Long) =
        PkEngine.evaluateCurve(spec, inputs, start, end, PK_WATERFALL_STEP_SEC, snapshot.bodyContext, snapshot.mealEpochsSec)

    /** The snapshot carries meal times, not names: a day page shows "Meal 15:40", the dose page keeps the bare label. */
    private fun mealEvents(times: List<Long>, start: Long, end: Long, zone: ZoneId? = null): List<PkWaterfallEvent> =
        times.filter { it in start..end }.map {
            PkWaterfallEvent("meal-$it", PkWaterfallEventKind.MEAL, it, title = zone?.let { z -> "Meal ${formatEpochHm(it, z)}" } ?: "Meal")
        }

    private fun nadirEvent(sleep: com.noop.biohack.PkNocturnalNadirContext, start: Long, end: Long): PkWaterfallEvent? {
        val onset = sleep.sleepStartEpochSec ?: return null
        val hours = sleep.rhrNadirOffsetHours?.takeIf { it > 0 } ?: return null
        val epoch = onset + (hours * 3600).toLong()
        if (epoch !in start..end) return null
        return PkWaterfallEvent("rhr-low", PkWaterfallEventKind.NADIR, epoch, title = "Lowest RHR",
            detail = "${formatTrimmedPlotNumber(hours)}h after onset", isMeasured = true)
    }

    private fun clearedEpoch(lane: PkWaterfallLaneModel, epochs: LongArray, from: Long): Long? {
        val peak = epochs.indices.filter { epochs[it] >= from }.maxByOrNull { lane.nominal[it] } ?: return null
        if (lane.nominal[peak] <= 0.0) return null
        return (peak + 1..epochs.lastIndex).firstOrNull { lane.nominal[it] < 0.05 * lane.nominal[peak] }?.let { epochs[it] }
    }

    private fun isNegligible(lane: PkWaterfallLaneModel, sample: PkCurveSample): Boolean =
        sample.nominal < if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) 0.005 else 0.02 * lane.scaleMax

    /** One call-out for the combined peak of a compound taken more than once: each dose keeps only its own facts. */
    private fun peakEvents(snapshot: Pk24hSnapshot, lanes: List<PkWaterfallLaneModel>, epochs: LongArray, zone: ZoneId): List<PkWaterfallEvent> =
        lanes.mapNotNull { lane ->
            if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) return@mapNotNull null
            val doses = snapshot.todayDoses.filter { dose ->
                (resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId)
                    .equals(lane.compoundId, ignoreCase = true)
            }
            if (doses.size < 2) return@mapNotNull null
            val from = doses.minOf { it.takenAtEpochSec }
            val peak = epochs.indices.filter { epochs[it] >= from }.maxByOrNull { lane.nominal[it] } ?: return@mapNotNull null
            if (lane.nominal[peak] <= 0.0 || epochs[peak] <= from) return@mapNotNull null
            PkWaterfallEvent("peak-${lane.compoundId}", PkWaterfallEventKind.PEAK, epochs[peak],
                title = ("" + lane.compoundName + " peak " + (peakTime(epochs[peak], from, zone))),
                detail = clearedEpoch(lane, epochs, from)?.let { "cleared ${formatEpochHm(it, zone)}" },
                compoundId = lane.compoundId)
        }

    /** A compound still on board but not taken today (a depot) has its level called out at the top of the day. */
    private fun carriedLevelEvents(snapshot: Pk24hSnapshot, lanes: List<PkWaterfallLaneModel>, start: Long, zone: ZoneId): List<PkWaterfallEvent> {
        val takenToday = snapshot.todayDoses.mapNotNull { dose ->
            resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
        }.map { it.lowercase(java.util.Locale.US) }.toSet()
        return lanes.filter { it.compoundId.lowercase(java.util.Locale.US) !in takenToday && it.nominal.isNotEmpty() }.map { lane ->
            val first = PkCurveSample(lane.low[0], lane.nominal[0], lane.high[0])
            PkWaterfallEvent("level-${lane.compoundId}", PkWaterfallEventKind.LEVEL, start,
                // `est.` stays bound to its amount, so a wrapped call-out never leaves it alone on a line (B-11).
                title = "${lane.compoundName} ${shortLevel(lane, first).replace(" est.", "\u00A0est.")}",
                compoundId = lane.compoundId)
        }
    }

    /** "peak 08:45" for the curve that follows a dose; suppressed for instantaneous bolus/ethanol models. */
    private fun peakClearedClause(lane: PkWaterfallLaneModel, epochs: LongArray, from: Long, zone: ZoneId): String? {
        if (lane.kind == PkWaterfallLaneKind.ETHANOL_BAC) return null
        val peak = epochs.indices.filter { epochs[it] >= from }.maxByOrNull { lane.nominal[it] } ?: return null
        if (lane.nominal[peak] <= 0.0 || epochs[peak] <= from) return null
        return ("peak " + (peakTime(epochs[peak], from, zone)))
    }

    /** A peak on a later day than the dose (a weekly depot) names the weekday, so "02:00" is not read as today. */
    private fun peakTime(peak: Long, from: Long, zone: ZoneId): String {
        val day = java.time.Instant.ofEpochSecond(peak).atZone(zone).toLocalDate()
        val doseDay = java.time.Instant.ofEpochSecond(from).atZone(zone).toLocalDate()
        val hm = formatEpochHm(peak, zone)
        return if (day == doseDay) hm else "${day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)} $hm"
    }

    private fun dayEvents(snapshot: Pk24hSnapshot, lanes: List<PkWaterfallLaneModel>, zone: ZoneId, epochs: LongArray): List<PkWaterfallEvent> =
        snapshot.todayDoses.map { dose ->
            val canonicalCid = resolveCanonicalPkCompoundId(dose.compoundId, snapshot.allCompounds) ?: dose.compoundId
            val spec = snapshot.allCompounds.firstOrNull { it.id.equals(canonicalCid, ignoreCase = true) }
            val resolvedCid = spec?.id ?: canonicalCid
            val curve = snapshot.curvesByCompoundId[resolvedCid]
            val lane = lanes.firstOrNull { it.compoundId.equals(resolvedCid, ignoreCase = true) }
            val movable = lane != null && !GooseUnifiedDayProfileMath.isWeeklyDepotSpec(spec) && !dose.doseUnknown &&
                snapshot.doseInputsByCompoundId[resolvedCid].orEmpty().any { it.id == dose.id }
            val canCommit = movable && (dose.sourceKind == DoseSourceKind.MANUAL || dose.sourceKind == DoseSourceKind.SCHEDULE)
            val event = doseEvent(dose, spec, curve)
            val repeated = snapshot.todayDoses.count { d ->
                (resolveCanonicalPkCompoundId(d.compoundId, snapshot.allCompounds) ?: d.compoundId)
                    .equals(resolvedCid, ignoreCase = true)
            } > 1
            event.copy(
                title = calloutTitle(dose, spec, zone),
                detail = event.detail ?: lane?.takeUnless { repeated }?.let { peakClearedClause(it, epochs, dose.takenAtEpochSec, zone) },
                isMovable = movable, canCommit = canCommit, lockLabel = PK_WATERFALL_FOOD_LOCK.takeIf { movable && !canCommit },
            )
        }

    /** "08:00 Caffeine 95\u00A0mg"; a long name moves behind the amount so the gutter row cuts the name, never the amount. */
    private fun calloutTitle(dose: DoseEvent, spec: PkCompoundSpec?, zone: ZoneId): String {
        val name = if (spec?.matchesDoseAlias(dose.compoundName) == true) dose.compoundName
            else formatConsumerCompoundName(spec?.id ?: dose.compoundId, spec?.name ?: dose.compoundName)
        val amountRaw = dose.journalQuantity?.toString()
            ?: if (dose.doseUnknown) "unrecorded" else DoseQuantity(dose.doseAmount, dose.doseUnit).formatCompact()
        val amount = if (dose.doseUnknown) amountRaw else amountRaw.replace(' ', '\u00A0')
        val time = formatEpochHm(dose.takenAtEpochSec, zone)
        return if (name.length + amountRaw.length > 20) "$time $amount $name" else "$time $name $amount"
    }

    private fun doseEvent(dose: DoseEvent, spec: PkCompoundSpec?, curve: PkCurveResult?): PkWaterfallEvent {
        val end = (curve as? PkCurveResult.NonKinetic)?.absorptionWindowHours?.endInclusive
            ?.let { dose.takenAtEpochSec + (it * 3600).toLong() }
        val detail = when {
            dose.journalQuantity != null -> null
            dose.doseUnknown -> "amount unrecorded"
            curve is PkCurveResult.NonKinetic || curve is PkCurveResult.SaturationTimeline -> "intake · no curve"
            else -> null
        }
        return PkWaterfallEvent(
            id = "dose-${dose.id}",
            kind = PkWaterfallEventKind.DOSE,
            epochSec = dose.takenAtEpochSec,
            endEpochSec = end,
            title = formatConsumerDoseTitle(dose, spec, nonBreakingUnit = true),
            detail = detail,
            doseId = dose.id,
            compoundId = spec?.id ?: resolveCanonicalPkCompoundId(dose.compoundId) ?: dose.compoundId,
        )
    }

    private fun detailEvents(snapshot: PkDoseActivityDetailSnapshot, start: Long, end: Long) = buildList {
        add(doseEvent(snapshot.dose, snapshot.compound, snapshot.curve))
        addAll(mealEvents(snapshot.mealEpochsSec, start, end))
        for (note in snapshot.sessionNotes.filter { it.recordedAtEpochSec in start..end }) {
            val detail = listOfNotNull(note.mood?.label, note.intensity?.let { "$it/5" }, note.text.takeIf { it.isNotBlank() })
                .joinToString(" · ")
            add(PkWaterfallEvent("note-${note.id}", PkWaterfallEventKind.NOTE, note.recordedAtEpochSec,
                title = formatRelativeOffsetLabel(snapshot.dose.takenAtEpochSec, note.recordedAtEpochSec), detail = detail))
        }
        for (workout in snapshot.activeWorkouts.filter { it.endEpochSec >= start && it.startEpochSec <= end }) {
            add(PkWaterfallEvent(("workout-" + workout.startEpochSec), PkWaterfallEventKind.WORKOUT,
                maxOf(start, workout.startEpochSec), minOf(end, workout.endEpochSec), workout.sport))
        }
    }

    private fun bedtimeEvent(model: PkVerticalWaterfallModel, zone: ZoneId): PkWaterfallEvent? {
        val epoch = model.bedtimeEpochSec ?: return null
        val hm = formatEpochHm(epoch, zone)
        return PkWaterfallEvent("bedtime", PkWaterfallEventKind.BEDTIME, epoch,
            title = if (model.bedtimeIsMeasured) "Sleep $hm" else "Bedtime $hm",
            detail = bedtimeClauses(model, model.lanes, epoch).ifEmpty { null },
            isMeasured = model.bedtimeIsMeasured)
    }

    private fun bedtimeClauses(model: PkVerticalWaterfallModel, lanes: List<PkWaterfallLaneModel>, epoch: Long): String =
        bedtimeHeadlineLanes(model, lanes, epoch).joinToString(" · ") { (lane, sample) ->
            "${lane.compoundName} ${shortLevel(lane, sample)}${cautionSuffix(lane)}"
        }

    /** Where caution starts for this compound, said in words now that the unlabelled threshold line is gone. */
    private fun cautionSuffix(lane: PkWaterfallLaneModel): String {
        val caution = lane.cautionValue ?: return ""
        return when (lane.kind) {
            PkWaterfallLaneKind.SYSTEMIC_MASS -> " (caution ${formatTrimmedPlotNumber(caution)}\u00A0${lane.unitLabel})"
            PkWaterfallLaneKind.ETHANOL_BAC -> " (caution ${formatBac2Dec(caution)}\u00A0$NON_BREAKING_G_DL)"
            PkWaterfallLaneKind.PHASE_ENVELOPE -> ""
        }
    }

    private fun bedtimeHeadlineLanes(model: PkVerticalWaterfallModel, lanes: List<PkWaterfallLaneModel>, epoch: Long) =
        lanes.map { it to laneSample(model, it, epoch) }.filter { (lane, sample) -> !isNegligible(lane, sample) }
            .sortedBy { (lane, _) -> if (lane.cautionValue != null) 0 else 1 }.take(1)

    /** The bedtime level worth leading the day with: the compound name and its nominal level, null when nothing is on board at bed. */
    fun bedtimeHeadline(model: PkVerticalWaterfallModel): Pair<String, String>? {
        val epoch = model.bedtimeEpochSec ?: return null
        return bedtimeHeadlineLanes(model, model.lanes, epoch).firstOrNull()?.let { (lane, sample) -> lane.compoundName to shortLevel(lane, sample) }
    }

    /** Glossary-rounded bedtime headline ("≈70\u00A0mg" paired with unit "est.") so estimates never print false decimal precision (A9). */
    fun bedtimeHeadlineRounded(model: PkVerticalWaterfallModel): Pair<String, String>? {
        val epoch = model.bedtimeEpochSec ?: return null
        val (lane, sample) = bedtimeHeadlineLanes(model, model.lanes, epoch).firstOrNull() ?: return null
        val figure = when (lane.kind) {
            PkWaterfallLaneKind.SYSTEMIC_MASS -> {
                val unit = requireNotNull(lane.displayUnit)
                val canon = sample.nominal.coerceAtLeast(0.0) * unit.toCanonicalFactor
                val disp = resolvePreferredDisplayUnit(unit, canon)
                com.noop.ui.glossary.GooseGlossary.formatRoundedEstimate(canon / disp.toCanonicalFactor, disp.symbol)
                    .removeSuffix(" est.")
            }
            PkWaterfallLaneKind.ETHANOL_BAC -> "≈${formatBac2Dec(sample.nominal)}\u00A0$NON_BREAKING_G_DL"
            PkWaterfallLaneKind.PHASE_ENVELOPE -> "≈${sample.nominal.roundToInt()}%"
        }
        return lane.compoundName to figure
    }

    /** Scales a 24h day waterfall to fit inside [targetPlotHeightDp] so the bedtime rule and afternoon doses are visible on open (A9). */
    fun fitModelToMajorViewport(model: PkVerticalWaterfallModel, zone: ZoneId, targetPlotHeightDp: Float = 212f): PkVerticalWaterfallModel {
        val spanHours = ((model.endEpochSec - model.startEpochSec) / 3600f).coerceAtLeast(1f)
        val dpPerHour = ((targetPlotHeightDp - 2 * PK_WATERFALL_VERTICAL_PAD_DP) / spanHours).coerceIn(8f, PK_WATERFALL_DP_PER_HOUR)
        val step = if (dpPerHour < 12f) 4 else 2
        return model.copy(
            dpPerHour = dpPerHour,
            hourTicks = hourTicks(model.startEpochSec, model.endEpochSec, zone, stepHours = step),
        )
    }

    /** The central value only, so a gutter call-out is not cut mid-range. */
    private fun shortLevel(lane: PkWaterfallLaneModel, sample: PkCurveSample): String = when (lane.kind) {
        PkWaterfallLaneKind.SYSTEMIC_MASS -> {
            bedtimeFigure(lane, sample).nominal
        }
        PkWaterfallLaneKind.ETHANOL_BAC -> "${formatBac2Dec(sample.nominal)}\u00A0$NON_BREAKING_G_DL"
        PkWaterfallLaneKind.PHASE_ENVELOPE -> "${sample.nominal.roundToInt()}%"
    }

    private fun laneSample(model: PkVerticalWaterfallModel, lane: PkWaterfallLaneModel, epoch: Long): PkCurveSample {
        val epochs = model.sampleEpochs
        val ts = epoch.coerceIn(model.startEpochSec, model.endEpochSec)
        val left = ((ts - model.startEpochSec) / PK_WATERFALL_STEP_SEC).toInt()
        val right = minOf(left + 1, epochs.lastIndex)
        val fraction = if (right == left) 0.0 else (ts - epochs[left]).toDouble() / (epochs[right] - epochs[left])
        fun value(array: DoubleArray) = array[left] + fraction * (array[right] - array[left])
        return PkCurveSample(value(lane.low), value(lane.nominal), value(lane.high))
    }

    private fun onsetValue(lane: PkWaterfallLaneModel, sample: PkCurveSample): String =
        if (lane.kind == PkWaterfallLaneKind.SYSTEMIC_MASS) bedtimeFigure(lane, sample).text else laneValue(lane, sample)

    private fun laneClause(lane: PkWaterfallLaneModel, sample: PkCurveSample) = "${lane.compoundName} ${laneValue(lane, sample)}"

    /** The bedtime figure of a mass lane, from the same formatter the dose page and the log sheet use. */
    internal fun bedtimeFigure(lane: PkWaterfallLaneModel, sample: PkCurveSample): PkBedtimeFigure {
        val unit = requireNotNull(lane.displayUnit)
        val f = unit.toCanonicalFactor
        return pkBedtimeFigure(sample.low * f, sample.nominal * f, sample.high * f, unit, lane.isCollapsed)
    }

    private fun laneValue(lane: PkWaterfallLaneModel, sample: PkCurveSample): String = when (lane.kind) {
        PkWaterfallLaneKind.SYSTEMIC_MASS -> {
            val unit = requireNotNull(lane.displayUnit)
            val factor = unit.toCanonicalFactor
            val range = formatRangeForUnit(sample.low * factor, sample.nominal * factor, sample.high * factor, unit, lane.isCollapsed)
            if (lane.isCollapsed) "$range (your half-life)" else "$range est."
        }
        PkWaterfallLaneKind.ETHANOL_BAC -> "${formatBacRange2Dec(sample.low, sample.nominal, sample.high)} est."
        PkWaterfallLaneKind.PHASE_ENVELOPE -> "${sample.low.roundToInt()}–${sample.high.roundToInt()}% rel. phase"
    }

    private fun deltaLabel(lane: PkWaterfallLaneModel, delta: Double): String {
        val ethanol = lane.kind == PkWaterfallLaneKind.ETHANOL_BAC
        val threshold = if (ethanol) 0.005 else 0.5 / (lane.displayUnit?.toCanonicalFactor ?: 1.0)
        if (abs(delta) < threshold) return "no change"
        val amount = if (ethanol) formatBac2Dec(abs(delta)) else formatTrimmedPlotNumber(abs(delta))
        return "${if (delta >= 0) "+" else "−"}$amount ${lane.unitLabel}"
    }

    private data class DetailCopy(val restLine: String, val rangeLegend: String, val disclaimer: String?)

    private fun detailCopy(snapshot: PkDoseActivityDetailSnapshot, zone: ZoneId): DetailCopy =
        when (val curve = snapshot.curve) {
            is PkCurveResult.SystemicMassCurve -> {
                val range = if (curve.isRibbonCollapsed) "YOUR HALF-LIFE" else curve.halfLifeRangeHoursUsed?.let {
                    "TYPICAL HALF-LIFE ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}"
                } ?: "TYPICAL ESTIMATE"
                val rest = buildString {
                    curve.points.maxByOrNull { it.centralCanonical }?.let { append(("Peak ~" + formatEpochHm(it.epochSec, zone))) }
                    val n = snapshot.thatNight
                    val lo = n.estimatedAtSleepOnsetLow
                    val nom = n.estimatedAtSleepOnsetNominal
                    val hi = n.estimatedAtSleepOnsetHigh
                    val bed = n.sleepStartEpochSec
                    if (lo != null && nom != null && hi != null && bed != null) {
                        val factor = curve.displayUnit.toCanonicalFactor
                        val figure = pkBedtimeFigure(lo * factor, nom * factor, hi * factor, curve.displayUnit, curve.isRibbonCollapsed)
                        append(" · Bedtime ${formatEpochHm(bed, zone)}: ${figure.text}")
                    }
                    if (isEmpty()) append(formatConsumerCompoundName(snapshot.compound.id, snapshot.compound.name))
                }
                DetailCopy(rest, range, snapshot.disclaimer)
            }
            is PkCurveResult.EthanolBacCurve -> {
                val fast = curve.clearedByFastEpochSec
                val slow = curve.clearedBySlowEpochSec ?: curve.clearedByEpochSec
                val rest = if (fast != null && slow != null) "Cleared ~${formatEpochHm(fast, zone)}–${formatEpochHm(slow, zone)}"
                    else "Peak ~${formatBac2Dec(curve.peakMichaelisMentenBacGdL)}\u00A0$NON_BREAKING_G_DL est."
                DetailCopy(rest, "POP. CLEARANCE BAND", curve.disclaimer.ifBlank { PkEthanolModel.EPISTEMIC_DISCLAIMER })
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val rest = buildList {
                    curve.peakStartNominalEpochSec?.let { add("Peak ~${formatEpochHm(it, zone)}") }
                    val fast = curve.offsetEndFastEpochSec
                    val slow = curve.offsetEndSlowEpochSec
                    if (fast != null && slow != null) add("Ends ${formatEpochHm(fast, zone)}–${formatEpochHm(slow, zone)}")
                }.joinToString(" · ").ifEmpty { "Relative duration envelope (0–100%)" }
                DetailCopy(rest, "DURATION PHASE WINDOW (CC0)", curve.disclaimer.ifBlank { PkCurveResult.PHASE_ENVELOPE_DISCLAIMER })
            }
            else -> DetailCopy("Tracked without plasma decay curve", "NON-KINETIC", snapshot.disclaimer)
        }

    private fun detailProvenance(spec: PkCompoundSpec): String = when {
        spec.isUserOverride -> "Your half-life · ${spec.halfLifeHours?.let(::formatCompactHours) ?: ""}"
        spec.model is KineticModel.PhaseEnvelope -> "dose.wiki CC0 · Duration phase window (not blood concentration)"
        spec.model is KineticModel.SaturableEthanol -> "Population clearance model (not a blood measurement)"
        else -> {
            val rangeTxt = spec.provenance.halfLifeRangeHours?.let {
                "Typical half-life ${formatCompactHours(it.start)}–${formatCompactHours(it.endInclusive)}"
            } ?: "Population estimate"
            "${spec.provenance.sourceTier.label} · $rangeTxt (not a blood measurement)"
        }
    }
}
