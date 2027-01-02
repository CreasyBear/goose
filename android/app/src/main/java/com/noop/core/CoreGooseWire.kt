package com.noop.core

import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.DosesLeftOutDto
import com.noop.data.GoldenSnapshotContract
import com.noop.data.ProgramPhaseBandDto
import com.noop.data.SimilarDayMatchDto
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.json.JSONArray
import org.json.JSONObject

/**
 * The JSON contracts of the `goose.*` ops, field for field the Swift `GooseAppState` records (`Inputs/GooseRecords.swift`,
 * the `Snapshots` sources, `NoopCore/CoreGoose.swift`). Pure and synchronous: no JNI, no clock, no ambient zone or locale.
 * Every time is epoch seconds and every zone is an explicit [ZoneRecord]. Optional fields are left out when absent,
 * as Swift's synthesized `Codable` does; non-finite numbers travel as the strings `"NaN"`, `"Infinity"`, `"-Infinity"`
 * (the Swift encoder's `convertToString` strategy).
 */
object CoreGooseWire {

    // ---- Inputs (Kotlin -> Swift) ----

    /** A zone as data: a fixed offset, or Kotlin's `core.setTimeZone` transition table (H9). */
    data class ZoneRecord(val offsetSec: Int, val transitions: List<Transition>? = null) {
        data class Transition(val epochSec: Long, val offsetSec: Int)

        companion object {
            val UTC = ZoneRecord(0)

            /**
             * [zone]'s rules as a table, 10 years before [now] to 1 year after, at most 128 transitions: the window
             * `CoreShadow.buildTimeZonePayload` sends. `offsetSec` is the offset before the first transition.
             */
            fun of(zone: ZoneId, now: Instant): ZoneRecord {
                val rules = zone.rules
                if (rules.isFixedOffset) return ZoneRecord(rules.getOffset(now).totalSeconds)
                val start = now.minusSeconds(10L * 366L * 86_400L)
                val end = now.plusSeconds(366L * 86_400L)
                val out = ArrayList<Transition>()
                var cursor = start
                while (out.size < 128) {
                    val next = rules.nextTransition(cursor) ?: break
                    if (next.instant.isAfter(end)) break
                    out.add(Transition(next.instant.epochSecond, next.offsetAfter.totalSeconds))
                    cursor = next.instant
                }
                return ZoneRecord(rules.getOffset(start).totalSeconds, out.takeIf { it.isNotEmpty() })
            }
        }
    }

    data class DoseRecord(
        val id: String,
        val compoundId: String,
        val amount: Double,
        val unit: DoseUnit,
        val takenAtEpochSec: Long,
        val route: Route? = null,
        val formulation: Formulation? = null,
        val fedState: FedState? = null,
        val doseUnknown: Boolean? = null,
        val overrideHalfLifeHours: Double? = null,
        val scheduleId: String? = null,
        val externalRefId: String? = null,
        /** Null for every dose but one whose row cannot be read. */
        val unreadable: Boolean? = null,
        /** How far from UTC the clock was where it was taken. Its day and its night are those of that clock. Null when nobody knows. */
        val utcOffsetSeconds: Int? = null,
        /** The mass a dose typed in mL held. Null for a dose in any other unit, and when nobody knows. */
        val heldMg: Double? = null,
        /** True when the stored dose omitted `"route"` or carried an unrecognized code. Null otherwise so wire payloads with recorded routes do not change shape. */
        val routeUnrecorded: Boolean? = null,
    ) {
        companion object {
            fun of(dose: PkDoseInput, externalRefId: String? = null) = DoseRecord(
                id = dose.id, compoundId = dose.compoundId, amount = dose.quantity.amount, unit = dose.quantity.unit,
                takenAtEpochSec = dose.takenAtEpochSec, route = dose.recordedRoute, formulation = dose.formulation,
                fedState = dose.fedState, doseUnknown = dose.doseUnknown, overrideHalfLifeHours = dose.overrideHalfLifeHours,
                scheduleId = dose.scheduleId, externalRefId = externalRefId, unreadable = true.takeIf { dose.isUnreadable },
                utcOffsetSeconds = dose.utcOffsetSeconds, heldMg = dose.heldMg,
                routeUnrecorded = true.takeIf { dose.isRouteUnrecorded },
            )
        }
    }

    data class ScheduleRecord(
        val id: String,
        val compoundId: String,
        val startEpochSec: Long,
        val active: Boolean? = null,
        val steps: List<Step>,
        val route: Route? = null,
        val formulation: Formulation? = null,
        val endEpochSec: Long? = null,
        val cycleOnDays: Int? = null,
        val cycleOffDays: Int? = null,
        val cycleAnchorDayIso: String? = null,
        /** Null for a schedule that goes by date, as the core reads a missing one. */
        val stepAdvanceMode: StepAdvanceMode? = null,
        val note: String? = null,
        val programId: String? = null,
        val stackRecipeId: String? = null,
        val trialId: String? = null,
        /** The stored day of the first dose. Without it the core takes the schedule for one that is not saved yet. */
        val startDayIso: String? = null,
    ) {
        data class Step(
            val stepIndex: Int,
            val amount: Double,
            val unit: DoseUnit,
            val intervalHours: Double,
            val durationDays: Int,
            val label: String? = null,
            /** Null for a step that doses. */
            val stepKind: ScheduleStepKind? = null,
            /** The wall clock the dose was set for, in minutes past midnight. */
            val targetLocalMin: Int? = null,
        )

        companion object {
            fun of(s: DoseSchedule) = ScheduleRecord(
                id = s.id, compoundId = s.compoundId, startEpochSec = s.startEpochSec, active = s.active,
                steps = s.steps.map {
                    Step(
                        it.stepIndex, it.doseQuantity.amount, it.doseQuantity.unit, it.intervalHours, it.durationDays, it.label,
                        it.stepKind.takeIf { kind -> kind != ScheduleStepKind.ACTIVE }, it.targetLocalMin,
                    )
                },
                route = s.route, formulation = s.formulation, endEpochSec = s.endEpochSec, cycleOnDays = s.cycleOnDays,
                cycleOffDays = s.cycleOffDays, cycleAnchorDayIso = s.cycleAnchorDayIso,
                stepAdvanceMode = s.stepAdvanceMode.takeIf { it != StepAdvanceMode.CALENDAR },
                note = s.note.takeIf { it.isNotEmpty() }, programId = s.programId, stackRecipeId = s.stackRecipeId,
                trialId = s.trialId, startDayIso = s.startDayIso,
            )
        }
    }

    /** `GooseDataSourceKind` raw values. */
    enum class SourceKind { PRIMARY_STRAP, IMPORTED_HISTORY, HEALTH_CONNECT, MODEL_ESTIMATE, USER_EDITED }

    data class DayMetrics(
        val recoveryPct: Double? = null,
        val dayStrain: Double? = null,
        val sleepMinutes: Double? = null,
        val sleepNeedMinutes: Double? = null,
        val hrvMs: Double? = null,
        val restingHrBpm: Double? = null,
        val source: SourceKind = SourceKind.PRIMARY_STRAP,
    )

    data class ArchiveDay(
        val dayIso: String,
        val wristValid: Boolean,
        val hrvMs: Double? = null,
        val restingHrBpm: Int? = null,
        val sleepMinutes: Double? = null,
        val sleepHrCoverage: Double? = null,
        val dayStrain: Double = 0.0,
        val restModeHonored: Boolean = false,
        val bedtimeCaffeineMg: Double = 0.0,
        val hasConfirmedPkDose: Boolean = false,
    )

    data class Span(val startEpochSec: Long, val endEpochSec: Long)

    data class MomentumDay(val dayIso: String, val met: Boolean)

    data class TodayInputs(
        val zone: ZoneRecord,
        val nowEpochSec: Long,
        /** The biological day to answer for, `YYYY-MM-DD`. Swift owns its 04:00 bounds; no window is ever sent. */
        val dayIso: String? = null,
        val plannedBedtimeEpochSec: Long? = null,
        val doses: List<DoseRecord>,
        val mealEpochsSec: List<Long> = emptyList(),
        val schedules: List<ScheduleRecord> = emptyList(),
        val metrics: DayMetrics = DayMetrics(),
        val mainNight: Span? = null,
        val nadirEpochSec: Long? = null,
        val momentumDays: List<MomentumDay> = emptyList(),
        val archive: List<ArchiveDay> = emptyList(),
        val activeStackCount: Int = 0,
        /** The wearer's own compounds. Without them a dose of one resolves to nothing and is not on board. */
        val customCompounds: List<PkCompoundSpec> = emptyList(),
        val compoundOverrides: List<CompoundOverride> = emptyList(),
        /**
         * The wearer's body for Today's ethanol channel and its scrub readout. `goose.todayCore` resolves these two
         * keys into `TodayInputs.bodyContext` (`CoreGoose.TodayCoreArgs`), which is outside the inputs' own JSON;
         * absent, neither key is sent and the op answers for the standard body (75 kg, "unspecified"), as it always
         * did. Only the ethanol model reads them.
         */
        val bodyWeightKg: Double? = null,
        val bodySex: String? = null,
        /**
         * Store-derived compound place assignments (`GooseCompoundPlaces`, from 0). `null` omits the key on the wire
         * (`withoutStore` over the call's doses); a non-null map (including `emptyMap()`) sends `"compoundPlaces"` so
         * Swift runs `GooseCompoundPlaces.assign(places, firstDoses: ...)` and matches Kotlin's picker/row marks.
         */
        val compoundPlaces: Map<String, Int>? = null,
    )

    /** `GooseCompoundOverrideRecord`: the wearer's own half-life for one compound. */
    data class CompoundOverride(val compoundId: String, val overrideHalfLifeHours: Double, val note: String = "")

    data class SubstancesInputs(
        val zone: ZoneRecord,
        val riverStartEpochSec: Long,
        val riverEndEpochSec: Long,
        val nowEpochSec: Long,
        val bedtimeEpochSec: Long? = null,
        val doses: List<DoseRecord>,
        val mealEpochsSec: List<Long> = emptyList(),
        val schedules: List<ScheduleRecord> = emptyList(),
        val forecastDays: Int = 7,
        /**
         * The wearer's own compounds and half-life overrides, which `biohack.snapshot24h` reads from the store itself.
         * `goose.substancesCore` takes its doses as arguments, so without these a custom compound resolves to nothing
         * and an override is ignored: both keys are already decoded by `SubstancesInputs` on the Swift side.
         */
        val customCompounds: List<PkCompoundSpec> = emptyList(),
        val compoundOverrides: List<CompoundOverride> = emptyList(),
        /** Store-derived compound place assignments (`GooseCompoundPlaces`), omitted when `null`. */
        val compoundPlaces: Map<String, Int>? = null,
    )

    /** `MetricPolarity` raw values. */
    enum class Polarity { HIGHER_IS_FAVORABLE, LOWER_IS_FAVORABLE }

    data class DoseDetailInputs(
        val compoundId: String,
        val startDayIso: String,
        val doseTaken: List<Boolean?>,
        val outcomes: List<Outcome>,
        val behaviours: List<Behaviour> = emptyList(),
        val sleepCovariateKey: String? = null,
        val kdePoints: Int = 128,
        val bootstrapIterations: Int = 2_000,
        val fdrQ: Double = 0.10,
    ) {
        data class Outcome(val key: String, val polarity: Polarity, val values: List<Double?>)
        data class Behaviour(val canonical: String, val displayName: String? = null, val answers: List<Boolean?>)
    }

    data class FoodEntry(
        val id: String,
        val loggedAtEpochSec: Long,
        val name: String,
        val brand: String? = null,
        val grams: Double? = null,
        val kcal: Double,
        val proteinG: Double,
        val carbsG: Double,
        val fatG: Double,
        val fiberG: Double? = null,
        val alcoholG: Double? = null,
        val source: SourceKind? = null,
    )

    data class AheiScore(val score: Double, val parts: List<Part>, val loggedDays: Int, val processedShare: Double? = null) {
        data class Part(val component: String, val points: Double, val amountPerDay: Double, val isLimit: Boolean)
    }

    data class ActiveEnergy(val span: Span, val kcal: Double)

    /** `goose.foodDay` arguments: the day's `FoodDayInputs`, plus the week of entries when Swift should score AHEI. */
    data class FoodDayArgs(
        val dayIso: String,
        val dayStartEpochSec: Long,
        val entries: List<FoodEntry>,
        val restingKcalPerDay: Double? = null,
        val activeEnergy: List<ActiveEnergy> = emptyList(),
        val aheiWeek: AheiScore? = null,
        val weekEntries: List<FoodEntry>? = null,
        val zone: ZoneRecord? = null,
    )

    data class TrendsInputs(
        val zone: ZoneRecord,
        val endDayIso: String,
        val days: List<Day>,
        val doses: List<DoseRecord> = emptyList(),
        val mealEpochsSec: List<Long> = emptyList(),
        val overlayCompoundIds: List<String>? = null,
        val customCompounds: List<PkCompoundSpec> = emptyList(),
        val compoundOverrides: List<CompoundOverride> = emptyList(),
        val biomarkerDeltas: List<BiomarkerIntervalDto> = emptyList(),
        val similarDayMatches: List<SimilarDayMatchDto> = emptyList(),
        val programPhaseBandsByCompound: Map<String, List<ProgramPhaseBandDto>> = emptyMap(),
    ) {
        data class Day(
            val dayIso: String,
            val hrvMs: Double? = null,
            val restingHrBpm: Double? = null,
            val sleepMinutes: Double? = null,
            val recoveryPct: Double? = null,
            val dayStrain: Double? = null,
            val spo2Pct: Double? = null,
            /** What only the Trends list shows: the core compares it with the week before (`measures`). */
            val sleepEfficiencyPct: Double? = null,
            val deepMinutes: Double? = null,
            val remMinutes: Double? = null,
            val skinTempC: Double? = null,
            val respRateBpm: Double? = null,
            /** The strain is still being counted, or the night is still settling: the core leaves it out of means. */
            val strainIsOpen: Boolean = false,
            val nightIsOpen: Boolean = false,
            /** "strap" or "imported". */
            val recoverySource: String? = null,
            val strainSource: String? = null,
        )
    }

    // ---- Answers (Swift -> Kotlin) ----

    /** `TodayMilestoneKind` raw values. */
    enum class MilestoneKind { NOW, BED, NADIR, WAKE }

    data class CheckIn(
        val slotKey: String,
        val compoundId: String,
        val doseAmount: Double,
        val doseUnit: DoseUnit,
        val scheduledEpochSec: Long,
        val stepIndex: Int,
    )

    /**
     * What the core says is on board (Swift `GooseOnBoard`): now, or at bedtime for a day that is over. Which compounds
     * and how many is its rule alone, and no page works either out.
     */
    data class OnBoardAnswer(
        val compoundIds: List<String> = emptyList(),
        /** Under 1% of a dose: too low for a row, named in one line. */
        val almostGoneIds: List<String> = emptyList(),
        /** Logged, and nobody can give a level. */
        val withoutLevelIds: List<String> = emptyList(),
    )

    /** `CoreTodaySnapshot`: the Today numbers (HONEST-FLOOR today p95 = 6.146 ms). */
    data class CoreTodaySnapshot(
        /** The biological day these numbers are for; its 04:00 bounds are the two fields below. */
        val dayIso: String,
        val windowStartEpochSec: Long,
        val windowEndEpochSec: Long,
        val nowEpochSec: Long,
        val bedtimeEpochSec: Long,
        val channels: List<Channel>,
        val milestones: List<Milestone>,
        val sleepArc: Span?,
        val caffeineActiveNowMg: Double,
        val caffeineAtBedtimeMg: Double,
        val momentumStreakDays: Int,
        val momentumMetToday: Boolean,
        val momentumMetLast7: Int,
        val dueCheckIns: List<CheckIn>,
        val twinLevel: Int,
        val twinLifetimeXp: Long,
        val twinUnlockedGearMask: Long,
        val landmarkTiers: List<Int>,
        val doseMarks: List<DoseMark> = emptyList(),
        val onBoard: OnBoardAnswer? = null,
        /** The compounds with a level that day and no channel, next in order. */
        val moreChannelIds: List<String> = emptyList(),
        /** `23:00 assumed`, beside a figure at bedtime, when no bedtime was logged or planned. Null when one was. */
        val bedtimeAssumed: String? = null,
        /** `Assumes 75 kg`, beside a level of alcohol. Null when the weight was given. */
        val weightAssumed: String? = null,
    ) {
        /** One compound's day stream: `samples` normalised to its 8-day peak, `rawCanonicalSamples` in its unit. */
        data class Channel(
            val compoundId: String,
            val slot: Int,
            val weight: Float,
            val peakInHistoryCanonical: Double,
            val samples: Float32Samples,
            val rawCanonicalSamples: Float32Samples,
            /** The doses of this compound that are in none of this curve; the day's rows print its words. */
            val dosesLeftOut: DosesLeftOutDto? = null,
        )

        data class Milestone(val kind: MilestoneKind, val epochSec: Long)

        data class DoseMark(val compoundId: String, val takenAtEpochSec: Long)
    }

    /** `GooseOverlapKind` raw values. */
    enum class OverlapKind { GLP1_ORAL_ABSORPTION_TIMING, MULTIPLE_STIMULANTS_PRE_SLEEP, ETHANOL_CNS_ACTIVE_OVERLAP }

    data class CoreSubstancesSnapshot(
        val riverStartEpochSec: Long,
        val riverEndEpochSec: Long,
        val nowEpochSec: Long,
        val rivers: List<River>,
        val onBoard: List<OnBoard>,
        val onBoardMassTotalMg: Double,
        val forecasts: List<Forecast>,
        val overlaps: List<Overlap>,
        val dueCheckIns: List<CheckIn>,
        val almostGoneIds: List<String> = emptyList(),
        val withoutLevelIds: List<String> = emptyList(),
        /** `Assumes 75 kg`, beside a level of alcohol. Null when the weight was given. */
        val weightAssumed: String? = null,
    ) {
        /**
         * One compound's drawn curve. The Swift answer also carries a `displayUnitLabel` here; it is deliberately
         * one-way, because the deck reads the unit off the on-board row (and the catalogue where there is none), so
         * a second copy on the river could only ever disagree with it.
         */
        data class River(
            val compoundId: String,
            val slot: Int,
            val peakCanonical: Double,
            val centralSamples: Float32Samples,
            val totalSamples: Float32Samples,
        )

        /**
         * One compound's level now. [displayUnitLabel], [halfLifeHours] and [fractionRemainingInOneHour] are
         * `biohack.snapshot24h`'s keys (Swift `SubstancesSnapshot.OnBoard`); `goose.substancesCore`'s projection
         * (`CoreSnapshots.swift`) carries none of the three, so in Sample Mode they stay at their defaults and the
         * reader falls back to the catalogue half-life and to the river's own samples an hour out.
         *
         * [halfLifeHours] is the wearer's own, overrides applied, and null for a model that has none (ethanol BAC, a
         * homeostatic intake). [fractionRemainingInOneHour] is what the engine says is left an hour from now as a
         * fraction of the level now, never a stand-in constant.
         */
        data class OnBoard(
            val compoundId: String,
            val activeNowCanonical: Double,
            val clearBelowEpochSec: Long?,
            val displayUnitLabel: String = "",
            val halfLifeHours: Double? = null,
            val fractionRemainingInOneHour: Double? = null,
            /** The doses of this compound that are in none of this level; the row prints its words beside the level. */
            val dosesLeftOut: DosesLeftOutDto? = null,
        )

        data class Forecast(
            val scheduleId: String,
            val compoundId: String,
            val startEpochSec: Long,
            val stepSec: Long,
            val plannedDoseEpochsSec: List<Long>,
            val centralSamples: Float32Samples,
        )

        data class Overlap(
            val kind: OverlapKind,
            val compoundIds: List<String>,
            val startEpochSec: Long,
            val endEpochSec: Long,
            val headline: String = "",
            val detail: String = "",
            val citation: String = "",
        )
    }

    /** `EffectSignalTone` raw values. */
    enum class Tone { NEUTRAL_SILVER, FAVORABLE_EMERALD, UNFAVORABLE_AMBER }

    data class CoreDoseDetailSnapshot(
        val compoundId: String,
        val tabs: List<Tab>,
        val kdeBandwidthWith: Float?,
        val kdeGrid: Float32Samples?,
        val kdeWith: Float32Samples?,
        val kdeWithout: Float32Samples?,
        val impact: List<ImpactRow>,
        val byAdjustedP: List<Double>,
    ) {
        data class Tab(
            val metricKey: String,
            val nWith: Int,
            val nWithout: Int,
            val meanWith: Float,
            val meanWithout: Float,
            val meanDiff: Float,
            val lag1Rho: Float,
            val ar1Vif: Float,
            val adjustedCiLow: Float,
            val adjustedCiHigh: Float,
            val rawP: Double?,
            val holmP: Double?,
            val powered: Boolean,
            val tone: Tone,
        )

        data class ImpactRow(
            val canonical: String,
            val outcome: String,
            val nYes: Int,
            val nNo: Int,
            val lagDays: Int,
            val effectDelta: Double?,
            val ciLow: Double?,
            val ciHigh: Double?,
            val pValue: Double?,
            val adjustedP: Double?,
            val byRejected: Boolean,
            val ranked: Boolean,
        )
    }

    data class FoodDaySnapshot(
        val dayIso: String,
        val dayStartEpochSec: Long,
        val sampleCount: Int,
        val intakeKcalPerHour: Float32Samples,
        val burnKcalPerHour: Float32Samples,
        val macroRows: List<MacroRow>,
        val totals: Totals,
        val derived: List<DerivedChannel>,
        val aheiWeek: AheiScore?,
    ) {
        data class MacroRow(
            val entryId: String,
            val loggedAtEpochSec: Long,
            val kcal: Double,
            val proteinG: Double,
            val carbsG: Double,
            val fatG: Double,
            val source: SourceKind,
        )

        data class Totals(
            val kcal: Double,
            val proteinG: Double,
            val carbsG: Double,
            val fatG: Double,
            val fiberG: Double,
            val alcoholG: Double,
        )

        data class DerivedChannel(
            val compoundId: String,
            val slot: Int,
            val displayUnitLabel: String,
            val source: SourceKind,
            val doseCount: Int,
            val canonicalSamples: Float32Samples,
        )
    }

    /** `GooseTrendMetric` raw values. */
    enum class TrendMetric { HRV, RESTING_HR, SLEEP, RECOVERY, STRAIN }

    // ---- Encoders: inputs (sent) and answers (fixtures, round-trip tests) ----

    fun encode(z: ZoneRecord): JSONObject = JSONObject().put("offsetSec", z.offsetSec).apply {
        z.transitions?.let { list ->
            put("transitions", JSONArray(list.map { JSONObject().put("epochSec", it.epochSec).put("offsetSec", it.offsetSec) }))
        }
    }

    fun encode(d: DoseRecord): JSONObject = JSONObject()
        .put("id", d.id).put("compoundId", d.compoundId).num("amount", d.amount).put("unit", d.unit.name)
        .put("takenAtEpochSec", d.takenAtEpochSec)
        .putIf("route", d.route?.name).putIf("formulation", d.formulation?.name).putIf("fedState", d.fedState?.name)
        .putIf("doseUnknown", d.doseUnknown).optNum("overrideHalfLifeHours", d.overrideHalfLifeHours)
        .putIf("scheduleId", d.scheduleId).putIf("externalRefId", d.externalRefId).putIf("unreadable", d.unreadable)
        .putIf("utcOffsetSeconds", d.utcOffsetSeconds).optNum("heldMg", d.heldMg)
        .putIf("routeUnrecorded", d.routeUnrecorded)

    fun encode(s: ScheduleRecord): JSONObject = JSONObject()
        .put("id", s.id).put("compoundId", s.compoundId).put("startEpochSec", s.startEpochSec).putIf("active", s.active)
        .put(
            "steps",
            JSONArray(
                s.steps.map {
                    JSONObject().put("stepIndex", it.stepIndex).num("amount", it.amount).put("unit", it.unit.name)
                        .num("intervalHours", it.intervalHours).put("durationDays", it.durationDays).putIf("label", it.label)
                        .putIf("stepKind", it.stepKind?.name).putIf("targetLocalMin", it.targetLocalMin)
                },
            ),
        )
        .putIf("route", s.route?.name).putIf("formulation", s.formulation?.name).putIf("endEpochSec", s.endEpochSec)
        .putIf("cycleOnDays", s.cycleOnDays).putIf("cycleOffDays", s.cycleOffDays).putIf("cycleAnchorDayIso", s.cycleAnchorDayIso)
        .putIf("stepAdvanceMode", s.stepAdvanceMode?.name).putIf("note", s.note).putIf("programId", s.programId)
        .putIf("stackRecipeId", s.stackRecipeId).putIf("trialId", s.trialId).putIf("startDayIso", s.startDayIso)

    fun encode(m: DayMetrics): JSONObject = JSONObject()
        .optNum("recoveryPct", m.recoveryPct).optNum("dayStrain", m.dayStrain).optNum("sleepMinutes", m.sleepMinutes)
        .optNum("sleepNeedMinutes", m.sleepNeedMinutes).optNum("hrvMs", m.hrvMs).optNum("restingHrBpm", m.restingHrBpm)
        .put("source", m.source.name)

    fun encode(a: ArchiveDay): JSONObject = JSONObject()
        .put("dayIso", a.dayIso).put("wristValid", a.wristValid).optNum("hrvMs", a.hrvMs).putIf("restingHrBpm", a.restingHrBpm)
        .optNum("sleepMinutes", a.sleepMinutes).optNum("sleepHrCoverage", a.sleepHrCoverage).num("dayStrain", a.dayStrain)
        .put("restModeHonored", a.restModeHonored).num("bedtimeCaffeineMg", a.bedtimeCaffeineMg)
        .put("hasConfirmedPkDose", a.hasConfirmedPkDose)

    fun encode(s: Span): JSONObject = JSONObject().put("startEpochSec", s.startEpochSec).put("endEpochSec", s.endEpochSec)

    fun encode(i: TodayInputs): JSONObject = JSONObject()
        .put("zone", encode(i.zone)).put("nowEpochSec", i.nowEpochSec).putIf("dayIso", i.dayIso)
        .putIf("plannedBedtimeEpochSec", i.plannedBedtimeEpochSec)
        .put("doses", JSONArray(i.doses.map(::encode))).put("mealEpochsSec", JSONArray(i.mealEpochsSec))
        .put("schedules", JSONArray(i.schedules.map(::encode))).put("metrics", encode(i.metrics))
        .putIf("mainNight", i.mainNight?.let(::encode)).putIf("nadirEpochSec", i.nadirEpochSec)
        .put("momentumDays", JSONArray(i.momentumDays.map { JSONObject().put("dayIso", it.dayIso).put("met", it.met) }))
        .put("archive", JSONArray(i.archive.map(::encode))).put("activeStackCount", i.activeStackCount)
        .putIf("customCompounds", i.customCompounds.takeIf { it.isNotEmpty() }?.let { own -> JSONArray(own.map { JSONObject(BiohackJsonCodec.encodeCustomCompound(it)) }) })
        .put("compoundOverrides", JSONArray(i.compoundOverrides.map(::encode)))
        .optNum("bodyWeightKg", i.bodyWeightKg).putIf("bodySex", i.bodySex)
        .putIf("compoundPlaces", i.compoundPlaces?.let(::encodeCompoundPlaces))

    fun encode(o: CompoundOverride): JSONObject = JSONObject()
        .put("compoundId", o.compoundId).num("overrideHalfLifeHours", o.overrideHalfLifeHours).put("note", o.note)

    fun encode(i: SubstancesInputs): JSONObject = JSONObject()
        .put("zone", encode(i.zone)).put("riverStartEpochSec", i.riverStartEpochSec).put("riverEndEpochSec", i.riverEndEpochSec)
        .put("nowEpochSec", i.nowEpochSec).putIf("bedtimeEpochSec", i.bedtimeEpochSec)
        .put("doses", JSONArray(i.doses.map(::encode))).put("mealEpochsSec", JSONArray(i.mealEpochsSec))
        .put("schedules", JSONArray(i.schedules.map(::encode))).put("forecastDays", i.forecastDays)
        // `PkCompoundSpec` as Swift's own `Codable` reads it: the store's catalogue shape, the one both sides ship.
        .put("customCompounds", JSONArray(i.customCompounds.map { JSONObject(BiohackJsonCodec.encodeCustomCompound(it)) }))
        .put("compoundOverrides", JSONArray(i.compoundOverrides.map(::encode)))
        .putIf("compoundPlaces", i.compoundPlaces?.let(::encodeCompoundPlaces))

    fun encode(e: FoodEntry): JSONObject = JSONObject()
        .put("id", e.id).put("loggedAtEpochSec", e.loggedAtEpochSec).put("name", e.name).putIf("brand", e.brand)
        .optNum("grams", e.grams).num("kcal", e.kcal).num("proteinG", e.proteinG).num("carbsG", e.carbsG).num("fatG", e.fatG)
        .optNum("fiberG", e.fiberG).optNum("alcoholG", e.alcoholG).putIf("source", e.source?.name)

    fun encode(a: AheiScore): JSONObject = JSONObject()
        .num("score", a.score)
        .put(
            "parts",
            JSONArray(
                a.parts.map {
                    JSONObject().put("component", it.component).num("points", it.points)
                        .num("amountPerDay", it.amountPerDay).put("isLimit", it.isLimit)
                },
            ),
        )
        .put("loggedDays", a.loggedDays).optNum("processedShare", a.processedShare)

    fun encode(i: FoodDayArgs): JSONObject = JSONObject()
        .put("dayIso", i.dayIso).put("dayStartEpochSec", i.dayStartEpochSec).put("entries", JSONArray(i.entries.map(::encode)))
        .optNum("restingKcalPerDay", i.restingKcalPerDay)
        .put("activeEnergy", JSONArray(i.activeEnergy.map { JSONObject().put("span", encode(it.span)).num("kcal", it.kcal) }))
        .putIf("aheiWeek", i.aheiWeek?.let(::encode)).putIf("weekEntries", i.weekEntries?.let { JSONArray(it.map(::encode)) })
        .putIf("zone", i.zone?.let(::encode))

    fun encode(d: TrendsInputs.Day): JSONObject = JSONObject()
        .put("dayIso", d.dayIso).optNum("hrvMs", d.hrvMs).optNum("restingHrBpm", d.restingHrBpm)
        .optNum("sleepMinutes", d.sleepMinutes).optNum("recoveryPct", d.recoveryPct)
        .optNum("dayStrain", d.dayStrain).optNum("spo2Pct", d.spo2Pct)
        .optNum("sleepEfficiencyPct", d.sleepEfficiencyPct).optNum("deepMinutes", d.deepMinutes)
        .optNum("remMinutes", d.remMinutes).optNum("skinTempC", d.skinTempC).optNum("respRateBpm", d.respRateBpm)
        .putIf("strainIsOpen", true.takeIf { d.strainIsOpen }).putIf("nightIsOpen", true.takeIf { d.nightIsOpen })
        .putIf("recoverySource", d.recoverySource).putIf("strainSource", d.strainSource)

    fun encode(i: TrendsInputs): JSONObject = JSONObject()
        .put("zone", encode(i.zone)).put("endDayIso", i.endDayIso)
        .put(
            "days",
            JSONArray(
                i.days.map(::encode),
            ),
        )
        .put("doses", JSONArray(i.doses.map(::encode))).put("mealEpochsSec", JSONArray(i.mealEpochsSec))
        .putIf("overlayCompoundIds", i.overlayCompoundIds?.let { JSONArray(it) })
        .put("customCompounds", JSONArray(i.customCompounds.map { JSONObject(BiohackJsonCodec.encodeCustomCompound(it)) }))
        .put("compoundOverrides", JSONArray(i.compoundOverrides.map(::encode)))
        .put(
            "biomarkerDeltas",
            JSONArray(GoldenSnapshotContract.json.encodeToString(ListSerializer(BiomarkerIntervalDto.serializer()), i.biomarkerDeltas)),
        )
        .put(
            "similarDayMatches",
            JSONArray(GoldenSnapshotContract.json.encodeToString(ListSerializer(SimilarDayMatchDto.serializer()), i.similarDayMatches)),
        )
        .put(
            "programPhaseBandsByCompound",
            JSONObject(
                GoldenSnapshotContract.json.encodeToString(
                    MapSerializer(String.serializer(), ListSerializer(ProgramPhaseBandDto.serializer())),
                    i.programPhaseBandsByCompound,
                ),
            ),
        )

    private fun encode(c: CheckIn): JSONObject = JSONObject()
        .put("slotKey", c.slotKey).put("compoundId", c.compoundId).num("doseAmount", c.doseAmount).put("doseUnit", c.doseUnit.name)
        .put("scheduledEpochSec", c.scheduledEpochSec).put("stepIndex", c.stepIndex)

    fun encode(s: CoreTodaySnapshot): JSONObject = JSONObject()
        .put("dayIso", s.dayIso)
        .put("windowStartEpochSec", s.windowStartEpochSec).put("windowEndEpochSec", s.windowEndEpochSec).put("nowEpochSec", s.nowEpochSec).put("bedtimeEpochSec", s.bedtimeEpochSec)
        .put(
            "channels",
            JSONArray(
                s.channels.map {
                    JSONObject().put("compoundId", it.compoundId).put("slot", it.slot).num("weight", it.weight.toDouble())
                        .num("peakInHistoryCanonical", it.peakInHistoryCanonical)
                        .put("samples", Float32Base64.encode(it.samples.values))
                        .put("rawCanonicalSamples", Float32Base64.encode(it.rawCanonicalSamples.values))
                        .putIf("dosesLeftOut", encode(it.dosesLeftOut))
                },
            ),
        )
        .put("milestones", JSONArray(s.milestones.map { JSONObject().put("kind", it.kind.name).put("epochSec", it.epochSec) }))
        .putIf("sleepArc", s.sleepArc?.let(::encode))
        .num("caffeineActiveNowMg", s.caffeineActiveNowMg).num("caffeineAtBedtimeMg", s.caffeineAtBedtimeMg)
        .put("momentumStreakDays", s.momentumStreakDays).put("momentumMetToday", s.momentumMetToday)
        .put("momentumMetLast7", s.momentumMetLast7).put("dueCheckIns", JSONArray(s.dueCheckIns.map(::encode)))
        .put("twinLevel", s.twinLevel).put("twinLifetimeXp", s.twinLifetimeXp).put("twinUnlockedGearMask", s.twinUnlockedGearMask)
        .put("landmarkTiers", JSONArray(s.landmarkTiers))
        .put("moreChannelIds", JSONArray(s.moreChannelIds))
        .putIf("bedtimeAssumed", s.bedtimeAssumed).putIf("weightAssumed", s.weightAssumed)
        .put("doseMarks", JSONArray(s.doseMarks.map { JSONObject().put("compoundId", it.compoundId).put("takenAtEpochSec", it.takenAtEpochSec) }))
        .putIf(
            "onBoard",
            s.onBoard?.let {
                JSONObject().put("compoundIds", JSONArray(it.compoundIds)).put("almostGoneIds", JSONArray(it.almostGoneIds))
                    .put("withoutLevelIds", JSONArray(it.withoutLevelIds))
            },
        )

    fun encode(s: CoreSubstancesSnapshot): JSONObject = JSONObject()
        .putIf("weightAssumed", s.weightAssumed)
        .put("riverStartEpochSec", s.riverStartEpochSec).put("riverEndEpochSec", s.riverEndEpochSec).put("nowEpochSec", s.nowEpochSec)
        .put(
            "rivers",
            JSONArray(
                s.rivers.map {
                    JSONObject().put("compoundId", it.compoundId).put("slot", it.slot).num("peakCanonical", it.peakCanonical)
                        .put("centralSamples", Float32Base64.encode(it.centralSamples.values))
                        .put("totalSamples", Float32Base64.encode(it.totalSamples.values))
                },
            ),
        )
        .put(
            "onBoard",
            JSONArray(
                s.onBoard.map {
                    JSONObject().put("compoundId", it.compoundId).num("activeNowCanonical", it.activeNowCanonical)
                        .putIf("clearBelowEpochSec", it.clearBelowEpochSec)
                        .putIf("dosesLeftOut", encode(it.dosesLeftOut))
                        // Left out when absent, as `goose.substancesCore`'s own answer leaves them out.
                        .putIf("displayUnitLabel", it.displayUnitLabel.takeIf { label -> label.isNotEmpty() })
                        .optNum("halfLifeHours", it.halfLifeHours)
                        .optNum("fractionRemainingInOneHour", it.fractionRemainingInOneHour)
                },
            ),
        )
        .num("onBoardMassTotalMg", s.onBoardMassTotalMg)
        .put("almostGoneIds", JSONArray(s.almostGoneIds))
        .put("withoutLevelIds", JSONArray(s.withoutLevelIds))
        .put(
            "forecasts",
            JSONArray(
                s.forecasts.map {
                    JSONObject().put("scheduleId", it.scheduleId).put("compoundId", it.compoundId)
                        .put("startEpochSec", it.startEpochSec).put("stepSec", it.stepSec)
                        .put("plannedDoseEpochsSec", JSONArray(it.plannedDoseEpochsSec))
                        .put("centralSamples", Float32Base64.encode(it.centralSamples.values))
                },
            ),
        )
        .put(
            "overlaps",
            JSONArray(
                s.overlaps.map {
                    JSONObject().put("kind", it.kind.name).put("compoundIds", JSONArray(it.compoundIds))
                        .put("startEpochSec", it.startEpochSec).put("endEpochSec", it.endEpochSec)
                        .put("headline", it.headline).put("detail", it.detail).put("citation", it.citation)
                },
            ),
        )
        .put("dueCheckIns", JSONArray(s.dueCheckIns.map(::encode)))

    fun encode(s: CoreDoseDetailSnapshot): JSONObject = JSONObject()
        .put("compoundId", s.compoundId)
        .put(
            "tabs",
            JSONArray(
                s.tabs.map {
                    JSONObject().put("metricKey", it.metricKey).put("nWith", it.nWith).put("nWithout", it.nWithout)
                        .num("meanWith", it.meanWith.toDouble()).num("meanWithout", it.meanWithout.toDouble())
                        .num("meanDiff", it.meanDiff.toDouble()).num("lag1Rho", it.lag1Rho.toDouble())
                        .num("ar1Vif", it.ar1Vif.toDouble()).num("adjustedCiLow", it.adjustedCiLow.toDouble())
                        .num("adjustedCiHigh", it.adjustedCiHigh.toDouble()).optNum("rawP", it.rawP).optNum("holmP", it.holmP)
                        .put("powered", it.powered).put("tone", it.tone.name)
                },
            ),
        )
        .optNum("kdeBandwidthWith", s.kdeBandwidthWith?.toDouble())
        .putIf("kdeGrid", s.kdeGrid?.let { Float32Base64.encode(it.values) })
        .putIf("kdeWith", s.kdeWith?.let { Float32Base64.encode(it.values) })
        .putIf("kdeWithout", s.kdeWithout?.let { Float32Base64.encode(it.values) })
        .put(
            "impact",
            JSONArray(
                s.impact.map {
                    JSONObject().put("canonical", it.canonical).put("outcome", it.outcome).put("nYes", it.nYes).put("nNo", it.nNo)
                        .put("lagDays", it.lagDays).optNum("effectDelta", it.effectDelta).optNum("ciLow", it.ciLow)
                        .optNum("ciHigh", it.ciHigh).optNum("pValue", it.pValue).optNum("adjustedP", it.adjustedP)
                        .put("byRejected", it.byRejected).put("ranked", it.ranked)
                },
            ),
        )
        .put("byAdjustedP", JSONArray(s.byAdjustedP.map(::numberValue)))

    fun encode(s: FoodDaySnapshot): JSONObject = JSONObject()
        .put("dayIso", s.dayIso).put("dayStartEpochSec", s.dayStartEpochSec).put("sampleCount", s.sampleCount)
        .put("intakeKcalPerHour", Float32Base64.encode(s.intakeKcalPerHour.values))
        .put("burnKcalPerHour", Float32Base64.encode(s.burnKcalPerHour.values))
        .put(
            "macroRows",
            JSONArray(
                s.macroRows.map {
                    JSONObject().put("entryId", it.entryId).put("loggedAtEpochSec", it.loggedAtEpochSec).num("kcal", it.kcal)
                        .num("proteinG", it.proteinG).num("carbsG", it.carbsG).num("fatG", it.fatG).put("source", it.source.name)
                },
            ),
        )
        .put(
            "totals",
            with(s.totals) {
                JSONObject().num("kcal", kcal).num("proteinG", proteinG).num("carbsG", carbsG).num("fatG", fatG)
                    .num("fiberG", fiberG).num("alcoholG", alcoholG)
            },
        )
        .put(
            "derived",
            JSONArray(
                s.derived.map {
                    JSONObject().put("compoundId", it.compoundId).put("slot", it.slot).put("displayUnitLabel", it.displayUnitLabel)
                        .put("source", it.source.name).put("doseCount", it.doseCount)
                        .put("canonicalSamples", Float32Base64.encode(it.canonicalSamples.values))
                },
            ),
        )
        .putIf("aheiWeek", s.aheiWeek?.let(::encode))

    // ---- Decoders: answers (received) and inputs (round-trip tests) ----

    fun decodeZone(o: JSONObject) = ZoneRecord(
        offsetSec = o.getInt("offsetSec"),
        transitions = o.optArr("transitions")?.objects()?.map { ZoneRecord.Transition(it.getLong("epochSec"), it.getInt("offsetSec")) },
    )

    fun decodeDose(o: JSONObject) = DoseRecord(
        id = o.getString("id"), compoundId = o.getString("compoundId"), amount = o.dbl("amount"),
        unit = DoseUnit.valueOf(o.getString("unit")), takenAtEpochSec = o.getLong("takenAtEpochSec"),
        route = o.optStr("route")?.let(Route::valueOf), formulation = o.optStr("formulation")?.let(Formulation::valueOf),
        fedState = o.optStr("fedState")?.let(FedState::valueOf), doseUnknown = o.optBool("doseUnknown"),
        overrideHalfLifeHours = o.optDbl("overrideHalfLifeHours"), scheduleId = o.optStr("scheduleId"),
        externalRefId = o.optStr("externalRefId"), unreadable = o.optBool("unreadable"), utcOffsetSeconds = o.optIntOrNull("utcOffsetSeconds"),
        heldMg = o.optDbl("heldMg"), routeUnrecorded = o.optBool("routeUnrecorded"),
    )

    fun decodeSchedule(o: JSONObject) = ScheduleRecord(
        id = o.getString("id"), compoundId = o.getString("compoundId"), startEpochSec = o.getLong("startEpochSec"),
        active = o.optBool("active"),
        steps = o.getJSONArray("steps").objects().map {
            ScheduleRecord.Step(
                it.getInt("stepIndex"), it.dbl("amount"), DoseUnit.valueOf(it.getString("unit")), it.dbl("intervalHours"),
                it.getInt("durationDays"), it.optStr("label"), it.optStr("stepKind")?.let(ScheduleStepKind::valueOf),
                it.optIntOrNull("targetLocalMin"),
            )
        },
        route = o.optStr("route")?.let(Route::valueOf), formulation = o.optStr("formulation")?.let(Formulation::valueOf),
        endEpochSec = o.optLongOrNull("endEpochSec"), cycleOnDays = o.optLongOrNull("cycleOnDays")?.toInt(),
        cycleOffDays = o.optLongOrNull("cycleOffDays")?.toInt(), cycleAnchorDayIso = o.optStr("cycleAnchorDayIso"),
        stepAdvanceMode = o.optStr("stepAdvanceMode")?.let(StepAdvanceMode::valueOf),
        note = o.optStr("note"), programId = o.optStr("programId"), stackRecipeId = o.optStr("stackRecipeId"),
        trialId = o.optStr("trialId"), startDayIso = o.optStr("startDayIso"),
    )

    private fun decodeSpan(o: JSONObject) = Span(o.getLong("startEpochSec"), o.getLong("endEpochSec"))

    fun decodeTodayInputs(o: JSONObject) = TodayInputs(
        zone = decodeZone(o.getJSONObject("zone")), nowEpochSec = o.getLong("nowEpochSec"), dayIso = o.optStr("dayIso"),
        plannedBedtimeEpochSec = o.optLongOrNull("plannedBedtimeEpochSec"),
        doses = o.getJSONArray("doses").objects().map(::decodeDose), mealEpochsSec = o.getJSONArray("mealEpochsSec").longs(),
        schedules = o.getJSONArray("schedules").objects().map(::decodeSchedule),
        metrics = o.getJSONObject("metrics").let {
            DayMetrics(
                it.optDbl("recoveryPct"), it.optDbl("dayStrain"), it.optDbl("sleepMinutes"), it.optDbl("sleepNeedMinutes"),
                it.optDbl("hrvMs"), it.optDbl("restingHrBpm"), SourceKind.valueOf(it.getString("source")),
            )
        },
        mainNight = o.optObj("mainNight")?.let(::decodeSpan), nadirEpochSec = o.optLongOrNull("nadirEpochSec"),
        momentumDays = o.getJSONArray("momentumDays").objects().map { MomentumDay(it.getString("dayIso"), it.getBoolean("met")) },
        archive = o.getJSONArray("archive").objects().map {
            ArchiveDay(
                it.getString("dayIso"), it.getBoolean("wristValid"), it.optDbl("hrvMs"), it.optIntOrNull("restingHrBpm"),
                it.optDbl("sleepMinutes"), it.optDbl("sleepHrCoverage"), it.dbl("dayStrain"), it.getBoolean("restModeHonored"),
                it.dbl("bedtimeCaffeineMg"), it.getBoolean("hasConfirmedPkDose"),
            )
        },
        activeStackCount = o.getInt("activeStackCount"),
        compoundOverrides = o.getJSONArray("compoundOverrides").objects().map {
            CompoundOverride(it.getString("compoundId"), it.dbl("overrideHalfLifeHours"), it.getString("note"))
        },
        bodyWeightKg = o.optDbl("bodyWeightKg"), bodySex = o.optStr("bodySex"),
        compoundPlaces = o.optObj("compoundPlaces")?.let(::decodeCompoundPlaces),
    )

    private fun decodeCheckIn(o: JSONObject) = CheckIn(
        o.getString("slotKey"), o.getString("compoundId"), o.dbl("doseAmount"), DoseUnit.valueOf(o.getString("doseUnit")),
        o.getLong("scheduledEpochSec"), o.getInt("stepIndex"),
    )

    fun decodeCoreToday(o: JSONObject) = CoreTodaySnapshot(
        dayIso = o.getString("dayIso"), windowStartEpochSec = o.getLong("windowStartEpochSec"),
        windowEndEpochSec = o.getLong("windowEndEpochSec"), nowEpochSec = o.getLong("nowEpochSec"),
        bedtimeEpochSec = o.getLong("bedtimeEpochSec"),
        channels = o.getJSONArray("channels").objects().map {
            CoreTodaySnapshot.Channel(
                compoundId = it.getString("compoundId"), slot = it.getInt("slot"), weight = it.dbl("weight").toFloat(),
                peakInHistoryCanonical = it.dbl("peakInHistoryCanonical"), samples = it.samples("samples"),
                rawCanonicalSamples = it.samples("rawCanonicalSamples"), dosesLeftOut = dosesLeftOut(it),
            )
        },
        milestones = o.getJSONArray("milestones").objects().map {
            CoreTodaySnapshot.Milestone(MilestoneKind.valueOf(it.getString("kind")), it.getLong("epochSec"))
        },
        sleepArc = o.optObj("sleepArc")?.let(::decodeSpan),
        caffeineActiveNowMg = o.dbl("caffeineActiveNowMg"), caffeineAtBedtimeMg = o.dbl("caffeineAtBedtimeMg"),
        momentumStreakDays = o.getInt("momentumStreakDays"), momentumMetToday = o.getBoolean("momentumMetToday"),
        momentumMetLast7 = o.getInt("momentumMetLast7"),
        dueCheckIns = o.getJSONArray("dueCheckIns").objects().map(::decodeCheckIn),
        twinLevel = o.getInt("twinLevel"), twinLifetimeXp = o.getLong("twinLifetimeXp"),
        twinUnlockedGearMask = o.getLong("twinUnlockedGearMask"),
        landmarkTiers = o.getJSONArray("landmarkTiers").let { a -> List(a.length()) { a.getInt(it) } },
        doseMarks = o.optArr("doseMarks")?.objects()?.map {
            CoreTodaySnapshot.DoseMark(it.getString("compoundId"), it.getLong("takenAtEpochSec"))
        }.orEmpty(),
        moreChannelIds = o.optArr("moreChannelIds")?.strings().orEmpty(),
        bedtimeAssumed = o.optStr("bedtimeAssumed"),
        weightAssumed = o.optStr("weightAssumed"),
        onBoard = o.optObj("onBoard")?.let {
            OnBoardAnswer(
                it.getJSONArray("compoundIds").strings(), it.getJSONArray("almostGoneIds").strings(),
                it.getJSONArray("withoutLevelIds").strings(),
            )
        },
    )

    fun decodeCoreSubstances(o: JSONObject) = CoreSubstancesSnapshot(
        riverStartEpochSec = o.getLong("riverStartEpochSec"), riverEndEpochSec = o.getLong("riverEndEpochSec"),
        nowEpochSec = o.getLong("nowEpochSec"),
        rivers = o.getJSONArray("rivers").objects().map {
            CoreSubstancesSnapshot.River(
                it.getString("compoundId"), it.getInt("slot"), it.dbl("peakCanonical"), it.samples("centralSamples"),
                it.samples("totalSamples"),
            )
        },
        onBoard = o.getJSONArray("onBoard").objects().map {
            CoreSubstancesSnapshot.OnBoard(
                it.getString("compoundId"), it.dbl("activeNowCanonical"), it.optLongOrNull("clearBelowEpochSec"),
                it.optStr("displayUnitLabel").orEmpty(), it.optDbl("halfLifeHours"), it.optDbl("fractionRemainingInOneHour"),
                dosesLeftOut(it),
            )
        },
        onBoardMassTotalMg = o.dbl("onBoardMassTotalMg"),
        forecasts = o.getJSONArray("forecasts").objects().map {
            CoreSubstancesSnapshot.Forecast(
                it.getString("scheduleId"), it.getString("compoundId"), it.getLong("startEpochSec"), it.getLong("stepSec"),
                it.getJSONArray("plannedDoseEpochsSec").longs(), it.samples("centralSamples"),
            )
        },
        overlaps = o.getJSONArray("overlaps").objects().map {
            CoreSubstancesSnapshot.Overlap(
                OverlapKind.valueOf(it.getString("kind")), it.getJSONArray("compoundIds").strings(), it.getLong("startEpochSec"),
                it.getLong("endEpochSec"), it.optStr("headline").orEmpty(), it.optStr("detail").orEmpty(),
                it.optStr("citation").orEmpty(),
            )
        },
        dueCheckIns = o.getJSONArray("dueCheckIns").objects().map(::decodeCheckIn),
        almostGoneIds = o.optArr("almostGoneIds")?.strings().orEmpty(),
        withoutLevelIds = o.optArr("withoutLevelIds")?.strings().orEmpty(),
        weightAssumed = o.optStr("weightAssumed"),
    )

    fun decodeCoreDoseDetail(o: JSONObject) = CoreDoseDetailSnapshot(
        compoundId = o.getString("compoundId"),
        tabs = o.getJSONArray("tabs").objects().map {
            CoreDoseDetailSnapshot.Tab(
                metricKey = it.getString("metricKey"), nWith = it.getInt("nWith"), nWithout = it.getInt("nWithout"),
                meanWith = it.dbl("meanWith").toFloat(), meanWithout = it.dbl("meanWithout").toFloat(),
                meanDiff = it.dbl("meanDiff").toFloat(), lag1Rho = it.dbl("lag1Rho").toFloat(), ar1Vif = it.dbl("ar1Vif").toFloat(),
                adjustedCiLow = it.dbl("adjustedCiLow").toFloat(), adjustedCiHigh = it.dbl("adjustedCiHigh").toFloat(),
                rawP = it.optDbl("rawP"), holmP = it.optDbl("holmP"), powered = it.getBoolean("powered"),
                tone = Tone.valueOf(it.getString("tone")),
            )
        },
        kdeBandwidthWith = o.optDbl("kdeBandwidthWith")?.toFloat(), kdeGrid = o.optSamples("kdeGrid"),
        kdeWith = o.optSamples("kdeWith"), kdeWithout = o.optSamples("kdeWithout"),
        impact = o.getJSONArray("impact").objects().map {
            CoreDoseDetailSnapshot.ImpactRow(
                it.getString("canonical"), it.getString("outcome"), it.getInt("nYes"), it.getInt("nNo"), it.getInt("lagDays"),
                it.optDbl("effectDelta"), it.optDbl("ciLow"), it.optDbl("ciHigh"), it.optDbl("pValue"), it.optDbl("adjustedP"),
                it.getBoolean("byRejected"), it.getBoolean("ranked"),
            )
        },
        byAdjustedP = o.getJSONArray("byAdjustedP").let { a -> List(a.length()) { numberOf(a.get(it)) } },
    )

    private fun decodeAhei(o: JSONObject) = AheiScore(
        score = o.dbl("score"),
        parts = o.getJSONArray("parts").objects().map {
            AheiScore.Part(it.getString("component"), it.dbl("points"), it.dbl("amountPerDay"), it.getBoolean("isLimit"))
        },
        loggedDays = o.getInt("loggedDays"), processedShare = o.optDbl("processedShare"),
    )

    fun decodeFoodDay(o: JSONObject) = FoodDaySnapshot(
        dayIso = o.getString("dayIso"), dayStartEpochSec = o.getLong("dayStartEpochSec"), sampleCount = o.getInt("sampleCount"),
        intakeKcalPerHour = o.samples("intakeKcalPerHour"), burnKcalPerHour = o.samples("burnKcalPerHour"),
        macroRows = o.getJSONArray("macroRows").objects().map {
            FoodDaySnapshot.MacroRow(
                it.getString("entryId"), it.getLong("loggedAtEpochSec"), it.dbl("kcal"), it.dbl("proteinG"), it.dbl("carbsG"),
                it.dbl("fatG"), SourceKind.valueOf(it.getString("source")),
            )
        },
        totals = o.getJSONObject("totals").let {
            FoodDaySnapshot.Totals(it.dbl("kcal"), it.dbl("proteinG"), it.dbl("carbsG"), it.dbl("fatG"), it.dbl("fiberG"), it.dbl("alcoholG"))
        },
        derived = o.getJSONArray("derived").objects().map {
            FoodDaySnapshot.DerivedChannel(
                it.getString("compoundId"), it.getInt("slot"), it.getString("displayUnitLabel"),
                SourceKind.valueOf(it.getString("source")), it.getInt("doseCount"), it.samples("canonicalSamples"),
            )
        },
        aheiWeek = o.optObj("aheiWeek")?.let(::decodeAhei),
    )

    // ---- JSON helpers ----

    /** A finite number as itself; NaN and the infinities as Swift's `convertToString` strings. */
    private fun numberValue(d: Double): Any = when {
        d.isNaN() -> "NaN"
        d == Double.POSITIVE_INFINITY -> "Infinity"
        d == Double.NEGATIVE_INFINITY -> "-Infinity"
        else -> d
    }

    private fun numberOf(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> throw IllegalArgumentException("not a number: $v")
    }

    private fun JSONObject.num(key: String, d: Double): JSONObject = put(key, numberValue(d))
    private fun JSONObject.optNum(key: String, d: Double?): JSONObject = if (d == null) this else num(key, d)
    /** The core's words for the doses an answer left out, as they stand in it. */
    private fun encode(left: DosesLeftOutDto?): JSONObject? = left?.let {
        JSONObject(GoldenSnapshotContract.json.encodeToString(DosesLeftOutDto.serializer(), it))
    }

    private fun dosesLeftOut(o: JSONObject): DosesLeftOutDto? =
        o.optJSONObject("dosesLeftOut")?.let { GoldenSnapshotContract.json.decodeFromString(DosesLeftOutDto.serializer(), it.toString()) }

    private fun encodeCompoundPlaces(places: Map<String, Int>): JSONObject = JSONObject().apply {
        for ((id, place) in places.entries.sortedBy { it.key }) put(id, place)
    }

    private fun decodeCompoundPlaces(o: JSONObject): Map<String, Int> = linkedMapOf<String, Int>().apply {
        for (id in o.keys().asSequence().sorted()) put(id, o.getInt(id))
    }

    private fun JSONObject.putIf(key: String, v: Any?): JSONObject = if (v == null) this else put(key, v)
    private fun JSONObject.dbl(key: String): Double = numberOf(get(key))
    private fun JSONObject.optDbl(key: String): Double? = if (isNull(key)) null else numberOf(get(key))
    private fun JSONObject.optStr(key: String): String? = if (isNull(key)) null else getString(key)
    private fun JSONObject.optBool(key: String): Boolean? = if (isNull(key)) null else getBoolean(key)
    private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else getLong(key)
    private fun JSONObject.optIntOrNull(key: String): Int? = if (isNull(key)) null else getInt(key)
    private fun JSONObject.optObj(key: String): JSONObject? = if (isNull(key)) null else getJSONObject(key)
    private fun JSONObject.optArr(key: String): JSONArray? = if (isNull(key)) null else getJSONArray(key)
    private fun JSONObject.samples(key: String) = Float32Samples(Float32Base64.decode(getString(key)))
    private fun JSONObject.optSamples(key: String): Float32Samples? = optStr(key)?.let { Float32Samples(Float32Base64.decode(it)) }
    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
    private fun JSONArray.longs(): List<Long> = List(length()) { getLong(it) }
    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
}
