package com.noop.core

import com.noop.biohack.BlockBootstrapResult
import com.noop.biohack.CausalInterferometerMath
import com.noop.biohack.DatedMetric
import com.noop.biohack.DoseEvent
import com.noop.biohack.EffectDirection
import com.noop.biohack.FalseDiscoveryRate
import com.noop.biohack.InterferometerTabSeries
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalCovariate
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MetricPolarity
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.pk.DoseNight
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.biohack.pk.PkSamplePoint
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.ArchiveDayRecord
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PiezoCueId
import com.noop.biohack.twin.PondBehaviorMode
import com.noop.biohack.twin.PondCameoSpecies
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondWorldState
import com.noop.biohack.twin.SchmittHysteresisResolver
import com.noop.biohack.twin.SplitMix64
import com.noop.biohack.twin.TwinBackdropId
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.biohack.twin.UnlockLedgerEvaluation
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R6-01b-5 unified parity pack relocated to `:app` (`ADR-002`): 1,000 synthetic traces through JNI-backed Swift `CorePk`
 * (`pk.*`), `:biohack-core` stats, and `:biohack-core` twin, checked by parsed value against
 * `noop-android/Tools/parity_cases/biohack/traces_1000.json`.
 *
 * Regenerate: `GOOSE_WRITE_BIOHACK_PARITY=1 ./gradlew -p noop-android/android :app:testDemoDebugUnitTest --tests '*Biohack1000Trace*'`.
 */
class Biohack1000TraceParityGenTest {

    @Test
    fun parityPack() {
        TraceGoldenJson.writeOrVerify(
            TraceGoldenJson.dir("biohack"),
            "GOOSE_WRITE_BIOHACK_PARITY",
            linkedMapOf("traces_1000.json" to pack()),
        )
    }

    private val catalog = ClinicalCatalog.ALL
    private val units = DoseUnit.entries
    private val routes = Route.entries
    private val forms = Formulation.entries
    private val feds = FedState.entries
    private val zoneIds = listOf<ZoneId>(ZoneOffset.UTC, ZoneId.of("Australia/Sydney"), ZoneId.of("America/Santiago"))
    private val tableFrom = Instant.parse("2025-06-01T00:00:00Z")
    private val tableTo = Instant.parse("2027-06-01T00:00:00Z")

    private fun zoneTable(zone: ZoneId): List<Any?> {
        val rules = zone.rules
        val out = ArrayList<List<Long>>()
        var t = rules.nextTransition(tableFrom)
        while (t != null && t.instant.isBefore(tableTo)) {
            out.add(listOf(t.instant.epochSecond, t.offsetAfter.totalSeconds.toLong()))
            t = rules.nextTransition(t.instant)
        }
        return listOf(zone.id, rules.getOffset(tableFrom).totalSeconds, out)
    }

    private fun transitions(zone: ZoneId): List<Long> {
        val out = ArrayList<Long>()
        var t = zone.rules.nextTransition(Instant.parse("2025-09-01T00:00:00Z"))
        while (t != null && t.instant.isBefore(Instant.parse("2027-04-01T00:00:00Z"))) {
            out.add(t.instant.epochSecond)
            t = zone.rules.nextTransition(t.instant)
        }
        return out
    }

    private fun pack(): String {
        val master = Random(0x6007_5EL)
        val traces = (0 until 1000).map { trace(it, master.nextLong()) }
        val head = linkedMapOf<String, Any?>(
            "generator" to "Biohack1000TraceParityGenTest (biohack-core, seed 0x60075E); 100% synthetic",
            "enums" to linkedMapOf(
                "unit" to units, "route" to routes, "form" to forms, "fed" to feds,
                "compound" to catalog.map { it.id }, "state" to TwinStateId.entries, "backdrop" to TwinBackdropId.entries,
                "loop" to CoreLoopId.entries, "prop" to TwinPropId.entries, "piezo" to PiezoCueId.entries,
                "landmark" to PondLandmarkId.entries, "mode" to PondBehaviorMode.entries, "cameo" to PondCameoSpecies.entries,
            ),
            "zones" to zoneIds.map(::zoneTable),
        )
        return head.entries.joinToString(",\n", "{\n", ",\n") { TraceGoldenJson.quote(it.key) + ":" + TraceGoldenJson.j(it.value) } +
            "\"traces\":[\n" + traces.joinToString(",\n") + "\n]\n}\n"
    }

    private fun Random.chance(pct: Int) = nextInt(100) < pct
    private fun <T> Random.pick(xs: List<T>): T = xs[nextInt(xs.size)]

    /** Runs [f]; an exception becomes the discrete marker `"ERR"` (Swift must refuse the same input). */
    private inline fun guard(f: () -> Any?): Any? = try {
        f()
    } catch (_: IllegalArgumentException) {
        "ERR"
    } catch (_: IllegalStateException) {
        "ERR"
    } catch (_: CorePkUnavailable) {
        "ERR"
    }

    private fun o(e: Enum<*>?): Int? = e?.ordinal

    private fun hash(s: String?): Any? = s?.let { listOf(it.length, it.hashCode()) }

    private fun isKinetic(s: PkCompoundSpec) = s.model is KineticModel.Bateman1Comp || s.model is KineticModel.BimodalRelease

    private fun trace(index: Int, seed: Long): String {
        val r = Random(seed)
        val zi = index % 3
        val zone = zoneIds[zi]
        val days = r.nextInt(1, 22)
        val span = days * 86_400L
        val t0 = if (zi == 0) {
            1_767_225_600L + r.nextLong(0, 360) * 86_400L + r.nextLong(0, 1440) * 60L
        } else {
            val ts = transitions(zone)
            ts[(index / 3) % ts.size] - r.nextLong(0, span / 60 + 1) * 60L
        }

        val subset = LinkedHashSet<Int>().apply {
            add(index % catalog.size)
            repeat(r.nextInt(0, 4)) { add(r.nextInt(catalog.size)) }
        }.toList()
        val kineticIdx = subset.filter { isKinetic(catalog[it]) }
        val override: Pair<Int, Double>? = if (kineticIdx.isNotEmpty() && r.chance(25)) {
            val c = r.pick(kineticIdx)
            c to catalog[c].halfLifeHours!! * r.pick(listOf(0.6, 1.7))
        } else null
        val specs = subset.associateWith { c ->
            if (override?.first == c) catalog[c].withUserOverrideHalfLife(override.second) else catalog[c]
        }

        val schedules = ArrayList<List<Any?>>()
        repeat(if (kineticIdx.isEmpty()) 0 else r.nextInt(0, 4)) {
            val c = r.pick(kineticIdx)
            val spec = catalog[c]
            val steps = List(r.nextInt(1, 4)) {
                listOf(
                    spec.defaultDose.amount * r.pick(listOf(0.5, 1.0, 2.0, 3.0)),
                    units.indexOf(spec.defaultDose.unit),
                    r.pick(listOf(8.0, 12.0, 24.0, 48.0, 168.0)),
                    r.nextInt(1, 15),
                )
            }
            schedules.add(
                listOf(
                    c,
                    t0 + r.nextLong(0, days.toLong() + 1) * 86_400L + r.nextLong(0, 1440) * 60L,
                    if (r.chance(90)) 1 else 0,
                    steps,
                ),
            )
        }

        val nDoses = if (index % 50 == 0) 40 else maxOf(subset.size, 1 + (39 * r.nextDouble().let { it * it }).toInt())
        val doses = List(nDoses) { k ->
            val c = if (k < subset.size) subset[k] else r.pick(subset)
            val spec = catalog[c]
            var amount = spec.defaultDose.amount * r.pick(listOf(0.25, 0.5, 1.0, 1.5, 2.0))
            var unit = spec.defaultDose.unit
            if (unit.family == UnitFamily.MASS && r.chance(10)) {
                val u = r.pick(listOf(DoseUnit.MCG, DoseUnit.MG, DoseUnit.G))
                amount = DoseQuantity(amount, unit).convertTo(u).amount
                unit = u
            }
            val route = if (r.chance(5)) r.nextInt(routes.size) else routes.indexOf(spec.defaultRoute)
            val form = if (r.chance(10)) r.nextInt(forms.size) else forms.indexOf(spec.defaultFormulation)
            val hl = spec.halfLifeHours
            val sched = schedules.withIndex().firstOrNull { it.value[0] == c && r.chance(40) }?.index
            val base = listOf(
                c, r.nextLong(0, span / 60), amount, units.indexOf(unit), route, form, r.nextInt(feds.size),
                if (r.chance(5)) 1 else 0,
            )
            val extra = listOf(
                if (hl != null && r.chance(8)) hl * r.pick(listOf(0.5, 1.5, 2.0)) else null,
                if (r.chance(20)) r.nextInt(-48, 57) * 900 else null,
                sched,
            )
            if (extra.all { it == null }) base else base + extra
        }
        val mealMinutes = List(r.nextInt(0, 3 * days + 1)) { r.nextLong(0, span / 60) }
        val meals = mealMinutes.map { t0 + it * 60L }
        val bedtime: Long? = if (r.chance(50)) null else t0 + r.nextLong(0, days.toLong()) * 86_400L + 79_200L

        val n = if (index % 50 == 0) 120 else 10 + (110 * r.nextDouble().let { it * it }).toInt()
        val j0 = Instant.ofEpochSecond(t0).atZone(zone).toLocalDate().minusDays((n / 2).toLong())
        var hv = r.nextInt(30, 110)
        var rv = r.nextInt(45, 70)
        val hrv = IntArray(n) { hv = (hv + r.nextInt(-9, 10)).coerceIn(20, 130); hv }
        val rhr = IntArray(n) { rv = (rv + r.nextInt(-3, 4)).coerceIn(40, 80); rv }
        val slp = IntArray(n) { r.nextInt(180, 601) }
        fun behaviour() = String(CharArray(n) { val p = r.nextInt(100); if (p < 40) 'y' else if (p < 85) 'n' else '-' })
        val bx = behaviour()
        val by = behaviour()
        val fever = List(r.nextInt(0, 3)) { r.nextInt(n) }.distinct()
        val iterations = if (index % 40 == 7) 2000 else r.pick(listOf(200, 250, 300, 400, 500))
        val block = r.nextInt(1, 6)
        val steps = List(8) {
            listOf(
                r.pick(listOf(r.nextLong(100, 2_000), r.nextLong(2_000, 40_000), r.nextLong(40_000, 900_000))),
                r.nextInt(1440), r.nextInt(0, 160), if (r.chance(20)) null else r.nextInt(50, 200),
                if (r.chance(15)) null else r.nextInt(0, 101), if (r.chance(15)) 1 else 0, if (r.chance(12)) 1 else 0,
                if (r.chance(50)) null else r.nextLong(-100, 6_000),
            )
        }
        val seedHex = java.lang.Long.toHexString(seed)

        val input = linkedMapOf(
            "seed" to seed, "z" to zi, "t0" to t0, "days" to days, "sub" to subset, "ovr" to override?.toList(), "sch" to schedules,
            "doses" to doses, "meals" to mealMinutes, "bed" to bedtime, "j0" to j0, "hrv" to hrv, "rhr" to rhr, "slp" to slp, "bx" to bx,
            "by" to by, "fever" to fever, "B" to iterations, "block" to block, "steps" to steps, "seedHex" to seedHex,
        )

        val doseInputs = doses.mapIndexed { k, d ->
            PkDoseInput(
                id = "d$k", compoundId = catalog[d[0] as Int].id, quantity = DoseQuantity(d[2] as Double, units[d[3] as Int]),
                takenAtEpochSec = t0 + (d[1] as Long) * 60L, route = routes[d[4] as Int], formulation = forms[d[5] as Int],
                fedState = feds[d[6] as Int], doseUnknown = d[7] == 1, overrideHalfLifeHours = d.getOrNull(8) as Double?,
                scheduleId = (d.getOrNull(10) as Int?)?.let { "sch$it" }, utcOffsetSeconds = d.getOrNull(9) as Int?,
            )
        }
        val byCompound = subset.associateWith { c -> doseInputs.filter { it.compoundId == catalog[c].id } }
        val bw = ArrayList<String>()

        // ---- PK (via JNI CorePk) ------------------------------------------------------------------------------------
        val start = t0
        val end = t0 + span + 86_400L
        val step = maxOf(60L, (end - start + 510) / 511)
        val curves = LinkedHashMap<String, PkCurveResult>()
        val pk = subset.map { c ->
            val spec = specs.getValue(c)
            guard {
                val curve = CorePk.curve(
                    spec = spec,
                    doses = byCompound.getValue(c),
                    startEpochSec = start,
                    endEpochSec = end,
                    stepSec = step,
                    mealEpochsSec = meals,
                    legacyDefaultRouteKinetics = true,
                )
                curves[spec.id] = curve
                val thr = spec.clearanceThresholdCanonical ?: spec.bedtimeCautionCanonicalMg
                if (curve is PkCurveResult.SystemicMassCurve && thr != null &&
                    curve.points.any { abs(it.centralCanonical - thr) <= 1e-9 * maxOf(1.0, thr) }
                ) {
                    bw.add("pk")
                }
                curveJson(curve)
            }
        }
        val multi = guard {
            val m = CorePk.multiCompound24h(
                compoundsWithDoses = subset.map { specs.getValue(it) to byCompound.getValue(it) },
                startEpochSec = t0 + (days / 2) * 86_400L,
                endEpochSec = t0 + (days / 2) * 86_400L + 86_400L,
                stepSec = 900L,
                mealEpochsSec = meals,
                legacyDefaultRouteKinetics = true,
            ).chart
            listOf(
                m.yAxisMode,
                m.series.map { s -> listOf(s.compoundId, s.displayUnit, s.peakValue, s.points.size, s.points.sumOf { it.second }) },
            )
        }
        val overlaps = guard {
            val events = doseInputs.map { d ->
                val spec = catalog.first { it.id == d.compoundId }
                DoseEvent(
                    d.id, d.compoundId, spec.name, d.quantity.toCanonical(), d.takenAtEpochSec, spec.halfLifeHours ?: 0.0,
                    doseAmount = d.quantity.amount, doseUnit = d.quantity.unit, route = d.route, formulation = d.formulation,
                    fedState = d.fedState, scheduleId = d.scheduleId, doseUnknown = d.doseUnknown, utcOffsetSeconds = d.utcOffsetSeconds,
                )
            }
            PkOverlapNotes.findOverlapsFromCurves(events, curves, bedtimeEpochSec = bedtime).map {
                listOf(it.kind.ordinal, it.compoundIds, it.overlapStartEpochSec, it.overlapEndEpochSec, it.headline, hash(it.detail), hash(it.citation))
            }
        }
        val forecasts = schedules.mapIndexed { k, s ->
            val c = s[0] as Int
            val spec = specs[c] ?: catalog[c]
            guard {
                @Suppress("UNCHECKED_CAST")
                val schedule = DoseSchedule(
                    "sch$k", spec.id, s[1] as Long, s[2] == 1,
                    (s[3] as List<List<Any>>).mapIndexed { i, st ->
                        TitrationStep(i, DoseQuantity(st[0] as Double, units[st[1] as Int]), st[2] as Double, st[3] as Int, "S$i")
                    },
                    spec.defaultRoute, spec.defaultFormulation,
                )
                TraceForecastJni.projectAdherentTail(spec, byCompound[c].orEmpty(), schedule, t0 + span - 3_600L, 7, 3_600L, meals)
                    ?.let { tail ->
                        listOf(
                            tail.startEpochSec - t0, tail.endEpochSec - t0, tail.plannedDoseEpochsSec.size,
                            tail.plannedDoseEpochsSec.firstOrNull()?.minus(t0),
                            tail.plannedDoseEpochsSec.sumOf { it - t0 }, sampleSums(tail.points),
                        )
                    }
            }
        }
        val overlay = kineticIdx.firstOrNull()?.let { c ->
            val spec = specs.getValue(c)
            guard {
                val rhrMap = (0 until n).associate { j0.plusDays(it.toLong()).toString() to rhr[it].toDouble() }
                val hrvMap = (0 until n).associate { j0.plusDays(it.toLong()).toString() to hrv[it].toDouble() }
                val o = CorePk.biometricOverlay(
                    spec = spec,
                    confirmedDoses = byCompound.getValue(c),
                    dailyRhrBpm = rhrMap,
                    dailyHrvMs = hrvMap,
                    windowStartDayIso = Instant.ofEpochSecond(t0).atZone(zone).toLocalDate().toString(),
                    windowEndDayIso = Instant.ofEpochSecond(t0 + span).atZone(zone).toLocalDate().toString(),
                    mealEpochsSec = meals,
                    titrationMarkersByDay = emptyMap(),
                    zone = zone,
                    legacyDefaultRouteKinetics = true,
                )
                listOf(
                    o.days.size, o.days.firstOrNull()?.dayIso, o.days.lastOrNull()?.dayIso,
                    o.days.sumOf { it.pkMeanCanonical }, o.days.sumOf { it.pkPeakCanonical }, o.days.sumOf { it.pkTroughCanonical },
                    o.days.mapNotNull { d -> d.titrationStepLabel?.let { listOf(d.dayIso, it) } },
                    o.preStartBaselineRhrBpm, o.recent14dMeanRhrBpm, o.deltaRhrBpm,
                    o.preStartBaselineHrvMs, o.recent14dMeanHrvMs, o.deltaHrvMs,
                )
            }
        }
        val night = doseInputs.map {
            val wake = DoseNight.wakeDate(it.takenAtEpochSec, zone).toEpochDay()
            (wake - j0.toEpochDay()) * 4 + (wake - DoseNight.eveningDate(it.takenAtEpochSec, zone).toEpochDay()) * 2 +
                if (DoseNight.isPostMidnightPreSleep(it.takenAtEpochSec, zone)) 1 else 0
        }
        val advice = subset.map { c ->
            guard {
                val a = CorePk.trialProtocolAdvice(catalog[c].id, customSpec = if (override?.first == c) specs[c] else null)
                listOf(a.recommendedWashoutDays, a.exactWashoutHours, a.steadyStateRampDays, a.isTissueStored, a.isNonKinetic, hash(a.rationale))
            }
        }

        // ---- stats (delegating to :biohack-core bytecode) -----------------------------------------------------------
        val dates = List(n) { j0.plusDays(it.toLong()) }
        val feverDays = fever.map { dates[it] }.toSet()
        val rows = listOf("x" to bx, "y" to by).flatMap { (key, s) ->
            dates.mapIndexed { k, d -> JournalBehaviorRow(d, key, when (s[k]) { 'y' -> true; 'n' -> false; else -> null }, key.uppercase()) }
        }
        val impact = guard {
            JournalImpactEngine.evaluate(
                linkedMapOf(
                    "hrv" to dates.indices.associate { dates[it] to hrv[it].toDouble() },
                    "rhr" to dates.indices.associate { dates[it] to rhr[it].toDouble() },
                ),
                rows, feverDays, seed, iterations, 0.10,
                mapOf(JournalCovariate.SleepMinutes to dates.indices.associate { dates[it] to slp[it].toDouble() }),
            )
        }
        val impactOut = (impact as? List<*>)?.map { row ->
            val x = row as JournalImpactRow
            listOf(
                x.canonical + x.outcome, x.nYes, x.nNo, x.lagDays, x.effectDelta, x.ciLow, x.ciHigh, x.excludesZero,
                x.fdrSignificant, x.feverDaysExcluded, x.status is JournalImpactStatus.Ranked, x.pValue, x.adjustedP, x.byRejected,
                x.balance.driver?.covariate, x.balance.measures.lastOrNull()?.smd,
            )
        } ?: impact
        val half = n / 2
        val detrended = guard {
            bootJson(
                BiohackCoreStatsBridge.estimateDetrendedEffect(
                    fullSeries = dates.indices.map { DatedMetric(dates[it].toString(), hrv[it].toDouble()) },
                    baselineDates = dates.take(half).map { it.toString() }.toSet(),
                    activeDates = dates.drop(half).map { it.toString() }.toSet(),
                    metric = PrimaryMetric.HRV_MS,
                    iterations = iterations,
                    seed = seed,
                    feverDates = feverDays.map { it.toString() }.toSet(),
                ),
            )
        }
        val moving = guard {
            bootJson(
                BiohackCoreStatsBridge.movingBlockBootstrap(
                    baselineResiduals = hrv.take(half).map { it.toDouble() },
                    activeResiduals = hrv.drop(half).map { it.toDouble() },
                    metric = PrimaryMetric.RHR_BPM,
                    blockLengthDays = block,
                    iterations = iterations,
                    seed = seed,
                ),
            )
        }
        fun tab(key: String, v: IntArray, pol: MetricPolarity) = InterferometerTabSeries(
            key,
            FloatArray(n) { v[it].toFloat() }.filterIndexed { k, _ -> bx[k] == 'y' }.toFloatArray(),
            FloatArray(n) { v[it].toFloat() }.filterIndexed { k, _ -> bx[k] != 'y' }.toFloatArray(),
            pol,
            List(n) { it.toLong() to v[it].toFloat() },
        )
        val tabs = listOf(
            tab("hrv", hrv, MetricPolarity.HIGHER_IS_FAVORABLE),
            tab("rhr", rhr, MetricPolarity.LOWER_IS_FAVORABLE),
            tab("slp", slp, MetricPolarity.HIGHER_IS_FAVORABLE),
        )
        val adjusted = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs, CausalInterferometerMath.MIN_NIGHTS, 0.05)
        val interf = adjusted.map { (key, e) ->
            val w = e.welch
            listOf(
                key, w.meanWith, w.meanWithout, w.ciLow, w.nWith, w.nWithout, w.tone, e.lag1Rho, e.ar1Vif,
                e.adjustedCiLow, e.adjustedCiHigh, e.rawTwoSidedP, e.holmAdjustedP, e.isPowered, e.tone,
            )
        }
        val samples = FloatArray(n) { hrv[it].toFloat() }
        val grid = FloatArray(8) { 20f + it * 14f }
        val kde = listOf(CausalInterferometerMath.silvermanBandwidth(samples), CausalInterferometerMath.evaluateSilvermanKde(samples, grid))
        val ps = ((impact as? List<*>)?.mapNotNull { (it as JournalImpactRow).pValue } ?: emptyList()) + adjusted.values.map { it.rawTwoSidedP }
        if (ps.any { abs(it - 0.05) < 1e-9 || abs(it - 0.10) < 1e-9 }) bw.add("st")
        val byq = FalseDiscoveryRate.benjaminiYekutieli(ps, 0.10)
        val fdr = listOf(
            byq.adjusted,
            byq.rejected.joinToString("") { if (it) "1" else "0" },
            BiohackCoreStatsBridge.holmOrder(ps.toDoubleArray()),
        )

        // ---- twin ---------------------------------------------------------------------------------------------------
        val archive = (0 until n).map { k ->
            val h = hrv[k]; val rh = rhr[k]; val s = slp[k]
            ArchiveDayRecord(
                civilDateIso = dates[k].toString(), wristValid = s % 7 != 0, chargePct = if (k % 4 == 0) null else (h % 100).toDouble(),
                hrvRmssdMs = h.toDouble(), restingHrBpm = rh, sleepMinutes = s.toDouble(), editedSleep = k % 11 == 5,
                sleepHrCoverage = if (k % 3 == 0) null else (s % 100) / 100.0, dayStrain = (rh % 21).toDouble() + 0.5,
                restModeHonored = bx[k] == 'n' && k % 5 == 0, bedtimeCaffeineMg = (h % 45).toDouble(), hasConfirmedPkDose = by[k] == 'y',
                awake01to05Excursion = k % 13 == 0, sailingLoadScore = if (k % 6 == 0) (s % 80).toDouble() else 0.0,
            )
        }
        val ledger = ActivityUnlockLedger.evaluate(archive)
        val rolls = (0L until 2L).map { listOf(SplitMix64.mix(seed, it), SplitMix64.unitDouble(seed, it)) }
        var mem = TwinMachineMemory()
        var now = 0L
        var honk = 0L
        var snap: GooseTwinSignalSnapshot? = null
        var plan: TwinRenderPlan? = null
        var hi = false
        var lo = false
        val hiBits = StringBuilder()
        val loBits = StringBuilder()
        val machine = steps.mapIndexed { k, st ->
            now += st[0] as Long
            honk += st[5] as Int
            val wall = t0 + now / 1000
            val caff = st[2] as Int
            val s = GooseTwinSignalSnapshot(
                monotonicElapsedMs = now, wallEpochSec = wall,
                civilDateIso = Instant.ofEpochSecond(wall).atZone(zone).toLocalDate().toString(), localMinuteOfDay = st[1] as Int,
                inSleepWindow = st[6] == 1, chargePct = (st[4] as Int?)?.toDouble(), hrvRmssdMs = hrv[0].toDouble(),
                hrvBaseline7dMs = hrv[1].toDouble(), restingHrBpm = rhr[0], rhrBaseline7dBpm = rhr[1].toDouble(),
                sleepMinutes = slp[0].toDouble(), dayStrain = (rhr[0] % 21).toDouble(), liveBpm = st[3] as Int?,
                z4ThresholdBpm = 152,
                caffeineActiveNowMg = caff.toDouble(), caffeineAtBedtimeMg = (caff / 2).toDouble(),
                lastMealEpochSec = (st[7] as Long?)?.let { wall - it }, honkTapImpulseId = honk,
            )
            val out = GooseTwinStateMachine.evaluate(mem, s)
            mem = out.memory
            snap = s
            plan = out.plan
            hi = SchmittHysteresisResolver.schmittHigh(hi, caff.toDouble(), 28.0, 22.0)
            lo = SchmittHysteresisResolver.schmittLow(lo, hrv[k % n].toDouble() / 2.0, 34.0, 36.0)
            hiBits.append(if (hi) '1' else '0')
            loBits.append(if (lo) '1' else '0')
            val p = out.plan
            listOf(
                o(p.state), o(p.backdrop), o(p.loop), p.framePeriodMs, o(p.eyeOverlay), o(p.piezoCueOnTransition),
                p.honkBurstActive, p.stackedProps.sumOf { 1L shl it.ordinal }, mem.stateEnteredAtMs,
            )
        }
        val inputs = PondLandmarkUnlockInputs(
            ledger, activeStackCount = subset.size % 3, trialCount = n % 3,
            sailingSessionCount = n % 13, hasCustomCaffeineHalfLife = override != null,
        )
        val pondSeed = GoosePondWorldEngine.parseVaultSeed(seedHex)
        val landmarks = GoosePondWorldEngine.projectLandmarks(inputs, snap!!)
        val state0 = GoosePondWorldEngine.initialState(snap!!, plan!!, landmarks, pondSeed)
        var state = state0
        repeat(24) { state = GoosePondWorldEngine.step(state, snap!!, plan!!, landmarks, pondSeed) }

        val out = linkedMapOf(
            "pk" to pk, "multi" to multi, "overlaps" to overlaps, "forecast" to forecasts, "overlay" to overlay, "night" to night,
            "advice" to advice, "impact" to impactOut, "detrended" to detrended, "moving" to moving, "interf" to interf, "kde" to kde,
            "fdr" to fdr, "ledger" to ledgerJson(ledger), "rolls" to rolls, "machine" to machine,
            "schmitt" to listOf(hiBits.toString(), loBits.toString()),
            "landmarks" to landmarks.values.sortedBy { it.id.ordinal }.let { ls ->
                listOf(ls.map { listOf(o(it.id), it.tier) }, hash(ls.joinToString("|") { "${it.isAutoKindled}${it.metricSummary}" }))
            },
            "pond0" to listOf(state0.gooseX, state0.gooseY, o(state0.mode), o(state0.cameoSpecies)),
            "pond" to stateJson(state),
        )
        return TraceGoldenJson.j(linkedMapOf("in" to input, "out" to out, "bw" to bw))
    }

    private fun sampleSums(points: List<PkSamplePoint>): List<Any?> {
        var c = 0.0; var t = 0.0; var lo = 0.0; var hi = 0.0; var ribbon = 0; var proj = 0
        for (p in points) {
            c += p.centralCanonical; t += p.totalCanonical
            if (p.centralLowCanonical != null) { lo += p.centralLowCanonical!!; ribbon++ }
            if (p.centralHighCanonical != null) hi += p.centralHighCanonical!!
            if (p.isProjected) proj++
        }
        val maxVal = points.maxOfOrNull { it.centralCanonical }
        val q = points.size
        return listOf(
            q, c, t, lo, hi, ribbon, proj, maxVal,
            listOf(q / 4, q / 2, 3 * q / 4).filter { it < q }.map { points[it].centralCanonical },
        )
    }

    private fun curveJson(c: PkCurveResult): Any? = when (c) {
        is PkCurveResult.SystemicMassCurve -> listOf(
            "S", c.displayUnit, c.peakCanonical, c.clearBelowThresholdEpochSec,
            c.clearBelowLowEpochSec, c.clearBelowHighEpochSec, c.hasUnknownDose, c.provenanceTier,
            c.halfLifeRangeHoursUsed?.let { listOf(it.start, it.endInclusive) }, c.isRibbonCollapsed, sampleSums(c.points),
            c.steadyStateEstimate?.let { s ->
                listOf(
                    s.intervalHours, s.accumulationRatio, s.steadyStateTmaxHours,
                    s.steadyStateTroughCanonical, s.steadyStatePeakCanonical, s.hoursTo90Pct, s.hoursTo95Pct, s.hoursTo97Pct,
                    s.exactWashoutHoursTo3Pct, s.currentFractionOfSteadyStatePeak,
                )
            },
        )
        is PkCurveResult.EthanolBacCurve -> {
            var zo = 0.0; var mm = 0.0; var lo = 0.0; var hi = 0.0
            for (p in c.points) { zo += p.zeroOrderGdL; mm += p.michaelisMentenGdL; lo += p.mmLowGdL ?: 0.0; hi += p.mmHighGdL ?: 0.0 }
            listOf(
                "E", c.points.size, c.peakZeroOrderBacGdL, c.peakMichaelisMentenBacGdL, c.zeroOrderClearedByEpochSec,
                c.michaelisMentenClearedByEpochSec, c.clearedByEpochSec, c.clearedByFastEpochSec, c.clearedBySlowEpochSec,
                c.hasUnknownDose, zo, mm, lo, hi, hash(c.disclaimer),
            )
        }
        is PkCurveResult.SaturationTimeline -> listOf(
            "T", c.currentSaturationPct, c.estimatedWashoutDays, c.hasUnknownDose,
            c.dailySaturationFraction.size, c.dailySaturationFraction.firstOrNull()?.first, c.dailySaturationFraction.lastOrNull()?.first,
            c.dailySaturationFraction.sumOf { it.second },
        )
        is PkCurveResult.NonKinetic -> listOf(
            "N", hash(c.reason), c.linkedBiomarkerKey, c.linkedTelemetry,
            c.absorptionWindowHours?.let { listOf(it.start, it.endInclusive) }, c.halfLifeHours,
        )
        is PkCurveResult.PhaseEnvelopeCurve -> listOf("P", c.peakIntensity, sampleSums(c.points))
    }

    private fun bootJson(b: BlockBootstrapResult) = listOf(
        b.metric, b.pointEstimate, b.ciLower95, b.ciUpper95, b.baselineMeanResidual,
        b.activeMeanResidual, b.baselineCount, b.activeCount, b.blockLengthDays, b.bootstrapIterations, b.practicalThreshold,
        BiohackCoreStatsBridge.isConfirmedFor(b, EffectDirection.INCREASE),
        BiohackCoreStatsBridge.isNegativeFor(b, EffectDirection.DECREASE),
    )

    private fun ledgerJson(e: UnlockLedgerEvaluation) = listOf(
        e.daysScanned, e.wornDaysCount, e.lifetimeXp, e.level, e.unlockedGearMask,
        e.firstUnlockedDateByProp.entries.sortedBy { it.key.ordinal }.map { listOf(it.key.ordinal, it.value) },
        listOf(
            e.verifiedSailingDays, e.verifiedRunningDays, e.verifiedCyclingDays, e.verifiedTriathlonDays, e.verifiedStrengthDays,
            e.honoredRestDays, e.verifiedSleepNights, e.confirmedPkDays, e.popperNullVerdictCount, e.confirmedTrialCount,
        ),
    )

    private fun stateJson(s: PondWorldState): List<Any?> = listOf(
        s.tick, s.gooseX, s.gooseY, s.targetX, s.targetY, s.facingDir, o(s.mode), s.modeTicksRemaining, o(s.activeLoop), s.isSwimming,
        o(s.nearLandmark), s.tapRippleX, s.tapRippleY, s.tapRippleTicksLeft, s.dinghyX, s.dinghyY, s.dinghyDir, o(s.cameoSpecies),
        s.cameoX, s.cameoY, s.cameoFacingDir, hash(s.cameoFieldNote), s.hasCompanionFrog, s.companionFrogX, s.companionFrogY,
    )
}

/**
 * Fixed-step forecast tail matching the frozen `traces_1000.json` v5 pack (`BiohackTraceParity.swift`
 * `PkForecast.legacyFixedStepAdherentTail`), evaluating superposition via JNI [CorePk.levels].
 */
private object TraceForecastJni {
    fun generatePlannedDoses(
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        horizonDays: Int = 14,
    ): List<PkDoseInput> {
        require(horizonDays > 0) { "horizonDays must be > 0" }
        if (!schedule.active || schedule.steps.isEmpty()) return emptyList()

        val horizonEnd = asOfEpochSec + horizonDays.toLong() * 86_400L
        if (schedule.startEpochSec > horizonEnd) return emptyList()

        val orderedSteps = schedule.steps.sortedBy { it.stepIndex }
        val planned = mutableListOf<PkDoseInput>()
        var cursor = schedule.startEpochSec
        var seq = 0

        for (idx in orderedSteps.indices) {
            val step = orderedSteps[idx]
            val intervalSec = (step.intervalHours * 3600.0).roundToLong().coerceAtLeast(60L)
            val isFinalStep = idx == orderedSteps.lastIndex
            val stepEnd = if (isFinalStep) {
                horizonEnd
            } else {
                minOf(horizonEnd, cursor + step.durationDays.toLong() * 86_400L - 1L)
            }

            while (cursor <= stepEnd) {
                if (cursor > asOfEpochSec) {
                    seq += 1
                    planned.add(
                        PkDoseInput(
                            id = "projected_${schedule.id}_$seq",
                            compoundId = schedule.compoundId,
                            quantity = step.doseQuantity,
                            takenAtEpochSec = cursor,
                            route = schedule.route,
                            formulation = schedule.formulation,
                            fedState = FedState.FASTED,
                            doseUnknown = false,
                            scheduleId = schedule.id,
                        ),
                    )
                }
                cursor += intervalSec
            }
            if (cursor > horizonEnd) break
        }
        return planned
    }

    fun projectAdherentTail(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        horizonDays: Int = 14,
        stepSec: Long = 3_600L,
        mealEpochsSec: List<Long> = emptyList(),
    ): PkForecastTail? {
        require(stepSec > 0L) { "stepSec must be > 0" }
        for (dose in confirmedDoses) {
            if (!dose.doseUnknown) {
                require(dose.quantity.family == compound.unitFamily) {
                    "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
                }
            }
        }
        for (step in schedule.steps) {
            require(step.doseQuantity.family == compound.unitFamily) {
                "Unit family mismatch in schedule ${schedule.id} step ${step.stepIndex} for ${compound.id}: expected ${compound.unitFamily}, got ${step.doseQuantity.family} (${step.doseQuantity.unit.symbol})"
            }
        }
        if (compound.model !is KineticModel.Bateman1Comp && compound.model !is KineticModel.BimodalRelease) {
            return null
        }

        val confirmedHistory = confirmedDoses.filter { it.takenAtEpochSec <= asOfEpochSec }
        val plannedFuture = generatePlannedDoses(schedule, asOfEpochSec, horizonDays)
        val combined = confirmedHistory + plannedFuture

        val endEpochSec = asOfEpochSec + horizonDays.toLong() * 86_400L
        val sampleTimes = ArrayList<Long>()
        var t = asOfEpochSec
        while (t <= endEpochSec) {
            sampleTimes.add(t)
            t += stepSec
        }
        if (sampleTimes.lastOrNull() != endEpochSec) {
            sampleTimes.add(endEpochSec)
        }
        val tsArr = sampleTimes.toLongArray()
        val solved = CorePk.levels(
            spec = compound,
            doses = combined,
            epochsSec = tsArr,
            mealEpochsSec = mealEpochsSec,
            legacyDefaultRouteKinetics = true,
        )
        val points = List(tsArr.size) { idx ->
            PkSamplePoint(tsArr[idx], solved.central[idx], solved.total[idx], isProjected = true)
        }

        return PkForecastTail(
            compoundId = compound.id,
            displayUnit = compound.defaultDose.unit,
            startEpochSec = asOfEpochSec,
            endEpochSec = endEpochSec,
            points = points,
            plannedDoseEpochsSec = plannedFuture.map { it.takenAtEpochSec },
            label = PkForecast.PROJECTED_ADHERENT_LABEL,
        )
    }
}

/**
 * Invokes `:biohack-core`'s compiled `internal` bootstrap and Holm-order entry points without duplicating stats code
 * or widening production module visibility.
 */
private object BiohackCoreStatsBridge {
    private val statsCls = Class.forName("com.noop.biohack.BlockBootstrapStats")
    private val statsInstance = statsCls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
    private val detrendMethod = statsCls.methods.first {
        it.name.startsWith("estimateDetrendedEffect") && !it.name.endsWith("\$default") && it.parameterCount == 9
    }.apply { isAccessible = true }
    private val mbbMethod = statsCls.methods.first {
        it.name.startsWith("movingBlockBootstrap") && !it.name.endsWith("\$default") && it.parameterCount == 6
    }.apply { isAccessible = true }
    private val confirmedMethod = BlockBootstrapResult::class.java.methods.first {
        it.name.startsWith("isConfirmedFor") && it.parameterCount == 1
    }.apply { isAccessible = true }
    private val negativeMethod = BlockBootstrapResult::class.java.methods.first {
        it.name.startsWith("isNegativeFor") && it.parameterCount == 1
    }.apply { isAccessible = true }
    private val holmMethod = CausalInterferometerMath::class.java.methods.first {
        it.name.startsWith("holmOrder") && it.parameterCount == 1
    }.apply { isAccessible = true }

    private inline fun <T> unwrap(call: () -> T): T = try {
        call()
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    fun estimateDetrendedEffect(
        fullSeries: List<DatedMetric>,
        baselineDates: Set<String>,
        activeDates: Set<String>,
        metric: PrimaryMetric,
        iterations: Int,
        seed: Long,
        feverDates: Set<String>,
    ): BlockBootstrapResult = unwrap {
        detrendMethod.invoke(statsInstance, fullSeries, baselineDates, activeDates, metric, 30, 3, iterations, seed, feverDates)
            as BlockBootstrapResult
    }

    fun movingBlockBootstrap(
        baselineResiduals: List<Double>,
        activeResiduals: List<Double>,
        metric: PrimaryMetric,
        blockLengthDays: Int,
        iterations: Int,
        seed: Long,
    ): BlockBootstrapResult = unwrap {
        mbbMethod.invoke(statsInstance, baselineResiduals, activeResiduals, metric, blockLengthDays, iterations, seed)
            as BlockBootstrapResult
    }

    fun isConfirmedFor(result: BlockBootstrapResult, direction: EffectDirection): Boolean = unwrap {
        confirmedMethod.invoke(result, direction) as Boolean
    }

    fun isNegativeFor(result: BlockBootstrapResult, direction: EffectDirection): Boolean = unwrap {
        negativeMethod.invoke(result, direction) as Boolean
    }

    @Suppress("UNCHECKED_CAST")
    fun holmOrder(rawP: DoubleArray): List<Int> = unwrap {
        holmMethod.invoke(CausalInterferometerMath, rawP) as List<Int>
    }
}

private object TraceGoldenJson {
    fun j(v: Any?): String = when (v) {
        null -> "null"
        is Boolean, is Int, is Long -> v.toString()
        is Double -> when {
            v.isNaN() -> "\"NaN\""
            v == Double.POSITIVE_INFINITY -> "\"Infinity\""
            v == Double.NEGATIVE_INFINITY -> "\"-Infinity\""
            else -> v.toString()
        }
        is Float -> v.toRawBits().toString()
        is String -> quote(v)
        is Enum<*> -> quote(v.name)
        is LocalDate -> quote(v.toString())
        is FloatArray -> v.joinToString(",", "[", "]") { it.toRawBits().toString() }
        is DoubleArray -> v.joinToString(",", "[", "]") { j(it) }
        is IntArray -> v.joinToString(",", "[", "]")
        is LongArray -> v.joinToString(",", "[", "]")
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + j(it.value) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { j(it) }
        is Pair<*, *> -> "[" + j(v.first) + "," + j(v.second) + "]"
        else -> error("unsupported ${v::class}")
    }

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    fun dir(name: String): File = listOf(
        "../../Tools/parity_cases/$name",
        "../Tools/parity_cases/$name",
        "Tools/parity_cases/$name",
        "noop-android/Tools/parity_cases/$name",
    ).map(::File).firstOrNull { it.parentFile?.isDirectory == true } ?: File("../../Tools/parity_cases/$name")

    fun writeOrVerify(dir: File, writeEnv: String, files: Map<String, String>) {
        if (System.getenv(writeEnv) == "1") {
            dir.mkdirs()
            for ((name, text) in files) File(dir, name).writeText(text)
            return
        }
        for ((name, text) in files) {
            val committed = File(dir, name)
            assertTrue("missing ${committed.path}; regenerate with $writeEnv=1", committed.isFile)
            compare("$name:$", parse(committed.readText()), parse(text))
        }
    }

    private fun close(a: Double, b: Double): Boolean {
        if (a == b) return true
        val d = abs(a - b)
        return d < 5e-7 || d <= 1e-12 * max(abs(a), abs(b))
    }

    private fun compare(path: String, committed: Any?, generated: Any?) {
        when {
            committed is Double && generated is Double ->
                if (!close(committed, generated)) fail("$path: committed $committed vs Kotlin now $generated (beyond H7)")
            committed is Map<*, *> && generated is Map<*, *> -> {
                assertEquals("$path: keys", committed.keys.toList(), generated.keys.toList())
                for (k in committed.keys) compare("$path.$k", committed[k], generated[k])
            }
            committed is List<*> && generated is List<*> -> {
                assertEquals("$path: length", committed.size, generated.size)
                for (i in committed.indices) compare("$path[$i]", committed[i], generated[i])
            }
            else -> assertEquals(path, committed, generated)
        }
    }

    private fun parse(text: String): Any? {
        var i = 0
        fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
        lateinit var value: () -> Any?
        fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (text[i] == '}') { i++; return out }
            while (true) {
                ws()
                val k = value() as String
                ws(); check(text[i] == ':') { "expected : at $i" }; i++
                out[k] = value()
                ws()
                if (text[i++] == '}') return out
            }
        }
        fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            ws()
            if (text[i] == ']') { i++; return out }
            while (true) {
                out.add(value())
                ws()
                if (text[i++] == ']') return out
            }
        }
        value = {
            ws()
            when (val c = text[i]) {
                '{' -> { i++; obj() }
                '[' -> { i++; arr() }
                '"' -> {
                    i++
                    val sb = StringBuilder()
                    while (text[i] != '"') {
                        if (text[i] == '\\') {
                            i++
                            when (val e = text[i]) {
                                'u' -> { sb.append(text.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                                'n' -> sb.append('\n')
                                't' -> sb.append('\t')
                                'r' -> sb.append('\r')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                else -> sb.append(e)
                            }
                        } else {
                            sb.append(text[i])
                        }
                        i++
                    }
                    i++
                    sb.toString()
                }
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> {
                    val start = i
                    while (i < text.length && (text[i].isDigit() || text[i] in "+-.eE")) i++
                    val token = text.substring(start, i)
                    check(token.isNotEmpty()) { "unexpected '$c' at $start" }
                    if (token.any { it in ".eE" }) token.toDouble() else token.toLong()
                }
            }
        }
        return value()
    }
}
