package com.noop.sample

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownScheduler
import com.noop.alarm.WindDownStore
import com.noop.ble.WhoopConnectionService
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreBackup
import com.noop.core.CoreBiohack
import com.noop.data.BackupSync
import com.noop.data.DataBackup
import com.noop.data.GoldenFixtureBoot
import com.noop.food.FoodDataPrefs
import com.noop.ingest.HealthConnectImporter
import com.noop.notif.DoseDueNotifier
import com.noop.notif.DoseNoticeReach
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.gooseRouteMayOpen
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DueDose
import com.noop.widget.WidgetSnapshotStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * What belongs to the whole app and not to one process: alarms, notices, the strap's service, widgets, the health store and
 * backups. The sample's process stops before each. Here it has the phone's own context, which refuses nothing, so a function
 * that forgets to ask breaks this, and [SampleContext] does not cover for it.
 *
 * The files, the settings and the doses are not here. They need the real core in a process of its own, on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SampleStaysInsideTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @After
    fun leave() {
        GoldenFixtureBoot.processNameOverride = null
        WidgetSnapshotStore.resetPlacementCacheForTest()
    }

    private fun inTheSample(act: () -> Unit) {
        GoldenFixtureBoot.processNameOverride = app.packageName + SampleContext.PROCESS_SUFFIX
        try {
            act()
        } finally {
            GoldenFixtureBoot.processNameOverride = null
        }
    }

    private fun due(scheduleId: String): DueDose {
        val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
        return DueDose(
            suggestion = PkScheduledDoseSuggestion(
                scheduleId, spec.id, spec.name, 0, "200 mg daily", DoseQuantity(200.0, DoseUnit.MG),
                Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, "Due 08:00",
            ),
            spec = spec, slotKey = "sched:$scheduleId:2027-01-15", dueAtSec = 1_800_000_000L,
            phase = CoreBiohack.DueSlotPhase.DUE, alreadyLogged = false,
        )
    }

    @Test
    fun `the alarms of the user stay as they are`() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val wake = SmartAlarmStore.from(app)
        wake.enabled = true
        wake.targetMinutes = 420
        val nudge = WindDownStore.from(app)
        SmartAlarmScheduler.arm(app, wake)
        WindDownScheduler.schedule(app, nudge, wakeMinutes = 420)
        fun armed() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
            .map { it.triggerAtMs to shadowOf(it.operation).savedIntent.action }
        val before = armed()
        assertTrue("the wake alarm and the nudge are set", before.size >= 2)

        inTheSample {
            WindDownScheduler.schedule(app, nudge, wakeMinutes = 300)
            WindDownScheduler.cancel(app)
            assertNull(SmartAlarmScheduler.arm(app, wake))
            SmartAlarmScheduler.cancel(app, wake)
        }

        assertEquals(before, armed())
    }

    /** A reminder of the sample would have the request code of the real one, and put its own dose into the real Taken button. */
    @Test
    @Config(shadows = [com.noop.widget.WidgetLaunchShadow::class])
    fun `the reminder of the user still takes the dose of the user`() {
        val manager = app.getSystemService(NotificationManager::class.java)
        fun taken() = shadowOf(manager).getNotification("dose-due", 4260)?.actions?.first()?.actionIntent
            ?.let { shadowOf(it).savedIntent.getStringExtra("scheduleId") }
        DoseLoopPrefs.setReminders(app, true)
        DoseLoopPrefs.setHideCompoundNames(app, false)
        DoseLoopPrefs.setNotifiedSlots(app, null)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due("mine"))))
        assertEquals("mine", taken())

        inTheSample {
            DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due("sample"))))
            DoseDueNotifier.clear(app)
        }

        assertEquals("mine", taken())
    }

    /** Every camera and microphone page asks for the permission first, and every lookup online asks [FoodDataPrefs]. */
    @Test
    fun `the sample sees nothing, hears nothing and looks nothing up online`() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FoodDataPrefs(app).mode = FoodDataPrefs.ONLINE
        FoodDataPrefs(app).unknownBarcodesOnline = true
        assertEquals("the user allowed it", PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.CAMERA))

        val sample = SampleContext.of(app)
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            assertEquals(permission, PERMISSION_DENIED, ContextCompat.checkSelfPermission(sample, permission))
            assertEquals(permission, PERMISSION_DENIED, sample.checkSelfPermission(permission))
        }
        inTheSample {
            assertEquals(FoodDataPrefs.NONE, FoodDataPrefs(app).mode)
            assertFalse(FoodDataPrefs(app).unknownBarcodesOnline)
        }
        assertEquals("the setting of the user stays", FoodDataPrefs.ONLINE, FoodDataPrefs(app).mode)
    }

    /** Refusing after the file is open is too late: an empty one is deleted then, and a backup is read. */
    @Test
    fun `a file of the user is refused before it is opened`() {
        val chosen = Uri.parse("content://documents/mine.noopbak")
        var wasOpened = false
        shadowOf(app.contentResolver).registerInputStream(chosen, object : InputStream() {
            override fun read(): Int = (-1).also { wasOpened = true }
            override fun close() {
                wasOpened = true
            }
        })

        inTheSample {
            assertEquals(CoreBackup.Result.Failed(CoreBackup.EXPORT_IN_SAMPLE), CoreBackup.export(app, chosen))
            val refused = assertThrows(IOException::class.java) { DataBackup.exportTo(app, chosen) }
            assertEquals(CoreBackup.EXPORT_IN_SAMPLE, refused.message)
            assertEquals(CoreBackup.Result.Failed(CoreBackup.RESTORE_IN_SAMPLE), CoreBackup.import(app, chosen))
            assertEquals(DataBackup.ImportResult.Failed(CoreBackup.RESTORE_IN_SAMPLE), DataBackup.importFrom(app, chosen))
            assertNull(CoreBackup.dosesLeftOutOf(app, chosen))
        }

        assertFalse(wasOpened)
    }

    /** A log can be exported there, and a report about the phone shared. */
    @Test
    fun `no way in the sample leads to Diagnostics`() {
        assertTrue(gooseRouteMayOpen(sampleActive = false, route = GooseRoute.Diagnostics))
        inTheSample {
            val router = GooseRouter(initialEpochDay = 0L)
            assertFalse(router.push(GooseRoute.Diagnostics))
            assertTrue(router.stack.isEmpty())
        }
    }

    @Test
    fun `no way in the sample leads to the backup page`() {
        assertTrue(gooseRouteMayOpen(sampleActive = false, route = GooseRoute.LocalBackupExport))
        inTheSample {
            var said = 0
            val router = GooseRouter(initialEpochDay = 0L)
            assertFalse(router.push(GooseRoute.LocalBackupExport, onBlockedInSample = { said++ }))
            assertTrue(router.stack.isEmpty())
            assertEquals("the strip answers the tap", 1, said)
            assertTrue(router.push(GooseRoute.Settings))
        }
    }

    @Test
    fun `the strap service, the widgets, the health store and the backups are out of reach`() = inTheSample {
        val phone = shadowOf(app)
        while (phone.nextStoppedService != null) Unit
        WhoopConnectionService.stop(app)
        assertNull("the service holds the strap of the user", phone.nextStoppedService)

        WidgetSnapshotStore.placementProbeOverride = { true }
        assertFalse(WidgetSnapshotStore.hasAnyPlacedWidget(app))

        assertEquals(HealthConnectClient.SDK_UNAVAILABLE, HealthConnectImporter.sdkStatus(app))
        assertEquals("Settings asked the phone, and that ended the sample", DoseNoticeReach.NotInSample, DoseDueNotifier.reach(app))

        val written = ByteArrayOutputStream()
        assertEquals(CoreBackup.Result.Failed(CoreBackup.EXPORT_IN_SAMPLE), CoreBackup.export(app, written))
        assertEquals(0, written.size())
        assertEquals(
            DataBackup.ImportResult.Failed(CoreBackup.RESTORE_IN_SAMPLE),
            BackupSync.restoreFrom(app, Uri.EMPTY, importer = { _, _, _ -> error("a restore ran in the sample") }),
        )
    }
}
