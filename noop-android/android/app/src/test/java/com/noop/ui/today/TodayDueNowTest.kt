package com.noop.ui.today

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.doseRow
import com.noop.biohack.format.hasExpired
import com.noop.biohack.format.skippedDoses
import com.noop.biohack.format.tookDoses
import com.noop.biohack.format.tookFromButton
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.skippedScheduleSlots
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.data.CannedDue
import com.noop.data.DoseUnitCode
import com.noop.data.DueReads
import com.noop.data.GooseStoreGateway
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.biohack.CHOOSE_A_VIAL
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseMark
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A tap on the due card stores what the card says, from the vial it names, and nothing else. The iPhone's twin is in `GooseTodayStateTests`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w375dp-h812dp-xhdpi")
class TodayDueNowTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private var host: NoopApplication? = null
    private var choiceScope: CoroutineScope? = null
    private var mounted by mutableStateOf(false)
    private var zone: ZoneId = ZoneId.systemDefault()
    private val day = LocalDate.of(2026, 11, 19)
    private var now: Long = day.atTime(9, 0).atZone(zone).toEpochSecond()
    private var notices = GooseNoticeBoard()
    private val opened = mutableListOf<String>()
    private lateinit var store: BiohackStore
    private lateinit var choices: GooseDueChoices

    private fun runCleanupSteps(steps: List<() -> Unit>) {
        var firstFailure: Throwable? = null
        for (step in steps) {
            try {
                step()
            } catch (cleanupError: Throwable) {
                if (firstFailure == null) {
                    firstFailure = cleanupError
                } else if (firstFailure !== cleanupError) {
                    firstFailure.addSuppressed(cleanupError)
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
    }

    @Before
    fun openTheStore() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        host = app
        choiceScope = null
        mounted = false
        runBlocking { app.startupScoringBarrier.await() }
        zone = ZoneId.systemDefault()
        now = day.atTime(9, 0).atZone(zone).toEpochSecond()
        notices = GooseNoticeBoard()
        opened.clear()
        BiohackStoreProvider.startOver()
        FakeCoreBiohackSeam.install()
        FakeCoreBiohackSeam.reset()
        sessionClock.pin(Instant.ofEpochSecond(now))
        assertSame(app, NoopApplication.instanceOrNull())
        val openedStore = BiohackStoreProvider.openOrShut(app)
        store = openedStore
        assertSame(openedStore, GooseStoreGateway.biohackStoreOrShut(app))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        choiceScope = scope
        choices = GooseDueChoices(app, scope, notices) {}
    }

    @After
    fun closeTheStore() {
        val activeScope = choiceScope
        val activeHost = host
        choiceScope = null
        host = null
        runCleanupSteps(
            listOf(
                {
                    if (mounted) {
                        compose.runOnIdle { mounted = false }
                        compose.waitForIdle()
                    }
                },
                {
                    if (activeScope != null) {
                        runBlocking {
                            checkNotNull(activeScope.coroutineContext[Job]).cancelAndJoin()
                        }
                    }
                },
                { shadowOf(Looper.getMainLooper()).idle() },
                { BiohackStoreProvider.startOver() },
                { FakeCoreBiohackSeam.uninstall() },
                { shadowOf(Looper.getMainLooper()).idle() },
                { activeHost?.onTerminate() },
                {
                    if (activeHost != null) {
                        val field = NoopApplication::class.java.getDeclaredField("instance").apply { isAccessible = true }
                        if (field.get(null) === activeHost) {
                            field.set(null, null)
                        }
                        assertNotSame(activeHost, NoopApplication.instanceOrNull())
                    }
                },
            ),
        )
    }

    private fun vial(id: String, label: String) = CannedDue.vial(id, label, draw = 0.25, remaining = 10.0, units = 5.0)
        .copy(strength = CoreGoose.DrawStrengthDto(5.0, DoseUnitCode.MG))

    /** One injected dose of 0.25 mg, due at 08:00 each day, and the vials that can give it. */
    private fun due(vararg vials: CoreBiohack.DueDoseLotWire): List<TodayDueLayout.Due> {
        store.upsertSchedule(
            DoseSchedule(
                id = "s", compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id, startEpochSec = day.minusDays(3).atTime(8, 0).atZone(zone).toEpochSecond(),
                active = true, steps = listOf(TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 24.0, 60, "0.25 mg")), route = Route.SUBCUTANEOUS,
            ),
        )
        val read = DueReads.day(CannedDue.daily(store, zone, now, mapOf("s" to vials.toList())), ClinicalCatalog.ALL)
        return TodayDueLayout.due(read.items, emptyMap(), now)
    }

    private fun card(due: List<TodayDueLayout.Due>) =
        TodayDueCard.make(due, choices.vials, choices.part, emptyList(), now, day, zone) { GooseMark.NoCurve }!!

    /** The card as Today has it: a dose that was settled here is no longer in the list. */
    private fun show(due: List<TodayDueLayout.Due>) {
        mounted = true
        compose.setContent {
            if (mounted) {
                GooseTheme(reducedMotion = true) {
                    TodayDueNow(
                        due.filter { it.id !in choices.settled }, choices, emptyList(), now, day, zone, mark = { GooseMark.NoCurve },
                        open = { opened += it.slotKey }, openSaved = {},
                    )
                }
            }
        }
    }

    private fun tap(label: String) {
        compose.onNodeWithText(label).performClick()
        compose.waitUntil(15_000) { !choices.working }
        compose.waitForIdle()
    }

    @Test
    fun streamAndSingleTakeKeepTheirOwnIdsWhenAStackOnlyCommitsTheRemainingSlots() = runBlocking {
        val start = day.minusDays(3).atTime(8, 0).atZone(zone).toEpochSecond()
        listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.L_THEANINE, ClinicalCatalog.MAGNESIUM_GLYCINATE).forEach { spec ->
            store.upsertSchedule(DoseSchedule(spec.id, spec.id, start,
                steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 60))))
        }
        val items = DueReads.day(CannedDue.daily(store, zone, now), ClinicalCatalog.ALL).items
        assertEquals(3, items.size)
        val first = items.first()
        val controller = TodayDoseWriteController
        val stream = controller.confirmStreamDue(TodayDoseWriteState(), first, store, now, Dispatchers.Unconfined)
        assertTrue(stream.committed)
        val firstId = store.listAllDoses().single().id
        assertEquals(firstId, stream.state.committedDoseIdsBySlot[first.slotKey])

        // The stack was drawn before the stream saved its first member. Swift returns only the two new rows.
        val remaining = items.drop(1).reversed()
        val stack = controller.confirmScheduleStack(stream.state, items.reversed(), first.slotKey, store, now, Dispatchers.Unconfined)
        assertTrue(stack.committed)
        assertEquals("Logged 2 of 3 scheduled doses.", stack.state.lastError)
        assertEquals(remaining, stack.state.loggedDue)
        val take = stack.state.takesBySlot.getValue(remaining.first().slotKey)
        assertEquals(remaining.map { it.slotKey }, take.doses.map { it.slotKey })
        assertEquals(store.listAllDoses().associate { checkNotNull(it.externalRefId) to it.id }, stack.state.committedDoseIdsBySlot)
        assertEquals(stream.state.takesBySlot[first.slotKey], stack.state.takesBySlot[first.slotKey])
        assertTrue(take.takeId != stream.state.takesBySlot.getValue(first.slotKey).takeId)
        val undone = controller.undoReceipt(stack.state, remaining, null, store, Dispatchers.Unconfined, nowMs = now * 1_000 + 100)
        assertTrue(undone.committed)
        assertEquals(firstId, store.listAllDoses().single().id)

        val single = controller.confirmScheduleItem(undone.state, remaining.first(), null, store, now + 1, Dispatchers.Unconfined)
        assertTrue(single.committed)
        val retaken = store.listAllDoses().single { it.id != firstId }
        assertEquals(retaken.id, single.state.committedDoseIdsBySlot[remaining.first().slotKey])
        assertTrue(take.doses.none { it.doseId == retaken.id })
        assertTrue(controller.undoStreamDue(single.state, first, store, Dispatchers.Unconfined, nowMs = now * 1_000 + 2_000).committed)
        assertEquals(retaken.id, store.listAllDoses().single().id)
    }

    @Test
    fun whatTheDueCardSaysIsWhatIsStored() {
        val due = due(vial("v1", "Vial v1"))
        val card = card(due)
        val row = card.rows.single()
        show(due)
        // The row opens the dose, and stores nothing.
        compose.onNode(hasText(row.name) and hasClickAction()).performClick()
        assertEquals(listOf(due.single().id), opened)
        assertTrue(store.listAllDoses().isEmpty())

        tap(card.take)
        assertNull(choices.problem, choices.problem)
        val stored = store.listAllDoses().single()
        val amount = GooseFormatter.amount(stored.doseAmount, stored.doseUnit)
        assertEquals("the whole name", ClinicalCatalog.SEMAGLUTIDE_SC.name, row.name)
        assertEquals(row.name, stored.compoundName)
        assertEquals(row.amount, amount)
        assertEquals("the button too", card.take, "Take ${amount.text}")
        assertEquals(row.detail, GooseFormatter.doseRow(amount, stored.route))
        // 0.25 mg at 5 mg/mL is 0.05 mL, 5 units.
        assertEquals("v1", stored.lotId)
        assertEquals("Vial v1" to "5 units", row.vial?.draw?.let { it.vial to it.value.text })
        assertEquals(now, stored.takenAtEpochSec)
        assertNull(stored.injectionSite)
        assertEquals(card.saved, GooseFormatter.takeLine(1, stored.takenAtEpochSec, zone, siteMissing = true))
        compose.onAllNodesWithTag("today.due").assertCountEquals(0)

        // The notice says it, and its Undo takes back all of it.
        assertEquals(GooseFormatter.tookDoses(1, now, zone), notices.notice?.title)
        runBlocking { notices.undo() }
        assertTrue(store.listAllDoses().isEmpty())
        assertTrue(choices.settled.isEmpty())
    }

    @Test
    fun withTwoVialsNothingIsStoredUntilOneIsChosen() {
        val due = due(vial("v1", "Vial v1"), vial("v2", "Vial v2"))
        show(due)
        compose.onNode(hasText(CHOOSE_A_VIAL) and hasClickAction() and isNotEnabled()).assertIsNotEnabled()
        // The screen is not the only guard: a Take that comes all the same stores nothing.
        choices.take(due, zone)
        assertTrue(!choices.working && store.listAllDoses().isEmpty())

        compose.runOnIdle { choices.choose(due.single().id, GooseDueChoices.Vial.Lot("v2")) }
        compose.waitForIdle()
        tap(card(due).take)
        assertEquals("v2", store.listAllDoses().single().lotId)
    }

    @Test
    fun aSkipLogsNothingAndItsUndoPutsTheDoseBack() {
        val due = due(vial("v1", "Vial v1"))
        show(due)
        tap(card(due).skip)
        assertTrue(store.listAllDoses().isEmpty())
        assertEquals(setOf(due.single().id), store.skippedScheduleSlots().toSet())
        assertEquals(GooseFormatter.skippedDoses(1), notices.notice?.title)
        compose.onAllNodesWithTag("today.due").assertCountEquals(0)
        runBlocking { notices.undo() }
        assertTrue(store.skippedScheduleSlots().isEmpty())
        compose.waitForIdle()
        compose.onAllNodesWithTag("today.due").assertCountEquals(1)
    }

    /** What Goose counts in a vial is an estimate, and the dose is what happened. So a refusal of the vial asks, and a yes is stored. */
    @Test
    fun aVialTheCoreWouldNotUseIsAskedAboutAndTheYesIsStored() {
        val due = due(vial("v1", "Vial v1"))
        val core = CoreBiohack.callSeam!!
        val said = mutableListOf<List<String>>()
        CoreBiohack.callSeam = { op, args ->
            val yes = if (op != CoreBiohack.TAKE_DUE) null
            else JSONObject(args).getJSONArray("takenFromVial").let { keys -> List(keys.length()) { keys.getString(it) } }
            if (yes != null) said.add(yes)
            if (yes?.isEmpty() == true) {
                """{"error":"expired","refusal":{"reason":"expiredLot","compoundId":"${ClinicalCatalog.SEMAGLUTIDE_SC.id}","lotId":"v1","lotLabel":"Vial v1","doseIndex":0}}"""
            } else core(op, args)
        }
        show(due)
        tap(card(due).take)
        assertTrue("nothing is stored before the answer", store.listAllDoses().isEmpty())
        assertNull("it is a question and no error", choices.problem)
        compose.onNodeWithText(GooseFormatter.hasExpired("Vial v1")).assertExists()

        tap(GooseFormatter.tookFromButton("Vial v1"))
        assertEquals(listOf(emptyList<String>(), listOf(due.single().id)), said)
        assertEquals("v1", store.listAllDoses().single().lotId)
        assertNull(choices.asked)
    }

    /** Only the two reasons that a yes answers are asked about, and never twice for one dose. */
    @Test
    fun anotherReasonIsNoQuestion() {
        val due = due(vial("v1", "Vial v1"))
        fun ask(reason: String, said: Set<String> = emptySet()) = TodayDueLayout.fromVial(CoreBiohack.DoseRefusalWire(reason, lotId = "v1"), due, emptyMap(), said)
        assertEquals(true, ask("expiredLot")?.isExpired)
        assertEquals(false, ask("lotTooSmall")?.isExpired)
        assertNull(ask("lotClosed"))
        assertNull(ask("expiredLot", setOf(due.single().id)))
    }
}
