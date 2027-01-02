package com.noop.ble

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * T2-1 verification for [WhoopBleClient]:
 * 1. Production `strapLogArchive` is configured with `asyncFlush = true`.
 * 2. `_logRevision` performs zero emissions when no collector is subscribed and throttles
 *    bursts to max 4 Hz (250 ms) with a trailing coalesced emission when a collector exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrapLogRevisionThrottleTest {

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun logRevisionSkipsWhenUncollectedAndCoalescesAt4HzWhenCollected() = runTest {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        var nowMs = 1_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { nowMs }

        // Trigger lazy archive init and confirm production uses asyncFlush = true.
        client.externalLog("line-0-uncollected")
        assertTrue("production strapLogArchive must use asyncFlush=true", client.assembly.strapLog.strapLogArchive.asyncFlush)

        // Zero collectors -> zero _logRevision emissions across bursts.
        val beforeUncollected = client.logRevision.value
        repeat(20) { i ->
            nowMs += 10L
            client.externalLog("burst-uncollected-$i")
        }
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals("uncollected logRevision must not emit", beforeUncollected, client.logRevision.value)

        // With an active collector -> immediate leading bump, burst coalesced within 250ms,
        // and trailing bump once 250ms elapses.
        val observed = mutableListOf<Long>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            client.logRevision.collect { observed += it }
        }
        try {
            observed.clear()
            nowMs = 5_000L
            client.externalLog("collected-1")
            assertEquals("first line in window emits immediately", 1, observed.size)

            // 10 more lines within 50ms -> coalesced into a single scheduled trailing bump.
            repeat(10) { i ->
                nowMs += 5L
                client.externalLog("collected-burst-$i")
            }
            assertEquals("burst within 250ms must not emit per line", 1, observed.size)

            // Advance 250ms -> trailing coalesced emission fires once.
            nowMs += LOG_REVISION_MIN_INTERVAL_MS
            ShadowLooper.idleMainLooper(LOG_REVISION_MIN_INTERVAL_MS, TimeUnit.MILLISECONDS)
            assertEquals("trailing coalesced emission must fire after 250ms", 2, observed.size)
        } finally {
            job.cancel()
        }
    }
}
