package com.noop.biohack

import com.noop.core.CorePk
import com.noop.core.CoreGooseWire
import com.noop.core.Float32Samples
import com.noop.data.CannedDue
import com.noop.data.DueDay
import com.noop.ui.designsystem.GooseDarkTokens

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreRead
import com.noop.ui.biohack.buildPkActivityRowModel
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.designsystem.GooseCompoundColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import com.noop.ui.journal.JournalSources
import com.noop.ui.today.nextInWords

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackOverlayAndScheduleTest {

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
        private val rhr: Map<String, Double> = emptyMap(),
        private val hrv: Map<String, Double> = emptyMap(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> =
            when (metric) {
                CoreRead.Metric.RestingHr -> rhr
                CoreRead.Metric.Hrv -> hrv
                else -> emptyMap()
            }.filterKeys { it in fromDayIso..toDayIso }
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @Test
    fun loadBiometricOverlayThreadsLocalTzIntoDstDays() = runBlocking {
        val ny = ZoneId.of("America/New_York")
        val dstFallBackDay = LocalDate.of(2026, 11, 1) // 25h = 90,000s
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "ny_caf_prev",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                takenAtEpochSec = dstFallBackDay.minusDays(1).atTime(18, 0).atZone(ny).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "ny_caf_day",
                spec = ClinicalCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = dstFallBackDay.atTime(8, 0).atZone(ny).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val nySnap = loader.loadBiometricOverlay(
            compoundId = ClinicalCatalog.CAFFEINE.id,
            endDay = dstFallBackDay,
            windowDays = 1,
            zone = ny,
        )!!
        val utcSnap = loader.loadBiometricOverlay(
            compoundId = ClinicalCatalog.CAFFEINE.id,
            endDay = dstFallBackDay,
            windowDays = 1,
            zone = ZoneOffset.UTC,
        )!!

        assertEquals(1, nySnap.overlay.days.size)
        assertTrue(
            "Local America/New_York DST window must differ from UTC window",
            abs(nySnap.overlay.days.single().pkMeanCanonical - utcSnap.overlay.days.single().pkMeanCanonical) > 1e-3,
        )
    }

    /** DOSES-104: a schedule with no slot today is not in the due list, and the deck says when it is next from the core's plan. */
    @Test
    fun aScheduleWithNoSlotTodayReadsWhenItIsNext() {
        val zone = ZoneOffset.UTC
        val start = LocalDate.of(2026, 12, 1).atTime(8, 0).atZone(zone).toEpochSecond()
        val schedule = DoseSchedule(
            id = "sched_sema", compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id, startEpochSec = start,
            steps = listOf(TitrationStep(0, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28, "0.5 mg weekly")),
            route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE,
        )
        val now = start + 48L * 3_600L
        val plan = CoreGooseWire.CoreSubstancesSnapshot.Forecast(
            schedule.id, schedule.compoundId, now, 3_600L, listOf(start + 168L * 3_600L), Float32Samples(FloatArray(2)),
        )
        val due = DueDay("2026-12-03", states = mapOf(schedule.id to CannedDue.state(schedule, "2026-12-03")))
        val next = JournalSources.liveNext(due, listOf(plan), now).single()
        assertEquals("Next in 5 days", next.dueLabel)
        assertNull("it is not offered as due", next.dueAtEpochSec)
        assertEquals("Next in 1 day", nextInWords(now + 23L * 3_600L + 60L, now))
        assertEquals("Next in 1 hour", nextInWords(now + 1_800L, now))
    }

    @Test
    fun uniformCompoundColorsAndCanonicalEventIdsHoldAcrossAliasesAndWaterfall() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        val espressoDose = DoseEvent(
            id = "d_esp_1",
            compoundId = "espresso",
            compoundName = "Espresso",
            doseMg = 95.0,
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            halfLifeHours = 5.5,
            doseAmount = 95.0,
            doseUnit = DoseUnit.MG,
        )
        val cafDose = createDoseEventForSpec(
            id = "d_caf_2",
            spec = ClinicalCatalog.CAFFEINE,
            quantity = DoseQuantity(95.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(14, 0).atZone(zone).toEpochSecond(),
        )
        store.logDose(espressoDose)
        store.logDose(cafDose)

        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snap = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val row0 = buildPkActivityRowModel(
            dose = espressoDose,
            spec = ClinicalCatalog.CAFFEINE,
            curve = snap.curvesByCompoundId[ClinicalCatalog.CAFFEINE.id],
            windowStartEpochSec = snap.windowStartEpochSec,
            windowEndEpochSec = snap.windowEndEpochSec,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            zone = zone,
            colorIndex = 0,
        )
        val row4 = buildPkActivityRowModel(
            dose = cafDose,
            spec = ClinicalCatalog.CAFFEINE,
            curve = snap.curvesByCompoundId[ClinicalCatalog.CAFFEINE.id],
            windowStartEpochSec = snap.windowStartEpochSec,
            windowEndEpochSec = snap.windowEndEpochSec,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
            bedtimeEpochSec = day.atTime(23, 0).atZone(zone).toEpochSecond(),
            zone = zone,
            colorIndex = 4,
        )
        assertEquals(row0.compoundId, row4.compoundId)
        assertEquals(
            GooseCompoundColors.forCompound(row0.compoundId, GooseDarkTokens),
            GooseCompoundColors.forCompound(row4.compoundId, GooseDarkTokens),
        )
        assertEquals(
            GooseCompoundColors.forCompound(resolveCanonicalPkCompoundId("espresso")!!, GooseDarkTokens),
            GooseCompoundColors.forCompound(ClinicalCatalog.CAFFEINE.id, GooseDarkTokens),
        )

        assertTrue(snap.curvesByCompoundId.containsKey(ClinicalCatalog.CAFFEINE.id))

        // Preserve PhaseEnvelope curve contract on PhaseEnvelope detail snapshot.
        val tsv = "slug\tname\taliases\tpsychoactive_class\troute\tdose_unit\ttypical_dose\tonset_min_min\tonset_max_min\tcomeup_min_min\tcomeup_max_min\tpeak_min_min\tpeak_max_min\toffset_min_min\toffset_max_min\ttotal_min_min\ttotal_max_min\tafter_min_min\tafter_max_min\n" +
            "modafinil\tModafinil\tProvigil\tEugeroic\tORAL\tmg\t100\t60\t120\t0\t0\t120\t240\t240\t480\t600\t900\t60\t720"
        val phaseSpec = CorePk.loadCatalog(tsv).drop(ClinicalCatalog.ALL.size).single()
        val detailStore = InMemoryBiohackStore()
        val detailDose = DoseEvent(
            id = "phase_1",
            compoundId = phaseSpec.id,
            compoundName = phaseSpec.name,
            doseMg = 100.0,
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            halfLifeHours = 0.0,
            doseAmount = 100.0,
            doseUnit = DoseUnit.MG,
        )
        detailStore.logDose(detailDose)
        val phaseLoader = PkSnapshotLoader(detailStore, StubTelemetry(), Dispatchers.Unconfined, catalogProvider = {
            ClinicalCatalog.ALL + phaseSpec
        })
        val detailSnap = phaseLoader.loadDoseActivityDetail("phase_1", day, zone)!!
        assertTrue(detailSnap.curve is PkCurveResult.PhaseEnvelopeCurve)
    }
}
