package com.noop.ui.goose


import com.noop.ui.trends.ioDispatcher
import com.noop.ui.biohack.*
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Automated acceptance suite proving `INV-INT-07` (Empty State & Visibility Discipline):
 * - A fresh store with 0 logged doses produces 0 overlay chips and 0 honesty cards.
 * - Unlogged `0% Creatine`, `0 µg Tirzepatide`, and unlogged `Vitamin D3` tissue-store noise
 *   are structurally impossible.
 */
class PkEmptyStateAndVisibilityDisciplineTest {

    private class EmptyTelemetrySource : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0)
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = emptyList()
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @Test
    fun freshStoreWithZeroLoggedDosesProducesZeroOverlayChipsZeroHonestyCardsAndZero24hTraces() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()
        val loader = PkSnapshotLoader(
            store = store,
            telemetry = EmptyTelemetrySource(),
            ioDispatcher = Dispatchers.Unconfined,
        )

        val allDoses = store.listAllDoses()
        assertTrue("Fresh store must start with 0 logged doses", allDoses.isEmpty())

        // 1. 0 overlay chips (no unlogged 0 ug Tirzepatide or 0% Creatine)
        val overlayChips = selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, allDoses)
        assertTrue("Fresh store must emit 0 overlay chips, got $overlayChips", overlayChips.isEmpty())

        // 2. 0 honesty cards even when saturation/non-kinetic curves are supplied with 0% / 0 doses
        val snapshot = loader.load24hSnapshot(day = day, zone = zone)
        val loggedIds = resolveLoggedCompoundIds(allDoses, snapshot.allCompounds)
        assertTrue(loggedIds.isEmpty())

        val fakeZeroCurves = mapOf<String, PkCurveResult>(
            PkCompoundCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                dailySaturationFraction = listOf(day.toString() to 0.0),
                currentSaturationPct = 0.0,
                estimatedWashoutDays = 30,
            ),
            PkCompoundCatalog.VITAMIN_D3.id to PkCurveResult.NonKinetic(
                compoundId = PkCompoundCatalog.VITAMIN_D3.id,
                reason = "Tissue-stored fat-soluble vitamin",
                linkedBiomarkerKey = "Vitamin D",
            ),
            PkCompoundCatalog.MAGNESIUM_GLYCINATE.id to PkCurveResult.NonKinetic(
                compoundId = PkCompoundCatalog.MAGNESIUM_GLYCINATE.id,
                reason = "Homeostatic electrolyte intake",
                linkedTelemetry = "Nocturnal RHR",
            ),
        )
        val honestyCards = buildPkHonestyCards(
            allCompounds = snapshot.allCompounds,
            curvesByCompoundId = snapshot.curvesByCompoundId + fakeZeroCurves,
            todayDoses = snapshot.todayDoses,
            loggedCompoundIds = loggedIds,
            zone = zone,
        )
        assertTrue(
            "Fresh store with 0 logged doses must emit 0 honesty cards (no 0% Creatine / 0 ug Tirzepatide), got $honestyCards",
            honestyCards.isEmpty(),
        )

        // 3. 24h chart model emits 0 series and 0 dose ticks on empty store
        val chartModel = buildPk24hChartModel(
            snapshot = snapshot,
            selectedCompoundIds = snapshot.allCompounds.map { it.id }.toSet(),
            zone = zone,
        )
        assertTrue("Fresh store must emit 0 24h PK series", chartModel.series.isEmpty())
        assertTrue("Fresh store must emit 0 24h dose ticks", chartModel.doseTicks.isEmpty())
    }

    @Test
    fun loggingSingleCompoundRevealsOnlyThatCompoundAndSuppressesAllUnloggedNoise() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val store = InMemoryBiohackStore()

        val caffeineDose = createDoseEventForSpec(
            id = "dose_caf_1",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(110.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        store.logDose(caffeineDose)

        val allDoses = store.listAllDoses()
        val overlayChips = selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, allDoses)
        assertEquals(listOf(PkCompoundCatalog.CAFFEINE.id), overlayChips.map { it.id })
        assertFalse(overlayChips.any { it.id == PkCompoundCatalog.TIRZEPATIDE_SC.id })
        assertFalse(overlayChips.any { it.id == PkCompoundCatalog.CREATINE_MONOHYDRATE.id })

        val loggedIds = resolveLoggedCompoundIds(allDoses, PkCompoundCatalog.ALL)
        val honestyCards = buildPkHonestyCards(
            allCompounds = PkCompoundCatalog.ALL,
            curvesByCompoundId = mapOf(
                PkCompoundCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                    compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                    dailySaturationFraction = listOf(day.toString() to 0.0),
                    currentSaturationPct = 0.0,
                    estimatedWashoutDays = 30,
                ),
            ),
            todayDoses = allDoses,
            loggedCompoundIds = loggedIds,
            zone = zone,
        )
        assertTrue("Unlogged 0% Creatine must remain suppressed when only Caffeine is logged", honestyCards.isEmpty())

        // Logging Creatine unlocks its saturation card; deleting it suppresses it again cleanly.
        val creatineDose = createDoseEventForSpec(
            id = "dose_cr_1",
            spec = PkCompoundCatalog.CREATINE_MONOHYDRATE,
            quantity = DoseQuantity(5.0, DoseUnit.G),
            takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
        )
        store.logDose(creatineDose)
        val withCreatineIds = resolveLoggedCompoundIds(store.listAllDoses(), PkCompoundCatalog.ALL)
        val cardsWithCreatine = buildPkHonestyCards(
            allCompounds = PkCompoundCatalog.ALL,
            curvesByCompoundId = mapOf(
                PkCompoundCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                    compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                    dailySaturationFraction = listOf(day.toString() to 0.12),
                    currentSaturationPct = 12.0,
                    estimatedWashoutDays = 30,
                ),
            ),
            todayDoses = store.listAllDoses(),
            loggedCompoundIds = withCreatineIds,
            zone = zone,
        )
        assertEquals(1, cardsWithCreatine.size)
        assertEquals(PkCompoundCatalog.CREATINE_MONOHYDRATE.id, cardsWithCreatine.single().compoundId)

        // Deleting Creatine returns immediately to 0 Creatine cards
        store.deleteDose(creatineDose.id)
        val afterDeleteIds = resolveLoggedCompoundIds(store.listAllDoses(), PkCompoundCatalog.ALL)
        val cardsAfterDelete = buildPkHonestyCards(
            allCompounds = PkCompoundCatalog.ALL,
            curvesByCompoundId = mapOf(
                PkCompoundCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                    compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                    dailySaturationFraction = listOf(day.toString() to 0.0),
                    currentSaturationPct = 0.0,
                    estimatedWashoutDays = 30,
                ),
            ),
            todayDoses = store.listAllDoses(),
            loggedCompoundIds = afterDeleteIds,
            zone = zone,
        )
        assertTrue(cardsAfterDelete.isEmpty())
    }
}
