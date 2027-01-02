package com.noop.biohack

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseSavedDose
import com.noop.biohack.format.routeAndSite
import com.noop.biohack.format.takenDetail
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.ui.biohack.DoseEdit
import com.noop.ui.capture.PkLastDoseMemoryResolver
import com.noop.ui.strain.doseHistory
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DoseRouteOriginTest {

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    @Test
    fun codecPreservesThreeWayRouteDistinctionAndCopySynchronization() {
        val v1Omitted = """{"id":"v1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5}"""
        val nullRoute = """{"id":"n1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":null}"""
        val blankRoute = """{"id":"b1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"   "}"""
        val bogusRoute = """{"id":"u1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"bogus"}"""
        val explicitOral = """{"id":"o1","compoundId":"caffeine","compoundName":"Caffeine","doseMg":120,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"route":"ORAL"}"""
        val explicitSubq = """{"id":"s1","compoundId":"semaglutide_sc","compoundName":"Semaglutide","doseMg":0.25,"takenAtEpochSec":1760000000,"halfLifeHours":168,"doseAmount":0.25,"doseUnit":"MG","route":"SUBCUTANEOUS"}"""

        val omitted = BiohackJsonCodec.decodeDose(v1Omitted)
        assertEquals(DoseRouteOrigin.Omitted, omitted.routeOrigin)
        assertNull(omitted.recordedRoute)
        assertEquals(Route.ORAL, omitted.route)
        assertFalse(JSONObject(BiohackJsonCodec.encodeDose(omitted)).has("route"))
        assertEquals(omitted, BiohackJsonCodec.decodeDose(BiohackJsonCodec.encodeDose(omitted)))

        for (raw in listOf(nullRoute, blankRoute)) {
            val decoded = BiohackJsonCodec.decodeDose(raw)
            assertEquals(DoseRouteOrigin.Omitted, decoded.routeOrigin)
            assertNull(decoded.recordedRoute)
            assertFalse(JSONObject(BiohackJsonCodec.encodeDose(decoded)).has("route"))
        }

        val bogus = BiohackJsonCodec.decodeDose(bogusRoute)
        assertEquals(DoseRouteOrigin.Unrecognized("bogus"), bogus.routeOrigin)
        assertNull(bogus.recordedRoute)
        assertEquals("bogus", JSONObject(BiohackJsonCodec.encodeDose(bogus)).getString("route"))
        assertEquals(bogus, BiohackJsonCodec.decodeDose(BiohackJsonCodec.encodeDose(bogus)))

        val oral = BiohackJsonCodec.decodeDose(explicitOral)
        assertEquals(DoseRouteOrigin.Recorded(Route.ORAL), oral.routeOrigin)
        assertEquals(Route.ORAL, oral.recordedRoute)
        assertEquals("ORAL", JSONObject(BiohackJsonCodec.encodeDose(oral)).getString("route"))
        assertNotEquals(omitted.copy(id = "o1"), oral)

        val subq = BiohackJsonCodec.decodeDose(explicitSubq)
        assertEquals(DoseRouteOrigin.Recorded(Route.SUBCUTANEOUS), subq.routeOrigin)
        assertEquals(Route.SUBCUTANEOUS, subq.recordedRoute)

        // Kotlin `.copy(route = ...)` on a constructed DoseEvent stays synchronized with `routeOrigin`.
        val copied = oral.copy(route = Route.SUBCUTANEOUS)
        assertEquals(DoseRouteOrigin.Recorded(Route.SUBCUTANEOUS), copied.routeOrigin)
        assertEquals(Route.SUBCUTANEOUS, copied.recordedRoute)
    }

    @Test
    fun wordedAmountEditRoundTripsNoteOnlyExplicitNonOralCorrectionAndExplicitOralControl() {
        val zone = ZoneId.of("UTC")
        val rawWorded = """{"id":"dose-scoops","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":1796562000,"halfLifeHours":6,"doseUnknown":true,"sourceKind":"MANUAL","userModified":false,"utcOffsetSeconds":0,"journalQuantity":{"amount":"2","unit":"scoops"}}"""
        val storedWorded = BiohackJsonCodec.decodeDose(rawWorded)
        assertEquals(DoseRouteOrigin.Omitted, storedWorded.routeOrigin)
        assertNull(storedWorded.recordedRoute)

        val tempDb = File.createTempFile("dose_route_origin_update", ".sqlite")
        try {
            val store = CoreBiohackStore(
                BiohackStoreHandle(
                    mode = BiohackStoreMode.LIVE,
                    dbPath = tempDb.absolutePath,
                    zoneId = zone,
                    generation = 1L,
                    ownerContext = null,
                ),
            )

            // 1. Note-only edit on worded amount keeps route omitted and preserves `2 scoops` readout.
            val form = DoseEdit.of(storedWorded, usual = DoseUnit.MG)
            assertNull(form.route)
            assertEquals("2 scoops", form.readout.text)
            val notedEvent = form.copy(note = "before bed").over(storedWorded, zone)
            assertEquals(DoseRouteOrigin.Omitted, notedEvent.routeOrigin)
            assertEquals(JournalQuantity("2", "scoops"), notedEvent.journalQuantity)
            val notedPayload = JSONObject(store.encodeUpdateDosePayload(notedEvent))
            assertFalse("note-only update must omit route", notedPayload.has("route"))
            assertEquals("before bed", notedPayload.getString("note"))
            assertEquals("2", notedPayload.getJSONObject("journalQuantity").getString("amount"))
            assertFalse(JSONObject(correctedDosePayload(rawWorded, storedWorded, notedEvent)).has("route"))

            // 2. Explicit non-oral correction (`Route.SUBLINGUAL`) on worded amount emits `"route":"SUBLINGUAL"`.
            val sublingualEvent = form.copy(route = Route.SUBLINGUAL, note = "under tongue").over(storedWorded, zone)
            assertEquals(DoseRouteOrigin.Recorded(Route.SUBLINGUAL), sublingualEvent.routeOrigin)
            assertEquals(Route.SUBLINGUAL, sublingualEvent.recordedRoute)
            assertEquals(JournalQuantity("2", "scoops"), sublingualEvent.journalQuantity)
            val sublingualPayload = JSONObject(store.encodeUpdateDosePayload(sublingualEvent))
            assertEquals("SUBLINGUAL", sublingualPayload.getString("route"))
            assertEquals("scoops", sublingualPayload.getJSONObject("journalQuantity").getString("unit"))
            val decodedSublingual = BiohackJsonCodec.decodeDose(sublingualPayload.toString())
            assertEquals(DoseRouteOrigin.Recorded(Route.SUBLINGUAL), decodedSublingual.routeOrigin)
            assertEquals(JournalQuantity("2", "scoops"), decodedSublingual.journalQuantity)

            // 3. Explicit oral control (`Route.ORAL`) on worded amount emits `"route":"ORAL"` instead of omitting it.
            val oralEvent = form.copy(route = Route.ORAL).over(storedWorded, zone)
            assertEquals(DoseRouteOrigin.Recorded(Route.ORAL), oralEvent.routeOrigin)
            val oralPayload = JSONObject(store.encodeUpdateDosePayload(oralEvent))
            assertEquals("ORAL", oralPayload.getString("route"))
            assertEquals("2", oralPayload.getJSONObject("journalQuantity").getString("amount"))
            assertEquals(DoseRouteOrigin.Recorded(Route.ORAL), BiohackJsonCodec.decodeDose(oralPayload.toString()).routeOrigin)

            // 4. Malformed `"route":"bogus"` survives a note-only edit verbatim.
            val rawBogus = """{"id":"d-bogus","compoundId":"caffeine","compoundName":"Caffeine","doseMg":80,"takenAtEpochSec":1796562000,"halfLifeHours":5.5,"route":"bogus"}"""
            val storedBogus = BiohackJsonCodec.decodeDose(rawBogus)
            val bogusForm = DoseEdit.of(storedBogus, usual = DoseUnit.MG)
            assertNull(bogusForm.route)
            val notedBogus = bogusForm.copy(note = "kept raw route").over(storedBogus, zone)
            assertEquals(DoseRouteOrigin.Unrecognized("bogus"), notedBogus.routeOrigin)
            assertEquals("bogus", JSONObject(store.encodeUpdateDosePayload(notedBogus)).getString("route"))
            assertEquals("bogus", JSONObject(correctedDosePayload(rawBogus, storedBogus, notedBogus)).getString("route"))
        } finally {
            tempDb.delete()
        }
    }

    @Test
    fun displayHistoryMemoryAndWireInputsDoNotFabricateOralForUnrecordedRoutes() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 12, 8)
        val omitted = BiohackJsonCodec.decodeDose(
            """{"id":"c-omit","compoundId":"caffeine","compoundName":"Caffeine","doseMg":100,"takenAtEpochSec":1796752800,"halfLifeHours":5.5}""",
        )
        val wordedSublingual = BiohackJsonCodec.decodeDose(
            """{"id":"w-sl","compoundId":"magnesium_glycinate","compoundName":"Magnesium Glycinate","doseMg":0,"takenAtEpochSec":1796756400,"halfLifeHours":6,"doseUnknown":true,"route":"SUBLINGUAL","journalQuantity":{"amount":"2","unit":"scoops"}}""",
        )
        val explicitOral = DoseEvent(
            id = "c-oral", compoundId = "caffeine", compoundName = "Caffeine",
            doseMg = 150.0, takenAtEpochSec = 1_796_750_000L, halfLifeHours = 5.5, route = Route.ORAL,
        )

        // Formatting
        val missingRoute: Route? = null
        assertEquals("Not recorded", GooseFormatter.route(missingRoute))
        assertEquals("Route not recorded", GooseFormatter.routeAndSite(missingRoute, null))
        assertEquals("Route not recorded, left thigh", GooseFormatter.routeAndSite(missingRoute, "LEFT_QUAD"))
        assertEquals("18:00, route not recorded", GooseFormatter.takenDetail(1_796_752_800L, missingRoute, hasVial = false, hasCurve = true, zone = zone))
        assertEquals(
            listOf("100 mg Caffeine, route not recorded, now"),
            GooseFormatter.savedSentence(
                listOf(GooseSavedDose(GooseFormatter.amount(100.0, DoseUnit.MG), "Caffeine", missingRoute)),
                takenAt = null, zone = zone, today = today,
            ),
        )

        // PreviousHistory summary omits unrecorded route and shows recorded route on worded quantities.
        val history = doseHistory(
            doseId = "c-omit",
            doses = listOf(omitted, wordedSublingual),
            compoundId = "caffeine",
            overlay = null,
            revision = 1L,
            zone = zone,
        )
        assertEquals("100 mg", history.records.first { it.id == "c-omit" }.summary)
        assertEquals("2 scoops · Sublingual", history.records.first { it.id == "w-sl" }.summary)

        // Last-dose quick-log memory ignores unrecorded routes instead of memorizing Oral.
        val memoryOnlyOmitted = PkLastDoseMemoryResolver.resolveMap(listOf(omitted), ClinicalCatalog.ALL)
        assertTrue(memoryOnlyOmitted.isEmpty())
        val memoryWithOlderRecorded = PkLastDoseMemoryResolver.resolveMap(listOf(omitted, explicitOral), ClinicalCatalog.ALL)
        assertEquals(Route.ORAL, memoryWithOlderRecorded["caffeine"]?.route)

        // Wire PK input carries `route = null` and `routeUnrecorded = true` for omitted routes, and leaves recorded wire shape unchanged.
        val omittedWire = CoreGooseWire.encode(CoreGooseWire.DoseRecord.of(omitted.toPkDoseInput()))
        assertFalse(omittedWire.has("route"))
        assertTrue(omittedWire.getBoolean("routeUnrecorded"))

        val recordedWire = CoreGooseWire.encode(CoreGooseWire.DoseRecord.of(explicitOral.toPkDoseInput()))
        assertEquals("ORAL", recordedWire.getString("route"))
        assertFalse(recordedWire.has("routeUnrecorded"))
    }
}
