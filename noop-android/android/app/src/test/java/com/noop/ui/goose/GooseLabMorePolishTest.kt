package com.noop.ui.goose


import com.noop.core.CoreLive
import com.noop.data.JournalDisclosurePolicy
import com.noop.data.applySerializedConfounderToggle
import com.noop.data.applySerializedMetabolicMutation
import com.noop.data.computeActivePhaseProgress
import com.noop.data.computeQuartileStats
import com.noop.data.extractMeasuredPrimaryMetric
import com.noop.data.formatForestBound
import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.biohack.BiomarkerBand
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ReferenceRange
import com.noop.core.CoreRead
import com.noop.ui.strain.liveHeartTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class GooseLabMorePolishTest {

    @Test
    fun activePhaseProgressClampsAndHandlesZeroRequiredDays() {
        assertEquals(0f, computeActivePhaseProgress(0, 14), 1e-6f)
        assertEquals(0.5f, computeActivePhaseProgress(7, 14), 1e-6f)
        assertEquals(1f, computeActivePhaseProgress(14, 14), 1e-6f)
        assertEquals(1f, computeActivePhaseProgress(20, 14), 1e-6f)
        assertEquals(0f, computeActivePhaseProgress(5, 0), 1e-6f)
    }

    @Test
    fun extractMeasuredPrimaryMetricUsesMeasuredDeepMinutesAndNeverSynthesizesFromTotalSleep() {
        val dayWithoutDeep = CoreRead.Day(
            day = "2026-11-26",
            charge = 74.0,
            effort = 11.2,
            rest = 88.0,
            sleepMinutes = 450.0,
            deepMinutes = null,
            remMinutes = 95.0,
            lightMinutes = 260.0,
            efficiency = 91.0,
            restingHr = 52,
            hrv = 64.5,
            respRate = 14.2,
            spo2 = 97.5,
            skinTempDev = 0.1,
            steps = 8200,
        )
        assertNull(extractMeasuredPrimaryMetric(dayWithoutDeep, PrimaryMetric.DEEP_SLEEP_MIN))
        assertEquals(64.5, extractMeasuredPrimaryMetric(dayWithoutDeep, PrimaryMetric.HRV_MS)!!, 1e-6)
        assertEquals(52.0, extractMeasuredPrimaryMetric(dayWithoutDeep, PrimaryMetric.RHR_BPM)!!, 1e-6)
        assertEquals(74.0, extractMeasuredPrimaryMetric(dayWithoutDeep, PrimaryMetric.RECOVERY_PCT)!!, 1e-6)

        val dayWithDeep = dayWithoutDeep.copy(deepMinutes = 82.0)
        assertEquals(82.0, extractMeasuredPrimaryMetric(dayWithDeep, PrimaryMetric.DEEP_SLEEP_MIN)!!, 1e-6)
        assertNull(extractMeasuredPrimaryMetric(null as CoreRead.Day?, PrimaryMetric.HRV_MS))
    }

    @Test
    fun serializedMetabolicMutationsPreserveConcurrentElectrolyteAndConfounderEdits() = runBlocking {
        val mutex = Mutex()
        var persisted = MetabolicDayLog(date = "2026-11-26", bedtimeEpochSec = 1_700_000_000L)

        val jobs = listOf(
            async(Dispatchers.Default) {
                applySerializedMetabolicMutation(
                    mutex = mutex,
                    readLatest = {
                        val snap = persisted
                        delay(15)
                        snap
                    },
                    writeUpdated = { persisted = it },
                    transform = { it.copy(electrolytesMg = it.electrolytesMg + 500.0) },
                )
            },
            async(Dispatchers.Default) {
                applySerializedMetabolicMutation(
                    mutex = mutex,
                    readLatest = {
                        val snap = persisted
                        delay(10)
                        snap
                    },
                    writeUpdated = { persisted = it },
                    transform = { it.copy(electrolytesMg = it.electrolytesMg + 1000.0) },
                )
            },
            async(Dispatchers.Default) {
                applySerializedMetabolicMutation(
                    mutex = mutex,
                    readLatest = {
                        val snap = persisted
                        delay(5)
                        snap
                    },
                    writeUpdated = { persisted = it },
                    transform = { it.copy(confounders = it.confounders + ConfounderType.ALCOHOL) },
                )
            },
        )
        jobs.awaitAll()

        assertEquals(1500.0, persisted.electrolytesMg, 1e-6)
        assertTrue(ConfounderType.ALCOHOL in persisted.confounders)
    }

    @Test
    fun serializedConfounderTogglesFlipCleanlyViaProductionHandler() = runBlocking {
        val mutex = Mutex()
        var persisted = MetabolicDayLog(date = "2026-11-26", bedtimeEpochSec = 1_700_000_000L)

        // 1. Two queued rapid taps on the SAME confounder via production applySerializedConfounderToggle -> off -> on -> off
        val sameConfounderTaps = listOf(
            async(Dispatchers.Default) {
                applySerializedConfounderToggle(
                    mutex = mutex,
                    confounder = ConfounderType.ALCOHOL,
                    readLatest = {
                        val snap = persisted
                        delay(15)
                        snap
                    },
                    writeUpdated = { persisted = it },
                )
            },
            async(Dispatchers.Default) {
                applySerializedConfounderToggle(
                    mutex = mutex,
                    confounder = ConfounderType.ALCOHOL,
                    readLatest = {
                        val snap = persisted
                        delay(5)
                        snap
                    },
                    writeUpdated = { persisted = it },
                )
            },
        )
        sameConfounderTaps.awaitAll()
        assertFalse(ConfounderType.ALCOHOL in persisted.confounders)

        // 2. Two queued rapid taps on DIFFERENT confounders via production path -> BOTH preserved
        val distinctConfounderTaps = listOf(
            async(Dispatchers.Default) {
                applySerializedConfounderToggle(
                    mutex = mutex,
                    confounder = ConfounderType.ALCOHOL,
                    readLatest = {
                        val snap = persisted
                        delay(15)
                        snap
                    },
                    writeUpdated = { persisted = it },
                )
            },
            async(Dispatchers.Default) {
                applySerializedConfounderToggle(
                    mutex = mutex,
                    confounder = ConfounderType.LATE_MEAL,
                    readLatest = {
                        val snap = persisted
                        delay(5)
                        snap
                    },
                    writeUpdated = { persisted = it },
                )
            },
        )
        distinctConfounderTaps.awaitAll()
        assertTrue(ConfounderType.ALCOHOL in persisted.confounders)
        assertTrue(ConfounderType.LATE_MEAL in persisted.confounders)
    }

    @Test
    fun forestBoundFormatsCleanly() {
        assertEquals("12", formatForestBound(12.4))
        assertEquals("10", formatForestBound(-10.0))
        assertEquals("3.5", formatForestBound(3.5))
        assertEquals("3", formatForestBound(3.0))
    }

    @Test
    fun biomarkerUnitCompatibilityBlocksCrossUnitPlotting() {
        assertTrue(areBiomarkerUnitsCompatible("mg/dL", "mg/dL"))
        assertTrue(areBiomarkerUnitsCompatible("  MG/DL ", "mg/dL"))
        assertFalse(areBiomarkerUnitsCompatible("mmol/L", "mg/dL"))
        assertFalse(areBiomarkerUnitsCompatible("nmol/L", "ng/mL"))
        assertFalse(areBiomarkerUnitsCompatible("", "mg/dL"))
    }

    @Test
    fun buildUnitSafeBloodworkSummaryGatesBadgesCountsBulletsDeltasAndMissingUnits() {
        // 1. Spec-compatible latest + matching prior -> unitSafe = true, counted in optimalCount, numeric delta emitted
        val matchingPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-09-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 84.0, "mg/dL", "2026-09-01")),
            ),
            BiomarkerPanel(
                panelId = "p2",
                date = "2026-11-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 72.0, "mg/dL", "2026-11-01")),
            ),
        )
        val matchingSummary = buildUnitSafeBloodworkSummary(
            BiomarkerVault.computeLongitudinalDeltas(matchingPanels),
            matchingPanels,
        )
        val matchingRow = matchingSummary.rows.single()
        assertEquals(1, matchingSummary.optimalCount)
        assertEquals(0, matchingSummary.outCount)
        assertTrue(matchingRow.specUnitCompatible)
        assertFalse(matchingRow.priorUnitMismatch)
        assertTrue(matchingRow.unitSafe)
        assertEquals(BiomarkerBand.OPTIMAL, matchingRow.verifiedBand)
        assertEquals("mg/dL", matchingRow.displayUnit)
        assertEquals("-12 mg/dL vs 09-01", matchingRow.deltaLine)

        // 2. Prior unit mismatch (mmol/L -> mg/dL) -> unitSafe = false, excluded from counts, no badge/bullet/delta
        val priorMismatchPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-09-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 2.1, "mmol/L", "2026-09-01")),
            ),
            BiomarkerPanel(
                panelId = "p2",
                date = "2026-11-01",
                labName = "Lab B",
                readings = listOf(BiomarkerReading("apob", "ApoB", 72.0, "mg/dL", "2026-11-01")),
            ),
        )
        val priorMismatchSummary = buildUnitSafeBloodworkSummary(
            BiomarkerVault.computeLongitudinalDeltas(priorMismatchPanels),
            priorMismatchPanels,
        )
        val priorMismatchRow = priorMismatchSummary.rows.single()
        assertEquals(0, priorMismatchSummary.optimalCount)
        assertEquals(0, priorMismatchSummary.outCount)
        assertTrue(priorMismatchRow.specUnitCompatible)
        assertTrue(priorMismatchRow.priorUnitMismatch)
        assertFalse(priorMismatchRow.unitSafe)
        assertNull(priorMismatchRow.verifiedBand)
        assertEquals("Unit changed (mmol/L → mg/dL)", priorMismatchRow.deltaLine)

        // 3. Non-spec matching units (both mmol/L vs mg/dL spec) -> unitSafe = false, excluded from counts, no badge/bullet/delta
        val bothNonSpecPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-09-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 2.1, "mmol/L", "2026-09-01")),
            ),
            BiomarkerPanel(
                panelId = "p2",
                date = "2026-11-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 1.8, "mmol/L", "2026-11-01")),
            ),
        )
        val bothNonSpecSummary = buildUnitSafeBloodworkSummary(
            BiomarkerVault.computeLongitudinalDeltas(bothNonSpecPanels),
            bothNonSpecPanels,
        )
        val bothNonSpecRow = bothNonSpecSummary.rows.single()
        assertEquals(0, bothNonSpecSummary.optimalCount)
        assertEquals(0, bothNonSpecSummary.outCount)
        assertFalse(bothNonSpecRow.specUnitCompatible)
        assertFalse(bothNonSpecRow.priorUnitMismatch)
        assertFalse(bothNonSpecRow.unitSafe)
        assertNull(bothNonSpecRow.verifiedBand)
        assertEquals("Unit differs (mmol/L vs mg/dL)", bothNonSpecRow.deltaLine)

        // 4. spec == null with matching latest/prior units -> unitSafe = false, NO numeric delta emitted
        val customMarkerPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-09-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("custom_xyz", "Custom XYZ", 10.0, "U/L", "2026-09-01")),
            ),
            BiomarkerPanel(
                panelId = "p2",
                date = "2026-11-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("custom_xyz", "Custom XYZ", 14.0, "U/L", "2026-11-01")),
            ),
        )
        val customSummary = buildUnitSafeBloodworkSummary(
            BiomarkerVault.computeLongitudinalDeltas(customMarkerPanels),
            customMarkerPanels,
        )
        val customRow = customSummary.rows.single()
        assertNull(customRow.delta.spec)
        assertFalse(customRow.unitSafe)
        assertNull(customRow.verifiedBand)
        assertEquals(0, customSummary.optimalCount)
        assertEquals(0, customSummary.outCount)
        assertEquals("No ref unit (2026-11-01)", customRow.deltaLine)

        // 5a. Blank latestReading.unit preserves empty unit without spec fallback -> unitSafe = false
        val blankLatestUnitPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-10-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 72.0, "", "2026-10-01")),
            ),
        )
        val blankLatestDelta = BiomarkerVault.computeLongitudinalDeltas(blankLatestUnitPanels)
        assertEquals("", blankLatestDelta.single().unit)
        val blankLatestSummary = buildUnitSafeBloodworkSummary(blankLatestDelta, blankLatestUnitPanels)
        val blankLatestRow = blankLatestSummary.rows.single()
        assertEquals("", blankLatestRow.displayUnit)
        assertFalse(blankLatestRow.specUnitCompatible)
        assertFalse(blankLatestRow.unitSafe)
        assertNull(blankLatestRow.verifiedBand)
        assertEquals(0, blankLatestSummary.optimalCount)
        assertEquals(0, blankLatestSummary.outCount)
        assertEquals("Unit missing (spec mg/dL)", blankLatestRow.deltaLine)

        // 5b. Blank priorReading.unit with valid latestReading.unit -> priorUnitMismatch = true, unitSafe = false, unverified provenance
        val blankPriorUnitPanels = listOf(
            BiomarkerPanel(
                panelId = "p1",
                date = "2026-09-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 84.0, "", "2026-09-01")),
            ),
            BiomarkerPanel(
                panelId = "p2",
                date = "2026-11-01",
                labName = "Lab A",
                readings = listOf(BiomarkerReading("apob", "ApoB", 72.0, "mg/dL", "2026-11-01")),
            ),
        )
        val blankPriorSummary = buildUnitSafeBloodworkSummary(
            BiomarkerVault.computeLongitudinalDeltas(blankPriorUnitPanels),
            blankPriorUnitPanels,
        )
        val blankPriorRow = blankPriorSummary.rows.single()
        assertTrue(blankPriorRow.specUnitCompatible)
        assertTrue(blankPriorRow.priorUnitMismatch)
        assertFalse(blankPriorRow.unitSafe)
        assertNull(blankPriorRow.verifiedBand)
        assertEquals(0, blankPriorSummary.optimalCount)
        assertEquals(0, blankPriorSummary.outCount)
        assertEquals("Unit unverified (? → mg/dL)", blankPriorRow.deltaLine)
    }

    @Test
    fun biomarkerVaultParseCsvPreservesMissingUnitsEndToEnd() {
        // 1. Blank latest unit with explicit prior unit -> preserved as "", fails unitSafe
        val blankLatestCsv = """
            date,marker,value,unit,lab
            2026-09-01,ApoB,84,mg/dL,Lab A
            2026-11-01,ApoB,72,,Lab A
        """.trimIndent()
        val blankLatestPanels = BiomarkerVault.parseCsv(blankLatestCsv)
        assertEquals(2, blankLatestPanels.size)
        assertEquals("mg/dL", blankLatestPanels[0].readings.single().unit)
        assertEquals("", blankLatestPanels[1].readings.single().unit)
        val blankLatestDeltas = BiomarkerVault.computeLongitudinalDeltas(blankLatestPanels)
        assertEquals("", blankLatestDeltas.single().unit)
        val blankLatestSummary = buildUnitSafeBloodworkSummary(blankLatestDeltas, blankLatestPanels)
        val blankLatestRow = blankLatestSummary.rows.single()
        assertEquals("", blankLatestRow.displayUnit)
        assertFalse(blankLatestRow.specUnitCompatible)
        assertTrue(blankLatestRow.priorUnitMismatch)
        assertFalse(blankLatestRow.unitSafe)
        assertNull(blankLatestRow.verifiedBand)
        assertEquals(0, blankLatestSummary.optimalCount)
        assertEquals(0, blankLatestSummary.outCount)
        assertEquals("Unit unverified (mg/dL → ?)", blankLatestRow.deltaLine)

        // 2. Blank prior unit with explicit latest unit -> preserved as "", fails unitSafe
        val blankPriorCsv = """
            date,marker,value,unit,lab
            2026-09-01,ApoB,84,,Lab A
            2026-11-01,ApoB,72,mg/dL,Lab A
        """.trimIndent()
        val blankPriorPanels = BiomarkerVault.parseCsv(blankPriorCsv)
        assertEquals(2, blankPriorPanels.size)
        assertEquals("", blankPriorPanels[0].readings.single().unit)
        assertEquals("mg/dL", blankPriorPanels[1].readings.single().unit)
        val blankPriorDeltas = BiomarkerVault.computeLongitudinalDeltas(blankPriorPanels)
        assertEquals("mg/dL", blankPriorDeltas.single().unit)
        val blankPriorSummary = buildUnitSafeBloodworkSummary(blankPriorDeltas, blankPriorPanels)
        val blankPriorRow = blankPriorSummary.rows.single()
        assertEquals("mg/dL", blankPriorRow.displayUnit)
        assertTrue(blankPriorRow.specUnitCompatible)
        assertTrue(blankPriorRow.priorUnitMismatch)
        assertFalse(blankPriorRow.unitSafe)
        assertNull(blankPriorRow.verifiedBand)
        assertEquals(0, blankPriorSummary.optimalCount)
        assertEquals(0, blankPriorSummary.outCount)
        assertEquals("Unit unverified (? → mg/dL)", blankPriorRow.deltaLine)

        // 3. Omitted unit column entirely -> preserved as "", fails unitSafe
        val omittedUnitCsv = """
            date,marker,value,lab
            2026-10-01,ApoB,72,Lab A
        """.trimIndent()
        val omittedUnitPanels = BiomarkerVault.parseCsv(omittedUnitCsv)
        assertEquals(1, omittedUnitPanels.size)
        assertEquals("", omittedUnitPanels.single().readings.single().unit)
        val omittedUnitDeltas = BiomarkerVault.computeLongitudinalDeltas(omittedUnitPanels)
        assertEquals("", omittedUnitDeltas.single().unit)
        val omittedUnitSummary = buildUnitSafeBloodworkSummary(omittedUnitDeltas, omittedUnitPanels)
        val omittedUnitRow = omittedUnitSummary.rows.single()
        assertEquals("", omittedUnitRow.displayUnit)
        assertFalse(omittedUnitRow.specUnitCompatible)
        assertFalse(omittedUnitRow.priorUnitMismatch)
        assertFalse(omittedUnitRow.unitSafe)
        assertNull(omittedUnitRow.verifiedBand)
        assertEquals(0, omittedUnitSummary.optimalCount)
        assertEquals(0, omittedUnitSummary.outCount)
        assertEquals("Unit missing (spec mg/dL)", omittedUnitRow.deltaLine)

        // 4. Explicit matching spec units -> unitSafe = true, verifiedBand & delta preserved
        val validCsv = """
            date,marker,value,unit,lab
            2026-09-01,ApoB,84,mg/dL,Lab A
            2026-11-01,ApoB,72,mg/dL,Lab A
        """.trimIndent()
        val validPanels = BiomarkerVault.parseCsv(validCsv)
        assertEquals(2, validPanels.size)
        assertEquals("mg/dL", validPanels[0].readings.single().unit)
        assertEquals("mg/dL", validPanels[1].readings.single().unit)
        val validDeltas = BiomarkerVault.computeLongitudinalDeltas(validPanels)
        assertEquals("mg/dL", validDeltas.single().unit)
        val validSummary = buildUnitSafeBloodworkSummary(validDeltas, validPanels)
        val validRow = validSummary.rows.single()
        assertEquals("mg/dL", validRow.displayUnit)
        assertTrue(validRow.specUnitCompatible)
        assertFalse(validRow.priorUnitMismatch)
        assertTrue(validRow.unitSafe)
        assertEquals(BiomarkerBand.OPTIMAL, validRow.verifiedBand)
        assertEquals(1, validSummary.optimalCount)
        assertEquals(0, validSummary.outCount)
        assertEquals("-12 mg/dL vs 09-01", validRow.deltaLine)
    }

    @Test
    fun biomarkerBulletGeometryPreservesBandOrderingAndMarkerBounds() {
        val std = ReferenceRange(min = 30.0, max = 400.0)
        val opt = ReferenceRange(min = 70.0, max = 150.0)

        val inOpt = computeBiomarkerRangeFractions(110.0, std, opt)
        assertTrue(inOpt.stdStart <= inOpt.optStart)
        assertTrue(inOpt.optStart < inOpt.optEnd)
        assertTrue(inOpt.optEnd <= inOpt.stdEnd)
        assertTrue(inOpt.markerFrac in inOpt.optStart..inOpt.optEnd)

        val outHigh = computeBiomarkerRangeFractions(520.0, std, opt)
        assertTrue(outHigh.markerFrac > outHigh.stdEnd)
        assertTrue(outHigh.markerFrac <= 1f)

        val outLow = computeBiomarkerRangeFractions(10.0, std, opt)
        assertTrue(outLow.markerFrac < outLow.stdStart)
        assertTrue(outLow.markerFrac >= 0f)
    }

    @Test
    fun quartileStatsComputesMonotonicMedianAndIqr() {
        assertNull(computeQuartileStats(emptyList()))
        assertNull(computeQuartileStats(listOf(Double.NaN, Double.POSITIVE_INFINITY)))

        val single = computeQuartileStats(listOf(42.0))
        assertNotNull(single)
        assertEquals(42.0, single!!.q25, 1e-6)
        assertEquals(42.0, single.median, 1e-6)
        assertEquals(42.0, single.q75, 1e-6)

        val stats = computeQuartileStats(listOf(10.0, 20.0, 30.0, 40.0, 50.0))!!
        assertEquals(20.0, stats.q25, 1e-6)
        assertEquals(30.0, stats.median, 1e-6)
        assertEquals(40.0, stats.q75, 1e-6)
    }

    /** Two stretches of readings are not joined on the live chart, and an old number is not shown. */
    @Test
    fun theLiveChartBreaksWhereNoReadingCame() {
        val heart = CoreLive.parse(JSONObject("""{"stretches":[[{"at":100.0,"bpm":70}],[{"at":120.0,"bpm":90}]],"hrv":{"missing":7}}"""))
        assertNull(heart.bpm)
        assertEquals("Needs 7 more beats", heart.hrvMissing)
        assertEquals(listOf(70.0, null, 90.0), liveHeartTrace(heart, 0L).map { it.value })
    }

    @Test
    fun journalDisclosurePolicyStillLocksBuildingStateToRawTimeline() {
        val obsSet = JournalImpactEngine.ObservationSet(
            canonical = "caffeine",
            displayName = "Caffeine",
            outcome = "HRV (ms)",
            lagDays = 1,
            observations = emptyList(),
            feverExcludedDates = emptySet(),
            nYes = 5,
            nNo = 6,
            meanYesResidual = null,
            meanNoResidual = null,
            effectDelta = null,
        )
        val buildingRow = JournalImpactRow(
            canonical = "caffeine",
            displayName = "Caffeine",
            outcome = "HRV (ms)",
            nYes = 5,
            nNo = 6,
            lagDays = 1,
            effectDelta = null,
            ciLow = null,
            ciHigh = null,
            excludesZero = false,
            fdrSignificant = false,
            feverDaysExcluded = 0,
            status = JournalImpactStatus.Building(nYes = 5, nNo = 6),
        )
        val policy = JournalDisclosurePolicy.resolve(buildingRow, obsSet, JournalCohortView.DISTRIBUTION)
        assertFalse(policy.isRanked)
        assertFalse(policy.allowDistribution)
        assertFalse(policy.showResidualReadout)
        assertEquals(JournalCohortView.TIMELINE, policy.effectiveView)
    }
}
