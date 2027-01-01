package com.noop.ui.biohack

import android.app.Application
import android.content.Context
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.JournalStore
import com.noop.data.ProgramKindCode
import com.noop.data.ProgramSummaryDto
import com.noop.domain.GooseSessionClock
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.dosePageLinks
import com.noop.ui.journal.JournalDay
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.TodayCoreBase
import com.noop.ui.today.TodayLevels
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp-mdpi",
    shadows = [
        DoseHistoryNavigationTest.Clock::class, DoseHistoryNavigationTest.Store::class,
        DoseHistoryNavigationTest.Day::class, DoseHistoryNavigationTest.Compound::class, DoseHistoryNavigationTest.Detail::class,
    ],
)
class DoseHistoryNavigationTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createComposeRule()
    private val router = GooseRouter()

    private companion object {
        val zone = ZoneId.of("America/Denver")
        val today = LocalDate.of(2026, 11, 1)
        val day = today.minusDays(1).toEpochDay()
        val now = today.atTime(21, 0).atZone(zone).toInstant()
        lateinit var store: InMemoryBiohackStore
        var schedules = emptyList<DoseSchedule>()
    }

    // Supply synthetic reads in place of the native levels, vials and night. Both mounted
    // pages query the same journal. The selection, history visibility and router are real.
    @Implements(GooseSessionClocks::class, isInAndroidSdk = false)
    class Clock {
        @Implementation fun current(): GooseSessionClock = GooseSessionClocks.fixed(now, zone)
    }

    @Implements(JournalStore::class, isInAndroidSdk = false)
    class Store {
        @Implementation fun biohackStoreOrShut(context: Context): BiohackStore = store
    }

    @Implements(JournalDay.Companion::class, isInAndroidSdk = false)
    internal class Day {
        @Implementation suspend fun read(context: Context, date: LocalDate, zone: ZoneId): JournalDay {
            val at = now.epochSecond
            val window = LogicalDay.window(date, zone)
            val core = CoreGooseWire.CoreTodaySnapshot(
                date.toString(), window.first, window.last + 1, at, date.atTime(23, 0).atZone(zone).toEpochSecond(),
                emptyList(), emptyList(), null, 0.0, 0.0, 0, false, 0, emptyList(), 0, 0, 0, emptyList(),
            )
            val base = TodayCoreBase(core, emptyList(), emptyList())
            return JournalDay(
                date, zone, date == today, at, base,
                CoreGooseWire.CoreSubstancesSnapshot(
                    window.first, window.last + 1, at, emptyList(), emptyList(), 0.0, emptyList(), emptyList(), emptyList(),
                ),
                emptyList(), schedules, schedules.mapNotNull { it.programId }.distinct().map {
                    ProgramSummaryDto(it, "Stack $it", ProgramKindCode.STACK, "2026-10-01", null, true,
                        null, null, null, peakCanonical = null, troughCanonical = null, trialStatusBadge = null)
                }, 0, null, store.dosesForWindow(window.first, window.last),
                CoreBiohack.LevelChoice(emptyList(), emptyList()), TodayLevels(base),
            )
        }
    }

    @Implements(DosePageReads.Companion::class, isInAndroidSdk = false)
    internal class Compound {
        @Implementation suspend fun read(context: Context, day: JournalDay, id: String) = DosePageReads(
            all = RecoveryRead.Done(store.listAllDoses().filter { it.compoundId == id }), injections = emptyList(),
            detail = RecoveryRead.NotLoaded, openVials = RecoveryRead.NotLoaded, vialInUse = null,
            hasVial = false, injectedBy = null, sites = null, program = DosePrograms(schedules, emptyList()),
        )
    }

    @Implements(DoseReads.Companion::class, isInAndroidSdk = false)
    internal class Detail {
        @Implementation suspend fun read(context: Context, day: JournalDay, dose: DoseEvent) =
            DoseReads(store.getDoseById(dose.id), emptyList(), emptyList(), null, null, RecoveryRead.NotLoaded)
    }

    private fun mount(id: String, plans: List<DoseSchedule> = emptyList(), schedule: String? = null, program: String? = null) {
        store = InMemoryBiohackStore(emitMutationSignal = false)
        schedules = plans
        fun log(key: String, at: Instant) = store.logDose(
            DoseEvent(key, "synthetic", "Synthetic", 100.0, at.epochSecond, 5.0, utcOffsetSeconds = zone.rules.getOffset(at).totalSeconds,
                scheduleId = if (key == "a") schedule else plans.firstOrNull()?.id,
                programId = if (key == "a") program else plans.firstOrNull()?.programId),
        )
        log("a", Instant.parse("2026-11-01T07:30:00Z"))
        log("b", Instant.parse("2026-11-01T08:30:00Z"))
        router.push(GooseRoute.DoseDetail(id, day))
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            val entry = router.topEntry ?: return@setContent
            val route = entry.second as? GooseRoute.DoseDetail ?: return@setContent
            GooseTheme(reducedMotion = true) {
                holder.SaveableStateProvider(entry.first) {
                    DoseDetailScreen(
                        route.doseId, route.epochDay, onBack = { router.pop(holder) },
                        onOpenDoseDetail = { selected, date -> router.push(GooseRoute.DoseDetail(selected, date)) },
                    ) { target -> dosePageLinks { router.push(it) }.openProgram!!.invoke(target) }
                }
            }
        }
    }

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun detail(id: String, ordinal: String) {
        compose.onNodeWithTag("screen.previousDoses").assertDoesNotExist()
        compose.onNodeWithTag("screen.doseDetail").assertIsDisplayed()
        assertEquals(GooseRoute.DoseDetail(id, day), router.topRoute)
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("parts")
        val action = hasTestTag("doseDetail.delete") and hasText("Delete 100 mg, Sun 1 Nov, 01:30 (the $ordinal time)")
        await(action)
        compose.onNode(action).performScrollTo().assertIsDisplayed().assertIsEnabled()
    }

    private fun history() {
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("earlier")
        compose.onNodeWithTag("doseDetail.history").performScrollTo().performClick()
        compose.onNodeWithTag("screen.previousDoses").assertIsDisplayed()
        await(hasText("Sun 1 Nov, 01:30 (the first time)"))
    }

    private fun choose(ordinal: String) {
        compose.onNode(hasText("Sun 1 Nov, 01:30 (the $ordinal time)")).assertIsDisplayed().performClick()
    }

    private fun plan(id: String, program: String?) = DoseSchedule(
        id, "synthetic", now.epochSecond - 172_800, programId = program,
        steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 30)),
    )

    private fun programRow() {
        detail("a", "first")
        compose.onNode(hasScrollToKeyAction()).performScrollToKey("related")
        compose.onNode(hasText("Program")).performScrollTo().assertIsDisplayed()
    }

    @Test fun relatedProgramUsesTheTappedScheduleAndBackRestoresThatDose() {
        mount("a", listOf(plan("other", "evening"), plan("member", "morning_stack")), "member", "morning_stack")
        val original = router.topEntry
        val doses = store.listAllDoses()
        programRow()
        compose.onNode(hasText("Program")).performClick()
        compose.runOnIdle {
            val target = router.topRoute as GooseRoute.BodyLoadPk
            assertEquals(GoosePkTab.BODY_LOAD_24H, target.initialTab)
            assertEquals(listOf(SupplyPage.Program.of("morning_stack")), decodeSupplyRoute(target.initialCompoundId))
            assertEquals(2, router.stack.size)
            router.pop()
        }
        detail("a", "first")
        assertEquals(listOf(original), router.stack.toList())
        assertEquals(doses, store.listAllDoses())
    }

    @Test fun relatedProgramDoesNotGuessFromAnotherDoseOrAConflictingSchedule() {
        mount("a", listOf(plan("other", "morning_stack"), plan("member", "evening")), "member", "morning_stack")
        programRow()
        compose.onNode(hasText("Program")).assertHasNoClickAction()
        assertEquals(GooseRoute.DoseDetail("a", day), router.topRoute)
    }

    @Test fun relatedProgramRequiresOneMatchingMemberWhenOnlyTheProgramWasRecorded() {
        mount("a", listOf(plan("first", "morning_stack"), plan("second", "morning_stack")), program = "morning_stack")
        programRow()
        compose.onNode(hasText("Program")).assertHasNoClickAction()
    }

    @Test fun pausedStandaloneScheduleRequiresAnUnambiguousStoredKey() {
        val dose = DoseEvent("saved", "synthetic", "Synthetic", 100.0, now.epochSecond, 5.0, scheduleId = "single")
        val paused = plan("single", null).copy(active = false)
        fun target(event: DoseEvent, vararg rows: DoseSchedule) =
            DosePrograms(rows.toList(), emptyList()).target(event, emptyList(), emptyList())?.id

        assertEquals("single", target(dose, paused))
        assertNull(target(dose.copy(scheduleId = null), paused))
        assertNull(target(dose, paused.copy(id = "other")))
        assertNull(target(dose, paused.copy(compoundId = "different")))
        assertNull(target(dose, paused, paused.copy(active = true)))
        assertNull(target(dose, paused, plan("member", "single")))
        assertNull(target(dose, paused.copy(programId = "missing")))
    }

    @Test fun choosingTheMountedDoseLeavesHistoryWithoutPushingAnotherDetail() {
        mount("a")
        val original = store.listAllDoses()
        val entry = router.topEntry
        detail("a", "first")
        history()
        choose("first")
        detail("a", "first")
        assertEquals(listOf(entry), router.stack.toList())
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(0, router.stack.size) }
        assertEquals(original, store.listAllDoses())
    }

    @Test fun anotherOccurrencePushesOnceAndBackRestoresHistory() {
        mount("b")
        val original = store.listAllDoses()
        detail("b", "second")
        history()
        choose("first")
        detail("a", "first")
        assertEquals(2, router.stack.size)
        compose.onNodeWithContentDescription("Back").performClick()
        await(hasText("Sun 1 Nov, 01:30 (the second time)"))
        compose.onNodeWithTag("screen.previousDoses").assertIsDisplayed()
        choose("second")
        detail("b", "second")
        assertEquals(1, router.stack.size)
        assertEquals(original, store.listAllDoses())
    }
}
