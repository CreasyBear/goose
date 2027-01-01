package com.noop.widget

import android.app.Application
import android.app.Instrumentation
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.os.UserHandle
import android.widget.RemoteViews
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.analytics.DaytimeStress
import com.noop.core.CoreRuntime
import com.noop.core.CoreStress
import com.noop.data.DailyMetric
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.WildcardType
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/**
 * The stress widget's two blank states, and the gate that stops it staying blank.
 *
 * The curve used to be scored ONLY by `AppViewModel`, which runs while the app is open, while the BLE
 * service, the widget's actual heartbeat, pushed heart rate without ever scoring stress. `load` drops
 * any curve that is not today's, so the widget reset to a bare dash every midnight and nothing refilled
 * it until the app happened to be opened during waking hours. For anyone who uses the widget INSTEAD of
 * opening the app it read as permanently broken.
 *
 * The service now scores too, throttled, because its collector runs at the live heart-rate rate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    application = Application::class,
    shadows = [WidgetLaunchShadow::class, StressWidgetBackgroundScoringTest.PlacedWidgetShadow::class],
)
class StressWidgetBackgroundScoringTest {
    @get:Rule val viewModels = ViewModelStoreRule()

    private val interval = 15L * 60L * 1000L

    class ScopedWidgetTestApplication : TestBleApplication() {
        override fun getApplicationContext(): Context = this
    }

    @Implements(AppWidgetManager::class)
    class PlacedWidgetShadow {
        companion object {
            @Volatile var installedReceivers: List<ComponentName> = emptyList()
            @Volatile var placedIdsByReceiver: Map<ComponentName, IntArray> = emptyMap()

            fun reset() {
                installedReceivers = emptyList()
                placedIdsByReceiver = emptyMap()
            }

            @JvmStatic
            @Implementation
            fun getInstance(context: Context): AppWidgetManager =
                Shadow.newInstanceOf(AppWidgetManager::class.java)
        }

        private fun infoFor(provider: ComponentName): AppWidgetProviderInfo =
            AppWidgetProviderInfo().apply { this.provider = provider }

        @Implementation
        fun getAppWidgetIds(provider: ComponentName): IntArray =
            placedIdsByReceiver[provider] ?: IntArray(0)

        @Implementation
        fun getInstalledProviders(): List<AppWidgetProviderInfo> =
            installedReceivers.map(::infoFor)

        @Implementation
        fun getInstalledProvidersForProfile(profile: UserHandle?): List<AppWidgetProviderInfo> =
            getInstalledProviders()

        @Implementation
        fun getInstalledProvidersForPackage(packageName: String?, profile: UserHandle?): List<AppWidgetProviderInfo> =
            installedReceivers
                .filter { packageName == null || it.packageName == packageName }
                .map(::infoFor)

        @Implementation
        fun updateAppWidget(appWidgetId: Int, views: RemoteViews?) = Unit

        @Implementation
        fun updateAppWidget(appWidgetIds: IntArray?, views: RemoteViews?) = Unit
    }

    @Before
    fun setUp() {
        PlacedWidgetShadow.reset()
        WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
        StressWidgetProducer.resetForTest()
    }

    @After
    fun tearDown() {
        PlacedWidgetShadow.reset()
        WidgetLaunchShadow.snapshot = WidgetLaunchShadow.ready
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
        StressWidgetProducer.resetForTest()
        CoreRuntime.resetScopeForTest()
    }

    private fun buildInMemoryWhoopRepository(
        dailyRowsProvider: () -> List<DailyMetric>,
        hrSampleCountProvider: () -> Int,
        nowSecProvider: () -> Long,
        fingerprintQueries: AtomicInteger,
    ): WhoopRepository {
        val activeRow = PairedDeviceRow(
            id = "my-whoop",
            brand = "WHOOP",
            model = "5.0",
            nickname = "Synthetic Strap",
            sourceKind = "strap",
            capabilities = "hr",
            status = "active",
            addedAt = 0L,
            lastSeenAt = 0L,
        )
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "SyntheticWhoopDao"
                "pairedDevices" -> listOf(activeRow)
                "activeDeviceId" -> activeRow.id
                "pairedDevice" -> activeRow.takeIf { it.id == args?.firstOrNull() }
                "countHrInWindow" -> {
                    fingerprintQueries.incrementAndGet()
                    hrSampleCountProvider()
                }
                "maxHrTsInWindow" -> {
                    fingerprintQueries.incrementAndGet()
                    nowSecProvider() - 60L
                }
                "dailyMetricsRange" -> {
                    val sourceId = args?.firstOrNull() as? String
                    if (sourceId == WhoopRepository.WHOOP_SOURCE) dailyRowsProvider() else emptyList<DailyMetric>()
                }
                else -> defaultDaoReturnValue(method)
            }
        } as WhoopDao
        return WhoopRepository(dao)
    }

    private fun defaultDaoReturnValue(method: java.lang.reflect.Method): Any? {
        val params = method.parameterTypes
        if (params.lastOrNull() == Continuation::class.java) {
            val genericCont = method.genericParameterTypes.last() as? ParameterizedType
            val arg = genericCont?.actualTypeArguments?.firstOrNull()
            val unwrapped = (arg as? WildcardType)?.lowerBounds?.firstOrNull() ?: arg
            val raw = (unwrapped as? ParameterizedType)?.rawType as? Class<*> ?: (unwrapped as? Class<*>)
            return when {
                raw == null -> null
                List::class.java.isAssignableFrom(raw) -> emptyList<Any>()
                raw == java.lang.Boolean::class.java -> false
                raw == java.lang.Integer::class.java -> 0
                raw == java.lang.Long::class.java -> 0L
                raw == String::class.java -> ""
                raw == Unit::class.java -> Unit
                else -> null
            }
        }
        val ret = method.returnType
        return when {
            Flow::class.java.isAssignableFrom(ret) -> flowOf(emptyList<Any>())
            List::class.java.isAssignableFrom(ret) -> emptyList<Any>()
            ret == java.lang.Boolean.TYPE -> false
            ret == java.lang.Integer.TYPE -> 0
            ret == java.lang.Long.TYPE -> 0L
            ret == String::class.java -> ""
            ret == Void.TYPE -> Unit
            else -> null
        }
    }

    @Test
    fun foregroundProducerChecksPlacementBeforeScoring() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(ScopedWidgetTestApplication::class.java, host) as ScopedWidgetTestApplication
        NoopPrefs.of(app).edit().clear().commit()
        val widgetPrefs = app.getSharedPreferences("noop_widget", Context.MODE_PRIVATE)
        widgetPrefs.edit().clear().commit()

        val standardReceiver = ComponentName(app, NoopWidgetReceiver::class.java)
        val compactReceiver = ComponentName(app, NoopCompactWidgetReceiver::class.java)
        val hrReceiver = ComponentName(app, HrWidgetReceiver::class.java)
        val stressReceiver = ComponentName(app, StressWidgetReceiver::class.java)
        PlacedWidgetShadow.installedReceivers = listOf(standardReceiver, compactReceiver, hrReceiver, stressReceiver)

        val reading = GooseSessionClocks.current().capture()
        val logicalDayIso = reading.logicalDay.toString()
        val fingerprintQueries = AtomicInteger(0)
        val scoreCalls = AtomicInteger(0)
        var hrSampleCount = 150
        var currentDailyRows = listOf(
            DailyMetric(
                deviceId = WhoopRepository.WHOOP_SOURCE,
                day = logicalDayIso,
                totalSleepMin = 450.0,
                restingHr = 51,
                avgHrv = 68.0,
            ),
        )

        val fakeRepo = buildInMemoryWhoopRepository(
            dailyRowsProvider = { currentDailyRows },
            hrSampleCountProvider = { hrSampleCount },
            nowSecProvider = { System.currentTimeMillis() / 1_000L },
            fingerprintQueries = fingerprintQueries,
        )
        NoopApplication::class.java.getDeclaredField("repository\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(fakeRepo))
        }

        StressWidgetProducer.scoreToday = { personalBaseline ->
            scoreCalls.incrementAndGet()
            val point = DaytimeStress.HourPoint(
                hour = 11,
                startTs = (System.currentTimeMillis() / 1_000L) - 600L,
                level = 1.8,
                meanHr = 73.0,
                rmssd = 39.0,
            )
            CoreStress.Day(
                result = DaytimeStress.Result(
                    hours = listOf(point),
                    sustainedHigh = false,
                    sustainedRun = 0,
                    dayMean = 1.8,
                    peak = point,
                ),
                usesPersonalBaseline = personalBaseline,
            )
        }

        val revisionBumps = AtomicInteger(0)
        val applyHandle = Snapshot.registerApplyObserver { written, _ ->
            if (WidgetRevision.value in written) revisionBumps.incrementAndGet()
        }

        fun offeredPushes(): Long {
            val snap = WidgetTelemetry.snapshot(System.currentTimeMillis())
            return snap.pushesAdmitted + snap.pushesGated
        }

        fun awaitSummaryPush(
            vm: AppViewModel,
            expectedRhr: Int,
            minOfferedPushes: Long,
            minRevisionBumps: Int,
        ) {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (vm.today.value?.restingHr == expectedRhr &&
                    offeredPushes() >= minOfferedPushes &&
                    revisionBumps.get() >= minRevisionBumps &&
                    widgetPrefs.getString("scoreDay", null) == logicalDayIso
                ) {
                    return
                }
                Thread.sleep(15L)
            }
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "Timed out waiting for foreground widget push (todayRhr=${vm.today.value?.restingHr}/$expectedRhr, " +
                    "offered=${offeredPushes()}/$minOfferedPushes, bumps=${revisionBumps.get()}/$minRevisionBumps, " +
                    "scoreDay=${widgetPrefs.getString("scoreDay", null)})",
                vm.today.value?.restingHr == expectedRhr &&
                    offeredPushes() >= minOfferedPushes &&
                    revisionBumps.get() >= minRevisionBumps &&
                    widgetPrefs.getString("scoreDay", null) == logicalDayIso,
            )
        }

        try {
            // 1. Unplaced Stress widget (only 2x2 standard widget placed): foreground summary pushes snapshot but skips stress scoring.
            PlacedWidgetShadow.placedIdsByReceiver = mapOf(standardReceiver to intArrayOf(101))
            WidgetSnapshotStore.invalidatePlacementCache()
            assertEquals(false, runBlocking { WidgetSnapshotStore.stressWidgetPlacement(app) })
            assertFalse(runBlocking { WidgetSnapshotStore.hasStressWidget(app) })

            val vm = ViewModelProvider(
                viewModels.newStore(),
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
                },
            )[AppViewModel::class.java]

            awaitSummaryPush(vm = vm, expectedRhr = 51, minOfferedPushes = 2L, minRevisionBumps = 1)
            assertEquals("Unplaced stress widget must skip foreground stress scoring", 0, scoreCalls.get())
            assertEquals("Unplaced stress widget must skip HR union fingerprint queries", 0, fingerprintQueries.get())
            assertFalse("Unplaced stress widget push must omit stressDay", widgetPrefs.contains("stressDay"))
            assertTrue(WidgetSnapshotStore.load(app).stressSeries.isEmpty())

            // 2. Place Stress widget on the home screen: foreground summary scores today's curve and publishes it to the widget store.
            PlacedWidgetShadow.placedIdsByReceiver = mapOf(
                standardReceiver to intArrayOf(101),
                stressReceiver to intArrayOf(202),
            )
            WidgetSnapshotStore.invalidatePlacementCache()
            PushGate.resetForTest()
            RenderedGate.resetForTest()
            assertTrue(runBlocking { WidgetSnapshotStore.hasStressWidget(app) })

            val offeredBeforePlaced = offeredPushes()
            val bumpsBeforePlaced = revisionBumps.get()
            currentDailyRows = listOf(currentDailyRows.single().copy(restingHr = 52, totalSleepMin = 460.0))
            CoreRuntime.noteDataChanged()

            awaitSummaryPush(
                vm = vm,
                expectedRhr = 52,
                minOfferedPushes = offeredBeforePlaced + 1L,
                minRevisionBumps = bumpsBeforePlaced + 1,
            )
            assertEquals("Placed stress widget must run foreground stress scoring once", 1, scoreCalls.get())
            assertTrue("Placed stress widget must query HR union fingerprint", fingerprintQueries.get() > 0)
            assertTrue("Placed stress widget push must persist stressDay", widgetPrefs.contains("stressDay"))
            assertEquals(listOf(1.8), WidgetSnapshotStore.load(app).stressSeries.map { it.level })

            // 3. Remove Stress widget and advance HR union witness: foreground summary pushes again without re-scoring stress.
            val fingerprintQueriesAfterPlaced = fingerprintQueries.get()
            PlacedWidgetShadow.placedIdsByReceiver = mapOf(standardReceiver to intArrayOf(101))
            WidgetSnapshotStore.invalidatePlacementCache()
            PushGate.resetForTest()
            RenderedGate.resetForTest()
            assertFalse(runBlocking { WidgetSnapshotStore.hasStressWidget(app) })

            val offeredBeforeRemoved = offeredPushes()
            val bumpsBeforeRemoved = revisionBumps.get()
            hrSampleCount = 260
            currentDailyRows = listOf(currentDailyRows.single().copy(restingHr = 53, totalSleepMin = 470.0))
            CoreRuntime.noteDataChanged()

            awaitSummaryPush(
                vm = vm,
                expectedRhr = 53,
                minOfferedPushes = offeredBeforeRemoved + 1L,
                minRevisionBumps = bumpsBeforeRemoved + 1,
            )
            assertEquals("Unplaced stress widget after removal must skip foreground stress scoring", 1, scoreCalls.get())
            assertEquals(
                "Unplaced stress widget after removal must skip HR union fingerprint queries",
                fingerprintQueriesAfterPlaced,
                fingerprintQueries.get(),
            )
            assertEquals(53, vm.today.value?.restingHr)
        } finally {
            applyHandle.dispose()
            viewModels.clearAll()
            app.onTerminate()
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun theFirstTickAfterLaunchScores() {
        // 0 means "not yet this process". If this were treated as a recent score the widget would stay
        // blank for a whole interval after every launch, which is the state being fixed.
        assertTrue(StressWidgetProducer.shouldRescore(nowMs = 1_700_000_000_000, lastScoreAtMs = 0L, intervalMs = interval))
    }

    @Test
    fun aTickInsideTheIntervalDoesNotRescore() {
        val now = 1_700_000_000_000
        assertFalse(StressWidgetProducer.shouldRescore(now, now - (interval - 1), interval))
        // The collector runs on live heart rate, so this is the common case by a wide margin.
        assertFalse(StressWidgetProducer.shouldRescore(now, now - 1_000, interval))
    }

    @Test
    fun theIntervalBoundaryItselfRescores() {
        val now = 1_700_000_000_000
        assertTrue(StressWidgetProducer.shouldRescore(now, now - interval, interval))
        assertTrue(StressWidgetProducer.shouldRescore(now, now - (interval + 1), interval))
    }

    @Test
    fun theScoredWindowIsSixAmToTenPm() {
        // The window the timeline actually scores. A blank OUTSIDE it is "nothing until morning"; a
        // blank inside it is "no scorable hour yet", and the widget says which.
        assertEquals(6, DaytimeStress.wakingStartHour)
        assertEquals(22, DaytimeStress.wakingEndHour)
        assertTrue(DaytimeStress.isWakingHourOfDay(6))
        assertTrue(DaytimeStress.isWakingHourOfDay(11))
        assertTrue(DaytimeStress.isWakingHourOfDay(21))
        // Both ends are exclusive-at-the-top: 22:00 is already outside.
        assertFalse(DaytimeStress.isWakingHourOfDay(22))
        assertFalse(DaytimeStress.isWakingHourOfDay(5))
    }

    @Test
    fun theHoursBehindTheReportedBlankAreOutsideTheWindow() {
        // The screenshot that prompted this was taken at 01:02, and the log at 11:20 was inside the
        // window. Pinning both keeps the two states distinguishable rather than collapsing into one.
        assertFalse(DaytimeStress.isWakingHourOfDay(1))
        assertFalse(DaytimeStress.isWakingHourOfDay(0))
        assertTrue(DaytimeStress.isWakingHourOfDay(11))
    }

    // #2120: what the stamp becomes once the attempt's outcome is known.

    /**
     * The case the report is about: a placed widget whose read came back null. The stamp rewinds to a
     * short retry floor, so the next emission tries again instead of the widget sitting blank for a
     * full interval while the wearer wonders why opening the app fixes it.
     */
    @Test
    fun `a placed widget whose read failed retries at the short floor`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = true,
            intervalMs = 15L * 60_000L, retryMs = 60_000L,
        )
        assertFalse(StressWidgetProducer.shouldRescore(now, stamp, 15L * 60_000L))
        assertTrue(StressWidgetProducer.shouldRescore(now + 60_000L, stamp, 15L * 60_000L))
    }

    /**
     * No widget placed is not a failure, it is the right answer, so it keeps the full interval. Retrying
     * sooner would re-run the placement check on a collector driven by live heart rate, which is the cost
     * the early stamp exists to avoid.
     */
    @Test
    fun `no widget placed keeps the full interval`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = false, intervalMs = 15L * 60_000L,
        )
        assertEquals(now, stamp)
        assertFalse(StressWidgetProducer.shouldRescore(now + 60_000L, stamp, 15L * 60_000L))
    }

    /**
     * The case the report is really about, and the one an earlier pass of this change left unfixed.
     *
     * The placement check fails closed, so a Glance or binder hiccup returns the same `false` a settled
     * "no widget placed" does. Treating them alike spends the whole interval on a widget that IS placed
     * and IS blank, which is the fifteen minutes the wearer works around by opening the app. A null
     * placement therefore retries at the short floor, exactly as a failed read does.
     */
    @Test
    fun `an unanswered placement check retries rather than spending the interval`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = null,
            intervalMs = 15L * 60_000L, retryMs = 60_000L,
        )
        assertFalse(StressWidgetProducer.shouldRescore(now, stamp, 15L * 60_000L))
        assertTrue(StressWidgetProducer.shouldRescore(now + 60_000L, stamp, 15L * 60_000L))
    }

    /**
     * And the distinction holds in the other direction: a SETTLED no keeps the full interval, so a device
     * with no stress widget does not start re-running the placement check on a hot collector. The two
     * cases used to be one value; this pins that they now behave differently.
     */
    @Test
    fun `a settled no and an unanswered check are told apart`() {
        val now = 1_000_000L
        val settled = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = false, intervalMs = 15L * 60_000L,
        )
        val unknown = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = null, intervalMs = 15L * 60_000L,
        )
        assertEquals(now, settled)
        assertNotEquals(settled, unknown)
    }

    /** A successful score keeps the full interval, which is the unchanged behaviour. */
    @Test
    fun `a produced curve keeps the full interval`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = true, widgetPlaced = true, intervalMs = 15L * 60_000L,
        )
        assertEquals(now, stamp)
        assertFalse(StressWidgetProducer.shouldRescore(now + 60_000L, stamp, 15L * 60_000L))
    }

    /**
     * A retry floor longer than the interval must not rewind INTO the future, which would push the next
     * attempt further out than doing nothing at all.
     */
    @Test
    fun `a retry floor longer than the interval never delays the next attempt`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = false, widgetPlaced = true,
            intervalMs = 60_000L, retryMs = 15L * 60_000L,
        )
        assertEquals(now, stamp)
    }

    /**
     * An unanswered placement check that then SCORES keeps the full interval, like any other success.
     *
     * The caller scores on unknown rather than skipping, because a device whose Glance check fails
     * persistently would otherwise never score at all and the widget would stay blank. Once a curve
     * exists there is nothing to retry, so the outcome, not the placement, decides the stamp.
     */
    @Test
    fun `an unanswered check that still produced a curve keeps the full interval`() {
        val now = 1_000_000L
        val stamp = StressWidgetProducer.stampAfterAttempt(
            nowMs = now, producedCurve = true, widgetPlaced = null, intervalMs = 15L * 60_000L,
        )
        assertEquals(now, stamp)
        assertFalse(StressWidgetProducer.shouldRescore(now + 60_000L, stamp, 15L * 60_000L))
    }
}
