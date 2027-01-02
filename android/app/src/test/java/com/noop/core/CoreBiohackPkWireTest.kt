package com.noop.core

import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingSource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Kotlin half of the shared wire fixtures for the PK ops (spec §2). Each `Fixtures/pk-<op>-response.json` is
 * decoded here and produced by the Swift encoder in `CoreBiohackWireFixtureTests`; each `pk-<op>-args.json` is encoded
 * here and decoded by the Swift argument struct there. A key either side spells differently, or gives a different
 * type, parts the two tests.
 */
@RunWith(RobolectricTestRunner::class)
class CoreBiohackPkWireTest {

    private fun fixture(name: String): JSONObject {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val path = "Packages/NoopCoreJNI/Tests/NoopCoreTests/Fixtures/$name.json"
        while (dir.parentFile != null && !File(dir, path).isFile) dir = dir.parentFile
        val file = File(dir, path)
        assertTrue(path, file.isFile)
        return JSONObject(file.readText())
    }

    /** Int, Long and Double all compare as doubles, so 0 and 0.0 are the same number on either side. */
    private fun normalise(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { normalise(value.get(it)) }.toSortedMap()
        is JSONArray -> List(value.length()) { normalise(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }

    private fun assertEncodes(fixtureName: String, encoded: JSONObject) {
        assertEquals(fixtureName, normalise(fixture(fixtureName)), normalise(encoded))
    }

    private val zone = CoreGooseWire.ZoneRecord(offsetSec = 28_800)
    private val dbPath = "/data/goose_biohack.sqlite"
    private val draft = CoreGooseWire.DoseRecord(
        id = "draft-1", compoundId = "caffeine", amount = 100.0, unit = DoseUnit.MG,
        takenAtEpochSec = 1_772_827_500L, route = Route.ORAL, formulation = Formulation.IMMEDIATE_RELEASE,
        fedState = FedState.AUTO, doseUnknown = false,
    )

    @Test
    fun caffeineAtBedtime() {
        assertEncodes(
            "pk-caffeineAtBedtime-args",
            CoreBiohack.encode(
                CoreBiohack.CaffeineAtBedtimeArgs(
                    dbPath = dbPath, zone = zone, nowEpochSec = 1_772_911_800L, bedtimeEpochSec = 1_772_895_600L,
                    mealEpochsSec = listOf(1_772_907_300L), overrideHalfLifeHours = 6.0, extraDoses = listOf(draft),
                ),
            ),
        )
        val out = CoreBiohack.decodeCaffeineAtBedtime(fixture("pk-caffeineAtBedtime-response"))
        assertEquals(9.359646560694186, out.residualMgAtBedtime!!, 0.0)
        assertEquals(100.0, out.totalDailyMg!!, 0.0)
        assertEquals(CaffeineRiskTier.LOW, out.riskTier)
        assertEquals(18.916666666666668, out.hoursSinceLastDose!!, 0.0)
        assertEquals("9 mg residual at bedtime · below sleep-architecture threshold", out.summary)
        assertEquals(0.25, out.depotMgAtBedtime!!, 0.0)
        assertEquals(9.609646560694186, out.totalBodyMgAtBedtime!!, 0.0)
        assertEquals(1_772_847_735L, out.clearBelowCautionEpochSec)
        assertEquals(false, out.hasUnknownDose)
        assertEquals(PkProvenanceTier.PEER_REVIEWED_CLINICAL, out.provenanceTier)
        assertEquals(1, out.todayDoseCount)
        assertNull(out.dosesLeftOut)

        // The only dose cannot be used: an amount nobody knows is null, and it is no 0.
        val unknown = CoreBiohack.decodeCaffeineAtBedtime(fixture("pk-caffeineAtBedtime-leftout-response"))
        assertNull(unknown.residualMgAtBedtime)
        assertNull(unknown.totalDailyMg)
        assertNull(unknown.riskTier)
        assertEquals(1, unknown.dosesLeftOut!!.inOtherUnit)
        assertEquals("1 dose left out, not in mg", unknown.dosesLeftOut!!.text)
    }

    @Test
    fun caffeineOnBoard() {
        assertEncodes(
            "pk-caffeineOnBoard-args",
            CoreBiohack.encode(
                CoreBiohack.CaffeineOnBoardArgs(
                    dbPath = dbPath, zone = zone, nowEpochSec = 1_772_911_800L, atEpochSec = 1_772_911_800L,
                    mealEpochsSec = listOf(1_772_907_300L),
                ),
            ),
        )
        val out = CoreBiohack.decodeCaffeineOnBoard(fixture("pk-caffeineOnBoard-response"))
        assertEquals(5.308382148559553, out.activeMg, 0.0)
        assertEquals("caffeine", out.specId)
        assertEquals(5.5, out.halfLifeHours!!, 0.0)
    }

    @Test
    fun mealTiming() {
        assertEncodes(
            "pk-mealTiming-args",
            CoreBiohack.encode(
                CoreBiohack.MealTimingArgs(
                    dbPath = dbPath, zone = zone, nowEpochSec = 1_772_911_800L, dayIso = "2026-03-07",
                    bedtimeEpochSec = 1_772_895_600L, rhrNadirOffsetHours = 3.5,
                    foodLogLastMealEpochSec = 1_772_884_800L, manualOverrideEpochSec = 1_772_881_200L,
                ),
            ),
        )
        val out = CoreBiohack.decodeMealTiming(fixture("pk-mealTiming-response"))
        assertEquals(1_772_881_200L, out.lastMealEpochSec)
        assertEquals(MealTimingSource.MANUAL_OVERRIDE, out.source)
        val a = out.assessment!!
        assertEquals(4.0, a.lastMealToBedtimeHours, 0.0)
        assertEquals(MealTimingClass.OPTIMAL_FASTED, a.classification)
        assertEquals(false, a.countsAsConfounder)
        assertEquals(3.5, a.rhrNadirOffsetHours!!, 0.0)
        assertEquals(false, a.nadirDelayed)
        assertEquals("Last meal 4.0 h before bed", a.summary)
    }

    /** An op with no meal and no manual time answers with all three absent, which must decode as nulls, not zeros. */
    @Test
    fun mealTimingWithNothingLoggedIsAllNull() {
        val out = CoreBiohack.decodeMealTiming(JSONObject("{}"))
        assertNull(out.lastMealEpochSec)
        assertNull(out.source)
        assertNull(out.assessment)
    }

    @Test
    fun dosePreview() {
        assertEncodes(
            "pk-dosePreview-args",
            CoreBiohack.encode(
                CoreBiohack.DosePreviewArgs(
                    dbPath = dbPath, zone = zone, nowEpochSec = 1_772_827_500L, draft = draft,
                    mealEpochsSec = listOf(1_772_820_000L), bedtimeEpochSec = 1_772_895_600L,
                    displayUnit = DoseUnit.MG, steps = 48,
                    body = CoreBodyContext.Body(weightKg = 92.0, sex = "male"),
                ),
            ),
        )
        val out = CoreBiohack.decodeDosePreview(fixture("pk-dosePreview-response"))
        assertEquals("caffeine", out.compoundId)
        assertEquals(1_772_827_500L, out.startEpochSec)
        assertEquals(43_200L, out.horizonSec)
        assertEquals(1_772_895_600L, out.bedtimeEpochSec)
        assertEquals(DoseUnit.MG, out.displayUnit)
        assertEquals(true, out.isKinetic)
        assertEquals(listOf(0.0, 0.0, 0.0), out.baseline)
        assertEquals(listOf(0.0, 90.07114, 78.90992), out.projected)
        assertEquals(0.6666666666666666, out.bedtimeFraction!!, 0.0)
        assertEquals(0.0, out.bedtimeBaselineDisplay!!, 0.0)
        assertEquals(37.04746, out.bedtimeTotalDisplay!!, 0.0)
        assertEquals(37.04746, out.bedtimeDeltaDisplay!!, 0.0)
        assertEquals(37.04746, out.bedtimeTotalCanonicalMg!!, 0.0)
        assertEquals(90.07114, out.peakCanonical, 0.0)
        assertEquals("mg", out.displayUnitLabel)
        assertEquals(1_772_847_735L, out.clearBelowEpochSec)
    }

    @Test
    fun steadyState() {
        assertEncodes(
            "pk-steadyState-args",
            CoreBiohack.encode(
                CoreBiohack.SteadyStateArgs(
                    compoundId = "semaglutide", doseCanonical = 0.25, bioavailability = 0.89, halfLifeHours = 165.0,
                    timeToPeakHours = 36.0, intervalHours = 168.0, currentCentralCanonical = 0.3,
                ),
            ),
        )
        val out = CoreBiohack.decodeSteadyState(fixture("pk-steadyState-response"))
        assertEquals("semaglutide", out.compoundId)
        assertEquals(168.0, out.intervalHours, 0.0)
        assertEquals(2.0, out.accumulationRatio, 0.0)
        assertEquals(36.0, out.steadyStateTmaxHours, 0.0)
        assertEquals(0.2225, out.steadyStateTroughCanonical, 0.0)
        assertEquals(0.445, out.steadyStatePeakCanonical, 0.0)
        assertEquals(548.0, out.hoursTo90Pct, 0.0)
        assertEquals(713.0, out.hoursTo95Pct, 0.0)
        assertEquals(835.0, out.hoursTo97Pct, 0.0)
        assertEquals(835.0, out.exactWashoutHoursTo3Pct, 0.0)
        assertEquals(0.6741573033707865, out.currentFractionOfSteadyStatePeak!!, 0.0)
    }

    @Test
    fun trialProtocolAdvice() {
        assertEncodes(
            "pk-trialProtocolAdvice-args",
            CoreBiohack.encode(
                CoreBiohack.TrialProtocolAdviceArgs(
                    compoundId = "semaglutide", overrideHalfLifeHours = 165.0, defaultWashoutDays = 7,
                ),
            ),
        )
        val out = CoreBiohack.decodeTrialProtocolAdvice(fixture("pk-trialProtocolAdvice-response"))
        assertEquals("semaglutide", out.compoundId)
        assertEquals(26, out.recommendedWashoutDays)
        assertEquals(835.0, out.exactWashoutHours!!, 0.0)
        assertEquals(30, out.steadyStateRampDays)
        assertEquals(false, out.isTissueStored)
        assertEquals(false, out.isNonKinetic)
        assertEquals("Washout 26 d (5 half-lives)", out.rationale)
    }

    @Test
    fun regimeShifts() {
        val values = listOf(
            50.0, 50.5, 49.5, 50.0, 50.5, 49.5, 50.0, null, 60.0, 60.5, 59.5, 60.0, 60.5, 59.5, 60.0,
        )
        assertEncodes(
            "pk-regimeShifts-args",
            CoreBiohack.encode(CoreBiohack.RegimeShiftsArgs(values = values, minSegmentLength = 7, maxShifts = 1)),
        )
        val out = CoreBiohack.decodeRegimeShifts(fixture("pk-regimeShifts-response"))
        assertEquals(2, out.segments.size)
        assertEquals(CoreBiohack.RegimeSegmentWire(0, 7, 0, 6, 50.0, 0.5), out.segments[0])
        assertEquals(CoreBiohack.RegimeSegmentWire(7, 14, 8, 14, 60.0, 0.5), out.segments[1])
        assertEquals(listOf(CoreBiohack.RegimeShiftWire(8, 50.0, 60.0, 10.0, 0.5, 20.0)), out.shifts)
    }

    @Test
    fun spo2Deviation() {
        assertEncodes(
            "pk-spo2Deviation-args",
            CoreBiohack.encode(
                CoreBiohack.Spo2DeviationArgs(recentPct = listOf(96.0, 95.5, 96.5, 96.0, 97.0), valuePct = 94.5),
            ),
        )
        val out = CoreBiohack.decodeSpo2Deviation(fixture("pk-spo2Deviation-response"))
        assertEquals(96.0, out.personalMedian!!, 0.0)
        assertEquals(-2.0, out.zScore, 0.0)
    }

    /** Below five nights the core sends no `personalMedian`: a missing key is null, never a 0 mg median. */
    @Test
    fun spo2DeviationBelowFiveNightsHasNoPersonalMedian() {
        val out = CoreBiohack.decodeSpo2Deviation(JSONObject("""{"zScore":2.0}"""))
        assertNull(out.personalMedian)
        assertEquals(2.0, out.zScore, 0.0)
    }

    @Test
    fun reconstituteVial() {
        assertEncodes(
            "pk-reconstituteVial-args",
            CoreBiohack.encode(
                CoreBiohack.ReconstituteVialArgs(
                    dbPath = dbPath, zone = zone, compoundId = "semaglutide", label = "Vial A", vialMg = 5.0,
                    diluentMl = 2.0, targetDoseAmount = 0.25, targetDoseUnit = DoseUnit.MG, lowThresholdDoses = 3,
                    shelfLifeDays = 28, route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE,
                    reconstitutedAtEpochSec = 1_772_880_000L, deactivatePreviousLots = true,
                ),
            ),
        )
        val out = CoreBiohack.decodeReconstituteVial(fixture("pk-reconstituteVial-response"))
        assertEquals("preset-1", out.presetId)
        assertEquals("lot-1", out.lotId)
        assertEquals("semaglutide", out.compoundId)
        assertEquals("Vial A", out.label)
        assertEquals(2.5, out.concentrationMgPerMl!!, 0.0)
        assertEquals(0.1, out.drawMl, 0.0)
        assertEquals(10.0, out.u100SyringeUnits, 0.0)
        assertEquals(20, out.wholeDosesPerVial)
        assertEquals(5.0, out.remainingAmountMg!!, 0.0)
        assertEquals(1_775_299_200L, out.expiresAtEpochSec)
    }

    /** The body keys travel only when the caller has a body; absent is the core's standard body. */
    @Test
    fun aDosePreviewWithNoBodySendsNeitherBodyKey() {
        val encoded = CoreBiohack.encode(
            CoreBiohack.DosePreviewArgs(dbPath = dbPath, nowEpochSec = 1_772_827_500L, draft = draft),
        )
        assertEquals(false, encoded.has("bodyWeightKg"))
        assertEquals(false, encoded.has("bodySex"))
    }

    /**
     * Spec §1.1 over the wire: the two body keys of `biohack.snapshot24h` and `biohack.doseDetail`. A caller that
     * passes no body sends neither key and gets the 75 kg "unspecified" body every call used before, so the lanes that
     * have not switched yet see no change.
     */
    @Test
    fun theBodyTravelsOnSnapshot24hAndDoseDetailOnlyWhenTheCallerHasOne() {
        val body = CoreBodyContext.Body(weightKg = 92.0, sex = "male")
        val snapshotWithBody = CoreBiohack.encode(
            CoreBiohack.Snapshot24hArgs(dbPath = dbPath, nowEpochSec = 1_772_911_800L, body = body),
        )
        assertEquals(92.0, snapshotWithBody.getDouble("bodyWeightKg"), 0.0)
        assertEquals("male", snapshotWithBody.getString("bodySex"))

        val snapshotWithout = CoreBiohack.encode(
            CoreBiohack.Snapshot24hArgs(dbPath = dbPath, nowEpochSec = 1_772_911_800L),
        )
        assertEquals(false, snapshotWithout.has("bodyWeightKg"))
        assertEquals(false, snapshotWithout.has("bodySex"))

        val detailWithBody = CoreBiohack.encode(
            CoreBiohack.DoseDetailArgs(
                dbPath = dbPath, compoundId = "ethanol", nowEpochSec = 1_772_911_800L,
                body = CoreBodyContext.Body(weightKg = 60.5, sex = CoreBodyContext.UNSPECIFIED_SEX),
            ),
        )
        assertEquals(60.5, detailWithBody.getDouble("bodyWeightKg"), 0.0)
        assertEquals("unspecified", detailWithBody.getString("bodySex"))

        val detailWithout = CoreBiohack.encode(
            CoreBiohack.DoseDetailArgs(dbPath = dbPath, compoundId = "ethanol", nowEpochSec = 1_772_911_800L),
        )
        assertEquals(false, detailWithout.has("bodyWeightKg"))
        assertEquals(false, detailWithout.has("bodySex"))
    }

    private fun oral(id: String, compoundId: String, amount: Double, unit: DoseUnit, at: Long) = CoreGooseWire.DoseRecord(
        id = id, compoundId = compoundId, amount = amount, unit = unit, takenAtEpochSec = at, route = Route.ORAL,
        formulation = Formulation.IMMEDIATE_RELEASE, fedState = FedState.AUTO, doseUnknown = false,
    )

    /**
     * `goose.todayCore`'s body, which Today's ethanol channel is drawn for. Two 14 g drinks 1.5 h apart before a 22:00
     * bedtime and a coffee at 14:00, the case the Swift side runs the op on: with 92 kg male the channel reads
     * 0.022948 g/dL at 21:00 against the standard body's 0.033517. A caller with no body sends neither key, which is
     * the 75 kg "unspecified" answer every caller got before.
     */
    @Test
    fun todayCoreCarriesTheWearersBodyOnlyWhenTheCallerHasOne() {
        val inputs = CoreGooseWire.TodayInputs(
            zone = CoreGooseWire.ZoneRecord.UTC, nowEpochSec = 1_773_003_600L, dayIso = "2026-03-08",
            plannedBedtimeEpochSec = 1_773_007_200L,
            doses = listOf(
                oral("c0", "caffeine", 100.0, DoseUnit.MG, 1_772_978_400L),
                oral("e1", "ethanol", 14.0, DoseUnit.G, 1_772_996_400L),
                oral("e2", "ethanol", 14.0, DoseUnit.G, 1_773_001_800L),
            ),
            bodyWeightKg = 92.0, bodySex = "male",
        )
        assertEncodes("pk-todayCore-body-args", CoreGooseWire.encode(inputs))

        val noBody = CoreGooseWire.encode(inputs.copy(bodyWeightKg = null, bodySex = null))
        assertEquals(false, noBody.has("bodyWeightKg"))
        assertEquals(false, noBody.has("bodySex"))
        assertEquals(inputs, CoreGooseWire.decodeTodayInputs(JSONObject(CoreGooseWire.encode(inputs).toString())))
    }

    /**
     * Sample Mode's engine is `goose.substancesCore`, which takes the doses as arguments, so the wearer's own
     * compounds and half-life overrides have to travel with them: without `customCompounds` a dose of a custom
     * compound resolves to nothing and the sample page loses the line. The Swift half decodes this same file as
     * `SubstancesInputs` and resolves the compound out of it.
     */
    @Test
    fun substancesCoreArgsCarryTheWearersOwnCompoundsAndOverrides() {
        val custom = PkCompoundSpec(
            id = "my_nootropic", name = "My Nootropic", category = PkCompoundCategory.CUSTOM, defaultRoute = Route.ORAL,
            defaultFormulation = Formulation.IMMEDIATE_RELEASE, unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(200.0, DoseUnit.MG),
            model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 1.0, bioavailability = 0.9),
            provenance = PkProvenance(sourceTier = PkProvenanceTier.USER_CUSTOM, citation = "Wearer's own compound"),
            qualitativeNotes = "",
        )
        assertEncodes(
            "pk-substancesCore-args",
            CoreGooseWire.encode(
                CoreGooseWire.SubstancesInputs(
                    zone = zone, riverStartEpochSec = 1_772_827_200L, riverEndEpochSec = 1_772_913_600L,
                    nowEpochSec = 1_772_911_800L, bedtimeEpochSec = 1_772_895_600L,
                    doses = listOf(oral("draft-1", "caffeine", 100.0, DoseUnit.MG, 1_772_827_500L)),
                    mealEpochsSec = listOf(1_772_907_300L), customCompounds = listOf(custom),
                    compoundOverrides = listOf(CoreGooseWire.CompoundOverride("caffeine", 6.0, "Slow metaboliser")),
                ),
            ),
        )
    }

    /**
     * The three keys the Doses deck needs beyond the id and the level. The decoder is hand-written `JSONObject`
     * reading, so a misspelt key is a null and then a zero on the screen; the Swift half spells the same file.
     */
    @Test
    fun snapshot24hAnswerCarriesTheUnitLabelTheHalfLifeAndTheHourFraction() {
        val out = CoreBiohack.decodeSnapshot24h(fixture("pk-snapshot24h-response"))
        assertEquals(2, out.sampleCount)
        val river = out.rivers.single()
        assertEquals("caffeine", river.compoundId)
        assertEquals(96.25, river.peakCanonical, 0.0)
        assertEquals(listOf(40f, 20f), river.centralSamples.values.toList())
        assertEquals(listOf(41f, 21f), river.totalSamples.values.toList())
        val onBoard = out.onBoard.single()
        assertEquals("caffeine", onBoard.compoundId)
        assertEquals("mg", onBoard.displayUnitLabel)
        assertEquals(20.0, onBoard.activeNowCanonical, 0.0)
        assertEquals(1_772_931_600L, onBoard.clearBelowEpochSec)
        assertEquals(5.5, onBoard.halfLifeHours!!, 0.0)
        assertEquals(0.8815892, onBoard.fractionRemainingInOneHour!!, 1e-9)
    }
}
