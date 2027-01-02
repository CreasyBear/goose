package com.noop.data

import com.noop.core.ActiveDeviceIdRequest
import com.noop.core.ArchiveDeviceRequest
import com.noop.core.CoreUserInputs.Companion.withJournalWriteLock
import com.noop.core.DeviceForPeripheralIdRequest
import com.noop.core.DeviceId
import com.noop.core.EpochSeconds
import com.noop.core.PairedDeviceRequest
import com.noop.core.PairedDevicesRequest
import com.noop.core.PeripheralId
import com.noop.core.RenameDeviceRequest
import com.noop.core.SetModelRequest
import com.noop.core.SetPeripheralIdRequest
import com.noop.core.StorePort
import com.noop.core.TouchLastSeenRequest
import com.noop.core.UpsertPairedDeviceRequest
import com.noop.core.requireStore

/** Swift owns registry transactions and namespace custody. Host mutations remain serialized
 * with journal writes and the startup pin coordinator. */
class DeviceRegistry private constructor(
    private val dao: DeviceRegistryDao,
    private val lanes: com.noop.core.CoreInputLanes?,
    private val custody: SharedCore,
    private val bindPin: (suspend (String, String?) -> Unit)?,
) {
    private val rows = dao.registryRows()

    /** Injected DAO fixtures may provide their own transaction and custody implementation. */
    internal constructor(
        dao: DeviceRegistryDao,
        transactor: Transactor,
        lanes: com.noop.core.CoreInputLanes? = null,
        core: SharedCore? = null,
    ) : this(
        dao = dao,
        lanes = lanes,
        custody = core ?: if (dao is StoreWhoopDao) com.noop.core.CoreDeviceData else InMemoryCustody(dao, transactor),
        bindPin = null,
    )

    /** Shared store operations that cover data beyond the Android DAO. */
    interface SharedCore {
        suspend fun forget(id: String)
        suspend fun clearRecordings(id: String)
        suspend fun adoptSerial(from: String, to: String, peripheralId: String): Boolean
        suspend fun setActive(id: String, now: Long)

        /** The ids that [id] had before. The core keeps a note of each one when it gives an entry another id. */
        suspend fun earlierIds(id: String): Set<String>
    }

    /** In-memory transaction seam for the registry fixtures. */
    interface Transactor {
        suspend fun <R> run(block: suspend () -> R): R
    }

    /** Production constructor: delegates multi-statement mutations to Swift Core via [core]. */
    constructor(
        db: WhoopDatabase,
        lanes: com.noop.core.CoreInputLanes? = null,
        core: SharedCore = com.noop.core.CoreDeviceData,
        bindPin: (suspend (String, String?) -> Unit)? = null,
    ) : this(
        dao = db.whoopDao(),
        lanes = lanes,
        custody = core,
        bindPin = bindPin,
    )

    /** All paired devices, oldest first. */
    suspend fun all(): List<PairedDeviceRow> =
        rows.pairedDevices().map { honestWhoopCapabilities(it) }

    /**
     * #548: calibrated SpO₂ % is never produced from a live WHOOP path — drop a stale registry bit so
     * Devices / day-owner UI never advertise a capability AnalyticsEngine will not fill. Twin of the
     * Swift `DeviceRegistryStore.decode` strip.
     */
    private fun honestWhoopCapabilities(row: PairedDeviceRow): PairedDeviceRow {
        val isWhoop = row.brand.equals("WHOOP", ignoreCase = true)
            || row.id == "my-whoop"
            || row.id.startsWith("whoop-")
        if (!isWhoop) return row
        val stripped = WhoopLiveCapabilities.stripSpo2Token(row.capabilities)
        return if (stripped == row.capabilities) row else row.copy(capabilities = stripped)
    }

    /** Every id that the entry [id] has or had. A reading that still waits can stand under each of them. */
    suspend fun idsOf(id: String): Set<String> = setOf(id) + custody.earlierIds(id)

    /** The single active device id, or null if none. */
    suspend fun activeDeviceId(): String? = rows.activeDeviceId()

    /** Add (or update) a device. */
    suspend fun add(row: PairedDeviceRow) = rows.upsertPairedDevice(row)

    /** Existence check, demotion and activation share one writer transaction. */
    suspend fun setActive(id: String, now: Long = System.currentTimeMillis() / 1000) =
        custody.setActive(id, now)

    suspend fun adoptSerialIdentity(activeId: String, serialId: String): Boolean = withJournalWriteLock {
        if (activeId == serialId) return@withJournalWriteLock false
        val pin = rows.pairedDevice(activeId)?.peripheralId ?: return@withJournalWriteLock false
        custody.adoptSerial(activeId, serialId, pin)
    }

    /** Stamp a device as seen right now — a real connect or disconnect, not every inbound packet, which
     *  would be a write per second for no more truth. Twin of Swift `DeviceRegistry.touchLastSeen`. (#1527) */
    suspend fun touchLastSeen(id: String, now: Long = System.currentTimeMillis() / 1000) =
        rows.touchLastSeen(id, now)

    /** Archive a device — keeps its row and samples (invariant I4). */
    suspend fun archive(id: String) = rows.archiveDevice(id)

    /**
     * Permanently FORGET a device: wipe all of its recorded data AND remove its registry entry (both the
     * `pairedDevice` row the Devices screen lists and its `device` provenance row), so a duplicate/stale
     * strap can be purged entirely instead of lingering in the archived "Removed" list forever (#1193).
     * The data wipe runs first; keep the paired row available for retry if any delete fails.
     */
    suspend fun forget(id: String) = withJournalWriteLock {
        custody.forget(id)
    }

    /** Update the model label for a device. Mirrors the Swift store's `setModel`. */
    suspend fun setModel(id: String, model: String) = rows.setModel(id, model)

    /** Persist (or clear) a device's stable BLE peripheral identifier (the MAC address on Android). Lets
     *  the seeded "my-whoop" adopt its strap's address on first connect and a specific WHOOP confirm its
     *  identity. Façade over [DeviceRegistryDao.setPeripheralId]; mirrors the Swift store. */
    suspend fun setPeripheralId(id: String, peripheralId: String?) {
        if (bindPin != null) bindPin.invoke(id, peripheralId) else rows.setPeripheralId(id, peripheralId)
    }

    /** The paired device whose `peripheralId` matches [peripheralId], or null if none — resolves a strap
     *  discovered by its MAC address back to its registry row. Mirrors the Swift store. */
    suspend fun deviceForPeripheralId(peripheralId: String): PairedDeviceRow? =
        rows.deviceForPeripheralId(peripheralId)

    /** Rename a device. A blank [nickname] clears it so the UI falls back to brand+model. Trims
     *  whitespace, mirroring the Swift `DeviceRegistry.rename`. */
    suspend fun rename(id: String, nickname: String?) {
        val trimmed = nickname?.trim()
        rows.renameDevice(id, if (!trimmed.isNullOrEmpty()) trimmed else null)
    }

    /** Permanently clear physical and computed recordings while keeping the paired device. */
    suspend fun deleteDeviceData(id: String): Unit = withJournalWriteLock {
        custody.clearRecordings(id)
    }

    /** Set the owner override for a day (insert-or-replace). */
    suspend fun setDayOwner(day: String, deviceId: String, locked: Boolean) {
        dao.setDayOwner(DayOwnershipRow(day = day, deviceId = deviceId, locked = locked))
        lanes?.mirror("dayOwnership", listOf(listOf(day)))
    }

    /** The owner override for a day, or null if none. */
    suspend fun dayOwner(day: String): DayOwnershipRow? {
        // Timed here rather than at the call site, matching the other per-day probes: the resolver that
        // drives these sits inside `analyzeRecentOnCpu`, which has no ratchet margin for a stopwatch.
        // See StoreProbeTally. Instrumentation only.
        val started = System.nanoTime()
        val row = dao.dayOwner(day)
        com.noop.analytics.StoreProbeTally.recordDayOwner(System.nanoTime() - started)
        return row
    }
}

internal fun DeviceRegistryDao.registryRows(): RegistryRows =
    if (this is StoreWhoopDao) registry else RegistryRows(this)

internal class RegistryRows(private val injected: DeviceRegistryDao? = null) {
    suspend fun pairedDevices(): List<PairedDeviceRow> {
        if (injected != null) return injected.pairedDevices()
        return StorePort.pairedDevices(PairedDevicesRequest()).requireStore().value.map { it.entity() }
    }

    suspend fun activeDeviceId(): String? {
        if (injected != null) return injected.activeDeviceId()
        return StorePort.activeDeviceId(ActiveDeviceIdRequest()).requireStore().value?.value
    }

    suspend fun upsertPairedDevice(row: PairedDeviceRow) {
        if (injected != null) return injected.upsertPairedDevice(row)
        StorePort.upsertPairedDevice(UpsertPairedDeviceRequest(row = row.transfer())).requireStore()
    }

    suspend fun touchLastSeen(id: String, now: Long) {
        if (injected != null) return injected.touchLastSeen(id, now)
        StorePort.touchLastSeen(TouchLastSeenRequest(id = DeviceId(id), now = EpochSeconds(now))).requireStore()
    }

    suspend fun archiveDevice(id: String) {
        if (injected != null) return injected.archiveDevice(id)
        StorePort.archiveDevice(ArchiveDeviceRequest(id = DeviceId(id))).requireStore()
    }

    suspend fun renameDevice(id: String, nickname: String?) {
        if (injected != null) return injected.renameDevice(id, nickname)
        StorePort.renameDevice(RenameDeviceRequest(id = DeviceId(id), nickname = nickname)).requireStore()
    }

    suspend fun setModel(id: String, model: String) {
        if (injected != null) return injected.setModel(id, model)
        StorePort.setModel(SetModelRequest(id = DeviceId(id), model = model)).requireStore()
    }

    suspend fun setPeripheralId(id: String, peripheralId: String?) {
        if (injected != null) return injected.setPeripheralId(id, peripheralId)
        StorePort.setPeripheralId(SetPeripheralIdRequest(id = DeviceId(id), peripheralId = peripheralId?.let(::PeripheralId))).requireStore()
    }

    suspend fun deviceForPeripheralId(peripheralId: String): PairedDeviceRow? {
        if (injected != null) return injected.deviceForPeripheralId(peripheralId)
        return StorePort.deviceForPeripheralId(DeviceForPeripheralIdRequest(peripheralId = PeripheralId(peripheralId))).requireStore().value?.entity()
    }

    suspend fun pairedDevice(id: String): PairedDeviceRow? {
        if (injected != null) return injected.pairedDevice(id)
        return StorePort.pairedDevice(PairedDeviceRequest(id = DeviceId(id))).requireStore().value?.entity()
    }
}

private fun PairedDeviceRow.transfer() = com.noop.core.PairedDeviceRow(
    id = DeviceId(id),
    brand = brand,
    model = model,
    nickname = nickname,
    peripheralId = peripheralId?.let(::PeripheralId),
    sourceKind = sourceKind,
    capabilities = capabilities,
    status = status,
    addedAt = addedAt,
    lastSeenAt = lastSeenAt,
)

private fun com.noop.core.PairedDeviceRow.entity() = PairedDeviceRow(
    id = id.value, brand = brand, model = model, nickname = nickname, peripheralId = peripheralId?.value,
    sourceKind = sourceKind, capabilities = capabilities, status = status, addedAt = addedAt, lastSeenAt = lastSeenAt,
)

/** The JVM registry fixtures supply an in-memory DAO and their own transaction. A native DAO cannot
 * enter this adapter, and production never falls back to individual mutations on a store failure. */
private class InMemoryCustody(
    private val dao: DeviceRegistryDao,
    private val transactor: DeviceRegistry.Transactor,
) : DeviceRegistry.SharedCore {
    init { require(dao !is StoreWhoopDao) }

    override suspend fun earlierIds(id: String) = emptySet<String>()

    override suspend fun setActive(id: String, now: Long) = transactor.run {
        dao.demoteActive()
        dao.promote(id, now)
    }

    override suspend fun adoptSerial(from: String, to: String, peripheralId: String): Boolean = transactor.run {
        val active = dao.pairedDevice(from) ?: return@run false
        val serial = dao.pairedDevice(to)
        dao.upsertPairedDevice(serial?.copy(peripheralId = peripheralId, model = active.model,
            status = "active", lastSeenAt = active.lastSeenAt) ?: active.copy(id = to))
        reKeyDeviceScopedRows(from, to)
        reKeyDeviceScopedRows("$from-noop", "$to-noop")
        dao.deletePairedDeviceRow(from)
        dao.deleteDeviceRow(from)
        true
    }

    override suspend fun forget(id: String) = transactor.run {
        clear(id)
        dao.deleteDeviceRow("$id-noop")
        dao.deleteDeviceRow(id)
        dao.deletePairedDeviceRow(id)
    }

    override suspend fun clearRecordings(id: String) = transactor.run { clear(id) }

    private suspend fun clear(id: String) {
        deleteDeviceScopedRows(id)
        deleteDeviceScopedRows("$id-noop")
    }

    /** Move every device-scoped row from [from] onto [to], canonical winning a PK clash, then clear the
     *  source. Registry rows are deliberately NOT touched here: a computed sibling has none, so the
     *  pairedDevice/device deletions stay with the caller and run once, for the real pairing only. */
    private suspend fun reKeyDeviceScopedRows(from: String, to: String) {
        dao.reKeyHr(from, to); dao.deleteHrFor(from)
        dao.reKeyHrAlt(from, to); dao.deleteHrAltFor(from)
        dao.reKeyRr(from, to); dao.deleteRrFor(from)
        dao.reKeySpo2(from, to); dao.deleteSpo2For(from)
        dao.reKeySkinTemp(from, to); dao.deleteSkinTempFor(from)
        dao.reKeyResp(from, to); dao.deleteRespFor(from)
        dao.reKeyGravity(from, to); dao.deleteGravityFor(from)
        dao.reKeySteps(from, to); dao.deleteStepsFor(from)
        dao.reKeyPpgHr(from, to); dao.deletePpgHrFor(from)
        dao.reKeyPpgWaveform(from, to); dao.deletePpgWaveformFor(from)
        dao.reKeyEcgWaveform(from, to); dao.deleteEcgWaveformFor(from)
        dao.reKeyV18Aux(from, to); dao.deleteV18AuxFor(from)
        dao.reKeyEvents(from, to); dao.deleteEventsFor(from)
        dao.reKeyBattery(from, to); dao.deleteBatteryFor(from)
        dao.reKeyDailyMetrics(from, to); dao.deleteDailyMetricsFor(from)
        dao.reKeySleepSessions(from, to); dao.deleteSleepSessionsFor(from)
        dao.reKeyJournal(from, to); dao.deleteJournalFor(from)
        dao.reKeyWorkouts(from, to); dao.deleteWorkoutsFor(from)
        dao.reKeyAppleDaily(from, to); dao.deleteAppleDailyFor(from)
        dao.reKeyAppleStepHour(from, to); dao.deleteAppleStepHoursFor(from)
        dao.reKeyMetricSeries(from, to); dao.deleteMetricSeriesFor(from)
        dao.reKeyDayOwnership(from, to); dao.deleteDayOwnershipFor(from)
        dao.reKeySleepStates(from, to); dao.deleteSleepStatesFor(from)
        dao.reKeyLabMarkers(from, to); dao.deleteLabMarkersFor(from)
        dao.reKeyLiveSessions(from, to); dao.deleteLiveSessionsFor(from)
        dao.reKeyDismissedWorkouts(from, to); dao.deleteDismissedWorkoutsFor(from)
        dao.reKeyDismissedSleeps(from, to); dao.deleteDismissedSleepsFor(from)
        dao.reKeyLiftExercises(from, to); dao.deleteLiftExercisesFor(from)
        dao.reKeyLiftPrograms(from, to); dao.deleteLiftProgramsFor(from)
        dao.reKeyLiftProgramItems(from, to); dao.deleteLiftProgramItemsFor(from)
        dao.reKeyLiftSessions(from, to); dao.deleteLiftSessionsFor(from)
        dao.reKeyLiftSets(from, to); dao.deleteLiftSetsFor(from)
    }

    private suspend fun deleteDeviceScopedRows(id: String) {
        dao.deleteHrFor(id)
        dao.deleteHrAltFor(id)
        dao.deleteRrFor(id)
        dao.deleteSpo2For(id)
        dao.deleteSkinTempFor(id)
        dao.deleteRespFor(id)
        dao.deleteGravityFor(id)
        dao.deleteStepsFor(id)
        dao.deletePpgHrFor(id)
        dao.deletePpgWaveformFor(id)
        dao.deleteEcgWaveformFor(id)
        dao.deleteV18AuxFor(id)
        dao.deleteEventsFor(id)
        dao.deleteBatteryFor(id)
        dao.deleteDailyMetricsFor(id)
        dao.deleteSleepSessionsFor(id)
        dao.deleteJournalFor(id)
        dao.deleteWorkoutsFor(id)
        dao.deleteAppleDailyFor(id)
        dao.deleteAppleStepHoursFor(id)
        dao.deleteMetricSeriesFor(id)
        dao.deleteDayOwnershipFor(id)
        dao.deleteScoreInputProvenanceFor(id)
        dao.deleteSleepStatesFor(id)
        dao.deleteLabMarkersFor(id)
        dao.deleteLiveSessionsFor(id)
        dao.deleteDismissedWorkoutsFor(id)
        dao.deleteDismissedSleepsFor(id)
        dao.deleteLiftExercisesFor(id)
        dao.deleteLiftProgramsFor(id)
        dao.deleteLiftProgramItemsFor(id)
        dao.deleteLiftSessionsFor(id)
        dao.deleteLiftSetsFor(id)
    }
}
