package com.noop.domain

import com.noop.ble.SourceIdentity
import com.noop.data.PairedDeviceRow

/**
 * What the Live Console should read out, given which device is active.
 */
object LiveConsoleReadout {

    fun activeIsWhoop(devices: List<PairedDeviceRow>, activeId: String?): Boolean {
        if (activeId == null) return true
        val active = devices.firstOrNull { it.id == activeId } ?: return true
        return SourceIdentity.isWhoop(active)
    }

    fun batteryPercent(activeIsWhoop: Boolean, whoopPct: Double?, ringPct: Int?): Int? =
        if (activeIsWhoop) whoopPct?.let { Math.round(it).toInt() } else ringPct
}
