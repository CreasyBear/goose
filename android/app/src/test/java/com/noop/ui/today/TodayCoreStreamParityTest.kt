package com.noop.ui.today

import com.noop.biohack.pk.PkPresentationCurves
import com.noop.biohack.pk.KineticModel
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import java.time.LocalDate
import com.noop.biohack.BiologicalDayWindow
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.designsystem.GooseDarkTokens

import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreBodyContext
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRead
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.PkFieldSeries
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R6-02c-1: Today reads its numbers from Swift `goose.todayCore` and keeps its presentation and the What-If ghost native.
 *
 * Four pinned scenarios. `*_input.json` is what [TodayCoreStream.buildInputs] sends for the scenario; `*_output.json` is
 * the real Swift `CoreTodaySnapshot(TodaySnapshot.build(_:))` answer for those exact bytes, produced by the R6-02b
 * `GooseAppState` package on the host (same `CoreGoose.encoder` settings). The tests check that:
 * 1. the Kotlin input builder still produces the pinned arguments (so the pinned answer stays the answer to them);
 * 2. the projection built from Swift's numbers matches the all-Kotlin engine (`computeProjection`) run on the same dose
 *    set: channels, ranking, normalised and raw samples, peaks, milestones, jewels and bedtime caffeine;
 * 3. the native ghost matches the all-Kotlin full recompute at every track position.
 *
 * Swift's dose rule differs from the old Kotlin Today on purpose (it is the shared rule iOS uses): a channel draws every
 * dose still shaping the window (`compound24hLookbackStartSec`), where the old Kotlin Today drew only doses logged in the
 * 04:00-04:00 capture day. The parity below therefore feeds the Kotlin engine that same dose set.
 *
 * Regenerate after a deliberate scenario change: `GOOSE_WRITE_TODAY_CORE_INPUTS=1 ./gradlew :app:testDemoDebugUnitTest
 * --tests '*TodayCoreStreamParityTest*'`, then `NOOP_UPDATE_TODAY_CORE_ANSWERS=1 swift test --package-path
 * Packages/NoopCoreJNI --filter TodayCoreAndroidAnswerTests`. That Swift test also re-answers every input on each plain
 * run, so a pinned answer can no longer outlive the engine that gave it: this suite stayed green while Swift moved to
 * the 04:00 day because it was replaying answers from before the move (Gate 1 P0-5).
 */
class TodayCoreStreamParityTest {

    private class Scenario(
        val name: String,
        val zone: ZoneId,
        val day: LocalDate,
        val now: Long,
        val plannedBedtime: Long?,
        val doses: List<PkDoseInput>,
        val meals: List<Long>,
        val night: CoreRead.Night?,
        val nadir: Long?,
    ) {
        val window = BiologicalDayWindow.of(day, zone)
        val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(now))
        fun inputs() = TodayCoreStream.buildInputs(day, now, plannedBedtime, doses, emptyMap(), meals, emptyList(), night, nadir, zoneRecord)
    }

    private companion object {
        const val H = 3_600L
        const val D = 86_400L

        fun dose(id: String, compoundId: String, mg: Double, at: Long, unit: DoseUnit = DoseUnit.MG) =
            PkDoseInput(id = id, compoundId = compoundId, quantity = DoseQuantity(mg, unit), takenAtEpochSec = at)

        /** A full day in UTC: overnight caffeine carry-over, fed and fasted doses, a weekly GLP-1, an undrawn mineral. */
        val A: Scenario = run {
            val s = 1_773_100_800L // 2026-03-10T00:00Z
            Scenario(
                name = "A",
                zone = ZoneId.of("UTC"),
                day = LocalDate.of(2026, 3, 10),
                now = s + 15 * H,
                plannedBedtime = s + 22 * H + 1_800,
                doses = listOf(
                    dose("c0", ClinicalCatalog.CAFFEINE.id, 120.0, s - 2 * H),
                    dose("c1", ClinicalCatalog.CAFFEINE.id, 95.0, s + 8 * H),
                    dose("t1", ClinicalCatalog.L_THEANINE.id, 200.0, s + 8 * H),
                    dose("c2", ClinicalCatalog.CAFFEINE.id, 80.0, s + 14 * H),
                    dose("m1", ClinicalCatalog.MELATONIN_IR.id, 0.5, s + 22 * H),
                    dose("g1", ClinicalCatalog.SEMAGLUTIDE_SC.id, 0.5, s - 3 * D),
                    dose("mg1", ClinicalCatalog.MAGNESIUM_GLYCINATE.id, 400.0, s + 21 * H),
                    dose("t0", ClinicalCatalog.L_THEANINE.id, 100.0, s - 3 * D),
                ),
                meals = listOf(s - 5 * H, s + 7 * H + 1_800, s + 12 * H + 1_800, s + 19 * H),
                night = CoreRead.Night(s - H, s + 7 * H, null, null, null, false, emptyList()),
                nadir = s + 3 * H + 1_800,
            )
        }

        /** A summer day in New York (zone sent as its transition table): caffeine only today, L-theanine two days back. */
        val B: Scenario = run {
            val s = 1_784_001_600L // 2026-07-14T00:00-04:00
            Scenario(
                name = "B",
                zone = ZoneId.of("America/New_York"),
                day = LocalDate.of(2026, 7, 14),
                now = s + 10 * H,
                plannedBedtime = null,
                doses = listOf(
                    dose("c1", ClinicalCatalog.CAFFEINE.id, 150.0, s + 7 * H),
                    dose("t-2", ClinicalCatalog.L_THEANINE.id, 250.0, s - 2 * D + 9 * H),
                    dose("cr", ClinicalCatalog.CREATINE_MONOHYDRATE.id, 5.0, s + 8 * H, DoseUnit.G),
                ),
                meals = listOf(s + 8 * H),
                night = CoreRead.Night(s - 2 * H, s + 6 * H, null, null, null, false, emptyList()),
                nadir = null,
            )
        }

        /** Golden fixture 05, live: melatonin at 02:15 in Perth while "today" is still yesterday's calendar date. */
        val F: Scenario = run {
            val at0215 = 1_772_907_300L // 2026-03-08T02:15+08:00
            Scenario(
                name = "F",
                zone = ZoneId.of("Australia/Perth"),
                day = LocalDate.of(2026, 3, 7),
                now = at0215 + 75 * 60, // 03:30, before the 04:00 rollover
                plannedBedtime = at0215,
                doses = listOf(
                    dose("late-melatonin", ClinicalCatalog.MELATONIN_IR.id, 1.0, at0215),
                    dose("early-caffeine", ClinicalCatalog.CAFFEINE.id, 100.0, 1_772_827_500L), // 04:05 on the 7th
                ),
                meals = listOf(at0215),
                night = CoreRead.Night(at0215, at0215 + 3_900, null, null, null, false, emptyList()),
                nadir = null,
            )
        }

        /** The 23 h biological day: 04:00 EST on 7 March to 04:00 EDT on 8 March 2026. */
        val G: Scenario = run {
            val s = 1_772_874_000L // 2026-03-07T04:00-05:00
            Scenario(
                name = "G",
                zone = ZoneId.of("America/New_York"),
                day = LocalDate.of(2026, 3, 7),
                now = s + 22 * H, // 03:00 EDT, after the clocks went forward
                plannedBedtime = null,
                doses = listOf(
                    dose("c1", ClinicalCatalog.CAFFEINE.id, 150.0, s + 4 * H),
                    dose("m1", ClinicalCatalog.MELATONIN_IR.id, 1.0, s + 20 * H + 1_800),
                ),
                meals = emptyList(),
                night = null,
                nadir = null,
            )
        }

        val SCENARIOS = listOf(A, B, F, G)
        val FIXTURES = File("src/test/resources/goose_core")
    }

    private fun fixture(name: String): JSONObject =
        JSONObject(checkNotNull(javaClass.classLoader.getResourceAsStream("goose_core/$name")) { "missing $name" }.use {
            it.readBytes().toString(Charsets.UTF_8)
        })

    private fun coreBase(sc: Scenario): TodayCoreBase {
        val core = CoreGooseWire.decodeCoreToday(fixture("today_core_${sc.name}_output.json"))
        return TodayCoreBase(core, sc.doses, sc.meals)
    }

    /**
     * The doses Swift's `TodaySnapshot.streamChannels` draws: still shaping the window, not after it.
     *
     * Swift's `GoosePkSampling.lookbackStart` reaches back further than the Kotlin day loader's for a first-order
     * compound — never less than `PkSteadyState.recommendedLookbackSec`, so a depot never cold-starts — and this
     * mirrors it, because a parity test that fed the two engines different doses would prove nothing.
     */
    private fun swiftActive(sc: Scenario): List<PkDoseInput> = sc.doses.filter { d ->
        val spec = ClinicalCatalog.findByIdOrAlias(d.compoundId) ?: return@filter false
        val kotlinLookback = PkSnapshotLoader.compound24hLookbackStartSec(spec, sc.window.startEpochSec)
        val lookback = when (val m = spec.model) {
            is KineticModel.Bateman1Comp ->
                minOf(kotlinLookback, sc.window.startEpochSec - PkPresentationCurves.recommendedLookbackSec(m.halfLifeHours))
            else -> kotlinLookback
        }
        d.takenAtEpochSec >= lookback && d.takenAtEpochSec <= sc.window.endEpochSec
    }

    private fun legacy(sc: Scenario) = TodayTimeStreamEngine.computeProjection(
        window = sc.window,
        zone = sc.zone,
        caffeine = ClinicalCatalog.CAFFEINE,
        nowEpochSec = sc.now,
        plannedBedtimeEpochSec = sc.plannedBedtime,
        activeDoses = swiftActive(sc),
        historyDoses = sc.doses,
        mealEpochsSec = sc.meals,
        measuredHr = emptyList(),
        mainNight = sc.night,
        nadirEpochSec = sc.nadir,
        nadirBpm = null,
        tokens = GooseDarkTokens,
    )

    private fun fromCore(sc: Scenario) =
        TodayCoreStream.project(coreBase(sc), sc.now, emptyList(), sc.night, null, GooseDarkTokens)

    @Test
    fun inputBuilderStillProducesThePinnedArguments() {
        if (System.getenv("GOOSE_WRITE_TODAY_CORE_INPUTS") == "1") {
            FIXTURES.mkdirs()
            for (sc in SCENARIOS) File(FIXTURES, "today_core_${sc.name}_input.json").writeText(CoreGooseWire.encode(sc.inputs()).toString(2) + "\n")
        }
        for (sc in SCENARIOS) {
            val encoded = CoreGooseWire.encode(sc.inputs())
            val pinned = fixture("today_core_${sc.name}_input.json")
            assertTrue("scenario ${sc.name}: arguments drifted from the pinned input", pinned.similar(encoded))
            // Round trip through the decoder too, so both directions of the input contract are pinned.
            assertEquals(sc.inputs(), CoreGooseWire.decodeTodayInputs(pinned))
        }
    }

    /**
     * The body Today sends. The pinned scenarios send none, so the pinned inputs above are unchanged and the op
     * answers for the standard 75 kg "unspecified" body, as it always did; a wearer's own body adds exactly two
     * keys, which `goose.todayCore` resolves into its `bodyContext` (the one the Doses day's river already used).
     */
    @Test
    fun theWearersBodyTravelsWithTodaysArgumentsOnlyWhenThereIsOne() {
        val without = CoreGooseWire.encode(A.inputs())
        assertFalse(without.has("bodyWeightKg"))
        assertFalse(without.has("bodySex"))

        val withBody = TodayCoreStream.buildInputs(
            A.day, A.now, A.plannedBedtime, A.doses, emptyMap(), A.meals, emptyList(), A.night, A.nadir, A.zoneRecord,
            body = CoreBodyContext.Body(weightKg = 92.0, sex = "male"),
        )
        val encoded = CoreGooseWire.encode(withBody)
        assertEquals(92.0, encoded.getDouble("bodyWeightKg"), 0.0)
        assertEquals("male", encoded.getString("bodySex"))
        assertEquals(withBody, CoreGooseWire.decodeTodayInputs(encoded))
        // Nothing else about the arguments moves with the body.
        assertTrue(fixture("today_core_${A.name}_input.json").similar(CoreGooseWire.encode(A.inputs())))
    }

    @Test
    fun swiftAnswerCarriesTheTodayContract() {
        val a = coreBase(A).core
        assertEquals(A.window, TodayCoreStream.windowOf(a))
        assertEquals(A.plannedBedtime, a.bedtimeEpochSec)
        assertEquals(
            listOf(CoreGooseWire.MilestoneKind.NOW, CoreGooseWire.MilestoneKind.BED, CoreGooseWire.MilestoneKind.NADIR, CoreGooseWire.MilestoneKind.WAKE),
            a.milestones.map { it.kind },
        )
        // Magnesium glycinate is not a drawn kinetic model; L-theanine three days back is history only.
        assertFalse(a.channels.any { it.compoundId == ClinicalCatalog.MAGNESIUM_GLYCINATE.id })
        for (ch in a.channels) {
            assertEquals(FIELD_SAMPLE_COUNT, ch.samples.size)
            assertEquals(FIELD_SAMPLE_COUNT, ch.rawCanonicalSamples.size)
        }
        // The weekly GLP-1 is drawn at the weekly weight.
        assertEquals(0.45f, a.channels.single { it.compoundId == ClinicalCatalog.SEMAGLUTIDE_SC.id }.weight, 0f)
        // Overnight carry-over: caffeine is already on board at 04:00 from the 22:00 dose.
        assertTrue(a.channels.single { it.compoundId == ClinicalCatalog.CAFFEINE.id }.rawCanonicalSamples[0] > 10f)
        val b = coreBase(B).core
        assertEquals(B.window.resolveBedtime(null, B.zone), b.bedtimeEpochSec)
        // Caffeine this morning, and the L-theanine from two days back that Swift's 45-day floor still reaches.
        assertEquals(listOf(ClinicalCatalog.CAFFEINE.id, ClinicalCatalog.L_THEANINE.id), b.channels.map { it.compoundId })
    }

    /**
     * Gate 1 P0-5: Android keeps Swift's `04:00` Today and draws it. While the presenter compared window starts and its
     * own was midnight, every one of these was thrown away and Today silently fell back to the Kotlin engine.
     */
    @Test
    fun todayAcceptsTheSwiftSnapshotForTheDayItAskedFor() {
        for (sc in SCENARIOS) {
            val base = coreBase(sc)
            assertEquals(sc.name, base, TodayCoreStream.accepted(base, sc.day))
            assertEquals("${sc.name} window", sc.window, TodayCoreStream.windowOf(base.core))
            // The negative controls: another day's answer is not this day's, and neither is no answer.
            assertNull(TodayCoreStream.accepted(base, sc.day.minusDays(1)))
            assertNull(TodayCoreStream.accepted(base, sc.day.plusDays(1)))
            assertNull(TodayCoreStream.accepted(null, sc.day))
            // The old rule, spelled out: no answer opens at midnight, so a midnight start matches none of them.
            assertNotEquals(sc.day.atStartOfDay(sc.zone).toEpochSecond(), base.core.windowStartEpochSec)
        }
    }

    @Test
    fun theLateNightDoseIsOnTheDialAndroidDraws() {
        val late = F.doses.single { it.id == "late-melatonin" }
        val drawn = fromCore(F).series
        assertEquals(F.window.startEpochSec to F.window.endEpochSec, drawn.windowStartEpochSec to drawn.windowEndEpochSec)
        // 02:15 is 22 h 15 min into a day that opened at 04:00.
        val expected = 22.25f / 24f
        assertEquals(expected, drawn.jewels.single { it.epochSec == late.takenAtEpochSec }.xFraction, 1e-4f)
        assertEquals(expected, drawn.milestones.single { it.id == "dose_late-melatonin" }.xFraction, 1e-4f)
        assertEquals(23.5f / 24f, drawn.milestones.single { it.id == "milestone_now" }.xFraction, 1e-4f)
        assertEquals(expected, F.window.fractionOrHidden(late.takenAtEpochSec), 1e-4f)
        assertEquals(late.takenAtEpochSec, fromCore(F).bedtimeEpochSec)
        val melatonin = drawn.channels.single { it.compoundId == ClinicalCatalog.MELATONIN_IR.id }
        assertTrue("the level rises after the dose", melatonin.rawCanonicalSamples.last() > 0.0)
        assertEquals("...and is zero before it", 0.0, melatonin.rawCanonicalSamples[FIELD_SAMPLE_COUNT / 2], 0.0)
        // The midnight window this replaces could not place it at all.
        val midnight = F.day.atStartOfDay(F.zone).toEpochSecond()
        assertEquals(-1f, BiologicalDayWindow(F.day, midnight, midnight + D).fractionOrHidden(late.takenAtEpochSec), 0f)
    }

    @Test
    fun aDstDayIsDrawnOverItsTrueSpan() {
        assertEquals(23 * H, G.window.spanSec)
        val drawn = fromCore(G).series
        assertEquals(23 * H, drawn.windowEndEpochSec - drawn.windowStartEpochSec)
        assertEquals(G.window.endEpochSec, drawn.sampleEpochsSec.last())
        assertEquals(22f / 23f, drawn.milestones.single { it.id == "milestone_now" }.xFraction, 1e-4f)
        val autumn = BiologicalDayWindow.of(LocalDate.of(2026, 10, 31), G.zone)
        assertEquals(25 * H, autumn.spanSec)
    }

    @Test
    fun projectionFromSwiftMatchesTheKotlinEngine() {
        for (sc in SCENARIOS) {
            assertParity(sc, legacy(sc), fromCore(sc), "logged doses")
        }
    }

    @Test
    fun nowRuleFollowsTheLiveClockNotTheSnapshotLoadTime() {
        // N-1: the hero's clock keeps moving after the loader captured Swift's snapshot (`core.nowEpochSec`).
        val base = coreBase(A)
        val loadedAt = base.core.nowEpochSec
        fun nowRule(now: Long) = TodayCoreStream.project(base, now, emptyList(), A.night, null, GooseDarkTokens)
            .series.milestones.single { it.id == "milestone_now" }
        assertEquals(loadedAt, nowRule(loadedAt).epochSec)
        val later = loadedAt + 2 * H + 17
        val moved = nowRule(later)
        assertEquals(later, moved.epochSec)
        assertEquals(A.window.fractionOf(later), moved.xFraction, 0f)
        // Bedtime (22:30) is still ahead at 17:00, and behind once the live clock passes it.
        fun bed(now: Long) = TodayCoreStream.project(base, now, emptyList(), A.night, null, GooseDarkTokens)
            .series.milestones.single { it.id == "milestone_bedtime" }
        assertTrue(bed(later).isFuture)
        assertFalse(bed(base.core.bedtimeEpochSec + 60).isFuture)
        // Past the window's end the NOW rule is not drawn at all, whatever the snapshot's own clock said.
        assertTrue(
            TodayCoreStream.project(base, A.window.endEpochSec + 60, emptyList(), A.night, null, GooseDarkTokens)
                .series.milestones.none { it.id == "milestone_now" },
        )
    }

    private fun assertParity(sc: Scenario, k: TodayTimeStreamProjection, s: TodayTimeStreamProjection, what: String) {
        val tag = "${sc.name} $what"
        assertEquals("$tag bedtime", k.bedtimeEpochSec, s.bedtimeEpochSec)
        assertEquals("$tag baseline bed caffeine", k.baselineBedtimeCaffeineMg, s.baselineBedtimeCaffeineMg, 5e-7)
        assertEquals("$tag projected bed caffeine", k.projectedBedtimeCaffeineMg, s.projectedBedtimeCaffeineMg, 5e-7)
        assertSeriesParity(tag, k.series, s.series)
    }

    private fun assertSeriesParity(tag: String, k: PkFieldSeries, s: PkFieldSeries) {
        assertEquals("$tag window", k.windowStartEpochSec, s.windowStartEpochSec)
        assertTrue("$tag epochs", k.sampleEpochsSec.contentEquals(s.sampleEpochsSec))
        assertEquals("$tag channel order", k.channels.map { it.compoundId }, s.channels.map { it.compoundId })
        for ((kc, sc) in k.channels.zip(s.channels)) {
            val c = "$tag ${kc.compoundId}"
            assertEquals("$c label", kc.label, sc.label)
            assertEquals("$c color", kc.color, sc.color)
            assertEquals("$c weight", kc.weight, sc.weight, 0f)
            assertEquals("$c unit", kc.displayUnitLabel, sc.displayUnitLabel)
            assertEquals("$c peak", kc.peakInHistoryCanonical, sc.peakInHistoryCanonical, 5e-7 + 1e-12 * kc.peakInHistoryCanonical)
            val scale = max(kc.peakInHistoryCanonical, 1e-12)
            for (i in 0 until FIELD_SAMPLE_COUNT) {
                // Raw levels cross JNI as Float32: equal to the Kotlin double within Float32 rounding of the peak.
                assertEquals("$c raw[$i]", kc.rawCanonicalSamples[i], sc.rawCanonicalSamples[i], 1e-6 * scale + 5e-7)
                assertEquals("$c ghost raw[$i]", kc.rawGhostCanonicalSamples[i], sc.rawGhostCanonicalSamples[i], 1e-9 * scale + 5e-7)
                assertEquals("$c samples[$i]", kc.samples[i], sc.samples[i], 2e-6f)
                assertEquals("$c ghost[$i]", kc.ghostSamples[i], sc.ghostSamples[i], 2e-6f)
            }
        }
        assertEquals("$tag milestones", k.milestones.map { it.id to it.epochSec }, s.milestones.map { it.id to it.epochSec })
        for ((km, sm) in k.milestones.zip(s.milestones)) {
            assertEquals("$tag ${km.id} label", km.label, sm.label)
            assertEquals("$tag ${km.id} detail", km.detail, sm.detail)
            assertEquals("$tag ${km.id} future", km.isFuture, sm.isFuture)
            assertEquals("$tag ${km.id} x", km.xFraction, sm.xFraction, 1e-6f)
        }
        assertEquals("$tag jewels", k.jewels.map { it.id to it.epochSec }, s.jewels.map { it.id to it.epochSec })
        for ((kj, sj) in k.jewels.zip(s.jewels)) {
            assertEquals("$tag ${kj.id} label", kj.label, sj.label)
            assertTrue("$tag ${kj.id} y", abs(kj.yNormalized - sj.yNormalized) <= 2e-6f)
        }
        assertEquals("$tag sleep arc", k.sleepArc, s.sleepArc)
        assertEquals("$tag ambient", k.ambientColor, s.ambientColor)
        assertNotNull(s.channels)
    }
}
