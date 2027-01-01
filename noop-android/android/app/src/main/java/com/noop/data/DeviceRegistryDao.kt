package com.noop.data

/** The registry surface shared by the live store and in-memory custody fixtures. */
interface DeviceRegistryDao {

    /** All paired devices, oldest first (Swift `all()` ORDER BY addedAt ASC). */
    suspend fun pairedDevices(): List<PairedDeviceRow>

    /**
     * The single `active` device id, or null if none (e.g. after archiving the only device).
     *
     * The ORDER BY is the one the core's repair keeps a row by (`DeviceRegistryStore.keepOneActive`),
     * so a store that holds two active rows hands every reader the SAME strap, and the same one the
     * repair would leave standing: a real pairing before the seeded `my-whoop` alias, one that has
     * adopted a strap before one that has not, then the one seen last. Without it the pick was
     * arbitrary, and the row a reader happened to get held no days at all (#53, finding 3).
     */
    suspend fun activeDeviceId(): String?

    /** Insert-or-replace a device by its id PK (Swift `add`'s ON CONFLICT(id) DO UPDATE upsert). */
    suspend fun upsertPairedDevice(row: PairedDeviceRow)

    /** Demote whatever device is currently active to `paired`. Half of the single-active swap
     *  (invariant I1); MUST run in the same transaction as [promote] — see [DeviceRegistry.setActive]. */
    suspend fun demoteActive()

    /** Promote one device to `active` and stamp its lastSeenAt. Other half of the I1 swap. */
    suspend fun promote(id: String, now: Long)

    /** Stamp a device as seen right now. Nothing in the BLE path wrote `lastSeenAt` before #1527 — it was
     *  set only when the row was created or promoted to active — so the Devices card reported
     *  time-since-ADDED, and a strap syncing daily could read "Last seen 45 d ago".
     *
     *  Archived rows are excluded: "Removed - data kept" is a deliberate resting state and a stray connect
     *  must not quietly resurrect one into looking live. Twin of the Swift store's `touchLastSeen`. */
    suspend fun touchLastSeen(id: String, now: Long)

    /** Archive a device (keeps the row + its samples — invariant I4). */
    suspend fun archiveDevice(id: String)

    /** Rename a device. A null/empty nickname clears it so the UI falls back to brand+model. Mirrors the
     *  Swift store's `UPDATE pairedDevice SET nickname = ? WHERE id = ?`. */
    suspend fun renameDevice(id: String, nickname: String?)

    /** Update the model label for an existing device (e.g. seeded "WHOOP" → "WHOOP 4.0" once the
     *  strap's service family is known from a live BLE connect). Twin of the Swift store's `setModel`. */
    suspend fun setModel(id: String, model: String)

    /** Persist (or clear) a device's stable BLE peripheral identifier (the MAC address on Android). Lets
     *  the seeded "my-whoop" adopt its strap's address on first connect and a specific WHOOP confirm its
     *  identity. Twin of the Swift store's `setPeripheralId`. */
    suspend fun setPeripheralId(id: String, peripheralId: String?)

    /** The paired device whose [peripheralId] matches, or null if none — so a strap discovered by its MAC
     *  address can be resolved back to its registry row. Twin of the Swift store's `deviceForPeripheralId`. */
    suspend fun deviceForPeripheralId(peripheralId: String): PairedDeviceRow?

    // MARK: deleteAllData — clear one device's recordings across every deviceId-keyed table.
    //
    // In-memory fixtures model the table-level steps. The live store admits only the complete
    // custody transaction. Clearing recordings preserves the paired device.

    suspend fun deleteHrFor(deviceId: String)
    suspend fun deleteHrAltFor(deviceId: String)
    suspend fun deleteRrFor(deviceId: String)
    suspend fun deleteSpo2For(deviceId: String)
    suspend fun deleteSkinTempFor(deviceId: String)
    suspend fun deleteRespFor(deviceId: String)
    suspend fun deleteGravityFor(deviceId: String)
    suspend fun deleteStepsFor(deviceId: String)
    suspend fun deletePpgHrFor(deviceId: String)
    suspend fun deletePpgWaveformFor(deviceId: String)
    suspend fun deleteEcgWaveformFor(deviceId: String)
    suspend fun deleteV18AuxFor(deviceId: String)
    suspend fun deleteEventsFor(deviceId: String)
    suspend fun deleteBatteryFor(deviceId: String)
    suspend fun deleteDailyMetricsFor(deviceId: String)
    suspend fun deleteSleepSessionsFor(deviceId: String)
    suspend fun deleteJournalFor(deviceId: String)
    suspend fun deleteWorkoutsFor(deviceId: String)
    suspend fun deleteAppleDailyFor(deviceId: String)
    // v38-apple-step-hour: no Android importer writes this table, but a `.noopbak` restored FROM iOS
    // carries its rows, so "delete this device's data" must clear them here too — otherwise the hourly
    // step history survives a delete on Android alone (the defect this set exists to close).
    suspend fun deleteAppleStepHoursFor(deviceId: String)
    suspend fun deleteMetricSeriesFor(deviceId: String)
    suspend fun deleteDayOwnershipFor(deviceId: String)
    suspend fun deleteScoreInputProvenanceFor(deviceId: String)
    // Added (audit finding): device-keyed tables the delete set previously missed, so "delete all data"
    // left raw band sleep-state (sleepStateSample), user-entered lab/blood markers (labMarker), live
    // coaching sessions (liveSession) and dismissed workout/sleep markers behind — a privacy defect for a
    // delete-means-gone app. DeviceRegistryTest.deleteDeviceDataCallsEveryDaoDeleteMethod asserts every
    // delete*For DAO method is wired into deleteDeviceData so a future migration can't reintroduce the gap.
    suspend fun deleteSleepStatesFor(deviceId: String)
    suspend fun deleteLabMarkersFor(deviceId: String)
    suspend fun deleteLiveSessionsFor(deviceId: String)
    suspend fun deleteDismissedWorkoutsFor(deviceId: String)
    suspend fun deleteDismissedSleepsFor(deviceId: String)
    // v46-lift-log: the five strength-log tables, including the CHILD rows. `liftProgramItem` and
    // `liftSet` join to their parents by id rather than by a foreign key, so deleting only the parents
    // would strip the programs and sessions and leave every logged set behind — the same shape as the
    // audit finding above. Landed WITH the schema rather than after it: no Android DAO writes these
    // tables yet, so nothing would notice the gap until something did, and `deleteDeviceDataCallsEvery\
    // DaoDeleteMethod` cannot see a table that has no method at all.
    suspend fun deleteLiftExercisesFor(deviceId: String)
    suspend fun deleteLiftProgramsFor(deviceId: String)
    suspend fun deleteLiftProgramItemsFor(deviceId: String)
    suspend fun deleteLiftSessionsFor(deviceId: String)
    suspend fun deleteLiftSetsFor(deviceId: String)

    /**
     * Delete individual sets by id, as editing a finished session does when a set is removed. The
     * session itself stays. Ported ahead of its consumer: Android has no Lift Log screen yet.
     * The Swift twin is `WhoopStore.deleteLiftSets`.
     */
    suspend fun deleteLiftSets(ids: List<String>)

    // Serial adoption keeps canonical rows on conflict and clears the provisional namespace.
    suspend fun reKeyHr(from: String, to: String)
    suspend fun reKeyHrAlt(from: String, to: String)
    suspend fun reKeyRr(from: String, to: String)
    suspend fun reKeySpo2(from: String, to: String)
    suspend fun reKeySkinTemp(from: String, to: String)
    suspend fun reKeyResp(from: String, to: String)
    suspend fun reKeyGravity(from: String, to: String)
    suspend fun reKeySteps(from: String, to: String)
    suspend fun reKeyPpgHr(from: String, to: String)
    suspend fun reKeyPpgWaveform(from: String, to: String)
    suspend fun reKeyEcgWaveform(from: String, to: String)
    suspend fun reKeyV18Aux(from: String, to: String)
    suspend fun reKeyEvents(from: String, to: String)
    suspend fun reKeyBattery(from: String, to: String)
    suspend fun reKeyDailyMetrics(from: String, to: String)
    suspend fun reKeySleepSessions(from: String, to: String)
    suspend fun reKeyJournal(from: String, to: String)
    suspend fun reKeyWorkouts(from: String, to: String)
    suspend fun reKeyAppleDaily(from: String, to: String)
    suspend fun reKeyAppleStepHour(from: String, to: String)
    suspend fun reKeyMetricSeries(from: String, to: String)
    suspend fun reKeyDayOwnership(from: String, to: String)
    suspend fun reKeySleepStates(from: String, to: String)
    suspend fun reKeyLabMarkers(from: String, to: String)
    suspend fun reKeyLiveSessions(from: String, to: String)
    suspend fun reKeyDismissedWorkouts(from: String, to: String)
    suspend fun reKeyDismissedSleeps(from: String, to: String)
    suspend fun reKeyLiftExercises(from: String, to: String)
    suspend fun reKeyLiftPrograms(from: String, to: String)
    suspend fun reKeyLiftProgramItems(from: String, to: String)
    suspend fun reKeyLiftSessions(from: String, to: String)
    suspend fun reKeyLiftSets(from: String, to: String)

    /** The registry row for [id], or null. (#771 adopt-serial needs the active row's fields to clone/carry.) */
    suspend fun pairedDevice(id: String): PairedDeviceRow?

    /** Drop a registry row / its `device` twin by id (#771: remove the folded-in provisional CB-UUID id). */
    suspend fun deletePairedDeviceRow(id: String)
    suspend fun deleteDeviceRow(id: String)

    /** Set the owner override for a day (insert-or-replace by the day PK). */
    suspend fun setDayOwner(row: DayOwnershipRow)

    /** The owner override for a day, or null if none has been set. */
    suspend fun dayOwner(day: String): DayOwnershipRow?
}
