package com.noop.ui.trends

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.core.CoreRead
import com.noop.core.CoreStoreError
import com.noop.core.HrNightBuckets
import com.noop.core.Result as CoreResult
import com.noop.data.DailyMetric
import com.noop.data.FoodMealDay
import com.noop.data.HrBucket
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.SpacetimeTrendWindow
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrendsExplorerLoaderTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private val zone = ZoneId.of("UTC")
    private val anchor = LocalDate.of(2026, 12, 16)
    private val width = AlignedNightsRules.HR_BUCKET_WIDTH_SEC

    private fun dailyRows(step: Boolean = true): List<DailyMetric> = (0 until 90).map { back ->
        val i = 89 - back
        DailyMetric(
            deviceId = "strap", day = anchor.minusDays(back.toLong()).toString(),
            totalSleepMin = 400.0 + (i % 5) * 12.0, restingHr = 52 + (i % 4),
            avgHrv = (if (step && i >= 60) 72.0 else 58.0) + (if (i % 2 == 0) -1.0 else 1.0),
            recovery = 60.0 + (i % 9), spo2Pct = 96.0,
        )
    }

    /** Night [back] days before the anchor: 22:00 to 06:00, fully asleep. */
    private fun night(back: Long): CoreRead.Night {
        val start = anchor.minusDays(back + 1).atTime(22, 0).atZone(zone).toEpochSecond()
        val end = start + 8L * 3_600L
        return CoreRead.Night(start, end, 0.9, 52, 60.0, false, listOf(CoreRead.Night.Stage("light", start, end)))
    }

    private class FakeSource(
        var nights: List<CoreRead.Night>,
        private val width: Long,
        /** Heart rate stops this many seconds before each night's wake: a night still syncing. */
        var hrShortfallSec: Long = 0L,
    ) : TrendsLayerSource {
        val threads = LinkedHashSet<String>()
        val doseReads = ArrayList<LongRange>()
        val hrReads = ArrayList<Pair<String, List<LongRange>>>()
        val mealReads = ArrayList<Pair<LocalDate, LocalDate>>()
        var nightReads = 0
        var hrFailure: CoreStoreError? = null
        // Coroutine debugging appends " @coroutine#n" to the name.
        private fun note() { threads += Thread.currentThread().name.substringBefore(" @") }

        override suspend fun caffeineDoses(startSec: Long, endSec: Long): List<Pair<Long, Double?>> {
            note(); doseReads += startSec..endSec
            return nights.map { (it.startTs - 6L * 3_600L) to 100.0 }.filter { it.first in startSec..endSec }
        }
        override suspend fun nights(fromSec: Long, toSec: Long): List<CoreRead.Night> {
            note(); nightReads++
            return nights.filter { it.endTs in fromSec..toSec }
        }
        override suspend fun hrBucketsForNights(strapId: String, windows: List<LongRange>, bucketWidthSec: Long): CoreResult<List<List<HrBucket>>, CoreStoreError> {
            note()
            hrReads += strapId to windows
            hrFailure?.let { return CoreResult.Err(it) }
            return CoreResult.Ok(windows.map { range ->
                val night = nights.first { it.startTs in range }
                val first = (range.first + bucketWidthSec - 1) / bucketWidthSec * bucketWidthSec
                generateSequence(first) { it + bucketWidthSec }
                    .takeWhile { it <= minOf(range.last, night.endTs - hrShortfallSec) }
                    .map { HrBucket(bucket = it, avgBpm = 50.0 + ((it - night.startTs) / width % 7), minBpm = 48.0, maxBpm = 60.0) }
                    .toList()
            })
        }
        override suspend fun mealsInRange(firstDay: LocalDate, lastDay: LocalDate): List<FoodMealDay> {
            note()
            mealReads += firstDay to lastDay
            return generateSequence(firstDay) { it.plusDays(1).takeIf { next -> next <= lastDay } }.map { day ->
                FoodMealDay(day, listOf(FoodMealDay.Meal("dinner", day.atTime(19, 0).atZone(ZoneId.of("UTC")).toEpochSecond())))
            }.toList()
        }
    }

    private fun request(coreRevision: Long = 1L, biohack: Long = 1L, food: Long = 1L, window: SpacetimeTrendWindow = SpacetimeTrendWindow.D21) =
        TrendsLayerRequest("strap", anchor, window, zone, coreRevision, biohack, food)

    private fun withNamedThreads(block: (main: CoroutineDispatcher, io: CoroutineDispatcher, compute: CoroutineDispatcher) -> Unit) {
        val pools = listOf("fake-main", "fake-io", "fake-default").map { name -> Executors.newSingleThreadExecutor { Thread(it, name) } }
        try {
            block(pools[0].asCoroutineDispatcher(), pools[1].asCoroutineDispatcher(), pools[2].asCoroutineDispatcher())
        } finally {
            pools.forEach { it.shutdownNow() }
        }
    }

    @Test
    fun analysisRunsOffTheCallingThreadAndIsCachedForIdenticalValueInputs() = withNamedThreads { main, io, compute ->
        val loader = TrendsExplorerLoader(FakeSource(emptyList(), width), io, compute)
        val key = TrendsAnalysisKey(dailyRows(), anchor, SpacetimeTrendWindow.D90, listOf(1L to 100.0), zone)
        assertNull("nothing is cached before the first pass", loader.cachedAnalysis(key))

        val first = runBlocking(main) { loader.analyse(key) }
        assertEquals(1, loader.analysisRuns.get())
        assertEquals("PELT, IQR and deltas run on the compute dispatcher, never on the caller's thread", "fake-default", loader.lastAnalysisThread?.substringBefore(" @"))
        assertTrue("the HRV step is found", first.peltFindings.any { it.laneId == GooseMetricKey.Hrv.name })
        val hrv = first.regime.plots.single { it.lane.metric == GooseMetricKey.Hrv }
        assertEquals("57 ms", hrv.labels.first())
        assertEquals("73 ms", hrv.labels.last())
        assertEquals("90 days measured", hrv.note)
        first.peltFindings.forEach { finding ->
            assertTrue(first.regime.rows.any { it.title == finding.headline && it.value == finding.unitDeltaText &&
                it.note.contains("${finding.preText} → ${finding.postText}") })
        }
        assertEquals(first.peltFindings.size, first.peltMarkers.size)
        assertNotNull(first.iqrByLaneId[GooseMetricKey.Hrv.name])
        assertEquals(5, first.rollingDeltas.size)
        assertEquals(SpacetimeTrendWindow.D90.days, first.axis.size)

        // An equal key built from fresh, equal value objects is a cache hit: no second pass, the same instance.
        val equalKey = TrendsAnalysisKey(dailyRows(), anchor, SpacetimeTrendWindow.D90, listOf(1L to 100.0), zone)
        assertSame(first, runBlocking(main) { loader.analyse(equalKey) })
        assertSame(first, loader.cachedAnalysis(equalKey))
        assertEquals(1, loader.analysisRuns.get())

        // Negative control: different data is analysed again.
        val other = runBlocking(main) { loader.analyse(key.copy(days = dailyRows(step = false))) }
        assertEquals(2, loader.analysisRuns.get())
        assertFalse(other.peltFindings.any { it.laneId == GooseMetricKey.Hrv.name })
        assertFalse(other.regime.plots.any { it.lane.metric == GooseMetricKey.Hrv })
    }

    @Test
    fun sleepStepKeepsTheCalendarIndexAcrossExcludedAndOpenNights() {
        val rows = dailyRows().map { it.copy(totalSleepMin = if (it.day < "2026-11-04") 400.0 else 460.0) }
        val key = TrendsAnalysisKey(rows, anchor, SpacetimeTrendWindow.D90, emptyList(), zone,
            unfinished = setOf(anchor.minusDays(60)), excluded = setOf(anchor.minusDays(55)))
        val sleep = analyseTrends(key).regime.plots.single { it.lane.metric == GooseMetricKey.SleepMinutes }
        assertEquals("—", sleep.labels[29])
        assertEquals("—", sleep.labels[34])
        assertEquals("7h 40m", sleep.labels.last())
        assertEquals(47, sleep.guides.single().index)
        assertEquals("4 Nov", sleep.guides.single().label)
    }

    @Test
    fun comparisonDetailsDistinguishUnreadFromTooFewCompletedDays() {
        val key = TrendsAnalysisKey(dailyRows().take(10), anchor, SpacetimeTrendWindow.D21, emptyList(), zone,
            unfinished = setOf(anchor), excluded = setOf(anchor.minusDays(1)))
        val sparse = analyseTrends(key).regime
        assertEquals(5, sparse.rows.size)
        assertTrue(sparse.rows.all { it.note == "8 of 14 days needed" })
        assertTrue(sparse.plots.isEmpty())
        val unread = analyseTrends(key.copy(excluded = null)).regime
        assertEquals(5, unread.rows.size)
        assertTrue(unread.rows.all { it.note == "Not loaded" })
        assertTrue(unread.plots.isEmpty())
    }

    @Test
    fun analysisMatchesTheLaneModelTheScreenUsedToBuildOnTheUiThread() {
        val rows = dailyRows()
        val analysis = analyseTrends(TrendsAnalysisKey(rows, anchor, SpacetimeTrendWindow.D90, emptyList(), zone))
        val axis = trendAxis(anchor, SpacetimeTrendWindow.D90)
        val series = trendLaneSeries(rows, anchor, SpacetimeTrendWindow.D90)
        assertEquals(axis, analysis.axis)
        assertEquals(series.map { it.metric.name to it.values }, analysis.lanes.map { it.metric.name to it.values })
        assertEquals(
            series.flatMap { TrendsRegimeShifts.detectForSeries(it.metric.name, it.label, it.values, axis, 2) },
            analysis.peltFindings,
        )
        assertEquals(TrendsRegimeShifts.computeThirtyDayIqrByLane(rows, anchor), analysis.iqrByLaneId)
        assertNull("no caffeine logged, no overlay", analysis.caffeineByDay)
    }

    @Test
    fun failedNewestNightCannotPromoteACachedNightAndRetryReadsOnlyTheMissingNight() = withNamedThreads { main, io, compute ->
        val source = FakeSource(listOf(night(1)), width)
        val loader = TrendsExplorerLoader(source, io, compute)
        val prior = runBlocking(main) { loader.loadLayer(request()) }
        assertEquals(night(1).startTs, prior.nights.single().triggerEpochs[PhaseLockTrigger.SleepOnset])
        source.nights = listOf(night(0), night(1))
        source.hrFailure = HrNightBuckets.decode("""{"error":"storeReadFailed","nights":[[]]}""", 1).errorOrNull()
        val next = request(coreRevision = 2L)
        val failed = runBlocking(main) { loader.loadLayer(next) }
        assertEquals(CoreStoreError.Storage, failed.nightFailure)
        assertTrue(failed.nights.isEmpty())
        assertTrue(failed.aligned.isEmpty())
        source.hrFailure = null
        val retried = runBlocking(main) { loader.loadLayer(next) }
        assertNull(retried.nightFailure)
        assertEquals(2, retried.nights.size)
        assertEquals(night(0).startTs, retried.nights.maxOf { it.triggerEpochs.getValue(PhaseLockTrigger.SleepOnset) })
        assertEquals(3, source.hrReads.size)
        assertEquals(source.hrReads[1], source.hrReads[2])
        assertTrue(night(0).startTs in source.hrReads.last().second.single())
    }

    @Test
    fun nightBatchRejectsPartialAndMalformedRepliesButAcceptsAnEmptyNight() {
        assertEquals(CoreStoreError.Decode, HrNightBuckets.decode("""{"nights":[[]]}""", 2).errorOrNull())
        assertEquals(CoreStoreError.Decode, HrNightBuckets.decode("""{"nights":[[[0,60]]]}""", 1).errorOrNull())
        val batch = HrNightBuckets.decode("""{"nights":[[],[[900,61.5,56,70]]]}""", 2)
        assertEquals(listOf(emptyList(), listOf(com.noop.core.HrBucket(900, 61.5, 56.0, 70.0))), batch.getOrNull())
    }

    @Test
    fun layerReadsAreBoundedPerNightAndARevisitReadsNothing() = withNamedThreads { main, io, compute ->
        val nights = (0L until 5L).map(::night)
        val source = FakeSource(nights, width)
        val loader = TrendsExplorerLoader(source, io, compute)

        val first = runBlocking(main) { loader.loadLayer(request()) }
        assertEquals(setOf("fake-io"), source.threads)
        assertEquals(5, first.nights.size)
        assertEquals(PhaseLockTrigger.entries.toSet(), first.aligned.keys)
        val expected = alignNights(first.nights, PhaseLockTrigger.SleepOnset)
        val aligned = first.view(PhaseLockTrigger.SleepOnset).result
        assertEquals(expected.validNightCount, aligned.validNightCount)
        assertEquals(expected.latestNadirRelMin, aligned.latestNadirRelMin)
        assertTrue("the loader's aligned curve is the one the screen used to compute", expected.latestCurve.contentEquals(aligned.latestCurve))

        val (strapId, windows) = source.hrReads.single()
        assertEquals("strap", strapId)
        assertEquals(nights.map { (it.startTs - AlignedNightsRules.LEAD_SEC)..(it.endTs + 3_600L) }, windows)
        // G3: one windowed dose read; the window covers the overlay's first day and every night's caffeine lookback.
        val doses = source.doseReads.single()
        assertTrue(doses.first <= nights.minOf { it.startTs } - AlignedNightsRules.CAFFEINE_LOOKBACK_SEC)
        assertTrue(doses.first > Long.MIN_VALUE && doses.last >= anchor.plusDays(1).atStartOfDay(zone).toEpochSecond())
        assertEquals(anchor.minusDays(5) to anchor.minusDays(1), source.mealReads.single())

        // The same request again (a tab revisit): nothing is read at all.
        assertSame(first, runBlocking(main) { loader.loadLayer(request()) })
        assertEquals(1, source.nightReads)

        // A new core revision re-lists the nights, but complete nights, unchanged doses and food days stay cached.
        val second = runBlocking(main) { loader.loadLayer(request(coreRevision = 2L)) }
        assertEquals(2, source.nightReads)
        assertEquals(1, source.hrReads.size)
        assertEquals(1, source.doseReads.size)
        assertEquals(1, source.mealReads.size)
        assertEquals(first.nights, second.nights)

        // Negative controls: each revision invalidates exactly its own read.
        runBlocking(main) { loader.loadLayer(request(coreRevision = 2L, biohack = 2L)) }
        assertEquals(2, source.doseReads.size)
        assertEquals(1, source.mealReads.size)
        runBlocking(main) { loader.loadLayer(request(coreRevision = 2L, biohack = 2L, food = 2L)) }
        assertEquals(2, source.mealReads.size)
        assertEquals(1, source.hrReads.size)
    }

    @Test
    fun aNightStillFillingIsReadAgainWhenTheCoreRevisionMoves() = withNamedThreads { main, io, compute ->
        val source = FakeSource(listOf(night(0)), width, hrShortfallSec = 4L * 3_600L)
        val loader = TrendsExplorerLoader(source, io, compute)
        runBlocking(main) { loader.loadLayer(request(coreRevision = 1L)) }
        runBlocking(main) { loader.loadLayer(request(coreRevision = 1L, food = 9L)) }
        assertEquals("same revision: the partial night is not re-read", 1, source.hrReads.size)
        source.hrShortfallSec = 0L
        val filled = runBlocking(main) { loader.loadLayer(request(coreRevision = 2L)) }
        assertEquals(2, source.hrReads.size)
        assertTrue(filled.nights.single().hrSamples.maxOf { it.first } >= night(0).endTs - 2L * width)
        runBlocking(main) { loader.loadLayer(request(coreRevision = 3L)) }
        assertEquals("a night whose heart rate reaches wake is settled", 2, source.hrReads.size)
        assertNotEquals(0, filled.view(PhaseLockTrigger.SleepOnset).result.validNightCount)
    }

    @Test
    fun explorerComposableHoldsNoAnalysisAndKeysOnNoLambda() = withNamedThreads { _, io, compute ->
        val loader = TrendsExplorerLoader(FakeSource(emptyList(), width), io, compute)
        val rows = dailyRows()
        var activeAnchor by mutableStateOf(anchor)
        var selectedWindow by mutableStateOf(SpacetimeTrendWindow.D90)
        var selectedMetric by mutableStateOf(GooseMetricKey.Hrv)
        var callbackGeneration by mutableIntStateOf(0)
        var openedClicks by mutableIntStateOf(0)

        val holdD90Gate = CompletableDeferred<Unit>()
        val holdStaleGate = CompletableDeferred<Unit>()
        val gatedAnalysisStarts = AtomicInteger(0)

        compose.setContent {
            GooseTheme {
                val cbGen = callbackGeneration
                // Fresh non-equal callback lambda allocated on every callbackGeneration tick.
                val onOpenCallback: (GooseMetricKey) -> Unit = { _ -> openedClicks += (cbGen + 1) }
                val analysisKey = remember(rows, activeAnchor, selectedWindow, zone) {
                    TrendsAnalysisKey(rows, activeAnchor, selectedWindow, emptyList(), zone)
                }
                var loadedAnalysis by remember(analysisKey) { mutableStateOf(loader.cachedAnalysis(analysisKey)) }
                LaunchedEffect(loader, analysisKey) {
                    gatedAnalysisStarts.incrementAndGet()
                    if (analysisKey.anchor == anchor && analysisKey.window == SpacetimeTrendWindow.D90 && !holdD90Gate.isCompleted) {
                        holdD90Gate.await()
                    }
                    if (analysisKey.anchor == anchor.minusDays(1L) && !holdStaleGate.isCompleted) {
                        holdStaleGate.await()
                    }
                    loadedAnalysis = loader.analyse(analysisKey)
                }

                Column {
                    val active = loadedAnalysis
                    if (active == null) {
                        Text("Loading ${selectedMetric.shortLabel} (${selectedWindow.days}d)")
                    } else {
                        val lane = active.lanes.first { it.metric == selectedMetric }
                        val latestVal = lane.values.lastOrNull()?.toInt()?.toString() ?: "—"
                        Text(
                            "${selectedMetric.shortLabel} · ${active.axis.size}d · $latestVal",
                            modifier = Modifier
                                .testTag("active_trend_summary")
                                .clickable { onOpenCallback(selectedMetric) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // While D90 read is held deterministic, recomposing with a new callback identity must NOT launch a second analysis!
        compose.onNodeWithText("Loading HRV (90d)").assertIsDisplayed()
        assertEquals(1, gatedAnalysisStarts.get())

        compose.runOnIdle { callbackGeneration = 1 }
        compose.waitForIdle()
        assertEquals("Changing only an unrelated callback identity must never restart analysis", 1, gatedAnalysisStarts.get())

        // Release D90 read -> single loaded result renders and updated callback works.
        fun awaitSummary(text: String) {
            val summary = hasTestTag("active_trend_summary") and hasText(text)
            compose.waitUntil(5_000L) { compose.onAllNodes(summary).fetchSemanticsNodes().size == 1 }
            compose.onNode(summary).assertIsDisplayed()
        }
        holdD90Gate.complete(Unit)
        // Anchor row i = 89 has HRV 72 + 1 and RHR 52 + 1.
        awaitSummary("HRV · 90d · 73")
        assertEquals(1, loader.analysisRuns.get())

        // Recompose again with another new callback lambda while D90 selection is unchanged -> 0 new analysis runs!
        compose.runOnIdle { callbackGeneration = 2 }
        compose.waitForIdle()
        assertEquals(1, loader.analysisRuns.get())
        compose.onNodeWithTag("active_trend_summary").performClick()
        compose.waitForIdle()
        assertEquals("Latest callback lambda must be invoked without triggering analysis", 3, openedClicks)

        // Negative control: start an older HRV/90d read held on holdStaleGate, switch to RestingHr + D21 BEFORE releasing
        // the older read, then release holdStaleGate and verify the stale result cannot overwrite Resting HR · 21d.
        compose.runOnIdle {
            activeAnchor = anchor.minusDays(1L)
            selectedMetric = GooseMetricKey.Hrv
            selectedWindow = SpacetimeTrendWindow.D90
        }
        compose.waitForIdle()
        compose.onNodeWithText("Loading HRV (90d)").assertIsDisplayed()

        compose.runOnIdle {
            activeAnchor = anchor
            selectedMetric = GooseMetricKey.RestingHr
            selectedWindow = SpacetimeTrendWindow.D21
        }

        awaitSummary("RHR · 21d · 53")
        holdStaleGate.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("RHR · 21d · 53").assertIsDisplayed()
        assertEquals(3, gatedAnalysisStarts.get())
        assertEquals(2, loader.analysisRuns.get())
    }
}
