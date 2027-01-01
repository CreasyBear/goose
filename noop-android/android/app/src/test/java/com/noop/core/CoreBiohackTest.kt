package com.noop.core

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.data.AdherenceSummaryDto
import com.noop.data.BiomarkerIntervalDto
import com.noop.data.DoseDetailDto
import com.noop.data.DoseDetailKdeDto
import com.noop.data.DoseDetailTabDto
import com.noop.data.EffectTone
import com.noop.data.GoldenSnapshotContract
import com.noop.data.InjectionSiteCode
import com.noop.data.InventoryLotDto
import com.noop.data.MetricPolarityCode
import com.noop.data.PresetMode
import com.noop.data.ProgramKindCode
import com.noop.data.ProgramSummaryDto
import com.noop.data.StackRecipeDto
import java.util.Collections
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CoreBiohackTest {

    private val calls = Collections.synchronizedList(mutableListOf<Pair<String, Thread>>())

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    @Test
    fun snapshot24hEncodesArgsAndDecodesResponse() {
        val args = CoreBiohack.Snapshot24hArgs(
            dbPath = "/tmp/goose_biohack.sqlite",
            zone = CoreGooseWire.ZoneRecord.UTC,
            nowEpochSec = 1_773_150_000L,
            riverStartEpochSec = 1_773_100_800L,
            riverEndEpochSec = 1_773_187_200L,
            bedtimeEpochSec = 1_773_181_800L,
            mealEpochsSec = listOf(1_773_120_000L),
            forecastDays = 7,
            maxLookbackHalfLifeHours = 120.0,
        )
        val encoded = CoreBiohack.encode(args)
        assertEquals("/tmp/goose_biohack.sqlite", encoded.getString("dbPath"))
        assertEquals(1_773_150_000L, encoded.getLong("nowEpochSec"))
        assertEquals(7, encoded.getInt("forecastDays"))

        val wireSnapshot = CoreGooseWire.CoreSubstancesSnapshot(
            riverStartEpochSec = 1_773_100_800L,
            riverEndEpochSec = 1_773_187_200L,
            nowEpochSec = 1_773_150_000L,
            rivers = listOf(
                CoreGooseWire.CoreSubstancesSnapshot.River(
                    compoundId = "caffeine",
                    slot = 0,
                    peakCanonical = 120.0,
                    centralSamples = Float32Samples(floatArrayOf(0f, 60f, 120f)),
                    totalSamples = Float32Samples(floatArrayOf(0f, 60f, 120f)),
                ),
            ),
            onBoard = listOf(CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 42.5, 1_773_180_000L)),
            onBoardMassTotalMg = 42.5,
            forecasts = emptyList(),
            overlaps = emptyList(),
            dueCheckIns = emptyList(),
        )
        val json = CoreGooseWire.encode(wireSnapshot).put("sampleCount", 3)
        val decoded = CoreBiohack.decodeSnapshot24h(JSONObject(json.toString()))
        assertEquals(3, decoded.sampleCount)
        assertEquals(42.5, decoded.onBoardMassTotalMg, 1e-6)
        assertEquals(wireSnapshot, decoded.toCoreSubstancesSnapshot())
    }

    @Test
    fun overlayEncodesArgsAndDecodesFloat32AndNullableStats() {
        val args = CoreBiohack.OverlayArgs(
            endDayIso = "2026-03-10",
            windowDays = 30,
            compoundIds = listOf("caffeine"),
            days = listOf(CoreGooseWire.TrendsInputs.Day("2026-03-10", hrvMs = 54.0, restingHrBpm = 51.0)),
        )
        val encoded = CoreBiohack.encode(args)
        assertFalse(encoded.has("dbPath"))
        assertEquals("2026-03-10", encoded.getString("endDayIso"))
        assertEquals(30, encoded.getInt("windowDays"))

        val responseJson = JSONObject()
            .put("endDayIso", "2026-03-10")
            .put(
                "overlays",
                JSONArray().put(
                    JSONObject()
                        .put("compoundId", "caffeine")
                        .put("slot", 2)
                        .put("days", 30)
                        .put("displayUnitLabel", "mg")
                        .put("pkMeanCanonical", Float32Base64.encode(floatArrayOf(10f, 25f)))
                        .put("preStartBaselineRhrBpm", 50.0)
                        .put("recent14dMeanRhrBpm", 52.0)
                        .put("deltaRhrBpm", 2.0)
                        .put("preStartBaselineHrvMs", JSONObject.NULL)
                        .put("recent14dMeanHrvMs", JSONObject.NULL)
                        .put("deltaHrvMs", JSONObject.NULL),
                ),
            )
        val decoded = CoreBiohack.decodeOverlay(responseJson)
        assertEquals("2026-03-10", decoded.endDayIso)
        assertEquals(1, decoded.overlays.size)
        val item = decoded.overlays.single()
        assertEquals("caffeine", item.compoundId)
        assertEquals(Float32Samples(floatArrayOf(10f, 25f)), item.pkMeanCanonical)
        assertEquals(2.0, item.deltaRhrBpm ?: 0.0, 1e-6)
        assertNull(item.deltaHrvMs)
    }

    @Test
    fun doseDetailDecodesHistorySessionNotesAndOptionalAnalysis() {
        val analysis = CoreGooseWire.CoreDoseDetailSnapshot(
            compoundId = "caffeine",
            tabs = listOf(
                CoreGooseWire.CoreDoseDetailSnapshot.Tab(
                    metricKey = "hrv",
                    nWith = 5,
                    nWithout = 6,
                    meanWith = 45.0f,
                    meanWithout = 50.0f,
                    meanDiff = -5.0f,
                    lag1Rho = 0.1f,
                    ar1Vif = 1.1f,
                    adjustedCiLow = -9.0f,
                    adjustedCiHigh = -1.0f,
                    rawP = 0.02,
                    holmP = 0.04,
                    powered = true,
                    tone = CoreGooseWire.Tone.UNFAVORABLE_AMBER,
                ),
            ),
            kdeBandwidthWith = 1.2f,
            kdeGrid = Float32Samples(floatArrayOf(40f, 50f)),
            kdeWith = Float32Samples(floatArrayOf(0.2f, 0.1f)),
            kdeWithout = Float32Samples(floatArrayOf(0.1f, 0.3f)),
            impact = emptyList(),
            byAdjustedP = listOf(0.04),
        )
        val json = JSONObject()
            .put("compoundId", "caffeine")
            .put("displayName", "Caffeine")
            .put("displayUnitLabel", "mg")
            .put("halfLifeHours", 5.0)
            .put("overrideHalfLifeHours", JSONObject.NULL)
            .put("activeNowCanonical", 64.25)
            .put("clearBelowEpochSec", 1_773_180_000L)
            .put("curveStartEpochSec", 1_773_100_800L)
            .put("curveEndEpochSec", 1_773_187_200L)
            .put("curveStepSec", 900L)
            .put("curveSamples", Float32Base64.encode(floatArrayOf(0f, 80f, 64.25f)))
            .put(
                "history",
                JSONArray().put(
                    JSONObject()
                        .put("id", "dose-1")
                        .put("takenAtEpochSec", 1_773_130_000L)
                        .put("doseAmount", 100.0)
                        .put("doseUnit", "MG")
                        .put("doseMg", 100.0)
                        .put("route", "ORAL")
                        .put("formulation", "IMMEDIATE_RELEASE")
                        .put("fedState", "FASTED")
                        .put("doseUnknown", false)
                        .put("note", "espresso")
                        .put(
                            "sessionNotes",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "note-1")
                                    .put("recordedAtEpochSec", 1_773_133_600L)
                                    .put("text", "clean focus"),
                            ),
                        ),
                ),
            )
            .put("analysis", CoreGooseWire.encode(analysis))

        val decoded = CoreBiohack.decodeDoseDetail(json)
        assertEquals("caffeine", decoded.compoundId)
        assertEquals("Caffeine", decoded.displayName)
        assertEquals(5.0, decoded.halfLifeHours ?: 0.0, 1e-6)
        assertNull(decoded.overrideHalfLifeHours)
        assertEquals(64.25, decoded.activeNowCanonical!!, 1e-6)
        assertEquals(1, decoded.history.size)
        val row = decoded.history.single()
        assertEquals(DoseUnit.MG, row.doseUnit)
        assertEquals(Route.ORAL, row.route)
        assertEquals(Formulation.IMMEDIATE_RELEASE, row.formulation)
        assertEquals(FedState.FASTED, row.fedState)
        assertEquals("clean focus", row.sessionNotes.single().text)
        assertEquals(analysis, decoded.analysis)
    }

    @Test
    fun doseDetailDecodesFullDoseDetailDtoAndSupplyFields() {
        val lot = InventoryLotDto(
            id = "lot-1", compoundId = "bpc157_sc", label = "Vial 1", mode = PresetMode.VIAL_RECONSTITUTION,
            remainingAmount = 4.0, initialAmount = 5.0, unitLabel = "mg", concentrationMgPerMl = 2.5,
            remainingDoses = 16, u100UnitsPerDose = 10.0, expiresAtEpochSec = 1_775_000_000L,
            isExpired = false, isLow = false, isEmpty = false, depletionDayIso = "2026-04-01",
        )
        val delta = BiomarkerIntervalDto(
            markerKey = "apob", displayName = "ApoB", unit = "mg/dL", latestDate = "2026-03-01",
            latestValue = 82.0, latestBand = "OPTIMAL", previousDate = "2026-01-01", previousValue = 98.0,
            absoluteDelta = -16.0, percentDelta = -16.3, linkedCompoundId = "bpc157_sc",
            meanDailyDoseCanonical = 0.5, cumulativeExposureAuc = 10.0, intervalAdherencePct = 90.0,
            activeProgramIds = listOf("p1"), provenanceNote = "lab",
        )
        val dto = DoseDetailDto(
            compoundId = "bpc157_sc",
            startDayIso = "2026-02-01",
            days = 30,
            tabs = listOf(
                DoseDetailTabDto(
                    metricKey = "hrv", polarity = MetricPolarityCode.HIGHER_IS_FAVORABLE,
                    nWith = 15, nWithout = 15, meanWith = 62.0, meanWithout = 58.0, meanDiff = 4.0,
                    lag1Rho = 0.1, ar1Vif = 1.1, adjustedCiLow = 1.0, adjustedCiHigh = 7.0,
                    rawP = 0.02, holmP = 0.04, powered = true, tone = EffectTone.FAVORABLE_EMERALD,
                ),
            ),
            kde = DoseDetailKdeDto(
                metricKey = "hrv", bandwidthWith = 1.5,
                grid = Float32Base64.encode(floatArrayOf(50f, 60f)),
                densityWith = Float32Base64.encode(floatArrayOf(0.2f, 0.3f)),
                densityWithout = Float32Base64.encode(floatArrayOf(0.3f, 0.2f)),
            ),
            impact = emptyList(),
            byAdjustedP = listOf(0.04),
            dailyExposure = emptyList(),
            similarDays = emptyList(),
            biomarkerDeltas = listOf(delta),
            activeLot = lot,
            siteHistory = listOf(InjectionSiteCode.ABDOMEN_UL, InjectionSiteCode.ABDOMEN_UR),
        )
        val json = JSONObject()
            .put("compoundId", "bpc157_sc")
            .put("displayName", "BPC-157")
            .put("displayUnitLabel", "µg")
            .put("halfLifeHours", 4.0)
            .put("overrideHalfLifeHours", JSONObject.NULL)
            .put("activeNowCanonical", 0.25)
            .put("clearBelowEpochSec", JSONObject.NULL)
            .put("curveStartEpochSec", 1_773_100_800L)
            .put("curveEndEpochSec", 1_773_187_200L)
            .put("curveStepSec", 900L)
            .put("curveSamples", Float32Base64.encode(floatArrayOf(0f, 0.25f)))
            .put("history", JSONArray())
            .put("analysis", JSONObject(GoldenSnapshotContract.json.encodeToString(DoseDetailDto.serializer(), dto)))
            .put("activeLot", JSONObject(GoldenSnapshotContract.json.encodeToString(InventoryLotDto.serializer(), lot)))
            .put("siteHistory", JSONArray(listOf("ABDOMEN_UL", "ABDOMEN_UR")))
            .put("recommendedSite", "ABDOMEN_LR")
            .put("biomarkerDeltas", JSONArray().put(JSONObject(GoldenSnapshotContract.json.encodeToString(BiomarkerIntervalDto.serializer(), delta))))

        val decoded = CoreBiohack.decodeDoseDetail(json)
        assertEquals(dto, decoded.analysisDto)
        assertEquals(lot, decoded.activeLot)
        assertEquals(listOf(InjectionSiteCode.ABDOMEN_UL, InjectionSiteCode.ABDOMEN_UR), decoded.siteHistory)
        assertEquals(InjectionSiteCode.ABDOMEN_LR, decoded.recommendedSite)
        assertEquals(listOf(delta), decoded.biomarkerDeltas)
        assertNotNull(decoded.analysis?.kdeGrid)
    }

    @Test
    fun doorBundleEncodesArgsAndDecodesResponse() {
        val args = CoreBiohack.DoorBundleArgs(
            dbPath = "/tmp/goose_biohack.sqlite",
            whoopDbPath = "/tmp/noop.sqlite",
            zone = CoreGooseWire.ZoneRecord.UTC,
            nowEpochSec = 1_773_150_000L,
            todayIso = "2026-03-10",
            calendarBackDays = 83,
            calendarAheadDays = 6,
        )
        val encoded = CoreBiohack.encode(args)
        assertEquals("/tmp/goose_biohack.sqlite", encoded.getString("dbPath"))
        assertEquals("/tmp/noop.sqlite", encoded.getString("whoopDbPath"))
        assertEquals("2026-03-10", encoded.getString("todayIso"))
        assertEquals(83, encoded.getInt("calendarBackDays"))
        assertEquals(6, encoded.getInt("calendarAheadDays"))

        val bundle = CoreBiohack.DoorBundleResponse(
            dayIso = "2026-03-10",
            dueGroups = emptyList(),
            activeLotAlerts = emptyList(),
            inventoryLots = emptyList(),
            stackRecipes = listOf(StackRecipeDto("r1", "AM", "caffeine:100MG", "Morning", 480, 1)),
            programs = listOf(
                ProgramSummaryDto(
                    id = "p1", title = "Cycle", kind = ProgramKindCode.CYCLE,
                    startDayIso = "2026-02-01", endDayIso = null, active = true,
                    cycleOnDays = 5, cycleOffDays = 2, adherencePct = 92.0,
                    peakCanonical = 12.5, troughCanonical = 1.5, trialStatusBadge = null,
                ),
            ),
            programRollups = emptyList(),
            adherenceSummary = AdherenceSummaryDto(
                fromDayIso = "2025-12-17", toDayIso = "2026-03-16",
                adherence7dPct = 100.0, adherence28dPct = 92.0, programAdherencePct = 92.0,
                totalDueItems = 20, totalTakenItems = 18, completeDays = 18, partialDays = 0,
                missedDays = 2, cycleOffDays = 4, washoutDays = 0, meanAbsTimingDeltaMinutes = 5.0,
                days = emptyList(),
            ),
            siteRecommendations = mapOf("bpc157_sc" to InjectionSiteCode.ABDOMEN_UL),
        )
        val raw = GoldenSnapshotContract.json.encodeToString(CoreBiohack.DoorBundleResponse.serializer(), bundle)
        assertEquals(bundle, CoreBiohack.decodeDoorBundle(JSONObject(raw)))
    }

    @Test
    fun everyEntryPointCrossesToIoAndErrorsPropagate() {
        val snapshotJson = CoreGooseWire.encode(
            CoreGooseWire.CoreSubstancesSnapshot(0, 86_400, 100, emptyList(), emptyList(), 0.0, emptyList(), emptyList(), emptyList()),
        ).put("sampleCount", 0).toString()
        val overlayJson = JSONObject().put("endDayIso", "2026-03-10").put("overlays", JSONArray()).toString()
        val detailJson = JSONObject()
            .put("compoundId", "caffeine")
            .put("displayName", "Caffeine")
            .put("displayUnitLabel", "mg")
            .put("activeNowCanonical", 0.0)
            .put("curveStartEpochSec", 0L)
            .put("curveEndEpochSec", 86_400L)
            .put("curveStepSec", 900L)
            .put("curveSamples", "")
            .put("history", JSONArray())
            .toString()

        val doorBundleJson = GoldenSnapshotContract.json.encodeToString(
            CoreBiohack.DoorBundleResponse.serializer(),
            CoreBiohack.DoorBundleResponse(
                dayIso = "2026-03-10",
                dueGroups = emptyList(),
                adherenceSummary = AdherenceSummaryDto(
                    fromDayIso = "2025-12-17", toDayIso = "2026-03-16",
                    adherence7dPct = null, adherence28dPct = null, programAdherencePct = null,
                    totalDueItems = 0, totalTakenItems = 0, completeDays = 0, partialDays = 0,
                    missedDays = 0, cycleOffDays = 0, washoutDays = 0, meanAbsTimingDeltaMinutes = null,
                    days = emptyList(),
                ),
            ),
        )

        CoreBiohack.callSeam = { op, _ ->
            calls.add(op to Thread.currentThread())
            when (op) {
                CoreBiohack.SNAPSHOT_24H -> snapshotJson
                CoreBiohack.OVERLAY -> overlayJson
                CoreBiohack.DOSE_DETAIL -> detailJson
                CoreBiohack.DOOR_BUNDLE -> doorBundleJson
                else -> """{"error":"unknown"}"""
            }
        }
        val single = Executors.newSingleThreadExecutor { r -> Thread(r, "caller-main-stand-in") }
        val dispatcher = single.asCoroutineDispatcher()
        try {
            val caller = runBlocking {
                withContext(dispatcher) {
                    CoreBiohack.snapshot24h(CoreBiohack.Snapshot24hArgs(nowEpochSec = 100L))
                    CoreBiohack.overlay(CoreBiohack.OverlayArgs(endDayIso = "2026-03-10"))
                    CoreBiohack.doseDetail(CoreBiohack.DoseDetailArgs(compoundId = "caffeine", nowEpochSec = 100L))
                    CoreBiohack.doorBundle(CoreBiohack.DoorBundleArgs(nowEpochSec = 100L, todayIso = "2026-03-10"))
                    Thread.currentThread()
                }
            }
            assertEquals("caller-main-stand-in", caller.name)
            assertEquals(
                listOf(CoreBiohack.SNAPSHOT_24H, CoreBiohack.OVERLAY, CoreBiohack.DOSE_DETAIL, CoreBiohack.DOOR_BUNDLE),
                calls.map { it.first },
            )
            for ((op, thread) in calls) assertNotEquals("$op ran on caller thread", caller, thread)

            CoreBiohack.callSeam = { _, _ -> """{"error":"db failed"}""" }
            try {
                runBlocking { CoreBiohack.overlay(CoreBiohack.OverlayArgs(endDayIso = "2026-03-10")) }
                fail("expected CoreBiohackException")
            } catch (expected: CoreBiohackException) {
                assertTrue(expected.message.orEmpty().contains("db failed"))
                assertEquals("a store that failed refused nothing", null, expected.refusal)
            }

            // A refusal is carried whole, and a field a newer core adds to it is no reason to lose it.
            CoreBiohack.callSeam = { _, _ -> """{"error":"Vial A is not open.","refusal":{"reason":"lotClosed","lotId":"lot_a","lotLabel":"Vial A","later":1}}""" }
            try {
                runBlocking { CoreBiohack.overlay(CoreBiohack.OverlayArgs(endDayIso = "2026-03-10")) }
                fail("expected CoreBiohackException")
            } catch (expected: CoreBiohackException) {
                assertEquals(CoreBiohack.DoseRefusalWire(reason = "lotClosed", lotId = "lot_a", lotLabel = "Vial A"), expected.refusal)
            }
        } finally {
            dispatcher.close()
        }
    }
}
