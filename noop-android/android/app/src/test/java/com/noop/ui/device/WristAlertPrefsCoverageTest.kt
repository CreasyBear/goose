package com.noop.ui.device

import android.app.Application
import com.noop.ble.strapBuzzAllowed
import com.noop.prefs.NoopPrefs
import com.noop.ui.NotifPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * H6–H10: every gate the new switches write has a production reader, and every gate that was inert now has a writer.
 * Writers are the two leaf screens; a reader must live in some other main file, so no key is written into the void.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WristAlertPrefsCoverageTest {

    private val mainDir: File = listOf(
        File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"),
        File("noop-android/android/app/src/main/java"),
    ).first { it.isDirectory }

    private val sources: Map<String, String> by lazy {
        mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(mainDir).path to it.readText() }
    }

    /** (screen, writer token in it, reader token another main file must hold, file that defines the reader). */
    private val gates = listOf(
        listOf(WRIST, "NotifPrefs.MASTER", "NotifPrefs.MASTER", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "NotifPrefs.ALL_OTHER", "NotifPrefs.ALL_OTHER", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "NotifPrefs.CALLS_MASTER", "NotifPrefs.CALLS_MASTER", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "NotifPrefs.CALLS_PHONE", "NotifPrefs.CALLS_PHONE", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "NotifPrefs.CALLS_VOIP", "NotifPrefs.CALLS_VOIP", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "NotifPrefs.QUIET", "NotifPrefs.inQuietHours(", "com/noop/ui/NotifPrefs.kt"),
        listOf(WRIST, "InactivityPrefs.ENABLED", "InactivityPrefs.config(", "com/noop/ui/InactivityPrefs.kt"),
        listOf(WRIST, "InactivityPrefs.THRESHOLD_MIN", "InactivityPrefs.config(", "com/noop/ui/InactivityPrefs.kt"),
        listOf(WRIST, "InactivityPrefs.ACTIVE_HOURS_ENABLED", "InactivityPrefs.config(", "com/noop/ui/InactivityPrefs.kt"),
        listOf(WRIST, "BiofeedbackPrefs.setCheckInEnabled", "BiofeedbackPrefs.stressConfig(", "com/noop/ui/BiofeedbackPrefs.kt"),
        listOf(WRIST, "BiofeedbackPrefs.setAutoNudge", "BiofeedbackPrefs.stressConfig(", "com/noop/ui/BiofeedbackPrefs.kt"),
        // The battery forecast lives under Battery alerts on the Strap Hub (§2.4).
        listOf(HUB, "viewModel::setBatteryAlertsEnabled", "NoopPrefs.batteryAlerts(", "com/noop/prefs/NoopPrefs.kt"),
        listOf(HUB, "viewModel::setPredictiveBatteryAlertsEnabled", "NoopPrefs.predictiveBatteryAlerts(", "com/noop/prefs/NoopPrefs.kt"),
    )

    @Test fun everyWristAlertSwitchWritesAGateThatProductionReads() {
        for ((screenPath, writer, reader, definer) in gates) {
            assertTrue("$screenPath must write $writer", writer in sources.getValue(screenPath))
            val readers = sources.filterKeys { it != screenPath && it != definer }.filterValues { reader in it }.keys
            assertTrue("$writer is written but nothing reads $reader", readers.isNotEmpty())
        }
    }

    /** §2.2: Wrist alerts owns every strap buzz and nothing else; the phone prompt, voice cues, cycle and battery moved. */
    @Test fun wristAlertsHoldsOnlyStrapBuzzes() {
        val screen = sources.getValue(WRIST)
        for (moved in listOf("BiofeedbackPrefs.setQuietHoursEnabled", "WorkoutVoicePrefs", "setCycleTrackingEnabled", "setPredictiveBatteryAlertsEnabled")) {
            assertFalse("$moved belongs on its own page, not Wrist alerts", moved in screen)
        }
    }

    /** A3: every strap-buzz sender in WhoopLiveEffects reads Wrist alerts' MASTER and the strap quiet hours. */
    @Test fun everyStrapBuzzReaderChecksMasterAndQuietHours() {
        val effects = sources.getValue("com/noop/ble/WhoopLiveEffects.kt")
        val senders = Regex("""internal fun WhoopClientAssembly\.(\w+)\(\)""").findAll(effects).map { m ->
            val body = effects.substring(m.range.last, effects.indexOf("\n}\n", m.range.last))
            m.groupValues[1] to body
        }.filter { (_, body) -> "buzz(" in body }.toList()
        assertEquals(setOf("maybeBuzzInactivity", "maybeNudgeStress"), senders.map { it.first }.toSet())
        for ((name, body) in senders) {
            assertTrue("$name must gate on MASTER and QUIET", "strapBuzzAllowed(" in body || "InactivityPrefs.config(" in body)
        }
        val gate = effects.substringAfter("fun strapBuzzAllowed(").substringBefore("\n\n")
        assertTrue("InactivityPrefs.config(" in gate && "notificationsMasterOn" in gate && "quietHoursEnabled" in gate)
        val config = sources.getValue("com/noop/ui/InactivityPrefs.kt").substringAfter("fun config(").substringBefore("\n\n")
        assertTrue("NotifPrefs.MASTER" in config && "NotifPrefs.QUIET" in config)
    }

    @Test fun theStrapBuzzGateFollowsMasterAndQuietHours() {
        val ctx = RuntimeEnvironment.getApplication()
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, false)
        assertFalse(strapBuzzAllowed(ctx))
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, true)
        assertTrue(strapBuzzAllowed(ctx))
        NotifPrefs.setBool(ctx, NotifPrefs.QUIET, true)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_START, 0)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_END, 24 * 60)
        assertFalse("a quiet time covering the whole day silences the stress nudge too", strapBuzzAllowed(ctx))
    }

    /**
     * R5-02 B7: the two phone-side buzz senders outside WhoopLiveEffects (app notifications, calls) read Wrist alerts'
     * MASTER and the quiet hours before every strap buzz they send.
     */
    @Test fun theNotificationListenerAndCallControllerCheckMasterAndQuietHoursBeforeEveryBuzz() {
        fun functionBefore(src: String, at: Int) = src.substring(src.lastIndexOf("fun ", at), at)
        val listener = sources.getValue("com/noop/notif/NoopNotificationListener.kt")
        val buzzes = Regex("""\bble\.buzz\(""").findAll(listener).map { it.range.first }.toList()
        assertTrue("the listener buzzes the strap", buzzes.isNotEmpty())
        for (at in buzzes) {
            val path = functionBefore(listener, at)
            assertTrue("listener buzz at $at must check MASTER", "NotifPrefs.getBool(ctx, NotifPrefs.MASTER, false)" in path)
            assertTrue("listener buzz at $at must check the quiet hours", "NotifPrefs.inQuietHours(ctx)" in path)
        }
        val calls = sources.getValue("com/noop/notif/CallAlertController.kt")
        val delivery = calls.substringAfter("private fun deliveryAllowed(").substringBefore("\n    }\n")
        assertTrue("NotifPrefs.getBool(context, NotifPrefs.MASTER, false)" in delivery && "NotifPrefs.inQuietHours(context)" in delivery)
        val callBuzz = calls.indexOf("ble.buzz(")
        assertTrue("the call buzz sits behind deliveryAllowed", "if (!deliveryAllowed(context))" in functionBefore(calls, callBuzz))
    }

    /** R5-02 B5: the in-app stress check-in follows only its own switch; Auto nudge and the strap gate decide the buzz alone. */
    @Test fun theStressCheckInCardIsDecoupledFromTheStrapBuzz() {
        val base = com.noop.analytics.StressOnsetDetector.Config(enabled = true, autoNudge = false)
        assertEquals(com.noop.ble.StressNudgeTargets(card = true, buzz = false), com.noop.ble.stressNudgeTargets(base, strapAllowed = true))
        assertEquals(com.noop.ble.StressNudgeTargets(card = true, buzz = false), com.noop.ble.stressNudgeTargets(base.copy(autoNudge = true), strapAllowed = false))
        assertEquals(com.noop.ble.StressNudgeTargets(card = true, buzz = true), com.noop.ble.stressNudgeTargets(base.copy(autoNudge = true), strapAllowed = true))
        assertEquals(com.noop.ble.StressNudgeTargets(card = false, buzz = false), com.noop.ble.stressNudgeTargets(base.copy(enabled = false, autoNudge = true), true))
        // The engine runs for the card even with Auto nudge off; its quiet hours (the Stress page's) still apply.
        val engine = com.noop.ble.checkInEngineConfig(base.copy(quietHoursEnabled = true))
        assertTrue(engine.autoNudge && engine.enabled && engine.quietHoursEnabled)
        val effects = sources.getValue("com/noop/ble/WhoopLiveEffects.kt")
        val body = effects.substringAfter("fun WhoopClientAssembly.maybeNudgeStress()").substringBefore("\n}\n")
        assertTrue("the hook asks only for the check-in before reading", "if (!config.enabled) return" in body)
        assertTrue("config = checkInEngineConfig(config)" in body && "if (targets.buzz)" in body && "if (targets.card)" in body)
        assertTrue("the check-in quiet hours live on the Stress page",
            "BiofeedbackPrefs.setQuietHoursEnabled" in sources.getValue("com/noop/ui/recovery/StressScreen.kt"))
    }

    @Test fun theMasterSaysItsStateInWords() {
        assertEquals("Off · nothing buzzes", wristAlertsMasterSubtitle(master = false, strapBonded = true))
        assertEquals("On · no strap connected · buzzes start when it connects", wristAlertsMasterSubtitle(true, false))
        assertEquals("Every strap buzz on this page. Off silences all of them.", wristAlertsMasterSubtitle(true, true))
    }

    @Test fun napDetectionHasItsSwitchOnTheNapsPage() {
        assertTrue("viewModel::setNapDetectionEnabled" in sources.getValue("com/noop/ui/sleep/SleepNapsPage.kt"))
        assertTrue(sources.values.any { "NapPrefs.config(" in it })
    }

    @Test fun theDeadFertileReminderIsGone() {
        assertFalse(sources.containsKey("com/noop/notif/FertileReminder.kt"))
    }

    @Test fun thePredictiveBatterySwitchIsNoLongerInert() {
        val ctx = RuntimeEnvironment.getApplication()
        assertTrue("default stays on, as it was when collapsed", NoopPrefs.predictiveBatteryAlerts(ctx))
        NoopPrefs.setPredictiveBatteryAlerts(ctx, false)
        assertFalse(NoopPrefs.predictiveBatteryAlerts(ctx))
        NoopPrefs.setPredictiveBatteryAlerts(ctx, true)
        NoopPrefs.setBatteryAlerts(ctx, false)
        assertEquals("the forecast stays under the battery alerts switch", false, NoopPrefs.predictiveBatteryAlerts(ctx))
    }

    private companion object {
        const val WRIST = "com/noop/ui/device/SettingsWristAlerts.kt"
        const val HUB = "com/noop/ui/device/StrapHubScreen.kt"
    }

    @Test fun inactivityCadenceStaysInItsRange() {
        assertEquals(30, stepInactivity(30, -15))
        assertEquals(60, stepInactivity(45, 15))
        assertEquals(120, stepInactivity(120, 15))
    }
}
