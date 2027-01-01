package com.noop.core

import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.data.GoldenSnapshotContract
import com.noop.data.ProgramPhaseBandDto
import com.noop.data.TrendMetric
import com.noop.data.TrendOverlayDto
import com.noop.data.TrendSeriesDto
import com.noop.data.TrendSummaryDto
import com.noop.data.TrendsDto
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The Kotlin side of the `goose.*` wire: Swift's `Float32Base64` pins, and every record through encode then decode. */
class CoreGooseWireTest {

    private fun bits(values: FloatArray) = values.map { java.lang.Float.floatToRawIntBits(it) }

    /** 0.1 mL at 2.5 mg/mL held 0.25 mg. Without it the core has no level for the dose. */
    @Test
    fun aDoseInMillilitresKeepsTheMassItHeld() {
        val typed = com.noop.biohack.DoseEvent(
            id = "d", compoundId = "semaglutide_sc", compoundName = "Semaglutide", doseMg = 0.25, takenAtEpochSec = 1_797_675_000L,
            halfLifeHours = 168.0, doseAmount = 0.1, doseUnit = DoseUnit.ML, route = Route.SUBCUTANEOUS, lotId = "a",
        )
        val sent = CoreGooseWire.DoseRecord.of(typed.toPkDoseInput())
        assertEquals(0.25, sent.heldMg!!, 0.0)
        assertEquals(sent, CoreGooseWire.decodeDose(CoreGooseWire.encode(sent)))
        for (other in listOf(typed.copy(lotId = null), typed.copy(doseUnit = DoseUnit.MG), typed.copy(doseUnknown = true))) {
            assertFalse(CoreGooseWire.encode(CoreGooseWire.DoseRecord.of(other.toPkDoseInput())).has("heldMg"))
        }
    }

    @Test
    fun float32Base64MatchesTheSwiftPins() {
        assertArrayEquals(floatArrayOf(1.0f), Float32Base64.decode("AACAPw=="), 0f)
        assertEquals("AACAPw==", Float32Base64.encode(floatArrayOf(1.0f)))
        assertEquals("", Float32Base64.encode(FloatArray(0)))
        assertEquals(0, Float32Base64.decode("").size)
        // Little-endian on every host: 0x01020304 is the bytes 04 03 02 01.
        assertEquals("BAMCAQ==", Float32Base64.encode(floatArrayOf(java.lang.Float.intBitsToFloat(0x01020304))))
    }

    @Test
    fun float32Base64IsBitExactForSignedZeroInfinitiesSubnormalsAndNaNPayloads() {
        val raw = intArrayOf(
            0x80000000.toInt(), // -0.0
            0x7F800000, 0xFF800000.toInt(), // +-inf
            0x00000001, 0x80000001.toInt(), 0x007FFFFF, // least subnormals, max subnormal
            0x7FC00001, 0xFFC12345.toInt(), 0x7F800001, // quiet NaN payloads, a signalling NaN
            0x7F7FFFFF, // greatest finite
        )
        val values = FloatArray(raw.size) { java.lang.Float.intBitsToFloat(raw[it]) }
        val decoded = Float32Base64.decode(Float32Base64.encode(values))
        assertEquals(raw.toList(), bits(decoded))
        assertEquals(Float32Samples(values), Float32Samples(decoded))
        assertNotEquals(Float32Samples(floatArrayOf(0f)), Float32Samples(floatArrayOf(-0f)))
    }

    @Test
    fun float32Base64RejectsMalformedInputWithoutCrashing() {
        for (bad in listOf("AACAPw", "AACAPw=", "AA==", "AACAPwA=", " AACAPw==", "AACAPw==\n", "@@@@", "AA\u0000A", "A===", "AACA=Pw=")) {
            try {
                Float32Base64.decode(bad)
                fail("accepted ${bad.replace("\n", "\\n")}")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    private val zone = CoreGooseWire.ZoneRecord.of(ZoneId.of("Australia/Sydney"), Instant.ofEpochSecond(1_773_100_800L))
    private val dose = CoreGooseWire.DoseRecord(
        "d1", "caffeine", 95.5, DoseUnit.MG, 1_773_130_000L, Route.SUBLINGUAL, Formulation.EXTENDED_BIMODAL, FedState.FED,
        false, 6.5, "s1", "sched:s1:slot_0",
    )
    private val schedule = CoreGooseWire.ScheduleRecord(
        "s1", "semaglutide_sc", 1_772_000_000L, true,
        listOf(CoreGooseWire.ScheduleRecord.Step(0, 0.25, DoseUnit.MG, 168.0, 28, "start"), CoreGooseWire.ScheduleRecord.Step(1, 0.5, DoseUnit.MG, 168.0, 28)),
    )

    @Test
    fun zoneRecordIsAnExplicitTransitionTable() {
        assertEquals(CoreGooseWire.ZoneRecord(0), CoreGooseWire.ZoneRecord.of(ZoneId.of("UTC"), Instant.EPOCH))
        assertEquals(CoreGooseWire.ZoneRecord(36_000), CoreGooseWire.ZoneRecord.of(ZoneId.of("+10:00"), Instant.EPOCH))
        val t = checkNotNull(zone.transitions)
        assertTrue(t.size in 2..128)
        assertTrue(t.zipWithNext().all { (a, b) -> a.epochSec < b.epochSec })
        assertEquals(setOf(36_000, 39_600), t.map { it.offsetSec }.toSet())
    }

    @Test
    fun todayInputsRoundTripAndLeaveAbsentOptionalsOut() {
        val full = CoreGooseWire.TodayInputs(
            zone = zone, nowEpochSec = 1_773_150_000L, dayIso = "2026-03-10", plannedBedtimeEpochSec = 1_773_181_800L,
            doses = listOf(dose, CoreGooseWire.DoseRecord("d2", "l_theanine", 200.0, DoseUnit.MG, 1_773_130_000L)),
            mealEpochsSec = listOf(1_773_120_000L), schedules = listOf(schedule),
            metrics = CoreGooseWire.DayMetrics(recoveryPct = 61.0, hrvMs = 48.25, source = CoreGooseWire.SourceKind.IMPORTED_HISTORY),
            mainNight = CoreGooseWire.Span(1_773_097_200L, 1_773_126_000L), nadirEpochSec = 1_773_113_400L,
            momentumDays = listOf(CoreGooseWire.MomentumDay("2026-03-09", true)),
            archive = listOf(CoreGooseWire.ArchiveDay("2026-03-09", true, hrvMs = 50.0, restingHrBpm = 52)), activeStackCount = 2,
            compoundOverrides = listOf(CoreGooseWire.CompoundOverride("caffeine", 7.5, "Slow metaboliser")),
            bodyWeightKg = 92.0, bodySex = "male",
        )
        val encoded = CoreGooseWire.encode(full)
        assertEquals(92.0, encoded.getDouble("bodyWeightKg"), 0.0)
        assertEquals("male", encoded.getString("bodySex"))
        assertEquals(full, CoreGooseWire.decodeTodayInputs(JSONObject(encoded.toString())))
        val minimal = CoreGooseWire.TodayInputs(zone = CoreGooseWire.ZoneRecord.UTC, nowEpochSec = 0, doses = emptyList())
        val m = CoreGooseWire.encode(minimal)
        for (absent in listOf("dayIso", "windowStartEpochSec", "plannedBedtimeEpochSec", "mainNight", "nadirEpochSec",
                              "bodyWeightKg", "bodySex")) {
            assertFalse(m.has(absent))
        }
        assertFalse(m.getJSONObject("zone").has("transitions"))
        assertEquals("PRIMARY_STRAP", m.getJSONObject("metrics").getString("source"))
        assertEquals(minimal, CoreGooseWire.decodeTodayInputs(m))
        // Swift's enums by raw value, epochs as integers.
        val d = encoded.getJSONArray("doses").getJSONObject(0)
        assertEquals("SUBLINGUAL", d.getString("route"))
        assertEquals("EXTENDED_BIMODAL", d.getString("formulation"))
        assertEquals(1_773_130_000L, d.get("takenAtEpochSec"))
        assertFalse(encoded.getJSONArray("doses").getJSONObject(1).has("externalRefId"))
    }

    @Test
    fun otherInputsEncodeEveryKeySwiftRequires() {
        val subs = CoreGooseWire.encode(CoreGooseWire.SubstancesInputs(zone, 1, 2, 3, null, listOf(dose), emptyList(), listOf(schedule)))
        for (k in listOf("zone", "riverStartEpochSec", "riverEndEpochSec", "nowEpochSec", "doses", "mealEpochsSec", "schedules",
                         "forecastDays", "customCompounds", "compoundOverrides")) {
            assertTrue(k, subs.has(k))
        }
        val food = CoreGooseWire.encode(
            CoreGooseWire.FoodDayArgs(
                "2026-03-10", 1_773_100_800L,
                listOf(CoreGooseWire.FoodEntry("f1", 1_773_120_000L, "Oats", kcal = 350.0, proteinG = 12.0, carbsG = 60.0, fatG = 6.0)),
                weekEntries = emptyList(), zone = CoreGooseWire.ZoneRecord.UTC,
            ),
        )
        for (k in listOf("dayIso", "dayStartEpochSec", "entries", "activeEnergy", "weekEntries", "zone")) assertTrue(k, food.has(k))
        assertFalse(food.has("aheiWeek"))
        val trends = CoreGooseWire.encode(
            CoreGooseWire.TrendsInputs(
                zone,
                "2026-03-10",
                listOf(CoreGooseWire.TrendsInputs.Day("2026-03-10", hrvMs = 40.0, spo2Pct = 97.5)),
                programPhaseBandsByCompound = mapOf(
                    "bpc157_sc" to listOf(ProgramPhaseBandDto(0, 4, "250 mcg", false)),
                ),
            ),
        )
        for (k in listOf("zone", "endDayIso", "days", "doses", "mealEpochsSec",
                         "customCompounds", "compoundOverrides", "biomarkerDeltas",
                         "similarDayMatches", "programPhaseBandsByCompound")) {
            assertTrue(k, trends.has(k))
        }
        assertEquals(97.5, trends.getJSONArray("days").getJSONObject(0).getDouble("spo2Pct"), 0.0)
        assertFalse(trends.has("overlayCompoundIds"))
    }

    private fun samples(vararg v: Float) = Float32Samples(v)

    @Test
    fun answersRoundTripIncludingNaNStatsAndMissingOptionals() {
        val today = CoreGooseWire.CoreTodaySnapshot(
            "2026-03-10", 10, 40, 20, 30,
            listOf(CoreGooseWire.CoreTodaySnapshot.Channel("caffeine", 3, 0.45f, 187.25, samples(0f, 0.5f, 1.5f), samples(0f, 93.6f, Float.NaN))),
            listOf(CoreGooseWire.CoreTodaySnapshot.Milestone(CoreGooseWire.MilestoneKind.BED, 30)), null, 12.5, 3.25, 4, true, 5,
            listOf(CoreGooseWire.CheckIn("sched:s1:slot_0", "semaglutide_sc", 0.5, DoseUnit.MG, 40, 1)), 7, 12_345L, 0x7FL, listOf(0, 2, 1),
            listOf(CoreGooseWire.CoreTodaySnapshot.DoseMark("caffeine", 15L)),
        )
        assertEquals(today, CoreGooseWire.decodeCoreToday(JSONObject(CoreGooseWire.encode(today).toString())))
        val withoutMarks = CoreGooseWire.encode(today).apply { remove("doseMarks") }
        assertTrue(CoreGooseWire.decodeCoreToday(withoutMarks).doseMarks.isEmpty())

        // The three keys `biohack.snapshot24h` adds to an on-board row carry real values here: the encoder writes
        // them only when they are set, so a typo in that branch is invisible to a default-only round trip. (The
        // river's own `displayUnitLabel` is deliberately one-way - Swift writes it, `CoreSubstancesSnapshot.River`
        // has no such field, and the deck reads the unit off the on-board row instead.)
        val subs = CoreGooseWire.CoreSubstancesSnapshot(
            1, 2, 3, listOf(CoreGooseWire.CoreSubstancesSnapshot.River("caffeine", 3, 99.0, samples(1f), samples(2f))),
            listOf(
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard("caffeine", 40.0, null, "mg", 7.25, 0.8815892),
                CoreGooseWire.CoreSubstancesSnapshot.OnBoard("x", 1.0, 99),
            ),
            41.0, listOf(CoreGooseWire.CoreSubstancesSnapshot.Forecast("s1", "semaglutide_sc", 5, 600, listOf(5, 605), samples(0.1f))),
            listOf(
                CoreGooseWire.CoreSubstancesSnapshot.Overlap(
                    CoreGooseWire.OverlapKind.MULTIPLE_STIMULANTS_PRE_SLEEP,
                    listOf("caffeine", "nicotine"),
                    1,
                    2,
                    "Stimulant overlap",
                    "Both active near bedtime",
                    "Smith 2024",
                ),
            ),
            emptyList(),
        )
        assertEquals(subs, CoreGooseWire.decodeCoreSubstances(JSONObject(CoreGooseWire.encode(subs).toString())))
        val onBoardJson = CoreGooseWire.encode(subs).getJSONArray("onBoard")
        assertEquals("mg", onBoardJson.getJSONObject(0).getString("displayUnitLabel"))
        assertEquals(7.25, onBoardJson.getJSONObject(0).getDouble("halfLifeHours"), 0.0)
        assertEquals(0.8815892, onBoardJson.getJSONObject(0).getDouble("fractionRemainingInOneHour"), 0.0)
        // A row without them writes none of the three, as `goose.substancesCore`'s own answer does.
        for (absent in listOf("displayUnitLabel", "halfLifeHours", "fractionRemainingInOneHour")) {
            assertFalse(absent, onBoardJson.getJSONObject(1).has(absent))
        }

        val detail = CoreGooseWire.CoreDoseDetailSnapshot(
            "caffeine",
            listOf(
                CoreGooseWire.CoreDoseDetailSnapshot.Tab(
                    "hrv", 0, 3, Float.NaN, 51.5f, Float.NaN, 0.2f, 1.4f, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, null, null,
                    false, CoreGooseWire.Tone.NEUTRAL_SILVER,
                ),
            ),
            null, null, null, null,
            listOf(CoreGooseWire.CoreDoseDetailSnapshot.ImpactRow("late_meal", "hrv", 5, 6, 1, -2.5, -4.0, -1.0, 0.01, 0.04, true, true)),
            listOf(0.04, Double.NaN),
        )
        val back = CoreGooseWire.decodeCoreDoseDetail(JSONObject(CoreGooseWire.encode(detail).toString()))
        assertEquals(bits(floatArrayOf(Float.NaN, Float.NaN)), bits(floatArrayOf(back.tabs[0].meanWith, back.tabs[0].meanDiff)))
        assertEquals(Float.NEGATIVE_INFINITY, back.tabs[0].adjustedCiLow, 0f)
        assertTrue(back.byAdjustedP[1].isNaN())
        assertEquals(detail.impact, back.impact)
        assertEquals(null, back.kdeGrid)

        val food = CoreGooseWire.FoodDaySnapshot(
            "2026-03-10", 1, 512, samples(1f, 2f), samples(3f),
            listOf(CoreGooseWire.FoodDaySnapshot.MacroRow("f1", 5, 350.0, 12.0, 60.0, 6.0, CoreGooseWire.SourceKind.USER_EDITED)),
            CoreGooseWire.FoodDaySnapshot.Totals(350.0, 12.0, 60.0, 6.0, 4.0, 0.0),
            listOf(CoreGooseWire.FoodDaySnapshot.DerivedChannel("caffeine", 3, "mg", CoreGooseWire.SourceKind.MODEL_ESTIMATE, 1, samples(9f))),
            CoreGooseWire.AheiScore(55.5, listOf(CoreGooseWire.AheiScore.Part("vegetables", 5.0, 2.5, false)), 7, null),
        )
        assertEquals(food, CoreGooseWire.decodeFoodDay(JSONObject(CoreGooseWire.encode(food).toString())))

        val trends = TrendsDto(
            endDayIso = "2026-03-10",
            series = listOf(
                TrendSeriesDto(
                    TrendMetric.RESTING_HR, 21, "2026-02-18",
                    Float32Base64.encode(floatArrayOf(Float.NaN, 52f)),
                    Float32Base64.encode(floatArrayOf(Float.NaN, 52f)),
                ),
            ),
            summaries = listOf(TrendSummaryDto(TrendMetric.HRV, 50.0, null, null, 3)),
            overlays = listOf(
                TrendOverlayDto(
                    "semaglutide_sc", 4, 21, Float32Base64.encode(floatArrayOf(0.5f)),
                    60.0, 58.0, -2.0, null, null, null,
                    Float32Base64.encode(floatArrayOf(0.8f)),
                    Float32Base64.encode(floatArrayOf(0.2f)),
                    listOf(0, 7),
                    listOf(ProgramPhaseBandDto(0, 6, "0.25 mg", false)),
                ),
            ),
            spo2Lanes = null,
            spo2Summary = null,
            biomarkerDeltas = emptyList(),
            similarDayMatches = emptyList(),
        )
        val encodedTrends = GoldenSnapshotContract.json.encodeToString(TrendsDto.serializer(), trends)
        assertEquals(trends, GoldenSnapshotContract.json.decodeFromString(TrendsDto.serializer(), encodedTrends))
    }

    @Test
    fun aSwiftErrorAnswerOrAMalformedSampleIsRefused() {
        // `{"error": …}` is what CoreGoose.swift answers for invalid arguments; decoders never see it as a snapshot.
        try {
            CoreGooseWire.decodeCoreToday(JSONObject("""{"error":"invalid arguments"}"""))
            fail("decoded an error answer")
        } catch (expected: org.json.JSONException) {
        }
        val good = JSONObject(
            GoldenSnapshotContract.json.encodeToString(
                TrendsDto.serializer(),
                TrendsDto(
                    endDayIso = "d",
                    series = listOf(TrendSeriesDto(TrendMetric.HRV, 1, "d", Float32Base64.encode(floatArrayOf(1f)), Float32Base64.encode(floatArrayOf(1f)))),
                    summaries = emptyList(),
                    overlays = emptyList(),
                    spo2Lanes = null,
                    spo2Summary = null,
                    biomarkerDeltas = emptyList(),
                    similarDayMatches = emptyList(),
                ),
            ),
        )
        good.getJSONArray("series").getJSONObject(0).put("values", "AACAPw")
        try {
            val dto = GoldenSnapshotContract.json.decodeFromString(TrendsDto.serializer(), good.toString())
            Float32Base64.decode(dto.series.first().values)
            fail("decoded an unpadded sample array")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
