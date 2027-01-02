package com.noop.ui.goose


import com.noop.ui.device.SamsungBackgroundSettings
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SamsungBackgroundSettingsTest {
    @Test fun absentDeviceCareOpensThisAppsDetails() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            SamsungBackgroundSettings.open(activity)
            val launched = shadowOf(activity).nextStartedActivity
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched.action)
            assertEquals("package:" + activity.packageName, launched.dataString)
        } finally {
            controller.pause().stop().destroy()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun samsungOnlyAndExportedTarget() {
        assertTrue(SamsungBackgroundSettings.visible("sAmSuNg"))
        assertFalse(SamsungBackgroundSettings.visible("Google"))
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        val resolved = SamsungBackgroundSettings.target(fallback) { true }
        assertEquals("com.samsung.android.lool", resolved.`package`)
        assertEquals(2, resolved.getIntExtra("activity_type", -1))
        assertSame(fallback, SamsungBackgroundSettings.target(fallback) { false })
    }
}
