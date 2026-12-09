package com.noop.ingest

import android.app.Application
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.ingest.HealthExportLedger.Backoff
import com.noop.ingest.HealthExportLedger.ErrorKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy

/** REAL-NOOPBAK A6: a failed export is classified and backs off instead of retrying on every sync. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HealthExportBackoffTest {

    private val now = 1_796_000_000_000L

    @Test
    fun `failures are classified as permission, invalid, quota or transient`() {
        assertEquals(ErrorKind.PERMISSION, HealthExportLedger.classify(SecurityException("not granted")))
        assertEquals(ErrorKind.INVALID, HealthExportLedger.classify(IllegalArgumentException("value out of range")))
        // The SDK raises Health Connect's rate-limit code as a plain IllegalStateException carrying the text.
        assertEquals(ErrorKind.QUOTA, HealthExportLedger.classify(IllegalStateException("API call quota exceeded")))
        assertEquals(ErrorKind.QUOTA, HealthExportLedger.classify(RuntimeException("wrapped", IllegalStateException("Rate limit exceeded"))))
        assertEquals(ErrorKind.TRANSIENT, HealthExportLedger.classify(IOException("binder died")))
        assertEquals(ErrorKind.TRANSIENT, HealthExportLedger.classify(IllegalStateException()))
    }

    @Test
    fun `retryable failures double the wait up to the cap`() {
        var b = Backoff()
        val waits = (1..12).map {
            b = HealthExportLedger.nextBackoff(b, listOf(ErrorKind.TRANSIENT), now)
            b.untilMs - now
        }
        assertEquals(HealthExportLedger.TRANSIENT_BACKOFF_BASE_MS, waits[0])
        assertEquals(2 * HealthExportLedger.TRANSIENT_BACKOFF_BASE_MS, waits[1])
        assertEquals(4 * HealthExportLedger.TRANSIENT_BACKOFF_BASE_MS, waits[2])
        assertTrue(waits.zipWithNext().all { (a, c) -> c >= a })
        assertEquals(HealthExportLedger.MAX_BACKOFF_MS, waits.last())

        val quota = HealthExportLedger.nextBackoff(Backoff(), listOf(ErrorKind.TRANSIENT, ErrorKind.QUOTA), now)
        assertEquals(HealthExportLedger.QUOTA_BACKOFF_BASE_MS, quota.untilMs - now)
    }

    @Test
    fun `success or a permission-only failure clears the backoff`() {
        val backingOff = Backoff(failures = 4, untilMs = now + 60_000)
        assertEquals(Backoff(), HealthExportLedger.nextBackoff(backingOff, emptyList(), now))
        assertEquals(Backoff(), HealthExportLedger.nextBackoff(backingOff, listOf(ErrorKind.PERMISSION), now))
    }

    @Test
    fun `one invalid payload never holds the other exports back`() {
        assertEquals(Backoff(), HealthExportLedger.nextBackoff(Backoff(), listOf(ErrorKind.INVALID, ErrorKind.PERMISSION), now))
        // Beside a real transient failure it still backs off, from the transient base.
        val mixed = HealthExportLedger.nextBackoff(Backoff(), listOf(ErrorKind.INVALID, ErrorKind.TRANSIENT), now)
        assertEquals(HealthExportLedger.TRANSIENT_BACKOFF_BASE_MS, mixed.untilMs - now)
    }

    @Test
    fun `an export is held off only until the wait ends, and a clock jump cannot hold it forever`() {
        val b = HealthExportLedger.nextBackoff(Backoff(), listOf(ErrorKind.QUOTA), now)
        assertTrue(b.deferred(now))
        assertTrue(b.deferred(b.untilMs - 1))
        assertFalse(b.deferred(b.untilMs))
        // The clock moved back a day: the wait is longer than any real backoff, so it no longer holds.
        assertFalse(b.deferred(now - 24L * 3600_000L))
    }

    @Test
    fun `a routine write during a backoff returns not ok without touching Health Connect or the database`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val until = System.currentTimeMillis() + 60 * 60_000L
        HealthExportLedger.saveBackoff(context, Backoff(failures = 3, untilMs = until))
        val untouchable = WhoopRepository(
            Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, m, _ ->
                if (m.declaringClass == Any::class.java) null else throw AssertionError("a deferred export read ${m.name}")
            } as WhoopDao,
        )

        val r = HealthConnectWriter.write(context, untouchable, "my-whoop")

        assertFalse(r.ok)
        assertEquals("REMOTE_ERROR", r.statusCode)
        assertEquals(until, r.deferredUntilMs)
        // The backoff itself is left as it was: deferring is not another failure.
        assertEquals(Backoff(3, until), HealthExportLedger.loadBackoff(context))
    }
}
