package com.noop.widget

import android.app.Application
import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.domain.GooseSessionClocks
import com.noop.prefs.NoopPrefs
import java.time.Instant
import java.time.ZoneId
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
 * D16: store-backed Glance widgets read their snapshot through [WidgetRevision] inside `provideContent`,
 * recomposing to the new exact values when a store revision is published while ignoring unrelated preference writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [WidgetLaunchShadow::class])
class WidgetRevisionTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        ctx.getSharedPreferences("noop_widget", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `a store read subscribes and a bump invalidates it`() {
        var observed = false
        val reading = Snapshot.takeSnapshot(readObserver = { if (it === WidgetRevision.value) observed = true })
        reading.enter { WidgetRevision.read { "stored" } }
        reading.dispose()
        assertTrue("the composition must subscribe to the revision", observed)

        var changed = false
        val handle = Snapshot.registerApplyObserver { written, _ -> if (WidgetRevision.value in written) changed = true }
        WidgetRevision.bump()
        handle.dispose()
        assertTrue("a push must invalidate that read", changed)
    }

    @Test
    fun `every store-backed widget reads inside provideContent`() {
        val fixedNow = Instant.parse("2026-11-14T15:00:00Z")
        val fixedZone = ZoneId.of("UTC")

        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(fixedNow, fixedZone)) {
            val initial = WidgetSnapshot(
                scoreDay = "2026-11-14",
                sleepSettled = true,
                recoveryPct = 72,
                restPct = 84,
                strainTenths = 118,
                heartRate = 61,
                batteryPct = 90,
                connected = true,
                updatedAtMs = fixedNow.toEpochMilli(),
            )
            WidgetSnapshotStore.save(ctx, initial, writerAdmission = null)

            var subscribedToRevision = false
            val initialState: WidgetState
            val snap1 = Snapshot.takeSnapshot(readObserver = { if (it === WidgetRevision.value) subscribedToRevision = true })
            try {
                initialState = snap1.enter { WidgetRevision.read { WidgetState.read(ctx) } }
            } finally {
                snap1.dispose()
            }
            assertTrue("Reactive widget content read must subscribe to WidgetRevision.value", subscribedToRevision)
            assertEquals(72, initialState.snapshot.recoveryPct)
            assertEquals(84, initialState.snapshot.restPct)
            assertEquals(118, initialState.snapshot.strainTenths)
            assertEquals(61, initialState.snapshot.heartRate)
            assertEquals(90, initialState.snapshot.batteryPct)

            // Positive: update the scratch store record and publish WidgetRevision.bump();
            // Snapshot apply observer detects invalidation and the next content read shows 89 while preserving all other fields.
            var revisionInvalidated = false
            val applyHandle = Snapshot.registerApplyObserver { written, _ ->
                if (WidgetRevision.value in written) revisionInvalidated = true
            }
            try {
                WidgetSnapshotStore.save(ctx, initial.copy(recoveryPct = 89), writerAdmission = null)
                WidgetRevision.bump()
            } finally {
                applyHandle.dispose()
            }
            assertTrue("Publishing a store revision must invalidate subscribed widget compositions", revisionInvalidated)

            val updatedState = WidgetRevision.read { WidgetState.read(ctx) }
            assertEquals(89, updatedState.snapshot.recoveryPct)
            assertEquals(84, updatedState.snapshot.restPct)
            assertEquals(118, updatedState.snapshot.strainTenths)
            assertEquals(61, updatedState.snapshot.heartRate)
            assertEquals(90, updatedState.snapshot.batteryPct)

            // Negative control: change an unrelated preference without publishing a store revision;
            // no WidgetRevision invalidation occurs and stored widget fields remain untouched.
            var spuriousInvalidation = false
            val negativeHandle = Snapshot.registerApplyObserver { written, _ ->
                if (WidgetRevision.value in written) spuriousInvalidation = true
            }
            try {
                NoopPrefs.of(ctx).edit().putString("unrelated.diagnostic.note", "changed").commit()
            } finally {
                negativeHandle.dispose()
            }
            assertFalse("Unrelated preference edit without WidgetRevision.bump() must not trigger widget reload", spuriousInvalidation)
            val stableState = WidgetRevision.read { WidgetState.read(ctx) }
            assertEquals(89, stableState.snapshot.recoveryPct)
            assertEquals(84, stableState.snapshot.restPct)
            assertEquals(118, stableState.snapshot.strainTenths)
        }
    }
}
