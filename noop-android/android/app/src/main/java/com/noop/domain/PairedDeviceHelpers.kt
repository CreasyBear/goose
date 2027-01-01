package com.noop.domain

import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.data.WhoopLiveCapabilities

internal fun displayName(device: PairedDeviceRow): String {
    device.nickname?.takeIf { it.isNotBlank() }?.let { return it }
    return if (device.model.contains(device.brand, ignoreCase = true)) device.model
    else "${device.brand} ${device.model}"
}

/**
 * A device this phone was paired with: it is in the list, it is not archived, and it has an address. A new store lists a
 * WHOOP that was never paired; it has none. Every page that says "paired" asks this.
 */
internal fun isPairedStrap(device: PairedDeviceRow): Boolean =
    device.status != com.noop.data.DeviceStatus.archived.name && !device.peripheralId.isNullOrBlank()

internal fun whoopPairedRow(
    strap: WhoopBleClient.DiscoveredWhoop,
    model: WhoopModel,
    nowSeconds: Long,
): PairedDeviceRow {
    val label = if (model == WhoopModel.WHOOP4) "4.0" else "5.0 MG"
    return PairedDeviceRow(
        id = "whoop-${strap.address}",
        brand = "WHOOP",
        model = label,
        nickname = strap.name?.takeIf { it.isNotBlank() },
        peripheralId = strap.address,
        sourceKind = SourceKind.liveBLE.name,
        capabilities = WhoopLiveCapabilities.encoded(label),
        status = DeviceStatus.paired.name,
        addedAt = nowSeconds,
        lastSeenAt = nowSeconds,
    )
}
