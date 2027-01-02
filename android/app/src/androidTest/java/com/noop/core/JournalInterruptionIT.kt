package com.noop.core

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.ProtocolState
import com.noop.biohack.TrialRecord
import com.noop.corebridge.BehavioursAdapter
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.*
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Requires -e isolatedStore true. All writes use the packaged core in the runner's disposable pair. */
@RunWith(AndroidJUnit4::class)
class JournalInterruptionIT {
    private val runner = InstrumentationRegistry.getInstrumentation() as IsolatedStoreRunner
    private val context = checkNotNull(runner.fixture)
    private val root = context.filesDir
    private val path = File(root, "journal-${UUID.randomUUID()}.sqlite").path
    private val day = LocalDate.of(2026, 12, 19)
    private val at = day.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)

    @org.junit.Before fun open() = runBlocking<Unit> {
        assertTrue(CoreShadowHost.openStore(context, "core-dao"))
        assertTrue(CoreShadowHost.running)
        CoreBiohack.ensureSchema(path, CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, java.time.Instant.ofEpochSecond(at)), "UTC", at)
        FoodAdapter.journalGate = { call -> BiohackFileGate.journal.swiftSide(call) }
    }

    @After fun clear() {
        FoodAdapter.resetForTest()
        FoodAdapter.journalGate = null
        BehavioursAdapter.resetForTest()
    }

    // Only direct fixture SQL needs the Kotlin side so the Swift cache closes before
    // Android SQLite opens the file. Every adapter call uses its ordinary runtime.
    private fun reopenedTrials(): List<TrialRecord> = BiohackFileGate.journal.kotlinSide {
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT payload FROM trials ORDER BY id", null).use { rows ->
                buildList {
                    while (rows.moveToNext()) add(BiohackJsonCodec.decodeTrial(rows.getString(0)))
                }
            }
        }
    }

    private suspend fun projection(): TrialsProjection {
        val result = BehavioursAdapter.trials(TrialsRequest(1, path, 0, at, day.toString(), "UTC", null, null))
        return requireNotNull(result.getOrNull()) { "trial read: $result" }
    }

    private suspend fun createTrial(): TrialReceipt {
        val first = TrialCommand(path, 1, day.toString(), "UTC", "first", 0, null, "new",
            "freeze:Magnesium Glycinate|dose=400.0|active=14|washout=7|metric=HRV_MS")
        val result = BehavioursAdapter.applyTrial(first)
        val saved = requireNotNull(result.getOrNull()) { "initial trial: $result" }
        assertEquals("T-101", saved.trialId)
        assertEquals(saved.revision, projection().sourceRevision)
        return saved
    }

    private fun replace(prior: TrialReceipt) =
        TrialCommand(path, 1, day.toString(), "UTC", "replace", prior.revision, prior.trialId, "new",
            "supersede:Magnesium Glycinate|dose=300|supersede=${prior.trialId}")

    @Test fun createTrialUsingDefaultRuntime() = runBlocking<Unit> {
        val saved = createTrial()
        assertEquals(saved.trialId, reopenedTrials().single().protocol.trialId)
        assertEquals(listOf("BASELINE_GATE"), projection().phases)
    }

    @Test fun replacementKeepsExactlyOneRunningTrialAfterSecondWriteInterrupted() = runBlocking<Unit> {
        val saved = createTrial()
        val original = reopenedTrials().single()
        BiohackFileGate.journal.kotlinSide {
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("""
                    CREATE TRIGGER interrupt_trial BEFORE INSERT ON trials
                    WHEN NEW.id = 'T-102' AND EXISTS (
                        SELECT 1 FROM trials WHERE id = 'T-101' AND payload LIKE '%INCONCLUSIVE%')
                    BEGIN SELECT RAISE(ABORT, 'interrupted replacement'); END
                """.trimIndent())
            }
        }
        val interrupted = BehavioursAdapter.applyTrial(replace(saved))
        assertNotNull(interrupted.toString(), interrupted.errorOrNull())
        BehavioursAdapter.resetForTest()
        val reopened = reopenedTrials()
        assertEquals(listOf(original), reopened)
        assertEquals(saved.trialId, reopened.single { it.state.isActiveTrial }.protocol.trialId)
        assertEquals(saved.revision, projection().sourceRevision)
        BiohackFileGate.journal.kotlinSide {
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("DROP TRIGGER interrupt_trial")
            }
        }
        val retry = BehavioursAdapter.applyTrial(replace(saved))
        val receipt = requireNotNull(retry.getOrNull()) { "replacement retry: $retry" }
        assertEquals("T-102", receipt.trialId)
        assertEquals(saved.revision + 1, receipt.revision)
        assertEquals(receipt.trialId, reopenedTrials().single { it.state.isActiveTrial }.protocol.trialId)
    }

    @Test fun replacementCommitsOnceAndRejectsStaleRevisionAndIdentity() = runBlocking<Unit> {
        val saved = createTrial()
        val original = reopenedTrials().single()
        val command = replace(saved)
        val result = BehavioursAdapter.applyTrial(command)
        val receipt = requireNotNull(result.getOrNull()) { "replacement: $result" }
        assertEquals("T-102", receipt.trialId)
        assertEquals(saved.revision + 1, receipt.revision)
        val reopened = reopenedTrials()
        assertEquals(2, reopened.size)
        val active = reopened.single { it.state.isActiveTrial }
        assertEquals(receipt.trialId, active.protocol.trialId)
        assertEquals("H-102", active.protocol.hypothesisId)
        assertEquals(300.0, active.protocol.doseMg, 0.0)
        val prior = reopened.single { it.protocol.trialId == saved.trialId }
        assertEquals(original.protocol, prior.protocol)
        assertEquals(ProtocolState.INCONCLUSIVE, prior.state)
        assertEquals(original.transitions, prior.transitions.dropLast(1))
        assertTrue(prior.transitions.last().note.contains(receipt.trialId))
        assertEquals(CoreStoreError.Stale, BehavioursAdapter.applyTrial(command).errorOrNull())
        val wrongId = command.copy(operationId = "stale-id", expectedRevision = receipt.revision)
        assertEquals(CoreStoreError.Stale, BehavioursAdapter.applyTrial(wrongId).errorOrNull())
        assertEquals(reopened, reopenedTrials())
        assertEquals(receipt.revision, projection().sourceRevision)
    }

    @Test fun lostNoteReplyIsUnknownAndSavedFoodStillHasUndoAfterReopen() = runBlocking {
        FoodAdapter.hostJournalPathProvider = { path }
        val native = FoodAdapter.runtimeCall
        var committedId: String? = null
        var written = false
        FoodAdapter.runtimeCall = { op, raw ->
            val reply = native(op, raw)
            if (op == "food.quick") {
                committedId = JSONObject(requireNotNull(reply)).getJSONArray("entries").getJSONObject(0).getString("id")
                written = JSONObject(requireNotNull(reply)).optJSONArray("entries")?.length() == 1
                null // Interrupt immediately after durable save, before SavedIntake can record the undo ID.
            } else reply
        }
        FoodAdapter.stageNoteDraft("note", listOf(FoodAdapter.NoteDraftCandidate(
            "one", "food", "Gate oats", kcal = 275.0, epochSec = at)))
        val result = FoodAdapter.confirmNote(NoteCommitRequest("live", 1, day.toString(), "UTC", "save",
            FoodAdapter.currentRevision(), "note", listOf("one")))
        assertTrue(result.toString(), written)
        assertEquals(CoreStoreError.UnknownCommit, result.errorOrNull())
        FoodAdapter.resetForTest()
        FoodAdapter.journalGate = { call -> BiohackFileGate.journal.swiftSide(call) }
        FoodAdapter.hostJournalPathProvider = { path }
        val read = FoodAdapter.foodDay(FoodDayRequest(1, "live", 1, at, day.toString(), "UTC", at - 43200, at + 43199))
        val reopened = requireNotNull(read.getOrNull()) { read.toString() }
        assertTrue(reopened.meals.toString(), reopened.meals.isNotEmpty())
        runner.openFixtureDb().rawQuery("SELECT name FROM foodLogEntry WHERE id = ?", arrayOf(requireNotNull(committedId))).use { rows ->
            assertTrue(rows.moveToFirst())
            assertEquals("Gate oats", rows.getString(0))
        }
        assertEquals("Saved food must still be recoverable", 1, reopened.undoTokens.size)
    }
}
