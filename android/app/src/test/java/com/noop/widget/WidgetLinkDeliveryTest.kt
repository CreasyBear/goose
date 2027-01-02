package com.noop.widget

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.JournalDoor
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.notif.DoseDueNotifier
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseShellDeepLinkEffect
import com.noop.ui.MainActivity
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.buildRootLandscapeBlockers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.util.Locale

/** Check the outgoing launch and the receiving shell separately. Only Android's task manager can join them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetLinkDeliveryTest {
    @get:Rule val directory = TemporaryFolder()
    @get:Rule val compose = createComposeRule()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val owner = ProcessWriterAdmission(initialGeneration = 71L)
    private val bus by lazy { newBus() }
    private val router by lazy { GooseRouter(initialJournalSegment = JournalSegment.Food) }
    private val setup = mutableStateOf(false)
    private val sample = mutableStateOf(false)

    private fun newBus() = GooseDeepLinkBus(SavedStateHandle()).apply { attach(directory.root, owner) }

    private fun link(uri: String) = GooseWidgetDeepLinks.intent(app, uri, owner.currentGeneration())

    private fun mount() {
        FakeCoreBiohackSeam.install()
        assertTrue(BiohackStoreProvider.door(app) is JournalDoor.Open)
        compose.setContent {
            GooseShellDeepLinkEffect(
                deepLinks = bus, router = router, saveableStateHolder = rememberSaveableStateHolder(),
                workouts = emptyList(), activeBlockers = buildRootLandscapeBlockers(emptySet(), router.modal),
                holdLinks = setup.value, sampleActive = sample.value, onBlockedInSample = { error("Unexpected route") },
            )
        }
        compose.waitForIdle()
    }

    @After fun close() {
        BiohackStoreProvider.startOver()
        FakeCoreBiohackSeam.uninstall()
    }

    @Test fun everyDestinationRequestsTopDeliveryWithoutClearingOrReorderingTheTask() {
        val destinations = with(GooseWidgetDeepLinks) {
            listOf(substances, doseDue("fixture"), LOG_DOSE, recovery, liveHr, stress, TODAY)
        }
        for (uri in destinations) {
            val tap = link(uri)
            assertEquals(MainActivity::class.java.name, tap.component?.className)
            assertEquals(Intent.ACTION_VIEW, tap.action)
            assertEquals(uri, tap.dataString)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP, tap.flags)
            assertEquals(setOf("generation"), tap.extras!!.keySet())
            val old = Intent(Intent.ACTION_VIEW, Uri.parse(uri), app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).addCategory("com.noop.widget.source.71")
                .putExtra("generation", 71L)
            assertFalse("A refresh must escape the launcher's cached old intent", old.filterEquals(tap))
            assertTrue("Repeated renders retain a stable identity", tap.filterEquals(link(uri)))
            assertFalse(tap.filterEquals(GooseWidgetDeepLinks.intent(app, uri, 72L)))
        }
    }

    @Test fun coldDosesWaitsForSetupAndUnlockThenEveryFreshWarmTapReturnsFromAnotherTab() {
        val empty = dosesWidgetModel(app.resources, DoseDueState("2026-01-01"), true, null,
            1_767_254_400_000L, DoseClock(Locale.US, ZoneOffset.UTC))
        assertEquals(DoseWidgetState.NONE, empty.state)
        val tap = link(empty.tapUri)
        setup.value = true
        bus.accept(tap)
        mount()
        assertEquals(GooseDoor.Today, router.door)
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle {
            bus.unlocked.value = false
            setup.value = false
        }
        compose.waitForIdle()
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle { bus.unlocked.value = true }
        compose.waitForIdle()
        assertDoses()

        for (other in listOf(GooseDoor.Today, GooseDoor.More, GooseDoor.More)) {
            compose.runOnIdle {
                router.selectDoor(other)
                router.selectJournalSegment(JournalSegment.Food)
            }
            compose.runOnIdle {
                assertEquals(other, router.door)
                bus.accept(Intent(tap))
            }
            compose.waitForIdle()
            assertDoses()
        }
        assertTrue("A reopened bus has no consumed link to replay", newBus().pending.value.isEmpty())
    }

    @Test fun focusedBodyPushesOnePageAndBackReturnsToToday() {
        val body = link(GooseWidgetDeepLinks.doseDue("fixture"))
        mount()
        compose.runOnIdle {
            router.selectDoor(GooseDoor.More)
            bus.accept(body)
            bus.accept(Intent(body))
        }
        compose.waitForIdle()
        assertEquals("fixture", (router.topRoute as GooseRoute.BodyLoadPk).initialCompoundId)
        assertEquals(1, router.stack.size)
        assertNull(router.modal)
        assertTrue(router.pop())
        assertNull(router.topRoute)
        assertEquals(GooseDoor.Today, router.door)
        assertTrue((BiohackStoreProvider.door(app) as JournalDoor.Open).store.listAllDoses().isEmpty())
    }

    private fun assertDoses() {
        assertEquals(GooseDoor.Journal, router.door)
        assertEquals(JournalSegment.Doses, router.journalSegment)
        assertTrue(router.stack.isEmpty())
        assertNull(router.modal)
        assertTrue(bus.pending.value.isEmpty())
        assertTrue((BiohackStoreProvider.door(app) as JournalDoor.Open).store.listAllDoses().isEmpty())
    }

    @Test fun loggerAndBodyRemainIndependentAndNeitherReplacesAnOutstandingForm() {
        mount()
        val log = link(GooseWidgetDeepLinks.LOG_DOSE)
        val body = link(GooseWidgetDeepLinks.substances)
        assertFalse(body.filterEquals(log))
        compose.runOnIdle { bus.accept(log) }
        compose.waitForIdle()
        val capture = router.modal as GooseModal.Capture
        assertEquals(CaptureMode.Dose, capture.mode)
        // The notification's Open action uses the same logger URI with an optional schedule extra.
        compose.runOnIdle { bus.accept(Intent(log).putExtra("scheduleId", "fixture")) }
        compose.waitForIdle()
        assertSame(capture, router.modal)
        assertTrue(bus.pending.value.isEmpty())
        compose.runOnIdle { bus.accept(body) }
        compose.waitForIdle()
        assertSame(capture, router.modal)
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle { router.dismissModal() }
        compose.waitForIdle()
        assertDoses()
    }

    @Test fun staleTapDoesNotNavigateOrClearHistoryEvenWhenItWasQueuedBeforeTheSwitch() {
        sample.value = true
        router.push(GooseRoute.Stress)
        val tap = link(GooseWidgetDeepLinks.substances)
        mount()
        compose.runOnIdle { bus.accept(tap) }
        compose.waitForIdle()
        assertEquals(1, bus.pending.value.size)
        compose.runOnIdle {
            owner.advanceGeneration()
            sample.value = false
        }
        compose.waitForIdle()
        assertTrue(bus.pending.value.isEmpty())
        compose.runOnIdle { bus.accept(tap) }
        compose.waitForIdle()
        assertTrue(bus.pending.value.isEmpty())
        assertEquals(GooseRoute.Stress, router.topRoute)
        assertTrue(router.pop())
        assertEquals(GooseDoor.Today, router.door)
    }

    @Test fun notificationFallbackUsesTheSameLaunchWhileTakenStaysABroadcast() {
        val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
        val due = DueDose(
            PkScheduledDoseSuggestion("fixture", spec.id, spec.name, 0, "200 mg", DoseQuantity(200.0, DoseUnit.MG),
                Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, "Due 08:00"),
            spec, "sched:fixture:2026-01-01", 1_767_254_400L, CoreBiohack.DueSlotPhase.DUE, alreadyLogged = false,
        )
        val open = shadowOf(DoseDueNotifier.takenAction(app, due, sdk = 30).actionIntent)
        assertTrue(open.isActivityIntent)
        val expected = GooseWidgetDeepLinks.intent(app, GooseWidgetDeepLinks.LOG_DOSE)
        assertTrue(expected.filterEquals(open.savedIntent))
        assertEquals(expected.flags, open.savedIntent.flags)
        assertTrue(shadowOf(DoseDueNotifier.takenAction(app, due, sdk = 34).actionIntent).isBroadcastIntent)

        val model = dosesWidgetModel(app.resources, DoseDueState("2026-01-01", listOf(due)), false, null,
            due.dueAtSec * 1000L, DoseClock(Locale.US, ZoneOffset.UTC))
            .copy(generation = 71L, offer = DoseOffer(71L, "fixture", false))
        val command = checkNotNull(DoseWidgetCommand.intent(app, model, checkNotNull(model.wideAction)))
        assertEquals(GooseWidgetDeepLinks.doseDue(spec.id), model.tapUri)
        assertFalse(command.filterEquals(link(model.tapUri)))
        assertFalse(command.hasCategory("com.noop.widget.source.71"))
        assertEquals("fixture", command.getStringExtra("operation"))
    }
}
