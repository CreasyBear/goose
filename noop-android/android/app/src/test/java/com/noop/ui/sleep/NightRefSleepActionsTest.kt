package com.noop.ui.sleep

import com.noop.core.CoreUsualRange
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.readmodel.SleepEditIntent
import com.noop.readmodel.SleepStretch
import com.noop.ui.SleepEditorSession
import com.noop.ui.designsystem.components.GooseNightStageKind
import java.time.ZoneId
import java.time.ZonedDateTime
import com.noop.core.CoreRead
import com.noop.core.NightRef
import com.noop.core.parseNightRef
import com.noop.core.toJson
import com.noop.core.RecordRef
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightRefSleepActionsTest {
    private val day = LocalDate.parse("2024-01-01")
    private val strap = NightRef("active-noop", 1704092400, 1704097800,
        "computedFromStrap", day.toString(), 1704090600, 1704097800)
    private val canonical = NightRef("my-whoop", strap.startTs + 1800, strap.startTs + 3600,
        "healthImport", day.toString(), strap.startTs + 1800, strap.startTs + 3600)

    private fun projection(ref: NightRef?) = CoreRead.parseNights("""
        [{"startTs":${strap.startTs},"endTs":${strap.endTs},"stages":[],"edited":false
          ${ref?.let { ",\"nightRef\":${it.toJson()}" }.orEmpty()}}]
    """.trimIndent()).single()

    private fun snapshot(night: CoreRead.Night) = GooseSleepSnapshot(day,
        CoreRead.parseDay("""{"day":"$day","nightRef":${canonical.toJson()}}"""),
        night, emptyList(), emptyList(), emptyList(), null)

    @Test fun editAndDeleteKeepTheDisplayedOwnerAndGroupBounds() = runBlocking {
        val data = snapshot(projection(strap))
        val requests = mutableListOf<JSONObject>()
        val writer: (String, String) -> String? = { op, payload ->
            assertEquals("write.sleepMutation", op)
            val request = JSONObject(payload).also(requests::add)
            val ref = parseNightRef(request.getJSONObject("nightRef"))
            // Simulate storage with BOTH namespaces: changing the owner resolves the other row.
            if (ref != strap) """{"ok":true,"changed":false,"count":0}"""
            else if (request.getString("action") == "deleteByRef") """
                {"ok":true,"changed":true,"count":1,"deleted":[{"deviceId":"${ref.ownerId}",
                  "startTs":${ref.startTs},"endTs":${ref.endTs},"motionJSON":"[0.1]"}]}
            """.trimIndent()
            else """{"ok":true,"changed":true,"count":1}"""
        }
        val newEnd = strap.endTs - 300
        assertNull(TrendsAndPhysiologyStore.editProjectedSleepOutcome(data.nightRef, strap.startTs, newEnd, "v3", false, writer, SLEEP_RECORD_UNAVAILABLE))
        val deleted = TrendsAndPhysiologyStore.deleteProjectedSleepRows(data.nightRef, writer).single()
        assertEquals(strap.ownerId, deleted.deviceId)
        assertEquals("[0.1]", deleted.motionJSON)
        assertEquals(listOf("editByRef", "deleteByRef"), requests.map { it.getString("action") })
        assertEquals(newEnd, requests.first().getLong("newEndTs"))
        assertTrue(requests.all { it.getJSONObject("nightRef").similar(strap.toJson()) })
    }

    @Test fun missingOrMismatchedHandleCannotBorrowTheDayOwner() = runBlocking {
        var attempts = 0
        val writer: (String, String) -> String? = { _, _ -> attempts++; null }
        for (shown in listOf(projection(null), projection(canonical), projection(strap.copy(groupStartTs = strap.endTs)))) {
            val data = snapshot(shown)
            assertEquals(canonical, data.day?.nightRef)
            assertNull(data.nightRef)
            assertEquals(SLEEP_RECORD_UNAVAILABLE,
                TrendsAndPhysiologyStore.editProjectedSleepOutcome(data.nightRef, strap.startTs, strap.endTs, "v3", false, writer, SLEEP_RECORD_UNAVAILABLE))
            assertTrue(TrendsAndPhysiologyStore.deleteProjectedSleepRows(data.nightRef, writer).isEmpty())
        }
        assertEquals(0, attempts)
    }

    @Test fun obsoleteHandleDoesNotRetryAgainstTheCanonicalImport() = runBlocking {
        var attempts = 0
        val writer: (String, String) -> String? = { _, payload ->
            attempts++
            val ref = JSONObject(payload).getJSONObject("nightRef")
            assertEquals(strap.ownerId, ref.getString("ownerId"))
            assertFalse(ref.similar(canonical.toJson()))
            """{"ok":true,"changed":false,"count":0}"""
        }
        val data = snapshot(projection(strap))
        assertEquals(SLEEP_RECORD_UNAVAILABLE,
            TrendsAndPhysiologyStore.editProjectedSleepOutcome(data.nightRef, strap.startTs, strap.endTs, "v3", false, writer, SLEEP_RECORD_UNAVAILABLE))
        assertTrue(TrendsAndPhysiologyStore.deleteProjectedSleepRows(data.nightRef, writer).isEmpty())
        assertEquals(2, attempts)
    }

    @Test fun referenceWireMatchesSwiftCanonicalFixtures() {
        assertTrue(strap.toJson().similar(JSONObject("""{"endTs":1704097800,"groupEndTs":1704097800,"groupStartTs":1704090600,"logicalDay":"2024-01-01","originKind":"computedFromStrap","ownerId":"active-noop","startTs":1704092400}""")))
        val record = RecordRef("dose", "active", "d1", 1704092400)
        assertTrue(record.toJson().similar(JSONObject("""{"kind":"dose","ownerId":"active","recordId":"d1","timestamp":1704092400}""")))
    }

    @Test fun editorPreservesTheReadGenerationGapsSecondsAndOneDirtyMode() {
        val start = strap.startTs
        val end = strap.endTs
        val spans = """[{"stage":"deep","start":$start,"end":${start + 17}},
            {"stage":"unscored","start":${start + 17},"end":${start + 300}},
            {"stage":"light","start":${start + 300},"end":$end}]"""
        val raw = """{"generation":47,"ref":${strap.toJson()},"start":$start,"end":$end,
            "original":$spans,"stages":$spans,"gaps":[1],"changedStretches":0,
            "zoneIdentifier":"UTC","canUndo":false,"canDelete":true}"""
        val read = SleepEditorSession.decode(raw, strap, "UTC")
        assertEquals(47L, read.generation)
        assertTrue(runCatching { SleepEditorSession.decode(raw, canonical, "UTC") }.isFailure)
        assertNull(read.changeStage(1, "wake"))
        val change = read.changeStage(0, "rem") as SleepEditIntent.Stages
        assertEquals(SleepStretch(start + 17, start + 300, "unscored"), change.proposed[1])
        val dirty = read.copy(stages = change.proposed, changedStretches = 1)
        assertNull(dirty.changeTime(true, start - 60))
        assertEquals(SleepEditIntent.None, dirty.changeStage(0, "deep"))
        assertNull(read.copy(end = end + 60).changeStage(0, "wake"))
        val command = JSONObject(SleepEditorSession.encode(change, read)).getJSONObject("stages")
        assertEquals("deep", command.getJSONArray("original").getJSONObject(0).getString("stage"))
        assertEquals("rem", command.getJSONArray("proposed").getJSONObject(0).getString("stage"))
        assertFalse(command.has("end"))
    }

    @Test fun bothOccurrencesOfBerlinWakeAreSelectableAndKeepTheSavedSecond() {
        val berlin = ZoneId.of("Europe/Berlin")
        val bed = ZonedDateTime.of(2026, 10, 24, 23, 10, 17, 0, berlin).toEpochSecond()
        val wake = ZonedDateTime.of(2026, 10, 25, 2, 30, 13, 0, berlin).withLaterOffsetAtOverlap().toEpochSecond()
        assertEquals(listOf(wake - 3613, wake), sleepClockChoices(false, 150, bed, wake, berlin))
        assertEquals(listOf(bed), sleepClockChoices(true, 1390, wake, bed, berlin))
        val spring = ZonedDateTime.of(2026, 3, 28, 23, 10, 17, 0, berlin).toEpochSecond()
        assertTrue(sleepClockChoices(false, 150, spring, spring + 14400, berlin).isEmpty())
    }

    @Test fun stageBaselinesStayWithTheirMeasurementAndMissingIsNotZero() {
        val bands = SleepRanges.from(CoreUsualRange.Ranges(mapOf(
            "deep" to CoreUsualRange.Range.Own(40.0, 70.0, 5),
            "rem" to CoreUsualRange.Range.Own(80.0, 120.0, 9),
            "awake" to CoreUsualRange.Range.TooFew(2, 4),
            "rest" to CoreUsualRange.Range.Own(85.0, 94.0, 10),
        )))
        assertEquals(40.0, bands.stages.getValue(GooseNightStageKind.Deep).low, 0.0)
        assertEquals(120.0, bands.stages.getValue(GooseNightStageKind.Rem).high, 0.0)
        assertNull(bands.stages[GooseNightStageKind.Awake])
        assertNull(bands.stages[GooseNightStageKind.Light])
        assertEquals(94.0, requireNotNull(bands.performance).high, 0.0)
    }
}
