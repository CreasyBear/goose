package com.noop.widget

import android.app.Application
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.data.CannedDue
import com.noop.data.DueSource
import com.noop.biohack.pk.TitrationStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The one-tap Taken: a widget or notification tap logs a due scheduled dose exactly once, stores what the
 * in-app scheduled row stores, undoes cleanly, and never guesses when the schedule is ambiguous.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseDueSlotsTest {

    private val zone = ZoneId.of("America/New_York")
    private val day = LocalDate.of(2026, 12, 8)
    private val now = day.atTime(9, 0).atZone(zone).toEpochSecond()
    private val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
    private val specs = ClinicalCatalog.ALL
    private val slot = "sched:sched_mg:$day"

    private fun schedule(id: String = "sched_mg", compoundId: String = spec.id) = DoseSchedule(
        id = id,
        compoundId = compoundId,
        startEpochSec = day.minusDays(10).atTime(8, 0).atZone(zone).toEpochSecond(),
        steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60, "200 mg daily")),
        route = spec.defaultRoute,
        formulation = spec.defaultFormulation,
    )

    private fun storeWith(vararg schedules: DoseSchedule) = InMemoryBiohackStore().apply { schedules.forEach(::upsertSchedule) }

    private fun liveSlotDoses(store: InMemoryBiohackStore): List<DoseEvent> = store.listAllDoses().filter { it.externalRefId == slot }

    private val clock = DoseClock(java.util.Locale.US, zone)

    private fun model(state: DoseDueState, hideNames: Boolean, logged: DoseLoggedReceipt? = null, nowMs: Long = now * 1_000L) =
        dosesWidgetModel(RuntimeEnvironment.getApplication().resources, state, hideNames, logged, nowMs, clock)

    /** The card of the one due dose, as it is drawn today. */
    private val card by lazy { runBlocking { resolve(storeWith(schedule())).due.single().drawn } }

    private suspend fun take(store: InMemoryBiohackStore, drawn: String = card, at: Long = now) =
        DoseDueSlots.take(CannedDue.source(store, zone), store, specs, drawn, at, zone)

    private suspend fun resolve(store: InMemoryBiohackStore) = DoseDueSlots.resolve(CannedDue.source(store, zone), store, specs, now, zone)

    /** DOSES-107: skipped in the app, a dose is not offered by the widget or a notification, and a tap logs nothing. */
    @Test
    fun `a skipped slot is not offered until the skip is undone`() = runBlocking {
        val store = storeWith(schedule())
        store.suppressExternalRef(slot, com.noop.ui.today.SLOT_SKIPPED)
        val state = resolve(store)
        assertTrue(state.due.isEmpty())
        assertNull(state.takeable)
        assertEquals("the next one is tomorrow's", day.plusDays(1).atTime(8, 0).atZone(zone).toEpochSecond(), state.nextAtSec)
        assertEquals(DoseTakeResult.NotTakeable, take(store))
        assertTrue(store.listAllDoses().isEmpty())

        store.unsuppressExternalRef(slot)
        assertEquals(slot, resolve(store).takeable?.slotKey)
    }

    @Test
    fun `a due dose resolves to one takeable slot`() = runBlocking {
        val state = resolve(storeWith(schedule()))
        assertEquals(day.toString(), state.dayKey)
        assertEquals(slot, state.takeable?.slotKey)
        assertEquals(day.atTime(8, 0).atZone(zone).toEpochSecond(), state.takeable?.dueAtSec)
    }

    @Test
    fun `repeated and concurrent taps write exactly one dose`() = runBlocking {
        val store = storeWith(schedule())
        val results = (1..24).map { async(Dispatchers.Default) { take(store) } }.awaitAll() + (1..10).map { take(store) }
        assertEquals(1, results.count { it is DoseTakeResult.Logged })
        assertTrue("the others say that it is logged", results.all { it is DoseTakeResult.Logged || it == DoseTakeResult.AlreadyLogged })
        assertEquals(1, liveSlotDoses(store).size)
        assertEquals(1, store.listAllDoses().size)
    }

    /** SUPPLY-049: the widget and the reminder name no vial, so a tap draws from none, even when only one could be used. */
    @Test
    fun `the stored dose is the schedule's own, and draws from no vial`() = runBlocking {
        val store = storeWith(schedule())
        val source = CannedDue.source(store, zone, mapOf("sched_mg" to listOf(CannedDue.vial("lot_a", "Vial A"))))
        val result = DoseDueSlots.take(source, store, specs, card, now, zone)
        assertTrue(result is DoseTakeResult.Logged)

        val dose = store.listAllDoses().single()
        assertNull(dose.lotId)
        assertNull(dose.presetId)
        assertEquals(zone.rules.getOffset(Instant.ofEpochSecond(now)).totalSeconds, dose.utcOffsetSeconds)
        assertEquals(DoseUnit.MG, dose.doseUnit)
        assertEquals(200.0, dose.doseMg, 0.0)
        assertEquals(DoseSourceKind.SCHEDULE, dose.sourceKind)
        assertEquals(slot, dose.externalRefId)
        assertEquals("200 mg daily", dose.note)
        assertEquals(day, Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone).toLocalDate())

        // With two vials the app waits for a choice. Outside it there is none to make, so the tap still takes, from no vial.
        val other = storeWith(schedule())
        val two = CannedDue.source(other, zone, mapOf("sched_mg" to listOf(CannedDue.vial("lot_a", "Vial A"), CannedDue.vial("lot_b", "Vial B"))))
        assertTrue(DoseDueSlots.take(two, other, specs, card, now, zone) is DoseTakeResult.Logged)
        assertNull(other.listAllDoses().single().lotId)
    }

    /** PROGRAMS-009: with the core unable to say which step it is, the widget shows no dose at all rather than a guess. */
    @Test
    fun `an unreadable due list offers nothing and logs nothing`() = runBlocking {
        val store = storeWith(schedule())
        val broken = DueSource { error("no answer") }
        assertTrue(runCatching { DoseDueSlots.resolve(broken, store, specs, now, zone) }.isFailure)
        assertTrue(runCatching { DoseDueSlots.take(broken, store, specs, card, now, zone) }.isFailure)
        assertTrue(store.listAllDoses().isEmpty())
    }

    /** The core answers one day at a time. A schedule with nothing in the next two weeks is looked for again, never dropped. */
    @Test
    fun `with no dose in the days asked the loop wakes to look again`() = runBlocking {
        val store = storeWith(schedule())
        val asked = mutableListOf<Long>()
        val quiet = DueSource { at -> asked += at; CannedDue.daily(InMemoryBiohackStore(), zone, at) }
        val state = DoseDueSlots.resolve(quiet, store, specs, now, zone)
        assertNull(state.nextAtSec)
        assertEquals(15, asked.size)
        assertEquals(day.plusDays(14).atTime(12, 0).atZone(zone).toEpochSecond(), state.wakeAtSec)
    }

    @Test
    fun `a redelivered tap from yesterday writes nothing`() = runBlocking {
        val store = storeWith(schedule())
        val yesterday = DoseDueSlots.resolve(CannedDue.source(store, zone), store, specs, now - 86_400L, zone).due.single().drawn
        assertEquals(DoseTakeResult.NotTakeable, take(store, yesterday))
        assertTrue(store.listAllDoses().isEmpty())
    }

    /** The card says 200 mg and the plan says 400 mg by now. Neither is stored: the card is drawn anew. */
    @Test
    fun `a card from before the plan was changed stores nothing`() = runBlocking {
        val changed = schedule().let { it.copy(steps = listOf(it.steps.single().copy(doseQuantity = DoseQuantity(400.0, DoseUnit.MG)))) }
        val store = storeWith(changed)
        assertEquals(DoseTakeResult.NotTakeable, take(store))
        assertTrue(store.listAllDoses().isEmpty())
        assertTrue(take(store, resolve(store).due.single().drawn) is DoseTakeResult.Logged)
    }

    @Test
    fun `an injection is opened in the app and never taken outside it`() = runBlocking {
        val store = storeWith(schedule().copy(route = com.noop.biohack.pk.Route.SUBCUTANEOUS))
        val state = resolve(store)
        assertNull(state.takeable)
        assertEquals(DoseTakeResult.NotTakeable, take(store, state.due.single().drawn))
        assertTrue(model(state, hideNames = false).wideAction is DosesWidgetAction.Open)
    }

    /** Honest floor: two doses due at once is a choice, so the tap opens the logger and writes nothing. */
    @Test
    fun `an ambiguous schedule writes nothing and opens the logger`() = runBlocking {
        val store = storeWith(schedule(), schedule(id = "sched_other", compoundId = ClinicalCatalog.MELATONIN_IR.id))
        val state = resolve(store)
        assertEquals(2, state.due.size)
        assertNull(state.takeable)
        assertEquals(DoseTakeResult.NotTakeable, take(store))
        assertTrue(store.listAllDoses().isEmpty())
        val model = model(state, hideNames = false)
        assertEquals(DosesWidgetAction.Open(GooseWidgetDeepLinks.substances), model.wideAction)
    }

    @Test
    fun `an unknown compound opens its dose-due shortcut instead of logging`() = runBlocking {
        val store = storeWith(schedule(compoundId = "not_in_catalog"))
        val state = resolve(store)
        assertNull(state.takeable)
        val model = model(state, hideNames = false)
        assertEquals(DosesWidgetAction.Open(GooseWidgetDeepLinks.doseDue("not_in_catalog")), model.wideAction)
    }

    @Test
    fun `a slot logged in the app is not offered again`() = runBlocking {
        val store = storeWith(schedule())
        assertTrue(take(store) is DoseTakeResult.Logged)
        val state = resolve(store)
        assertNull(state.takeable)
        assertEquals(day.plusDays(1).atTime(8, 0).atZone(zone).toEpochSecond(), state.wakeAtSec)
    }

    @Test
    fun `hidden names keep compounds and amounts off the widget`() = runBlocking {
        val store = storeWith(schedule())
        store.upsertInventory(PkInventoryItem(spec.id, "mg", 100.0, lowThreshold = 500.0))
        val state = resolve(store)
        val hidden = model(state, hideNames = true)
        val shown = model(state, hideNames = false)
        val name = state.due.single().name
        assertEquals("the name a wearer reads, not the id", "Magnesium Bisglycinate", name)
        fun names(m: DosesWidgetModel) = listOfNotNull(m.tight, m.line1, m.line2, m.lineA, m.lineB, m.detail, m.lowNamed, m.lowCount)
            .filter { it.contains("magnesium", ignoreCase = true) || it.contains(spec.id, ignoreCase = true) || it.contains("200") }
        assertEquals(emptyList<String>(), names(hidden))
        // Nor in the other states a name could show in: just logged, coming next, and two due at once.
        val nowMs = now * 1_000L
        val logged = DoseLoggedReceipt(nowMs - 60_000L, name)
        val quiet = state.copy(due = emptyList(), next = state.due.single().suggestion, nextAtSec = now + 86_400L)
        val two = state.copy(due = state.due + state.due)
        for ((what, s, receipt) in listOf(Triple("logged", quiet, logged), Triple("next", quiet, null), Triple("two due", two, null))) {
            assertTrue("$what shows the name when names are shown", names(model(s, false, receipt, nowMs)).any { it.contains(name) })
            assertEquals(what, emptyList<String>(), names(model(s, true, receipt, nowMs)))
        }
        assertEquals("Running low · 1 item", hidden.lowCount)
        assertNull(hidden.lowNamed)
        assertEquals(name, shown.lineB)
        assertTrue(shown.lowNamed!!.contains(name))
        // The 2×1 never names, even with names shown.
        for (text in listOfNotNull(shown.tight, shown.line1, shown.line2)) assertFalse(text, text.contains(name, ignoreCase = true))
        // A card that hides its dose offers no Taken: nobody could see what the tap stores.
        val open = DosesWidgetAction.Open(GooseWidgetDeepLinks.LOG_DOSE)
        assertEquals(listOf(DosesWidgetAction.Take(card), DosesWidgetAction.Take(card)), listOf(shown.wideAction, shown.smallAction))
        assertEquals(listOf(open, open), listOf(hidden.wideAction, hidden.smallAction))
    }

    /** A3: the quiet state names a clock time, which stays true however long the widget goes undrawn. */
    @Test
    fun `the quiet state shows when the next dose is due, not a countdown`() = runBlocking {
        val store = storeWith(schedule())
        assertTrue(take(store) is DoseTakeResult.Logged)
        val state = resolve(store)
        val nextAt = day.plusDays(1).atTime(8, 0).atZone(zone).toEpochSecond()
        assertEquals(nextAt, state.nextAtSec)
        val model = model(state, hideNames = false, logged = null, nowMs = (now + 1_000L) * 1_000L)
        assertEquals("Next Wed 08:00", model.lineA)
        assertEquals("Next · Wed", model.line1)
        assertEquals("08:00", model.line2)
        for (text in listOf(model.tight, model.line1, model.line2, model.lineA)) assertFalse(text, text.contains(" in "))
    }

    /** B7: a dose that has come due is never hidden behind the last dose's Undo. */
    @Test
    fun `a due dose outranks a live undo`() = runBlocking {
        val nowMs = now * 1_000L
        val logged = DoseLoggedReceipt(nowMs - 60_000L, null)
        val due = model(resolve(storeWith(schedule())), false, logged, nowMs)
        assertEquals(DoseWidgetState.OVERDUE, due.state)
        assertTrue(due.smallAction is DosesWidgetAction.Take)
        assertTrue(due.wideAction is DosesWidgetAction.Take)
        val quiet = model(DoseDueState(day.toString()), false, logged, nowMs)
        assertEquals(DoseWidgetState.LOGGED, quiet.state)
        assertEquals("Logged 08:59", quiet.lineA)
        assertEquals("until 09:14", quiet.detail)
        assertEquals(DosesWidgetAction.Undo, quiet.wideAction)
    }
}
