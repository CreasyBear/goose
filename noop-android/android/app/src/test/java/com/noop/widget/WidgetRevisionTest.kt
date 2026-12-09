package com.noop.widget

import android.app.Application
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * D16: the snapshot, coach and goals widgets read their store inside `provideContent` through [WidgetRevision], so a
 * push recomposes a running session; and the coach brief redraws nothing when no coach widget is placed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WidgetRevisionTest {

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
        val dir = listOf("src/main/java/com/noop/widget", "app/src/main/java/com/noop/widget").map(::File).first { it.isDirectory }
        for (file in listOf("NoopGlanceWidget.kt", "NoopCompactGlanceWidget.kt", "HrGlanceWidget.kt", "StressGlanceWidget.kt", "CoachBriefGlanceWidget.kt", "GoalsGlanceWidget.kt")) {
            val src = File(dir, file).readText()
            val provide = src.indexOf("provideContent {")
            assertTrue("$file must read through WidgetRevision", src.indexOf("WidgetRevision.read") > provide && provide > 0)
            val before = src.substring(src.indexOf("override suspend fun provideGlance"), provide)
            assertFalse("$file reads its store before provideContent", before.contains("WidgetSnapshotStore.load") || before.contains("getString("))
        }
        val snapshot = File(dir, "WidgetSnapshot.kt").readText()
        assertTrue("a push bumps before it redraws", snapshot.indexOf("WidgetRevision.bump()") in 1 until snapshot.indexOf("NoopGlanceWidget().updateAll"))
    }

    @Test
    fun `the coach brief redraws nothing with no coach widget placed`() = runBlocking {
        val before = WidgetRevision.value.intValue
        assertFalse(CoachBriefGlanceWidget.refreshIfPlaced(RuntimeEnvironment.getApplication()))
        assertTrue("no wasted recomposition either", WidgetRevision.value.intValue == before)
        val ui = listOf("src/main/java/com/noop/ui", "app/src/main/java/com/noop/ui").map(::File).first { it.isDirectory }
        val scheduler = File(ui, "CoachBriefScheduler.kt").readText()
        assertTrue(scheduler.contains("CoachBriefGlanceWidget.refreshIfPlaced("))
        assertFalse("the scheduler must not redraw unconditionally", scheduler.contains("updateAll("))
    }

    /** D17: one metric word map, owned by the Goals page. */
    @Test
    fun `the goals widget uses the goals word maps`() {
        val dir = listOf("src/main/java/com/noop/widget", "app/src/main/java/com/noop/widget").map(::File).first { it.isDirectory }
        val src = File(dir, "GoalsGlanceWidget.kt").readText()
        assertTrue(src.contains("GoalsWords.metricRes("))
        assertFalse("no private copy of the metric map", src.contains("R.string.forge_goals_m_workouts"))
    }
}
