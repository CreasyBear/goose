package com.noop

import android.content.res.Configuration
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.noop.core.SampleVariant
import com.noop.corebridge.RRHourQuery
import com.noop.corebridge.TimelineAdapter
import com.noop.data.GooseScreenSnapshotCache
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.ui.StrapStatusChrome
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.presenter.Timeline36hEvent
import com.noop.ui.presenter.Timeline36hUiModel
import com.noop.ui.presenter.rrInitialWindowStart
import com.noop.ui.presenter.rememberTodayReads
import com.noop.ui.today.TodayAnswer
import com.noop.ui.today.TodayRead
import com.noop.ui.today.TodayReads
import com.noop.ui.today.TodayStress
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TimelineNavigationIT {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneId.of("Australia/Perth")
    private val day = LocalDate.of(2026, 12, 21)
    private val epoch = day.toEpochDay()
    private fun at(hour: Int) = day.atTime(hour, 0).atZone(zone).toEpochSecond()

    private fun journal() = GooseRouter(
        initialDoor = GooseDoor.Journal, initialJournalSegment = JournalSegment.Behaviours, initialEpochDay = epoch + 1,
    )

    private fun restore(router: GooseRouter): GooseRouter {
        val clock = GooseSessionClocks.fixed(day.plusDays(1).atTime(16, 0).atZone(zone).toInstant(), zone, true)
        return GooseSessionClocks.withScoped(clock) {
            val saver = GooseRouter.saver { emptyList() }
            val saved = requireNotNull(with(saver) { SaverScope { true }.save(router) })
            requireNotNull(saver.restore(saved))
        }
    }

    @Test fun timelineHeaderBackInPortrait() = backToJournal(landscape = false)
    @Test fun timelineSystemBackInLandscape() = backToJournal(landscape = true)

    private fun backToJournal(landscape: Boolean) {
        val router = journal()
        router.openBehaviourTimeline(LogicalDay(day.toString()), at(9) + 120, landscape)
        lateinit var dispatcher: OnBackPressedDispatcher
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            val configuration = Configuration(LocalConfiguration.current).apply {
                orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                GooseTheme {
                    val route = router.topRoute as? GooseRoute.Timeline36h
                    if (route != null) {
                        Timeline36hScreen(
                            model = Timeline36hUiModel(
                                isLoading = true, selectedDate = LocalDate.ofEpochDay(route.epochDay),
                                model = null, hrPlot = null, sleepPlot = null, pkPlot = null, cutoffRule = null,
                                cutoffSlice = null, cutoffEpochSec = at(22), defaultCutoffEpochSec = at(22),
                                cutoffDrawerExpanded = false, evidence = emptyList(), strapChrome = StrapStatusChrome(),
                                provenanceNote = null,
                            ),
                            initialSelectedEpochSec = route.selectedEpochSec,
                            onEvent = { if (it == Timeline36hEvent.Back) router.pop() },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("timeline_36h_screen").assertExists()
        if (landscape) compose.runOnIdle { dispatcher.onBackPressed() }
        else compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("timeline_36h_screen").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(router.topRoute)
            assertEquals(GooseDoor.Journal, router.door)
            assertEquals(JournalSegment.Behaviours, router.journalSegment)
            assertEquals(day, router.selectedDate)
            assertEquals(epoch, router.dockEpochDay)
        }
    }

    @Test fun hourIsSteppedOnlyOnceAfterRotationAndBackToAPushedJournal() {
        val start = journal()
        start.push(GooseRoute.DayTimeline(epoch))
        start.push(GooseRoute.Journal)
        start.openBehaviourTimeline(LogicalDay(day.toString()), at(9) + 120, true)
        start.push((start.topRoute as GooseRoute.Timeline36h).hour(at(9)))
        start.updateTop { (it as GooseRoute.RrOscilloscope).copy(hourOffset = -2) }
        val rotated = restore(start)
        val hour = rotated.topRoute as GooseRoute.RrOscilloscope
        assertEquals(at(9), hour.anchorEpochSec)
        val read = TimelineAdapter.rrHour(RRHourQuery(day, zone, requireNotNull(hour.anchorEpochSec), hour.hourOffset))
        assertEquals(at(7), read.startEpochSec)
        assertEquals(at(8), read.endEpochSec)
        assertTrue(rotated.handleBack())
        val returned = restore(rotated)
        val timeline = returned.topRoute as GooseRoute.Timeline36h
        assertEquals(at(9) + 120, timeline.selectedEpochSec)
        assertEquals(hour, timeline.hour(at(9)))
        assertEquals(0, timeline.hour(at(10)).hourOffset)
        assertEquals(0, timeline.hour(null).hourOffset)
        assertTrue(returned.pop())
        assertEquals(GooseRoute.Journal, returned.topRoute)
        assertEquals(day, returned.pageDate(returned.topEntry?.first))
    }

    @Test fun absentAnchorKeepsEachSampleDefaultAndCanStillStep() {
        for ((variant, hour) in listOf(SampleVariant.base to 2, SampleVariant.area5 to 8)) {
            val router = journal()
            router.openBehaviourTimeline(LogicalDay(day.toString()), null, false)
            router.push((router.topRoute as GooseRoute.Timeline36h).hour(null))
            router.updateTop { (it as GooseRoute.RrOscilloscope).copy(hourOffset = -1) }
            val restored = restore(router)
            assertTrue(restored.pop())
            val reopened = (restored.topRoute as GooseRoute.Timeline36h).hour(null)
            assertNull(reopened.anchorEpochSec)
            val base = rrInitialWindowStart(day, zone, variant, null, null, at(21))
            assertEquals(at(hour), base)
            val read = TimelineAdapter.rrHour(RRHourQuery(day, zone, base, reopened.hourOffset))
            assertEquals(at(hour - 1), read.startEpochSec)
        }
    }

    @Test fun relatedMetricKeepsTheSteppedDayAndReturnsToTheOriginalKey() {
        val router = journal()
        router.openTrends(SpacetimeTrendWindow.D90)
        router.push(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, epoch + 1))
        router.updateTop { (it as GooseRoute.MetricHistory).copy(anchorEpochDay = epoch) }
        val stepped = router.pageDate(router.topEntry?.first)
        router.push(GooseRoute.MetricHistory(GooseMetricKey.Charge, GooseChartRange.D90, stepped.toEpochDay()))
        val restored = restore(router)
        assertEquals(day, restored.pageDate(restored.topEntry?.first))
        assertEquals(GooseMetricKey.Charge, (restored.topRoute as GooseRoute.MetricHistory).metric)
        restored.handleBack()
        assertEquals(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, epoch), restored.topRoute)
        assertEquals(SpacetimeTrendWindow.D90, restored.trendsWindow)
    }

    @Test fun healthLinksInheritTheirParentsDayAndKeepTheMarkerKey() {
        val router = journal()
        router.push(GooseRoute.RecoveryDetail(anchorEpochDay = epoch))
        router.push(GooseRoute.Health)
        router.push(GooseRoute.Stress)
        router.push(GooseRoute.LiveHrStress)
        val restored = restore(router)
        for (route in listOf(GooseRoute.LiveHrStress, GooseRoute.Stress, GooseRoute.Health)) {
            assertEquals(route, restored.topRoute)
            assertEquals(day, restored.pageDate(restored.topEntry?.first))
            restored.handleBack()
        }
        restored.push(GooseRoute.Healthspan)
        assertEquals(day, restored.pageDate(restored.topEntry?.first))
        restored.pop()
        restored.push(GooseRoute.BloodworkVault("apob"))
        val archive = restore(restored)
        assertEquals(GooseRoute.BloodworkVault("apob"), archive.topRoute)
        assertEquals(day, archive.pageDate(archive.topEntry?.first))
        assertFalse(archive.push(GooseRoute.LocalBackupExport, sampleActive = true))
        assertFalse(archive.push(GooseRoute.Ecg, sampleActive = true))
        assertEquals(GooseRoute.BloodworkVault("apob"), archive.topRoute)
    }

    @Test fun liveToSampleClearsTodayAndRejectsTheLateLiveRead() = switchSource("live", "sample:1")
    @Test fun sampleToLiveClearsTodayAndRejectsTheLateSampleRead() = switchSource("sample:1", "live")

    private fun switchSource(first: String, second: String) {
        val key = GooseScreenSnapshotCache.Key("today", "", epoch, true, zone.id, first, 4, 5, 6, 7, "")
        val source = mutableStateOf(key)
        val count = mutableStateOf(1)
        val oldStarted = CompletableDeferred<Unit>()
        val oldFinished = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val current = CompletableDeferred<Unit>()
        fun answer(mean: Double) = TodayReads(day, TodayAnswer.Known(TodayStress(mean, null, false)))
        lateinit var shown: TodayReads
        compose.setContent {
            val request = source.value
            val days = count.value
            val reads = rememberTodayReads(request, TodayRead.Done, days) {
                when {
                    request != key -> { current.await(); answer(1.5) }
                    days == 1 -> answer(0.6)
                    else -> withContext(NonCancellable) {
                        oldStarted.complete(Unit)
                        late.await()
                        oldFinished.complete(Unit)
                        answer(2.7)
                    }
                }
            }
            SideEffect { shown = reads }
        }
        try {
            compose.runOnIdle {
                assertEquals(0.6, shown.stress.value?.mean)
                count.value = 2
            }
            compose.waitUntil { oldStarted.isCompleted }
            compose.runOnIdle { source.value = key.copy(readerScope = second) }
            compose.runOnIdle {
                assertNull(shown.date)
                assertEquals(TodayAnswer.Loading, shown.stress)
                current.complete(Unit)
            }
            compose.runOnIdle {
                assertEquals(1.5, shown.stress.value?.mean)
                late.complete(Unit)
            }
            compose.waitUntil { oldFinished.isCompleted }
            compose.runOnIdle {
                assertEquals(day, shown.date)
                assertEquals(1.5, shown.stress.value?.mean)
            }
        } finally {
            late.complete(Unit)
            current.complete(Unit)
        }
    }
}
