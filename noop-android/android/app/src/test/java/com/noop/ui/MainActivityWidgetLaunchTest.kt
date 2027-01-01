package com.noop.ui

import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.noop.prefs.NoopPrefs
import com.noop.widget.GooseWidgetDeepLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise the framework's root decision at creation, before even an unlocked host can render. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ArrivalTestApplication::class)
class MainActivityWidgetLaunchTest {
    private val app get() = RuntimeEnvironment.getApplication() as ArrivalTestApplication
    private val generation get() = app.writerAdmission.currentGeneration()

    private fun tap(uri: String, issued: Long = generation) = GooseWidgetDeepLinks.intent(app, uri, issued)
    private fun persisted() = GooseDeepLinkBus(SavedStateHandle()).apply {
        attach(app.noBackupFilesDir, app.writerAdmission)
    }

    @Test fun newHostAboveSampleFinishesBeforeLiveEntryAndLeavesTheRootQueueAlone() {
        NoopPrefs.setAppLock(app, false)
        val root = persisted()
        root.accept(tap(GooseWidgetDeepLinks.recovery))
        val pending = root.pending.value.single()
        val issued = generation
        val log = GooseWidgetDeepLinks.LOG_DOSE
        val body = GooseWidgetDeepLinks.doseDue("fixture")
        val legacy = Intent(Intent.ACTION_VIEW, Uri.parse(log), app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("generation", issued)
            .addCategory("com.noop.widget.source.$issued")
        val direct = Intent(Intent.ACTION_VIEW, Uri.parse(log), app, MainActivity::class.java)
        for (launch in listOf(tap(body), tap(log), tap(body, issued - 1), legacy, direct)) {
            val controller = Robolectric.buildActivity(MainActivity::class.java, launch)
            val activity = controller.get()
            shadowOf(activity).setIsTaskRoot(false)
            controller.create()
            try {
                assertTrue(activity.isFinishing)
                assertTrue("The host must stop before initializing the live lock", activity.appLock.locked)
                assertEquals(0, checkNotNull(activity.findViewById<ViewGroup>(android.R.id.content)).childCount)
                assertNull(shadowOf(activity).nextStartedActivity)
                // Even another tap delivered while finish is pending must not attach or queue.
                controller.newIntent(tap(log))
                assertTrue(ViewModelProvider(activity)[GooseDeepLinkBus::class.java].pending.value.isEmpty())
                assertEquals(listOf(pending), persisted().pending.value)
                assertEquals(issued, generation)
            } finally {
                controller.destroy()
            }
        }
    }

    private fun lockedHost(launch: Intent, root: Boolean = true) =
        Robolectric.buildActivity(MainActivity::class.java, launch).apply {
            val activity = get()
            shadowOf(activity).setIsTaskRoot(root)
            NoopPrefs.setAppLock(activity, true)
            shadowOf(checkNotNull(activity.getSystemService(KeyguardManager::class.java))).setIsDeviceSecure(true)
            create()
            assertFalse(activity.isFinishing)
            assertTrue(activity.appLock.locked)
        }

    @Test fun coldWidgetRootQueuesBehindUnlockAndWarmLogStillUsesTheOriginalHost() {
        val controller = lockedHost(tap(GooseWidgetDeepLinks.substances))
        try {
            val activity = controller.get()
            val bus = ViewModelProvider(activity)[GooseDeepLinkBus::class.java]
            assertFalse(bus.unlocked.value)
            val body = bus.pending.value.single()
            assertTrue(bus.peek(body) is GooseLinkAction.DockTarget)
            assertEquals(Intent.ACTION_MAIN, activity.intent.action)
            controller.newIntent(tap(GooseWidgetDeepLinks.LOG_DOSE, generation - 1))
            assertEquals(listOf(body), bus.pending.value)
            controller.newIntent(tap(GooseWidgetDeepLinks.LOG_DOSE))
            assertEquals(2, bus.pending.value.size)
            assertEquals(body, bus.pending.value.first())
            assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Dose), bus.peek(bus.pending.value.last()))
            assertFalse(bus.unlocked.value)
            assertFalse(activity.isFinishing)
            assertEquals(Intent.ACTION_MAIN, activity.intent.action)
        } finally {
            controller.destroy()
        }
    }

    @Test fun recentsDoesNotReplayTheRootWidgetAndLauncherAliasesRemainOrdinaryStarts() {
        val history = tap(GooseWidgetDeepLinks.LOG_DOSE).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val controller = lockedHost(history)
        try {
            assertTrue(persisted().pending.value.isEmpty())
        } finally {
            controller.destroy()
        }
        for (alias in listOf("com.noop.IconDefault", "com.noop.IconNavy")) {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(app, alias)
            val host = lockedHost(launcher, root = false)
            try {
                assertEquals(Intent.ACTION_MAIN, host.get().intent.action)
                assertTrue(persisted().pending.value.isEmpty())
            } finally {
                host.destroy()
            }
        }
    }
}
