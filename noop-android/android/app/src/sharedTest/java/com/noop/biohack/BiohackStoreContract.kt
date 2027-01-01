package com.noop.biohack

import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * Shared contract test suite executed identically against:
 * - `FakeCoreBiohackSeam` in JVM unit tests (`FakeCoreBiohackContractTest`), AND
 * - real compiled `libgoose_core.so` in arm64 emulator instrumentation (`CoreStoreContractIT`).
 *
 * Any divergence between fake and real Core fails Gate A immediately (`r0-turn4` §A1).
 */
object BiohackStoreContract {

    fun runAll(
        store: BiohackStore,
        nowEpochSec: Long = 1_766_197_800L,
        seededLotId: String? = "lot_contract_01",
        seededPresetId: String? = "preset_contract_01",
    ) {
        verifyDose5Plus1FieldsRoundTrip(store, nowEpochSec, seededLotId, seededPresetId)
        verifyUpdateDoseClearsNoteAndOverride(store, nowEpochSec)
        verifyDeleteUndoAndRestore(store, nowEpochSec)
        verifyScheduledConfirmDoesNotPollutePendingRecovery(store, nowEpochSec)
        verifyStackAndCustomBehaviourRoundTrip(store, nowEpochSec)
    }

    fun verifyDose5Plus1FieldsRoundTrip(
        store: BiohackStore,
        nowEpochSec: Long,
        seededLotId: String? = "lot_contract_01",
        seededPresetId: String? = "preset_contract_01",
    ) {
        val dose = DoseEvent(
            id = "contract_dose_5p1",
            compoundId = "bpc_157",
            compoundName = "BPC-157",
            doseMg = 0.25,
            takenAtEpochSec = nowEpochSec,
            halfLifeHours = 4.0,
            doseAmount = 0.25,
            doseUnit = DoseUnit.MG,
            route = Route.SUBCUTANEOUS,
            formulation = Formulation.IMMEDIATE_RELEASE,
            scheduleId = "sched_contract",
            note = "Initial note",
            overrideHalfLifeHours = 6.5,
            sourceKind = DoseSourceKind.MANUAL,
            utcOffsetSeconds = 28_800,
            injectionSite = "LEFT_QUAD",
            injectionSiteSource = "userPicked",
            lotId = seededLotId,
            presetId = seededPresetId,
            programId = "prog_contract_01",
            scheduleStepIndex = 2,
        )
        store.logDose(dose)
        val loaded = store.getDoseById(dose.id)
        assertNotNull("Expected 5+1 dose to round-trip", loaded)
        loaded!!
        assertEquals("LEFT_QUAD", loaded.injectionSite)
        assertEquals("userPicked", loaded.injectionSiteSource)
        assertEquals(seededLotId, loaded.lotId)
        assertEquals(seededPresetId, loaded.presetId)
        assertEquals("prog_contract_01", loaded.programId)
        assertEquals(2, loaded.scheduleStepIndex)
        assertEquals("Initial note", loaded.note)
        assertEquals(6.5, loaded.overrideHalfLifeHours ?: Double.NaN, 1e-9)
    }

    fun verifyUpdateDoseClearsNoteAndOverride(store: BiohackStore, nowEpochSec: Long) {
        val original = DoseEvent(
            id = "contract_dose_clear",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 100.0,
            takenAtEpochSec = nowEpochSec - 600L,
            halfLifeHours = 5.5,
            doseAmount = 100.0,
            doseUnit = DoseUnit.MG,
            note = "wrong note",
            overrideHalfLifeHours = 7.0,
        )
        store.logDose(original)
        store.updateDose(original.copy(note = "", overrideHalfLifeHours = null))
        val updated = store.getDoseById(original.id)
        assertNotNull(updated)
        assertEquals("Clearing note must persist empty string", "", updated!!.note)
        assertNull("Clearing overrideHalfLifeHours must persist null", updated.overrideHalfLifeHours)
    }

    fun verifyDeleteUndoAndRestore(store: BiohackStore, nowEpochSec: Long) {
        val d = DoseEvent(
            id = "contract_dose_undo",
            compoundId = "l_theanine",
            compoundName = "L-Theanine",
            doseMg = 200.0,
            takenAtEpochSec = nowEpochSec - 1_200L,
            halfLifeHours = 1.2,
        )
        store.logDose(d)
        val opId = "op_undo_contract"
        assertTrue(store.deleteDoseForUndo(d.id, opId, journalOnly = false))
        assertNull(store.getDoseById(d.id))
        assertTrue(store.restoreDeletedDose(d.id, opId))
        assertNotNull(store.getDoseById(d.id))
    }

    fun verifyScheduledConfirmDoesNotPollutePendingRecovery(store: BiohackStore, nowEpochSec: Long) {
        val event = DoseEvent(
            id = "contract_sched_dose",
            compoundId = "creatine",
            compoundName = "Creatine",
            doseMg = 5_000.0,
            takenAtEpochSec = nowEpochSec - 300L,
            halfLifeHours = 3.0,
            doseAmount = 5.0,
            doseUnit = DoseUnit.G,
            scheduleId = "sched_creatine_daily",
            sourceKind = DoseSourceKind.SCHEDULE,
            externalRefId = "sched:sched_creatine_daily:2026-12-20",
        )
        val receipts = store.confirmScheduledStackWithReceipts(
            listOf(ScheduledDoseConfirmation("sched_creatine_daily", event.externalRefId!!, event)),
        )
        assertEquals(1, receipts.size)
        // D2/D7: stackReceipt: and confirmReq: rows must NEVER appear as unfinished food recovery.
        assertFalse("hasPendingRecovery must stay false after scheduled confirm", store.hasPendingRecovery())
        assertTrue("recoveries() must filter out receipt keys", store.recoveries().keys.none {
            it.startsWith("stackReceipt:") || it.startsWith("confirmReq:")
        })
    }

    fun verifyStackAndCustomBehaviourRoundTrip(store: BiohackStore, nowEpochSec: Long) {
        val item = StackCompound(
            id = "magnesium_l_threonate",
            name = "Mg L-Threonate",
            defaultDoseMg = 144.0,
            halfLifeHours = 6.0,
            timingLabel = "Pre-bed",
            active = true,
        )
        store.upsertStackCompound(item)
        assertTrue(store.listStack().any { it.id == item.id })
        val fetched = store.dosesForWindow(nowEpochSec - 86_400L, nowEpochSec + 86_400L)
        assertTrue(fetched.isNotEmpty())
    }
}
