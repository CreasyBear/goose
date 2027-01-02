package com.noop.stability

import android.app.Application
import android.os.Build
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.CrashLog
import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CrashLoopGuardTest {

    @Test
    fun `two crashes within 60s stays normal`() {
        val first = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = 10_000L)
        assertFalse(first.enterSafeMode)
        assertEquals(listOf(10_000L), first.retainedTimestampsMs)

        val second = CrashLoopGuard.recordCrash(first.retainedTimestampsMs, nowMs = 35_000L)
        assertFalse(second)
    }

    @Test
    fun `three crashes within or at 60s triggers Safe Mode`() {
        val t0 = 1_000_000L
        val e1 = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = t0)
        val e2 = CrashLoopGuard.evaluateCrash(e1.retainedTimestampsMs, nowMs = t0 + 30_000L)
        assertFalse(e2.enterSafeMode)

        // Exact 60_000ms boundary is inclusive -> enters Safe Mode.
        val triggered = CrashLoopGuard.recordCrash(e2.retainedTimestampsMs, nowMs = t0 + 60_000L)
        assertTrue(triggered)
    }

    @Test
    fun `three crashes spread over more than 60s stays normal`() {
        val t0 = 1_000_000L
        val e1 = CrashLoopGuard.evaluateCrash(emptyList(), nowMs = t0)
        val e2 = CrashLoopGuard.evaluateCrash(e1.retainedTimestampsMs, nowMs = t0 + 35_000L)
        // t0 is 60_001ms old -> evicted from the 60s window, leaving only 2 crashes.
        val e3 = CrashLoopGuard.evaluateCrash(e2.retainedTimestampsMs, nowMs = t0 + 60_001L)
        assertFalse(e3.enterSafeMode)
        assertEquals(listOf(t0 + 35_000L, t0 + 60_001L), e3.retainedTimestampsMs)
    }

    @Test
    fun `CrashCapture prefs persist Safe Mode and clearSafeMode resets cleanly`() {
        val ctx = RuntimeEnvironment.getApplication()
        CrashCapture.clearSafeMode(ctx)
        assertFalse(CrashCapture.isSafeMode(ctx))

        assertFalse(CrashCapture.recordCrashAt(ctx, nowMs = 100_000L))
        assertFalse(CrashCapture.recordCrashAt(ctx, nowMs = 120_000L))
        assertFalse(CrashCapture.isSafeMode(ctx))

        assertTrue(CrashCapture.recordCrashAt(ctx, nowMs = 145_000L))
        assertTrue(CrashCapture.isSafeMode(ctx))
        assertEquals(3, CrashCapture.recentCrashTimestampsMs(ctx).size)

        CrashCapture.clearSafeMode(ctx)
        assertFalse(CrashCapture.isSafeMode(ctx))
        assertTrue(CrashCapture.recentCrashTimestampsMs(ctx).isEmpty())
    }

    @Test
    fun `the last crash keeps its time after Safe mode and goes with its time when it is cleared`() {
        val ctx = RuntimeEnvironment.getApplication()
        val file = File(ctx.filesDir, "last_crash.txt")
        CrashCapture.clear(ctx)
        assertEquals(CrashLog.None, CrashCapture.read(ctx))

        repeat(3) {
            CrashCapture.begin(ctx, IllegalStateException("no"), threadName = "main", atMs = 100_000L + it).publish()
            CrashCapture.recordCrashAt(ctx, nowMs = 100_000L + it)
        }
        CrashCapture.clearSafeMode(ctx)
        assertEquals(100_002L, CrashCapture.lastCrashMs(ctx))

        // As an older build wrote it.
        file.writeText("java.lang.IllegalStateException: no")
        assertEquals(CrashLog.Text("java.lang.IllegalStateException: no"), CrashCapture.read(ctx))

        file.writeText("")
        assertEquals(CrashLog.Unreadable, CrashCapture.read(ctx))

        assertTrue(CrashCapture.clear(ctx))
        assertEquals(CrashLog.None, CrashCapture.read(ctx))
        assertNull(CrashCapture.lastCrashMs(ctx))
    }

    /** Two threads can crash at once. Each writes a file of its own, and the one that began last stays, whichever is ready first. */
    @Test
    fun `of two crashes at once the newest whole one stays`() {
        val ctx = RuntimeEnvironment.getApplication()
        CrashCapture.clear(ctx)
        // One from before, when the clock stood ahead.
        CrashCapture.begin(ctx, IllegalStateException("goose-zero"), threadName = "a", atMs = 300_000L).publish()

        val first = CrashCapture.begin(ctx, IllegalStateException("goose-one"), threadName = "a", atMs = 100_000L)
        val second = CrashCapture.begin(ctx, IllegalStateException("goose-two"), threadName = "b", atMs = 100_001L)
        assertTrue(CrashCapture.lastCrash(ctx).orEmpty().contains("goose-zero"))
        second.publish()
        assertEquals(100_001L, CrashCapture.lastCrashMs(ctx))
        first.publish()
        assertEquals(100_001L, CrashCapture.lastCrashMs(ctx))
        assertTrue(CrashCapture.lastCrash(ctx).orEmpty().contains("goose-two"))
        assertFalse(CrashCapture.lastCrash(ctx).orEmpty().contains("goose-one"))

        // One that Goose ended in the middle of leaves the whole one where it is, and goes with Clear.
        val cut = File(ctx.filesDir, "last_crash.txt.99.new")
        cut.writeText("goose-crash-2 100002 99")
        assertTrue(CrashCapture.lastCrash(ctx).orEmpty().contains("goose-two"))
        assertTrue(CrashCapture.clear(ctx))
        assertFalse(cut.exists())
        assertEquals(CrashLog.None, CrashCapture.read(ctx))
    }

    @Test
    fun `what an error said is on this phone and not in what leaves it`() {
        val ctx = RuntimeEnvironment.getApplication()
        val said = "no export for Anna Smith\n\tat com.noop.Anna.Smith(Anna.kt:60)\nCaused by: Anna.Smith"
        CrashCapture.begin(ctx, IllegalStateException(said), threadName = "OkHttp https://example.org/anna", atMs = 100_000L).publish()
        assertTrue(CrashCapture.lastCrash(ctx).orEmpty().contains(said))

        val shared = CrashCapture.forSharing(ctx).orEmpty()
        // All that stands above the errors, in its order: when it was, which build and which phone.
        assertEquals(
            listOf(
                "when:   ${Date(100_000L)}",
                "app:    ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${ctx.packageName}",
                "os:     Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                "device: ${Build.MANUFACTURER} ${Build.MODEL}",
                "What each error said is left out, because it can hold personal details.",
                "java.lang.IllegalStateException",
            ),
            shared.lines().take(6),
        )
        assertFalse(shared.contains("thread:"))
        assertTrue(shared.contains(CrashLoopGuardTest::class.java.name))
        assertFalse(shared.contains("Anna", ignoreCase = true))

        // An older build wrote one text, with the words in it.
        File(ctx.filesDir, "last_crash.txt").writeText("java.lang.IllegalStateException: Anna Smith")
        assertNull(CrashCapture.forSharing(ctx))
        CrashCapture.clear(ctx)
    }
}
