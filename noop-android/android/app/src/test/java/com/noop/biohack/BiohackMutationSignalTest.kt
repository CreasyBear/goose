package com.noop.biohack

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.core.CoreFood
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackMutationSignalTest {
    private val day = LocalDate.of(2026, 1, 2)
    private val dose = DoseEvent("synthetic-dose", "caffeine", "Caffeine", 40.0, day.atTime(9, 0).toEpochSecond(ZoneOffset.UTC), 5.5, utcOffsetSeconds = 0)
    private val foodDose = dose.copy(id = "synthetic-food", externalRefId = "food:synthetic:caffeine", sourceKind = DoseSourceKind.FOOD_LOG_ESTIMATED)

    private fun bothStores(block: (BiohackStore) -> Unit) {
        block(InMemoryBiohackStore())
        val app = RuntimeEnvironment.getApplication()
        val file = "mutation_signal_${UUID.randomUUID()}.sqlite"
        val sqlite = SqliteBiohackStore(app, file)
        try {
            block(sqlite)
        } finally {
            sqlite.close()
            app.deleteDatabase(file)
        }
    }

    private fun <T> raised(delta: Long = 1, mutate: () -> T): T {
        val before = BiohackMutationSignal.generation.value
        val result = mutate()
        assertEquals(before + delta, BiohackMutationSignal.generation.value)
        return result
    }

    @Test fun doseAndScheduleMutationsSignalExactlyOnce() = bothStores { store ->
        raised { store.logDose(dose) }
        raised { store.updateDose(dose.copy(note = "synthetic edit")) }
        val note = DoseSessionNote("note", dose.id, dose.takenAtEpochSec, DoseNoteMood.CALM, 2, text = "synthetic")
        raised { store.insertDoseNote(note) }
        assertEquals(true, raised { store.deleteDoseNote(note.id) })
        assertEquals(false, raised(0) { store.deleteDoseNote(note.id) })
        assertEquals(true, raised { store.deleteDose(dose.id) })
        assertEquals(false, raised(0) { store.deleteDose(dose.id) })

        val schedule = DoseSchedule(
            id = "schedule", compoundId = "caffeine", startEpochSec = dose.takenAtEpochSec, active = true,
            steps = listOf(TitrationStep(0, DoseQuantity(40.0, DoseUnit.MG), 24.0, 7)),
        )
        raised { store.upsertSchedule(schedule) }
        assertEquals(false, raised(0) { store.confirmScheduledDose(schedule.id, "slot-1", dose) })
        val scheduled = dose.copy(id = "scheduled-dose")
        assertEquals(true, raised { store.confirmScheduledDose(schedule.id, "slot-1", scheduled) })
        assertEquals(false, raised(0) { store.confirmScheduledDose(schedule.id, "slot-1", scheduled) })
        val otherSlots = listOf(
            ScheduledDoseConfirmation(schedule.id, "slot-2", dose.copy(id = "dose-2")),
            ScheduledDoseConfirmation(schedule.id, "slot-3", dose.copy(id = "dose-3")),
        )
        assertEquals(2, raised { store.confirmScheduledStack(otherSlots) })
        assertEquals(0, raised(0) { store.confirmScheduledStack(otherSlots) })
        assertEquals(true, raised { store.deleteSchedule(schedule.id) })
        assertEquals(false, raised(0) { store.deleteSchedule(schedule.id) })
    }

    @Test fun foodMutationsSignalOnlyWhenRowsChange() = bothStores { store ->
        assertEquals(FoodDoseUpsertStatus.INSERTED, raised { store.upsertFoodDerivedDose(foodDose) })
        val updated = foodDose.copy(note = "changed")
        assertEquals(FoodDoseUpsertStatus.UPDATED, raised { store.upsertFoodDerivedDose(updated) })
        raised(0) { store.upsertFoodDerivedDose(updated) }
        assertEquals(0, raised(0) {
            store.deleteOrphanFoodDoses(0, Long.MAX_VALUE, setOf(foodDose.externalRefId!!))
        })
        assertEquals(1, raised { store.deleteOrphanFoodDoses(0, Long.MAX_VALUE, emptySet()) })
        raised { store.upsertFoodDerivedDose(foodDose) }
        raised { store.updateDose(foodDose.copy(note = "user edit")) }
        assertEquals(FoodDoseUpsertStatus.SKIPPED_USER_MODIFIED, raised(0) { store.upsertFoodDerivedDose(foodDose) })
        raised { store.deleteDose(foodDose.id) }
        assertEquals(FoodDoseUpsertStatus.SKIPPED_SUPPRESSED, raised(0) { store.upsertFoodDerivedDose(foodDose) })
        raised { store.suppressExternalRef("another-ref", "synthetic", 1L) }
    }

    @Test fun otherCollectionMutatorsSignalOnce() = bothStores { store ->
        raised { store.upsertStackCompound(StackCompound("caffeine", "Caffeine", 40.0, 5.5, "synthetic")) }
        val custom = PkCompoundCatalog.CAFFEINE.copy(id = "synthetic_custom", name = "Synthetic")
        raised { store.upsertCustomCompound(custom) }
        assertEquals(true, raised { store.deleteCustomCompound(custom.id) })
        assertEquals(false, raised(0) { store.deleteCustomCompound(custom.id) })
        raised { store.upsertCompoundOverride(PkCompoundOverride("caffeine", 6.0)) }
        assertEquals(true, raised { store.deleteCompoundOverride("caffeine") })
        assertEquals(false, raised(0) { store.deleteCompoundOverride("caffeine") })
        val preset = PkPreset("preset", "caffeine", "Synthetic", PkPresetMode.CAPSULE_TABLET, unitStrengthMg = 40.0, defaultCountOrDose = 40.0, unit = DoseUnit.MG)
        raised { store.upsertPreset(preset) }
        assertEquals(true, raised { store.deletePreset(preset.id) })
        assertEquals(false, raised(0) { store.deletePreset(preset.id) })
        raised { store.upsertInventory(PkInventoryItem("caffeine", "doses", 2.0, 1.0)) }
        assertEquals(true, raised { store.deleteInventory("caffeine") })
        assertEquals(false, raised(0) { store.deleteInventory("caffeine") })
        raised { store.saveMetabolicLog(MetabolicDayLog(day.toString())) }
        raised { store.saveBiomarkerPanel(BiomarkerPanel("panel", day.toString(), "Synthetic", emptyList())) }
        val sailing = SailingTelemetryEngine.analyze(
            sessionId = "session", title = "Synthetic",
            hrSamples = (0 until 6).map { HrRrSample(dose.takenAtEpochSec + it * 60, 122.0) },
            maxHr = 190, ambientTempC = 24.0, priorDailyLoads = emptyList(),
        )
        raised { store.saveSailingSession(StoredSailingSession(sailing, emptyList())) }
        val trial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "t", hypothesisId = "h", hypothesisStatement = "Synthetic",
            competingHypothesis = "Synthetic null", compound = "Caffeine", doseMg = 40.0,
            timingRule = "Synthetic", primaryMetric = PrimaryMetric.HRV_MS,
            expectedDirection = EffectDirection.INCREASE, baselineDaysRequired = 7,
            activeDaysRequired = 14, washoutDays = 7, frozenAtEpochSec = dose.takenAtEpochSec,
        )
        raised { store.saveTrial(trial) }
        raised {
            store.saveEvidence(EvidenceEntry(
                evidenceId = "e", trialId = "t", hypothesisId = "h", compound = "Caffeine", doseMg = 40.0,
                primaryMetric = PrimaryMetric.HRV_MS, expectedDirection = EffectDirection.INCREASE,
                verdict = ProtocolState.NEGATIVE,
                effect = BlockBootstrapResult(PrimaryMetric.HRV_MS, 0.0, -1.0, 1.0, 0.0, 0.0, 7, 14, 3, 2_000, 3.0),
                adherencePct = 100.0, confounderOverlapPct = 0.0, observedConfounders = emptySet(),
                washoutCleanDays = 7, auditedAtEpochSec = dose.takenAtEpochSec, rationale = "Synthetic",
            ))
        }
    }

    @Test fun backupClearTwinAndRollbackFollowCommitBoundaries() = bothStores { store ->
        raised { store.logDose(dose) }
        raised { store.logDose(dose.copy(id = "backup-dose")) }
        val backup = store.exportBackupJson()
        raised { store.clearAll() }
        raised { store.importBackupJson(backup) }
        assertEquals(2, store.listAllDoses().size)
        raised(0) { store.writeTwinStateJson("""{"v":1}""", 1L) }
        raised(0) { store.writeTwinState(GooseTwinPersistedState()) }
        raised(0) {
            assertThrows(IllegalArgumentException::class.java) { store.upsertFoodDerivedDose(dose) }
        }
        assertEquals(2, store.listAllDoses().size)
    }

    @Test fun sqliteRollbackDoesNotSignal() {
        val app = RuntimeEnvironment.getApplication()
        val file = "mutation_rollback_${UUID.randomUUID()}.sqlite"
        val store = SqliteBiohackStore(app, file)
        try {
            store.logDose(dose)
            SQLiteDatabase.openDatabase(app.getDatabasePath(file).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL(
                    "CREATE TRIGGER reject_update BEFORE UPDATE ON dose_logs " +
                        "BEGIN SELECT RAISE(ABORT, 'synthetic rollback'); END",
                )
            }
            raised(0) {
                assertThrows(SQLiteConstraintException::class.java) { store.updateDose(dose.copy(note = "rejected")) }
            }
            assertEquals(dose, store.getDoseById(dose.id))
        } finally {
            store.close()
            app.deleteDatabase(file)
        }
    }

    @Test fun secondReconcilePassDoesNotSignal() = bothStores { store ->
        val entry = CoreFood.Entry(
            id = "fixture", loggedAt = dose.takenAtEpochSec, day = day.toString(), meal = "meal",
            foodId = null, name = "Brewed Coffee", brand = null, grams = 240.0, portionLabel = null,
            totals = emptyMap(), per100g = null, origin = "search", healthId = null,
        )
        assertEquals(1, raised { PkFoodSyncEngine.reconcileDay(day.toString(), listOf(entry), store, ZoneOffset.UTC) }.insertedCount)
        assertEquals(0, raised(0) { PkFoodSyncEngine.reconcileDay(day.toString(), listOf(entry), store, ZoneOffset.UTC) }.updatedCount)
    }
}
