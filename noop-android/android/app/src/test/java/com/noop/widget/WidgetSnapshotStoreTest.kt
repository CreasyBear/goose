package com.noop.widget

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T2-4 verification: [WidgetSnapshotStore.push] exits immediately BEFORE `save()` (SharedPrefs
 * writes) and BEFORE Glance Binder IPCs when zero widgets are placed, caches placement across
 * 1 Hz / 60s ticks, invalidates on widget receiver `onEnabled`/`onDisabled`, and self-heals after
 * [WidgetPlacementCache.FALLBACK_TTL_MS].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
class WidgetSnapshotStoreTest {

    private fun app(): Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
        app().getSharedPreferences("noop_widget", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        WidgetSnapshotStore.resetPlacementCacheForTest()
        PushGate.resetForTest()
        RenderedGate.resetForTest()
        WidgetTelemetry.resetForTest()
    }

    @Test
    fun pushSkipsSharedPrefsWriteAndCachesZeroWidgetPlacement() = runBlocking {
        val ctx = app()
        var nowMs = 10_000L
        WidgetPlacementCache.clockMs = { nowMs }
        var probes = 0
        WidgetSnapshotStore.placementProbeOverride = {
            probes += 1
            false
        }

        val snap1 = WidgetSnapshot(recoveryPct = 82, heartRate = 62, connected = true, updatedAtMs = 1_700_000_000_000L)
        val snap2 = snap1.copy(heartRate = 64, updatedAtMs = 1_700_000_060_000L)
        val snap3 = snap1.copy(recoveryPct = 85, updatedAtMs = 1_700_000_120_000L)

        WidgetSnapshotStore.push(ctx, snap1)
        WidgetSnapshotStore.push(ctx, snap2)
        WidgetSnapshotStore.push(ctx, snap3)

        assertEquals("zero-widget check must be cached across subsequent pushes", 1, probes)
        val prefs = ctx.getSharedPreferences("noop_widget", Context.MODE_PRIVATE)
        assertTrue("SharedPrefs must never be written when zero widgets are placed", prefs.all.isEmpty())
        val telemetry = WidgetTelemetry.snapshot(1_700_000_120_000L)
        assertEquals(0L, telemetry.pushesAdmitted)
        assertEquals(0L, telemetry.pushesGated)
    }

    @Test
    fun widgetReceiversInvalidateCacheAndFallbackTtlReprobes() = runBlocking {
        val ctx = app()
        var nowMs = 1_000L
        WidgetPlacementCache.clockMs = { nowMs }
        var placed = false
        var probes = 0
        WidgetSnapshotStore.placementProbeOverride = {
            probes += 1
            placed
        }

        // Initial zero-widget check caches false.
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(1, probes)

        // Each widget receiver's onEnabled/onDisabled invalidates the cache.
        NoopWidgetReceiver().onEnabled(ctx)
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(2, probes)

        NoopCompactWidgetReceiver().onDisabled(ctx)
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(3, probes)

        HrWidgetReceiver().onEnabled(ctx)
        placed = true
        assertTrue(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(4, probes)

        // When a widget IS placed, push() persists the snapshot to SharedPreferences.
        val snap = WidgetSnapshot(recoveryPct = 91, heartRate = 58, connected = true, updatedAtMs = 1_700_000_000_000L)
        WidgetSnapshotStore.push(ctx, snap)
        val prefs = ctx.getSharedPreferences("noop_widget", Context.MODE_PRIVATE)
        assertEquals(91, prefs.getInt("recovery", -1))
        assertEquals(58, prefs.getInt("hr", -1))

        // Removing widget + advancing past FALLBACK_TTL_MS triggers periodic fallback re-probe.
        placed = false
        StressWidgetReceiver().onDisabled(ctx)
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(5, probes)

        nowMs += WidgetPlacementCache.FALLBACK_TTL_MS - 1L
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals("cache must still hold 1ms before TTL expiry", 5, probes)

        nowMs += 1L
        placed = true
        assertTrue("cache must re-probe once FALLBACK_TTL_MS elapses", WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(6, probes)
    }

    /** L2 regression: placementProbeOverride returning null exercises fail-open (true, uncached)
     *  without falling through to AppWidgetManager. */
    @Test
    fun placementProbeNullFailsOpenWithoutCaching() {
        val ctx = app()
        var probes = 0
        WidgetSnapshotStore.placementProbeOverride = {
            probes += 1
            null
        }
        assertTrue("null probe must fail open to true", WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertTrue("null probe must remain uncached and re-probe next call", WidgetSnapshotStore.hasAnyPlacedWidget(ctx))
        assertEquals(2, probes)
    }
}
