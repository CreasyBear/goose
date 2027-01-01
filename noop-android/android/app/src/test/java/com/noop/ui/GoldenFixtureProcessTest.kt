package com.noop.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import com.noop.NoopApplication
import com.noop.data.GoldenFixtureBoot
import com.noop.data.GoldenFixtureLoader
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The application as the `:golden_fixture` process creates it: the process name is set before anything runs. */
class GoldenFixtureProcessApplication : NoopApplication() {
    override fun attachBaseContext(base: Context) {
        GoldenFixtureBoot.processNameOverride = "${base.packageName}${GoldenFixtureBoot.PROCESS_SUFFIX}"
        super.attachBaseContext(base)
    }
}

/**
 * Gate 1 R3 P0-2, Android: a fixture boot builds **0** Bluetooth clients, **0** repositories, **0** Room databases and
 * **0** WorkManagers — proved on a real `NoopApplication` that ran `onCreate` in a fixture process and then mounted all
 * six fixtures through the real fixture activity, not by reading the order of lines in a source file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = GoldenFixtureProcessApplication::class)
class GoldenFixtureProcessTest {
    private val app: NoopApplication get() = ApplicationProvider.getApplicationContext()

    @After
    fun forgetTheProcessName() {
        GoldenFixtureBoot.processNameOverride = null
    }

    /**
     * The fixture activities are built with `Robolectric.buildActivity`, not a Compose test rule, so nothing drains the main
     * looper after `destroy()`. Compose's process-wide `AndroidUiDispatcher.Main` is then left with a trampoline and a frame
     * dispatch scheduled (the global-snapshot apply collector queued on it), Robolectric drops that message when it resets
     * the looper, and the dispatcher never runs again in this sandbox: every later Compose test that writes global state
     * never goes idle (`AppNotIdleException`). Apply and drain before the test ends.
     */
    @After
    fun drainComposeDispatcher() {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun fixturePath(id: String): String {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return File(dir, "spec/golden-snapshots/$id.json").absolutePath
    }

    private fun assertNothingStarted() {
        assertFalse("Bluetooth client built", app.isBleInitialized())
        assertFalse("repository (and its Room database) built", app.isRepositoryBuilt())
        assertFalse("WorkManager configured", app.workManagerConfigured)
        assertFalse("Core, StorePort, schedulers or the Bluetooth environment started", app.fullStartupRan)
    }

    @Test
    fun aFixtureBootOfAllSixFixturesStartsNoBluetoothRoomRepositoryOrWorkManager() {
        assertTrue(app.isGoldenFixtureProcess)
        assertNothingStarted()
        for (id in GoldenFixtureLoader.fixtureIds) {
            val intent = Intent(app, GoldenFixtureActivity::class.java)
                .putExtra(GoldenFixtureLoader.INTENT_EXTRA, fixturePath(id))
            val controller = Robolectric.buildActivity(GoldenFixtureActivity::class.java, intent).setup()
            try {
                assertFalse("$id: the fixture activity finished instead of rendering", controller.get().isFinishing)
                assertNothingStarted()
            } finally {
                controller.pause().stop().destroy()
            }
        }
        assertNothingStarted()
    }

    @Test
    fun aFixtureProcessRefusesEveryStoreRadioAndScheduler() {
        // Anything that reaches for one fails loud rather than quietly opening it.
        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { app.workManagerConfiguration }
        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { app.repository }
        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { app.ble }
        assertThrows(GoldenFixtureBoot.FixtureProcessRefusal::class.java) { app.deviceRegistry }
        assertNothingStarted()
    }

    /** A normal process gets WorkManager on demand, from the default configuration: the gate is the fixture process. */
    @Test
    fun aNormalProcessStartsWorkManagerOnDemand() {
        GoldenFixtureBoot.processNameOverride = null
        val normal = NoopApplication()
        assertFalse(normal.isGoldenFixtureProcess)
        assertNotNull(normal.workManagerConfiguration)
        assertTrue(normal.workManagerConfigured)
    }

    /** The merged manifest this build runs: no WorkManager initializer, and the fixture door in its own process. */
    @Test
    fun theMergedManifestStartsNoWorkManagerAndIsolatesTheFixtureDoor() {
        val pm = app.packageManager
        val startup = pm.getProviderInfo(
            ComponentName(app, "androidx.startup.InitializationProvider"), PackageManager.GET_META_DATA,
        )
        val initializers = startup.metaData?.keySet().orEmpty()
        assertFalse("androidx.work.WorkManagerInitializer is merged", "androidx.work.WorkManagerInitializer" in initializers)
        assertFalse("androidx.emoji2.text.EmojiCompatInitializer" in initializers)
        val door = pm.getActivityInfo(ComponentName(app, GoldenFixtureActivity::class.java), 0)
        assertNotNull(door.processName)
        assertEquals("${app.packageName}${GoldenFixtureBoot.PROCESS_SUFFIX}", door.processName)
    }
}
