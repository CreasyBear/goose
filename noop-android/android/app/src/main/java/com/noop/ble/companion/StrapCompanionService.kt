package com.noop.ble.companion

import android.companion.DevicePresenceEvent
import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi
import com.noop.NoopApplication
import com.noop.prefs.NoopPrefs

/**
 * System-bound presence service for optional owner-enabled CompanionDeviceManager association
 * (wo-cdm, #106).
 *
 * API 31–35 deliver legacy address callbacks. API 36+ delivers association events.
 */
@RequiresApi(Build.VERSION_CODES.S)
class StrapCompanionService : CompanionDeviceService() {

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onDeviceAppeared(address: String) {
        dispatchLegacyPresence(Build.VERSION.SDK_INT) {
            if (NoopPrefs.companionPresence(this)) (application as? NoopApplication)?.companion?.deviceAppeared(address)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onDeviceDisappeared(address: String) {
        dispatchLegacyPresence(Build.VERSION.SDK_INT) {
            if (NoopPrefs.companionPresence(this)) (application as? NoopApplication)?.companion?.deviceDisappeared()
        }
    }

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (!NoopPrefs.companionPresence(this)) return
        (application as? NoopApplication)?.companion?.presenceEvent(event.associationId, event.event)
    }
}

internal inline fun dispatchLegacyPresence(sdk: Int, deliver: () -> Unit) {
    if (sdk in 31..35) deliver()
}

internal fun dispatchBlePresence(
    associationId: Int,
    kind: Int,
    addressOf: (Int) -> String?,
    appeared: (String) -> Unit,
    disappeared: () -> Unit,
) {
    if (kind != DevicePresenceEvent.EVENT_BLE_APPEARED && kind != DevicePresenceEvent.EVENT_BLE_DISAPPEARED) return
    val address = addressOf(associationId) ?: return
    if (kind == DevicePresenceEvent.EVENT_BLE_APPEARED) appeared(address) else disappeared()
}
