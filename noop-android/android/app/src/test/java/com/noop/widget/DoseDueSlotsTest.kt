package com.noop.widget

import android.app.Application
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.core.CoreFood
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.biohack.resolveNextScheduledDose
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
import kotlin.random.Random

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
    private val spec = PkCompoundCatalog.MAGNESIUM_GLYCINATE
    private val specs = PkCompoundCatalog.ALL
    private val slot = "sched:sched_mg:$day"

    private object NoFood : IntakeFoodBackend {
        override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
        override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
        override fun deleteEntries(ids: List<String>) = emptyList<CoreFood.Entry>()
        override fun entriesForDay(dayKey: String) = emptyList<CoreFood.Entry>()
    }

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

    private val clock = DoseClock(is24 = true, java.util.Locale.US, zone)

    private fun model(state: DoseDueState, hideNames: Boolean, logged: DoseLoggedReceipt? = null, nowMs: Long = now * 1_000L) =
        dosesWidgetModel(RuntimeEnvironment.getApplication().resources, state, hideNames, logged, nowMs, clock)

    private suspend fun take(store: InMemoryBiohackStore, dayKey: String = day.toString(), at: Long = now) =
        DoseDueSlots.take(store, NoFood, specs, "sched_mg", dayKey, at, zone)

    @Test
    fun `a due dose resolves to one takeable slot`() {
        val state = DoseDueSlots.resolve(storeWith(schedule()), specs, now, zone)
        assertEquals(day.toString(), state.dayKey)
        assertEquals(slot, state.takeable?.slotKey)
        assertEquals(day.atTime(8, 0).atZone(zone).toEpochSecond(), state.takeable?.dueAtSec)
    }

    @Test
    fun `repeated and concurrent taps write exactly one dose`() = runBlocking {
        val store = storeWith(schedule())
        val results = (1..24).map { async(Dispatchers.Default) { take(store) } }.awaitAll() + (1..10).map { take(store) }
        assertEquals(1, results.count { it is DoseTakeResult.Logged })
        assertEquals(1, liveSlotDoses(store).size)
        assertEquals(1, store.listAllDoses().size)
    }

    /** Replays SubstancesScreen.commitScheduled for the same slot and compares the stored rows. */
    @Test
    fun `the stored dose matches the in-app scheduled row`() = runBlocking {
        val widgetStore = storeWith(schedule())
        assertTrue(take(widgetStore) is DoseTakeResult.Logged)

        val appStore = storeWith(schedule())
        val sug = checkNotNull(resolveNextScheduledDose(schedule(), spec.name, emptyList(), now, zone))
        val appSlot = "sched:${sug.scheduleId}:$day"
        val staged = StagedIntakeItem.Dose(
            key = "dose:$appSlot", compoundSpec = spec, label = formatPkChipLabel(spec), quantity = sug.quantity,
            route = sug.route, formulation = sug.formulation, note = sug.stepLabel, scheduleId = sug.scheduleId,
            scheduleSlotKey = appSlot, sourceKind = DoseSourceKind.SCHEDULE,
        )
        IntakeCommitExecutor.commit(listOf(staged), now, day.toString(), null, appStore, NoFood, zone)

        val fromWidget = widgetStore.listAllDoses().single()
        val fromApp = appStore.listAllDoses().single()
        assertEquals(fromApp.copy(id = "id"), fromWidget.copy(id = "id"))
        assertEquals(
            appStore.doseExportPayloads().single().replace(fromApp.id, "id"),
            widgetStore.doseExportPayloads().single().replace(fromWidget.id, "id"),
        )
        assertEquals(zone.rules.getOffset(Instant.ofEpochSecond(now)).totalSeconds, fromWidget.utcOffsetSeconds)
        assertEquals(DoseUnit.MG, fromWidget.doseUnit)
        assertEquals(200.0, fromWidget.doseMg, 0.0)
        assertEquals(DoseSourceKind.SCHEDULE, fromWidget.sourceKind)
        assertEquals(slot, fromWidget.externalRefId)
        assertEquals(day, Instant.ofEpochSecond(fromWidget.takenAtEpochSec).atZone(zone).toLocalDate())
    }

    @Test
    fun `undo removes the dose and frees the slot`() = runBlocking {
        val store = storeWith(schedule())
        val logged = take(store) as DoseTakeResult.Logged
        val undo = DoseDueSlots.undo(store, NoFood, DoseDueSlots.encodeReceipt(logged.receipt), zone)
        assertTrue("undo: $undo", undo is IntakeUndoResult.Undone)
        assertTrue(liveSlotDoses(store).isEmpty())
        assertNotNull(DoseDueSlots.resolve(store, specs, now, zone).takeable)
        assertTrue(take(store) is DoseTakeResult.Logged)
        assertEquals(1, liveSlotDoses(store).size)
    }

    @Test
    fun `a redelivered tap from yesterday writes nothing`() = runBlocking {
        val store = storeWith(schedule())
        assertEquals(DoseTakeResult.NotTakeable, take(store, dayKey = day.minusDays(1).toString()))
        assertTrue(store.listAllDoses().isEmpty())
    }

    /** Honest floor: two doses due at once is a choice, so the tap opens the logger and writes nothing. */
    @Test
    fun `an ambiguous schedule writes nothing and opens the logger`() = runBlocking {
        val store = storeWith(schedule(), schedule(id = "sched_other", compoundId = PkCompoundCatalog.MELATONIN_IR.id))
        val state = DoseDueSlots.resolve(store, specs, now, zone)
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
        val state = DoseDueSlots.resolve(store, specs, now, zone)
        assertNull(state.takeable)
        val model = model(state, hideNames = false)
        assertEquals(DosesWidgetAction.Open(GooseWidgetDeepLinks.doseDue("not_in_catalog")), model.wideAction)
    }

    @Test
    fun `a slot logged in the app is not offered again`() = runBlocking {
        val store = storeWith(schedule())
        assertTrue(take(store) is DoseTakeResult.Logged)
        val state = DoseDueSlots.resolve(store, specs, now, zone)
        assertNull(state.takeable)
        assertEquals(day.plusDays(1).atTime(9, 0).atZone(zone).toEpochSecond(), state.wakeAtSec)
    }

    /** Random interleavings of taps, redeliveries and undos never leave two live doses in one slot. */
    @Test
    fun `random tap, redelivery and undo sequences never duplicate`() = runBlocking {
        val random = Random(20261208)
        repeat(200) {
            val store = storeWith(schedule())
            var receipt: String? = null
            repeat(12) {
                when (random.nextInt(4)) {
                    0, 1 -> (take(store) as? DoseTakeResult.Logged)?.let { receipt = DoseDueSlots.encodeReceipt(it.receipt) }
                    2 -> take(store, dayKey = day.minusDays(1).toString())
                    else -> receipt?.let { DoseDueSlots.undo(store, NoFood, it, zone); receipt = null }
                }
                assertTrue(liveSlotDoses(store).size <= 1)
                assertEquals(receipt != null, liveSlotDoses(store).isNotEmpty())
            }
        }
    }

    @Test
    fun `hidden names keep compounds and amounts off the widget`() {
        val store = storeWith(schedule())
        store.upsertInventory(PkInventoryItem(spec.id, "mg", 100.0, lowThreshold = 500.0))
        val state = DoseDueSlots.resolve(store, specs, now, zone)
        val hidden = model(state, hideNames = true)
        val shown = model(state, hideNames = false)
        val name = state.due.single().name
        for (text in listOfNotNull(hidden.tight, hidden.line1, hidden.line2, hidden.lineA, hidden.lineB, hidden.detail, hidden.lowNamed, hidden.lowCount)) {
            assertFalse("'$text' names the compound", text.contains(name, ignoreCase = true))
            assertFalse("'$text' shows the amount", text.contains("200"))
        }
        assertEquals("Running low · 1 item", hidden.lowCount)
        assertNull(hidden.lowNamed)
        assertEquals(name, shown.lineB)
        assertTrue(shown.lowNamed!!.contains(name))
        // The 2×1 never names, even with names shown.
        for (text in listOfNotNull(shown.tight, shown.line1, shown.line2)) assertFalse(text, text.contains(name, ignoreCase = true))
        // Hiding names never takes the one-tap action away.
        assertEquals(shown.wideAction, hidden.wideAction)
        assertEquals(shown.smallAction, hidden.smallAction)
    }

    /** A3: the quiet state names a clock time, which stays true however long the widget goes undrawn. */
    @Test
    fun `the quiet state shows when the next dose is due, not a countdown`() = runBlocking {
        val store = storeWith(schedule())
        assertTrue(take(store) is DoseTakeResult.Logged)
        val state = DoseDueSlots.resolve(store, specs, now, zone)
        val nextAt = day.plusDays(1).atTime(9, 0).atZone(zone).toEpochSecond()
        assertEquals(nextAt, state.nextAtSec)
        val model = model(state, hideNames = false, logged = null, nowMs = (now + 1_000L) * 1_000L)
        assertEquals("Next Wed 09:00", model.lineA)
        assertEquals("Next · Wed", model.line1)
        assertEquals("09:00", model.line2)
        for (text in listOf(model.tight, model.line1, model.line2, model.lineA)) assertFalse(text, text.contains(" in "))
    }

    /** B7: a dose that has come due is never hidden behind the last dose's Undo. */
    @Test
    fun `a due dose outranks a live undo`() {
        val nowMs = now * 1_000L
        val logged = DoseLoggedReceipt(nowMs - 60_000L, null)
        val due = model(DoseDueSlots.resolve(storeWith(schedule()), specs, now, zone), false, logged, nowMs)
        assertEquals(DoseWidgetState.OVERDUE, due.state)
        assertTrue(due.smallAction is DosesWidgetAction.Take)
        assertTrue(due.wideAction is DosesWidgetAction.Take)
        val quiet = model(DoseDueState(day.toString()), false, logged, nowMs)
        assertEquals(DoseWidgetState.LOGGED, quiet.state)
        assertEquals("Logged 08:59", quiet.lineA)
        assertEquals("until 09:14", quiet.detail)
        assertEquals(DosesWidgetAction.Undo, quiet.wideAction)
    }

    /** The dose was deleted in the app first: undoing the widget's receipt finds it gone and still succeeds. */
    @Test
    fun `undo after an in-app delete succeeds and leaves the slot empty`() = runBlocking {
        val store = storeWith(schedule())
        val logged = take(store) as DoseTakeResult.Logged
        assertTrue(store.deleteDoseForUndo(logged.receipt.insertedDoseIds.single(), "in_app_delete"))
        val undo = DoseDueSlots.undo(store, NoFood, DoseDueSlots.encodeReceipt(logged.receipt), zone)
        assertTrue("undo: $undo", undo is IntakeUndoResult.Undone)
        assertTrue(liveSlotDoses(store).isEmpty())
    }
}
