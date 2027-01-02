package com.noop.core

import android.content.Context
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.CaffeineBatemanAssessment
import com.noop.biohack.CaffeineBedtimeAssessment
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.EthanolSamplePoint
import com.noop.biohack.pk.MultiCompoundYAxisMode
import com.noop.biohack.pk.PkBiometricDayPoint
import com.noop.biohack.pk.PkBiometricOverlaySummary
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkMultiCompoundChartData
import com.noop.biohack.pk.PkNormalizedSeries
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.PkTrialAdvice
import com.noop.biohack.pk.SteadyStateSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/**
 * The pure way into the core's level arithmetic (Swift `CorePk`, `pk.*`, ADR-002).
 *
 * A level has one owner, `PkEngine` in the core. Android reaches it two ways: through a `biohack.*` op where the
 * caller stands in a suspend body and the core reads the dose journal, and through this file where it does not.
 * Everything a `pk.` op needs is in its arguments, so it opens no store, takes no lock and answers on the thread that
 * called it. That is what lets a page ask for a level from a `remember`, where a `biohack.*` op may not go
 * (`tools/perf/p07_main_thread.py`).
 *
 * Nothing here works a level out. Every function encodes what the caller already holds, hands it to the core and
 * reads the answer back into the model types of `:biohack-core`.
 *
 * With the native core absent (a JVM unit test, a build without `libgoose_core.so`) every call throws
 * [CorePkUnavailable]. A caller shows the level as missing with that reason; it never falls back to arithmetic of its
 * own, because there is no second implementation to fall back to.
 */
object CorePk {
    const val CATALOG = "pk.catalog"
    const val CAFFEINE_AT_BEDTIME = "pk.caffeineAtBedtime"
    const val CAFFEINE_ON_BOARD = "pk.caffeineOnBoard"
    const val CURVE = "pk.curve"
    const val LEVELS = "pk.levels"
    const val DOSE_PREVIEW = "pk.dosePreview"
    const val STEADY_STATE = "pk.steadyState"
    const val TRIAL_PROTOCOL_ADVICE = "pk.trialProtocolAdvice"
    const val BIOMETRIC_OVERLAY = "pk.biometricOverlay"
    const val MULTI_COMPOUND_24H = "pk.multiCompound24h"
    const val MULTI_COMPOUND_SERIES = "pk.multiCompoundSeries"
    const val RECOMMENDED_LOOKBACK = "pk.recommendedLookback"

    /**
     * Test-only stand-in for JNI, as [CoreBiohack.callSeam] is for the store ops: when set it answers in place of
     * [CoreRuntime.callPure], so JVM tests can hold the wire against the core's own fixtures.
     */
    @Volatile
    internal var callSeam: ((op: String, args: String) -> String)? = null

    /** Whether a `pk.` call can be made in this process at all. */
    val available: Boolean
        get() = callSeam != null || CoreRuntime.pureAvailable

    /** One immutable asset snapshot per reader. A failed initialization can be retried. */
    class CatalogScope(private val load: () -> List<PkCompoundSpec>) {
        val specs by lazy { load() }
    }

    /** Read on the owner's IO dispatcher. Only Swift interprets TSV rows and resolves collisions. */
    fun catalog(context: Context?): List<PkCompoundSpec> {
        if (context == null || !available) return ClinicalCatalog.ALL
        val assets = context.applicationContext?.assets ?: context.assets ?: return ClinicalCatalog.ALL
        val tsv = try {
            assets.open("pk-dosewiki-cc0.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: java.io.FileNotFoundException) {
            return ClinicalCatalog.ALL
        }
        return loadCatalog(tsv)
    }

    internal fun loadCatalog(tsv: String?): List<PkCompoundSpec> {
        val revision = "bundled"
        val answer = ask(PureCoreOp.CATALOG, JSONObject().put("revision", revision).putIf("tsv", tsv))
        val rows = answer.getJSONArray("specs")
        val clinicalCount = answer.getInt("clinicalCount")
        val specs = List(rows.length()) { BiohackJsonCodec.decodeCustomCompound(rows.getJSONObject(it).toString()) }
        if (answer.getString("revision") != revision || clinicalCount != ClinicalCatalog.ALL.size ||
            specs.take(clinicalCount) != ClinicalCatalog.ALL || specs.distinctBy { it.compoundId }.size != specs.size
        ) throw CorePkUnavailable("Incompatible compound catalogue", null)
        return specs
    }

    // ---- The questions ----

    /**
     * Caffeine at a planned bedtime from [doses], by the model the caller names.
     *
     * [bateman] is `Pharmacokinetics.assessCaffeineAtBedtimeBateman` (oral absorption, fed lag, depot, clear-by);
     * false is `assessCaffeineAtBedtime`, the legacy instantaneous decay, whose answer has `base` and nothing else.
     */
    fun caffeineAtBedtime(
        doses: List<PkDoseInput>,
        bedtimeEpochSec: Long,
        mealEpochsSec: List<Long> = emptyList(),
        overrideHalfLifeHours: Double? = null,
        bateman: Boolean = true,
    ): CaffeineAtBedtime {
        val args = JSONObject()
            .put("model", if (bateman) "bateman" else "instantaneous")
            .put("doses", doses(doses))
            .put("bedtimeEpochSec", bedtimeEpochSec)
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .optNum("overrideHalfLifeHours", overrideHalfLifeHours)
        val o = ask(PureCoreOp.CAFFEINE_AT_BEDTIME, args)
        val residual = o.optDbl("residualMgAtBedtime")
        val assessment = if (residual == null) {
            null
        } else {
            CaffeineBatemanAssessment(
                base = CaffeineBedtimeAssessment(
                    residualMgAtBedtime = residual,
                    totalDailyMg = o.optDbl("totalDailyMg") ?: 0.0,
                    riskTier = enumOf<CaffeineRiskTier>(o.getString("riskTier")),
                    hoursSinceLastDose = o.optDbl("hoursSinceLastDose"),
                    summary = o.optString("summary", ""),
                ),
                depotMgAtBedtime = o.optDbl("depotMgAtBedtime") ?: 0.0,
                totalBodyMgAtBedtime = o.optDbl("totalBodyMgAtBedtime") ?: residual,
                clearBelowCautionEpochSec = o.optLongOrNull("clearBelowCautionEpochSec"),
                hasUnknownDose = o.optBoolean("hasUnknownDose", false),
                provenanceTier = enumOf<PkProvenanceTier>(o.optString("provenanceTier", PkProvenanceTier.PEER_REVIEWED_CLINICAL.name)),
            )
        }
        val leftOut = o.getJSONObject0("dosesLeftOut")
        return CaffeineAtBedtime(
            assessment = assessment,
            summary = o.optString("summary", ""),
            dosesLeftOutText = leftOut?.optStringOrNull("text"),
            dosesLeftOutCount = leftOut?.getInt("count") ?: 0,
        )
    }

    /**
     * What the core says about caffeine at a bedtime.
     *
     * [assessment] is absent when caffeine was taken and no dose of it can be used (every one in mL of unknown
     * strength, or in a unit that does not measure it). That is not zero and not a failure: [dosesLeftOutText] is the
     * core's own words for it, and a page shows those instead of a number.
     */
    data class CaffeineAtBedtime(
        val assessment: CaffeineBatemanAssessment?,
        val summary: String,
        val dosesLeftOutText: String?,
        val dosesLeftOutCount: Int,
    )

    /** Caffeine on board at [atEpochSec], from the doses of the 72 h before it (`GoosePkSampling.caffeineMg`). */
    fun caffeineOnBoardMg(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        mealEpochsSec: List<Long>,
        atEpochSec: Long,
        bodyContext: PkBodyContext? = null,
    ): Double {
        val args = JSONObject()
            .put("spec", spec(spec))
            .put("doses", doses(doses))
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .put("atEpochSec", atEpochSec)
            .body(bodyContext)
        return ask(PureCoreOp.CAFFEINE_ON_BOARD, args).dbl("activeMg")
    }

    /** One compound's level at each of [epochsSec], and its peak over a history window where one is asked for. */
    fun levels(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        epochsSec: LongArray,
        mealEpochsSec: List<Long>,
        historyStartEpochSec: Long? = null,
        historyEndEpochSec: Long? = null,
        bodyContext: PkBodyContext? = null,
        legacyDefaultRouteKinetics: Boolean = false,
    ): Levels {
        val args = JSONObject()
            .put("spec", spec(spec))
            .put("doses", doses(doses))
            .put("epochsSec", JSONArray().apply { epochsSec.forEach { put(it) } })
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .putIf("historyStartEpochSec", historyStartEpochSec)
            .putIf("historyEndEpochSec", historyEndEpochSec)
            .body(bodyContext)
        if (legacyDefaultRouteKinetics) args.put("legacyDefaultRouteKinetics", true)
        val o = ask(PureCoreOp.LEVELS, args)
        return Levels(
            central = o.doubleArray("central"),
            total = o.doubleArray("total"),
            displayUnitLabel = o.optString("displayUnitLabel", ""),
            historyPeak = o.optDbl("historyPeak"),
        )
    }

    /** `A_central` and the total body amount at each instant asked for, with the peak of a history window. */
    data class Levels(
        val central: DoubleArray,
        val total: DoubleArray,
        val displayUnitLabel: String,
        val historyPeak: Double?,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Levels && central.contentEquals(other.central) && total.contentEquals(other.total) &&
                displayUnitLabel == other.displayUnitLabel && historyPeak == other.historyPeak

        override fun hashCode(): Int =
            (((central.contentHashCode() * 31) + total.contentHashCode()) * 31 + displayUnitLabel.hashCode()) * 31 +
                (historyPeak?.hashCode() ?: 0)
    }

    /**
     * One compound's whole curve over `[startEpochSec, endEpochSec]` (`PkEngine.evaluateCurve`).
     *
     * [clearBelowThresholdCanonical] keeps the engine's three cases apart (D34 B2): null is the compound's own
     * threshold, [NO_CLEAR_BELOW] is no clear-below time at all, any other number is that threshold.
     */
    fun curve(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext? = null,
        mealEpochsSec: List<Long> = emptyList(),
        clearBelowThresholdCanonical: Double? = null,
        legacyDefaultRouteKinetics: Boolean = false,
    ): PkCurveResult = projectCurve(
        spec, doses, startEpochSec, endEpochSec, stepSec, bodyContext, mealEpochsSec,
        clearBelowThresholdCanonical, legacyDefaultRouteKinetics,
    ).curve

    internal data class Readout(
        val epochSec: Long,
        val low: Double,
        val nominal: Double,
        val high: Double,
        val unitLabel: String,
    )

    internal data class Window(val start: Readout, val peak: Readout, val end: Readout)

    internal data class CurveProjection(
        val curve: PkCurveResult,
        val window: Window?,
        val plot: List<Float>,
        val dosesLeftOutText: String?,
    )

    private fun JSONObject.readout(key: String): Readout = getJSONObject(key).run {
        Readout(getLong("epochSec"), dbl("low"), dbl("nominal"), dbl("high"), getString("unitLabel"))
    }

    internal fun projectCurve(
        spec: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext? = null,
        mealEpochsSec: List<Long> = emptyList(),
        clearBelowThresholdCanonical: Double? = null,
        legacyDefaultRouteKinetics: Boolean = false,
        window: LongRange? = null,
        plotEndEpochSec: Long? = null,
    ): CurveProjection {
        val args = JSONObject()
            .put("spec", spec(spec))
            .put("doses", doses(doses))
            .put("startEpochSec", startEpochSec)
            .put("endEpochSec", endEpochSec)
            .put("stepSec", stepSec)
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .body(bodyContext)
        if (legacyDefaultRouteKinetics) args.put("legacyDefaultRouteKinetics", true)
        when {
            clearBelowThresholdCanonical == null -> Unit
            clearBelowThresholdCanonical == NO_CLEAR_BELOW -> args.put("clearBelowThresholdCanonical", false)
            else -> args.optNum("clearBelowThresholdCanonical", clearBelowThresholdCanonical)
        }
        window?.let {
            args.put("window", JSONObject().put("start", it.first).put("end", it.last))
        }
        args.putIf("plotEndEpochSec", plotEndEpochSec)
        val answer = ask(PureCoreOp.CURVE, args)
        val samples = answer.getJSONObject0("window")?.run {
            Window(readout("start"), readout("peak"), readout("end"))
        }
        return CurveProjection(
            curve = decodeCurve(answer),
            window = samples,
            plot = if (answer.has("plot")) answer.doubleList("plot").map { it.toFloat() } else emptyList(),
            dosesLeftOutText = answer.getJSONObject0("dosesLeftOut")?.getString("text"),
        )
    }

    /** [curve]'s "no clear-below time at all", which a null argument must never be read as. */
    val NO_CLEAR_BELOW: Double = Double.NEGATIVE_INFINITY

    /** The capture sheet's two series and its bedtime readings (`GooseDosePreviewEngine.evaluate`). */
    fun dosePreview(
        spec: PkCompoundSpec,
        existingDoses: List<PkDoseInput>,
        proposedDose: PkDoseInput?,
        mealEpochsSec: List<Long>,
        startEpochSec: Long,
        bedtimeEpochSec: Long,
        displayUnit: DoseUnit? = null,
        steps: Int = 48,
    ): DosePreview {
        val args = JSONObject()
            .put("spec", spec(spec))
            .put("existingDoses", doses(existingDoses))
            .putIf("proposedDose", proposedDose?.let(::dose))
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .put("startEpochSec", startEpochSec)
            .put("bedtimeEpochSec", bedtimeEpochSec)
            .putIf("displayUnit", displayUnit?.name)
            .put("steps", steps)
        val o = ask(PureCoreOp.DOSE_PREVIEW, args)
        return DosePreview(
            compoundId = o.getString("compoundId"),
            startEpochSec = o.getLong("startEpochSec"),
            horizonSec = o.getLong("horizonSec"),
            displayUnit = enumOf<DoseUnit>(o.getString("displayUnit")),
            isKinetic = o.getBoolean("isKinetic"),
            baseline = o.doubleList("baseline"),
            projected = o.doubleList("projected"),
            bedtimeFraction = o.optDbl("bedtimeFraction"),
            bedtimeBaselineDisplay = o.optDbl("bedtimeBaselineDisplay"),
            bedtimeTotalDisplay = o.optDbl("bedtimeTotalDisplay"),
            bedtimeDeltaDisplay = o.optDbl("bedtimeDeltaDisplay"),
            bedtimeTotalCanonicalMg = o.optDbl("bedtimeTotalCanonicalMg"),
        )
    }

    /** `GooseDosePreviewEngine.CurvePreview`, field for field. */
    data class DosePreview(
        val compoundId: String,
        val startEpochSec: Long,
        val horizonSec: Long,
        val displayUnit: DoseUnit,
        val isKinetic: Boolean,
        val baseline: List<Double>,
        val projected: List<Double>,
        val bedtimeFraction: Double?,
        val bedtimeBaselineDisplay: Double?,
        val bedtimeTotalDisplay: Double?,
        val bedtimeDeltaDisplay: Double?,
        val bedtimeTotalCanonicalMg: Double?,
    )

    /** The steady-state projection a Substances overlay draws (`PkSteadyStateView.evaluate`). */
    fun steadyState(
        doseCanonical: Double,
        bioavailability: Double,
        halfLifeHours: Double,
        timeToPeakHours: Double,
        intervalHours: Double,
        currentCentralCanonical: Double? = null,
        compoundId: String? = null,
    ): SteadyStateSummary {
        val args = JSONObject()
            .putIf("compoundId", compoundId)
            .optNum("doseCanonical", doseCanonical)
            .optNum("bioavailability", bioavailability)
            .optNum("halfLifeHours", halfLifeHours)
            .optNum("timeToPeakHours", timeToPeakHours)
            .optNum("intervalHours", intervalHours)
            .optNum("currentCentralCanonical", currentCentralCanonical)
        val o = ask(PureCoreOp.STEADY_STATE, args)
        return SteadyStateSummary(
            intervalHours = o.dbl("intervalHours"),
            accumulationRatio = o.dbl("accumulationRatio"),
            steadyStateTmaxHours = o.dbl("steadyStateTmaxHours"),
            steadyStateTroughCanonical = o.dbl("steadyStateTroughCanonical"),
            steadyStatePeakCanonical = o.dbl("steadyStatePeakCanonical"),
            hoursTo90Pct = o.dbl("hoursTo90Pct"),
            hoursTo95Pct = o.dbl("hoursTo95Pct"),
            hoursTo97Pct = o.dbl("hoursTo97Pct"),
            exactWashoutHoursTo3Pct = o.dbl("exactWashoutHoursTo3Pct"),
            currentFractionOfSteadyStatePeak = o.optDbl("currentFractionOfSteadyStatePeak"),
        )
    }

    /** The N-of-1 washout and ramp the Lab screen shows (`PkTrialProtocolAdvice.advise`). */
    fun trialProtocolAdvice(
        compoundId: String,
        customSpec: PkCompoundSpec? = null,
        overrideHalfLifeHours: Double? = null,
        defaultWashoutDays: Int = 7,
    ): PkTrialAdvice {
        val args = JSONObject()
            .put("compoundId", compoundId)
            .putIf("customSpec", customSpec?.let { JSONObject(BiohackJsonCodec.encodeCustomCompound(it)) })
            .optNum("overrideHalfLifeHours", overrideHalfLifeHours)
            .put("defaultWashoutDays", defaultWashoutDays)
        val o = ask(PureCoreOp.TRIAL_PROTOCOL_ADVICE, args)
        return PkTrialAdvice(
            compoundId = o.getString("compoundId"),
            recommendedWashoutDays = o.getInt("recommendedWashoutDays"),
            exactWashoutHours = o.optDbl("exactWashoutHours"),
            steadyStateRampDays = if (o.has("steadyStateRampDays") && !o.isNull("steadyStateRampDays")) o.getInt("steadyStateRampDays") else null,
            isTissueStored = o.getBoolean("isTissueStored"),
            isNonKinetic = o.getBoolean("isNonKinetic"),
            rationale = o.optString("rationale", ""),
        )
    }

    /** Daily PK load next to daily RHR and HRV over `[windowStartDayIso, windowEndDayIso]` (`PkEngine.evaluateBiometricOverlay`). */
    fun biometricOverlay(
        spec: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        dailyRhrBpm: Map<String, Double>,
        dailyHrvMs: Map<String, Double>,
        windowStartDayIso: String,
        windowEndDayIso: String,
        mealEpochsSec: List<Long> = emptyList(),
        titrationMarkersByDay: Map<String, String> = emptyMap(),
        zone: ZoneId,
        legacyDefaultRouteKinetics: Boolean = false,
    ): PkBiometricOverlaySummary {
        val anchorInstant = runCatching { LocalDate.parse(windowEndDayIso).atStartOfDay(zone).toInstant() }
            .getOrElse { Instant.EPOCH }
        val args = JSONObject()
            .put("spec", spec(spec))
            .put("confirmedDoses", doses(confirmedDoses))
            .put("dailyRhrBpm", doubleMap(dailyRhrBpm))
            .put("dailyHrvMs", doubleMap(dailyHrvMs))
            .put("windowStartDayIso", windowStartDayIso)
            .put("windowEndDayIso", windowEndDayIso)
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .put("titrationMarkersByDay", JSONObject(titrationMarkersByDay))
            .put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(zone, anchorInstant)))
        if (legacyDefaultRouteKinetics) args.put("legacyDefaultRouteKinetics", true)
        val o = ask(PureCoreOp.BIOMETRIC_OVERLAY, args)
        val daysArr = o.getJSONArray("days")
        val days = List(daysArr.length()) { i ->
            val d = daysArr.getJSONObject(i)
            PkBiometricDayPoint(
                dayIso = d.getString("dayIso"),
                pkMeanCanonical = d.dbl("pkMeanCanonical"),
                pkPeakCanonical = d.dbl("pkPeakCanonical"),
                pkTroughCanonical = d.dbl("pkTroughCanonical"),
                restingHrBpm = d.optDbl("restingHrBpm"),
                hrvMs = d.optDbl("hrvMs"),
                titrationStepLabel = d.optStringOrNull("titrationStepLabel"),
            )
        }
        return PkBiometricOverlaySummary(
            compoundId = o.getString("compoundId"),
            days = days,
            preStartBaselineRhrBpm = o.optDbl("preStartBaselineRhrBpm"),
            recent14dMeanRhrBpm = o.optDbl("recent14dMeanRhrBpm"),
            deltaRhrBpm = o.optDbl("deltaRhrBpm"),
            preStartBaselineHrvMs = o.optDbl("preStartBaselineHrvMs"),
            recent14dMeanHrvMs = o.optDbl("recent14dMeanHrvMs"),
            deltaHrvMs = o.optDbl("deltaHrvMs"),
        )
    }

    data class MultiCompound24h(
        val curves: List<PkCurveResult>,
        val chart: PkMultiCompoundChartData,
    )

    /** Evaluates multiple compounds over `[startEpochSec, endEpochSec]` and builds the 24h chart in one call. */
    fun multiCompound24h(
        compoundsWithDoses: List<Pair<PkCompoundSpec, List<PkDoseInput>>>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext? = null,
        mealEpochsSec: List<Long> = emptyList(),
        legacyDefaultRouteKinetics: Boolean = false,
    ): MultiCompound24h {
        val compoundsArr = JSONArray()
        for ((s, d) in compoundsWithDoses) {
            compoundsArr.put(
                JSONObject()
                    .put("spec", spec(s))
                    .put("doses", doses(d)),
            )
        }
        val args = JSONObject()
            .put("compounds", compoundsArr)
            .put("startEpochSec", startEpochSec)
            .put("endEpochSec", endEpochSec)
            .put("stepSec", stepSec)
            .put("mealEpochsSec", JSONArray(mealEpochsSec))
            .body(bodyContext)
        if (legacyDefaultRouteKinetics) args.put("legacyDefaultRouteKinetics", true)
        val o = ask(PureCoreOp.MULTI_COMPOUND_24H, args)
        val curvesArr = o.getJSONArray("curves")
        val curves = List(curvesArr.length()) { i -> decodeCurve(curvesArr.getJSONObject(i)) }
        val chart = decodeMultiCompoundChart(o.getJSONObject("chart"))
        return MultiCompound24h(curves = curves, chart = chart)
    }

    /** Builds exact-unit vs `% of own peak` series from evaluated curves (`PkForecast.buildMultiCompoundSeries`). */
    fun multiCompoundSeries(evaluated: List<Pair<PkCompoundSpec, PkCurveResult>>): PkMultiCompoundChartData {
        val items = JSONArray()
        for ((s, res) in evaluated) {
            val item = JSONObject()
                .put("compoundId", s.id)
                .put("compoundName", s.name)
            when (res) {
                is PkCurveResult.SystemicMassCurve -> {
                    item.put("kind", "systemicMass")
                    item.put("displayUnit", res.displayUnit.name)
                    item.optNum("peak", res.peakCanonical)
                    item.put(
                        "points",
                        JSONArray().apply {
                            for (p in res.points) {
                                put(JSONObject().put("epochSec", p.epochSec).optNum("value", p.centralCanonical))
                            }
                        },
                    )
                }
                is PkCurveResult.EthanolBacCurve -> {
                    item.put("kind", "ethanolBac")
                    item.optNum("peak", res.peakMichaelisMentenBacGdL)
                    item.put(
                        "points",
                        JSONArray().apply {
                            for (p in res.points) {
                                put(JSONObject().put("epochSec", p.epochSec).optNum("value", p.michaelisMentenGdL))
                            }
                        },
                    )
                }
                is PkCurveResult.PhaseEnvelopeCurve -> {
                    item.put("kind", "phaseEnvelope")
                    item.optNum("peak", res.peakIntensity)
                    item.put(
                        "points",
                        JSONArray().apply {
                            for (p in res.points) {
                                put(JSONObject().put("epochSec", p.epochSec).optNum("value", p.centralCanonical))
                            }
                        },
                    )
                }
                is PkCurveResult.SaturationTimeline -> item.put("kind", "saturationTimeline")
                is PkCurveResult.NonKinetic -> item.put("kind", "nonKinetic")
            }
            items.put(item)
        }
        val o = ask(PureCoreOp.MULTI_COMPOUND_SERIES, JSONObject().put("evaluated", items))
        return decodeMultiCompoundChart(o)
    }

    /** `PkSteadyState.recommendedLookbackSec(maxHalfLifeHours)` in seconds. */
    fun recommendedLookbackSec(maxHalfLifeHours: Double): Long {
        val o = ask(PureCoreOp.RECOMMENDED_LOOKBACK, JSONObject().optNum("maxHalfLifeHours", maxHalfLifeHours))
        return o.getLong("lookbackSec")
    }

    // ---- The call ----

    private fun ask(op: PureCoreOp, args: JSONObject): JSONObject {
        val seam = callSeam
        val raw = if (seam != null) seam(op.wireName, args.toString()) else CoreRuntime.callPure(op, args.toString())
        val o = JSONObject(raw)
        if (o.has("error")) {
            val said = if (o.isNull("said")) null else o.optString("said", "").ifBlank { null }
            throw CorePkUnavailable(o.optString("error", "pk call failed"), said)
        }
        return o
    }

    // ---- Encoders ----

    /**
     * Which compound, as the core should resolve it.
     *
     * A compound of the shared catalogue travels as its id alone, with the wearer's personal half-life beside it where
     * they set one. It must never travel as a written-out spec: the catalogue the core compiles in carries each
     * compound's `routeOverrides`, the per-route absorption that the Kotlin `PkCompoundSpec` has no field for, and
     * writing the Kotlin spec out would drop exactly the figures a route other than the default needs. Only a
     * compound the wearer made themselves, which has no route overrides to lose, travels whole.
     */
    private fun spec(spec: PkCompoundSpec): JSONObject {
        val id = spec.compoundId
        val catalog = ClinicalCatalog.findByIdOrAlias(id.slug)
        val useCatalog = catalog != null && spec.provenance.sourceTier != PkProvenanceTier.USER_CUSTOM
        val own = spec.model.halfLifeHoursOrNull
        val catalogHalfLife = catalog?.model?.halfLifeHoursOrNull
        val hasOverride = spec.isUserOverride ||
            (useCatalog && own != null && catalogHalfLife != null && kotlin.math.abs(own - catalogHalfLife) > 1e-9)
        val override = if (useCatalog && own != null && hasOverride) own else null
        return JSONObject()
            .put("compoundId", id.slug)
            .putIf("customSpec", if (!useCatalog) JSONObject(BiohackJsonCodec.encodeCustomCompound(spec)) else null)
            .optNum("overrideHalfLifeHours", override)
    }

    private fun doubleMap(m: Map<String, Double>): JSONObject = JSONObject().apply {
        for ((k, v) in m) optNum(k, v)
    }

    private fun doses(doses: List<PkDoseInput>): JSONArray = JSONArray(doses.map(::dose))

    private fun dose(d: PkDoseInput): JSONObject =
        CoreGooseWire.encode(CoreGooseWire.DoseRecord.of(d))

    // ---- Decoders ----

    private fun decodeCurve(o: JSONObject): PkCurveResult {
        val compoundId = o.getString("compoundId")
        return when (val kind = o.getString("kind")) {
            "systemicMass" -> {
                val c = o.getJSONObject("systemicMass")
                PkCurveResult.SystemicMassCurve(
                    compoundId = compoundId,
                    displayUnit = enumOf<DoseUnit>(c.getString("displayUnit")),
                    points = c.samplePoints("points"),
                    peakCanonical = c.dbl("peakCanonical"),
                    clearBelowThresholdEpochSec = c.optLongOrNull("clearBelowThresholdEpochSec"),
                    steadyStateEstimate = if (c.has("steadyStateEstimate") && !c.isNull("steadyStateEstimate")) {
                        c.getJSONObject("steadyStateEstimate").steadyState()
                    } else {
                        null
                    },
                    hasUnknownDose = c.optBoolean("hasUnknownDose", false),
                    provenanceTier = enumOf<PkProvenanceTier>(c.getString("provenanceTier")),
                    clearBelowLowEpochSec = c.optLongOrNull("clearBelowLowEpochSec"),
                    clearBelowHighEpochSec = c.optLongOrNull("clearBelowHighEpochSec"),
                    halfLifeRangeHoursUsed = c.range("halfLifeRangeLowHours", "halfLifeRangeHighHours"),
                    isRibbonCollapsed = c.optBoolean("isRibbonCollapsed", false),
                )
            }
            "ethanolBac" -> {
                val c = o.getJSONObject("ethanolBac")
                val pts = c.getJSONArray("points")
                PkCurveResult.EthanolBacCurve(
                    compoundId = compoundId,
                    points = List(pts.length()) { i ->
                        val p = pts.getJSONObject(i)
                        EthanolSamplePoint(
                            epochSec = p.getLong("epochSec"),
                            zeroOrderGdL = p.dbl("zeroOrderGdL"),
                            michaelisMentenGdL = p.dbl("michaelisMentenGdL"),
                            mmLowGdL = p.optDbl("mmLowGdL"),
                            mmHighGdL = p.optDbl("mmHighGdL"),
                        )
                    },
                    peakZeroOrderBacGdL = c.dbl("peakZeroOrderBacGdL"),
                    peakMichaelisMentenBacGdL = c.dbl("peakMichaelisMentenBacGdL"),
                    zeroOrderClearedByEpochSec = c.optLongOrNull("zeroOrderClearedByEpochSec"),
                    michaelisMentenClearedByEpochSec = c.optLongOrNull("michaelisMentenClearedByEpochSec"),
                    clearedByEpochSec = c.optLongOrNull("clearedByEpochSec"),
                    disclaimer = c.optString("disclaimer", ""),
                    hasUnknownDose = c.optBoolean("hasUnknownDose", false),
                    clearedByFastEpochSec = c.optLongOrNull("clearedByFastEpochSec"),
                    clearedBySlowEpochSec = c.optLongOrNull("clearedBySlowEpochSec"),
                )
            }
            "saturationTimeline" -> {
                val c = o.getJSONObject("saturationTimeline")
                val days = c.getJSONArray("dailySaturationFraction")
                PkCurveResult.SaturationTimeline(
                    compoundId = compoundId,
                    dailySaturationFraction = List(days.length()) { i ->
                        val d = days.getJSONObject(i)
                        d.getString("dayIso") to d.dbl("fraction")
                    },
                    currentSaturationPct = c.dbl("currentSaturationPct"),
                    estimatedWashoutDays = c.getInt("estimatedWashoutDays"),
                    hasUnknownDose = c.optBoolean("hasUnknownDose", false),
                )
            }
            "nonKinetic" -> {
                val c = o.getJSONObject("nonKinetic")
                PkCurveResult.NonKinetic(
                    compoundId = compoundId,
                    reason = c.optString("reason", ""),
                    linkedBiomarkerKey = c.optStringOrNull("linkedBiomarkerKey"),
                    linkedTelemetry = c.optStringOrNull("linkedTelemetry"),
                    absorptionWindowHours = c.range("absorptionWindowLowHours", "absorptionWindowHighHours"),
                    halfLifeHours = c.optDbl("halfLifeHours"),
                )
            }
            "phaseEnvelope" -> {
                val c = o.getJSONObject("phaseEnvelope")
                PkCurveResult.PhaseEnvelopeCurve(
                    compoundId = compoundId,
                    points = c.samplePoints("points"),
                    peakIntensity = c.dbl("peakIntensity"),
                    onsetNominalEpochSec = c.optLongOrNull("onsetNominalEpochSec"),
                    peakStartNominalEpochSec = c.optLongOrNull("peakStartNominalEpochSec"),
                    peakEndNominalEpochSec = c.optLongOrNull("peakEndNominalEpochSec"),
                    offsetEndFastEpochSec = c.optLongOrNull("offsetEndFastEpochSec"),
                    offsetEndNominalEpochSec = c.optLongOrNull("offsetEndNominalEpochSec"),
                    offsetEndSlowEpochSec = c.optLongOrNull("offsetEndSlowEpochSec"),
                    disclaimer = c.optString("disclaimer", PkCurveResult.PHASE_ENVELOPE_DISCLAIMER),
                    hasUnknownDose = c.optBoolean("hasUnknownDose", false),
                )
            }
            else -> throw CorePkUnavailable("unknown curve kind: $kind", null)
        }
    }

    private fun decodeMultiCompoundChart(o: JSONObject): PkMultiCompoundChartData {
        val mode = enumOf<MultiCompoundYAxisMode>(o.getString("yAxisMode"))
        val arr = o.getJSONArray("series")
        val series = List(arr.length()) { i ->
            val s = arr.getJSONObject(i)
            val ptsArr = s.getJSONArray("points")
            PkNormalizedSeries(
                compoundId = s.getString("compoundId"),
                compoundName = s.getString("compoundName"),
                displayUnit = s.optStringOrNull("displayUnit")?.let { enumOf<DoseUnit>(it) },
                peakValue = s.dbl("peakValue"),
                points = List(ptsArr.length()) { j ->
                    val p = ptsArr.getJSONObject(j)
                    p.getLong("epochSec") to p.dbl("value")
                },
            )
        }
        return PkMultiCompoundChartData(yAxisMode = mode, series = series)
    }

    private fun JSONObject.samplePoints(key: String): List<PkSamplePoint> {
        val arr = getJSONArray(key)
        return List(arr.length()) { i ->
            val p = arr.getJSONObject(i)
            PkSamplePoint(
                epochSec = p.getLong("epochSec"),
                centralCanonical = p.dbl("centralCanonical"),
                totalCanonical = p.dbl("totalCanonical"),
                isProjected = p.optBoolean("isProjected", false),
                centralLowCanonical = p.optDbl("centralLowCanonical"),
                centralHighCanonical = p.optDbl("centralHighCanonical"),
            )
        }
    }

    private fun JSONObject.steadyState(): SteadyStateSummary = SteadyStateSummary(
        intervalHours = dbl("intervalHours"),
        accumulationRatio = dbl("accumulationRatio"),
        steadyStateTmaxHours = dbl("steadyStateTmaxHours"),
        steadyStateTroughCanonical = dbl("steadyStateTroughCanonical"),
        steadyStatePeakCanonical = dbl("steadyStatePeakCanonical"),
        hoursTo90Pct = dbl("hoursTo90Pct"),
        hoursTo95Pct = dbl("hoursTo95Pct"),
        hoursTo97Pct = dbl("hoursTo97Pct"),
        exactWashoutHoursTo3Pct = dbl("exactWashoutHoursTo3Pct"),
        currentFractionOfSteadyStatePeak = optDbl("currentFractionOfSteadyStatePeak"),
    )

    // ---- JSON helpers, the same shapes `CoreBiohack` reads and writes ----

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

    private fun JSONObject.optNum(key: String, d: Double?): JSONObject = if (d == null) this else put(key, numberValue(d))
    private fun JSONObject.putIf(key: String, v: Any?): JSONObject = if (v == null) this else put(key, v)
    private fun JSONObject.dbl(key: String): Double = numberOf(get(key))
    private fun JSONObject.optDbl(key: String): Double? = if (!has(key) || isNull(key)) null else numberOf(get(key))
    private fun JSONObject.optLongOrNull(key: String): Long? = if (!has(key) || isNull(key)) null else getLong(key)
    private fun JSONObject.optStringOrNull(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
    private fun JSONObject.getJSONObject0(key: String): JSONObject? = if (!has(key) || isNull(key)) null else getJSONObject(key)

    private fun JSONObject.range(lowKey: String, highKey: String): ClosedFloatingPointRange<Double>? {
        val low = optDbl(lowKey) ?: return null
        val high = optDbl(highKey) ?: return null
        return low..high
    }

    private fun JSONObject.doubleArray(key: String): DoubleArray {
        val arr = getJSONArray(key)
        return DoubleArray(arr.length()) { numberOf(arr.get(it)) }
    }

    private fun JSONObject.doubleList(key: String): List<Double> {
        val arr = getJSONArray(key)
        return List(arr.length()) { numberOf(arr.get(it)) }
    }

    /** The wearer's body, as the two keys every op that models alcohol takes. Absent is the core's standard body. */
    private fun JSONObject.body(body: PkBodyContext?): JSONObject =
        if (body == null) this else optNum("bodyWeightKg", body.weightKg.takeIf { !body.isWeightAssumed }).put("bodySex", body.sex)

    private inline fun <reified T : Enum<T>> enumOf(raw: String): T =
        enumValues<T>().firstOrNull { it.name == raw }
            ?: throw CorePkUnavailable("the core answered with ${T::class.simpleName} \"$raw\", which this build does not know", null)
}

/**
 * A `pk.` call that gave no answer: the native core is not loaded, or it refused the arguments. There is no second
 * implementation of a level, so a caller that meets this shows the level as missing with [said] where the core wrote
 * words for the person, and never works one out itself.
 */
class CorePkUnavailable(message: String, val said: String?) : RuntimeException(message)
