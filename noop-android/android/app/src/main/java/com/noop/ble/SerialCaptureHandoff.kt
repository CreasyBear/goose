package com.noop.ble

import com.noop.data.DeviceRegistry
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopSerialIdentity

/** Older releases used the same file for ordinary selection and serial adoption.
 * Only a possible serial transition may be recovered by the serial callback. */
internal fun WhoopClientAssembly.pendingSerialAlias(): CaptureAlias? {
    val alias = capture.captureAlias ?: return null
    if (capture.aliasPrefs.getBoolean("selection", false)) return null
    return alias.takeIf { it.isSerialMove() }
}

internal fun CaptureAlias.isSerialMove() =
    old != new && address.isNotBlank() && WhoopSerialIdentity.mayAdopt(old) &&
        WhoopSerialIdentity.adoptedId(new.removePrefix("whoop-")) == new

private fun PairedDeviceRow.matches(alias: CaptureAlias) =
    SourceIdentity.isWhoop(this) && alias.address.equals(peripheralId?.trim(), ignoreCase = true)

/** Runs inside the identity transition and writer admission. The Swift move removes
 * the old pairing and writes the earlier-id link in the same transaction. A missing
 * answer, a matching address alone or an old startup preference proves neither result.
 * Return true only when the canonical owner is ready for publication. */
internal suspend fun WhoopClientAssembly.resolveSerialCapture(
    alias: CaptureAlias, registry: DeviceRegistry, accepted: Boolean = false,
): Boolean {
    if (pendingSerialAlias() != alias || capture.uncertainSerialCopy) return false
    val prefs = capture.aliasPrefs
    val rows = registry.all()
    val active = rows.singleOrNull { it.status == DeviceStatus.active.name } ?: return false
    if (!active.matches(alias) || registry.activeDeviceId() != active.id) return false
    val committed = prefs.getBoolean("serialCommitted", false)
    if (active.id == alias.old) {
        if (accepted || committed || alias.old in registry.idsOf(alias.new)) return false
        if (prefs.contains("serialSourceAddedAt")) {
            // This version has changed no capture owner before the registry accepts.
            if (active.addedAt == prefs.getLong("serialSourceAddedAt", 0L)) clearCaptureAlias(alias.old)
        } else {
            // A pre-upgrade process may already have moved some or all of the owners.
            if (EcgCaptureLifecycleState.fromWire(prefs.getString("originalEcg", null)) == null ||
                EcgCaptureLifecycleState.fromWire(prefs.getString("destinationEcg", null)) == null ||
                !prefs.contains("destinationImuMarker") || !prefs.contains("destinationImuProducer")) return false
            capture.uncertainSerialCopy = true
            rollbackCaptureSelection(alias.new)
            capture.uncertainSerialCopy = false
        }
        return false
    }
    if (active.id != alias.new || rows.any { it.id == alias.old }) return false
    if (!accepted && alias.old !in registry.idsOf(alias.new)) return false
    // No later rollback may touch this alias, including after a partial owner copy.
    if (!prefs.edit().putBoolean("serialCommitted", true).commit()) return false
    capture.uncertainSerialCopy = true
    if (!moveCaptureOwners(alias)) return false
    capture.uncertainSerialCopy = false
    return true
}

internal fun WhoopClientAssembly.finishSerialCapture(alias: CaptureAlias): Boolean =
    deviceId == alias.new && pendingSerialAlias() == alias &&
        capture.aliasPrefs.getBoolean("serialCommitted", false) && clearCaptureAlias(alias.new)
