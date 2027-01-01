package com.noop.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.biohack.BiohackFileGate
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
class FoodIntakeRecoveryIT {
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
    }

    private val label = "Fixture oats " + UUID.randomUUID()
    private fun reopen(journal: String = path) {
        FoodAdapter.resetForTest()
        FoodAdapter.journalGate = { call -> BiohackFileGate.journal.swiftSide(call) }
        FoodAdapter.hostJournalPathProvider = { journal }
    }

    private suspend fun save(operation: String, count: Int = 1): Result<NoteReceipt, CoreStoreError> {
        val items = List(count) { FoodAdapter.NoteDraftCandidate("item-$it", "food", label, kcal = 275.0, epochSec = at) }
        FoodAdapter.stageNoteDraft("draft", items)
        return FoodAdapter.confirmNote(NoteCommitRequest("live", 1, day.toString(), "UTC", operation,
            FoodAdapter.currentRevision(), "draft", items.map { it.itemId }))
    }

    private suspend fun projection(session: String = "live", date: LocalDate = day): FoodDayProjection {
        val read = FoodAdapter.foodDay(FoodDayRequest(1, session, FoodAdapter.currentRevision(), at,
            date.toString(), "UTC", at - 43200, at + 43199))
        return requireNotNull(read.getOrNull()) { read.toString() }
    }

    private fun savedIds(): Set<String> = runner.openFixtureDb()
        .rawQuery("SELECT id FROM foodLogEntry WHERE name = ?", arrayOf(label)).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }

    private suspend fun undo(token: String, revision: Long) =
        FoodAdapter.undoFoodOperation("live", 1, day.toString(), "UTC", "undo-" + UUID.randomUUID(), revision, token)

    @Test fun lostSecondReplyRecoversWholeNoteAndRetryCannotDuplicateOrResurrectIt() = runBlocking<Unit> {
        reopen()
        val other = requireNotNull(save("other").getOrNull())
        val original = other.actionReceiptIds.single()
        val otherToken = requireNotNull(other.undoToken)
        val native = FoodAdapter.runtimeCall
        val committed = mutableListOf<String>()
        FoodAdapter.runtimeCall = { op, raw ->
            val reply = native(op, raw)
            if (op != "food.quick") reply else {
                committed += JSONObject(requireNotNull(reply)).getJSONArray("entries").getJSONObject(0).getString("id")
                reply.takeUnless { committed.size == 2 }
            }
        }
        val before = FoodAdapter.currentRevision()
        assertEquals(CoreStoreError.UnknownCommit, save("lost", 2).errorOrNull())
        assertTrue(FoodAdapter.currentRevision() > before)
        assertEquals(2, committed.size)
        assertFalse(File("$path.food-undo").exists())
        reopen(File(root, "other-journal.sqlite").path)
        assertTrue(projection().undoTokens.isEmpty())
        reopen()
        assertTrue(projection("other").undoTokens.isEmpty())
        assertTrue(projection(date = day.plusDays(1)).undoTokens.isEmpty())
        val read = projection()
        assertEquals(2, read.undoTokens.size)
        val recovered = read.undoTokens.single { it != otherToken }
        assertEquals(CoreStoreError.Refused, save("lost", 2).errorOrNull())
        assertEquals((committed + original).toSet(), savedIds())
        assertEquals(CoreStoreError.Stale, undo(recovered, read.sourceRevision + 1).errorOrNull())
        assertEquals((committed + original).toSet(), savedIds())
        val undone = undo(recovered, read.sourceRevision)
        assertTrue(undone.toString(), undone is Result.Ok)
        assertTrue(FoodAdapter.currentRevision() > read.sourceRevision)
        reopen()
        assertEquals(listOf(otherToken), projection().undoTokens)
        assertEquals(CoreStoreError.Refused, undo(recovered, FoodAdapter.currentRevision()).errorOrNull())
        assertEquals(CoreStoreError.Refused, save("lost", 2).errorOrNull())
        assertEquals(setOf(original), savedIds())
    }

    @Test fun lostTakeBackReplyCannotResurrectTheConsumedToken() = runBlocking<Unit> {
        reopen()
        val receipt = requireNotNull(save("take-back").getOrNull())
        val token = requireNotNull(receipt.undoToken)
        val native = FoodAdapter.runtimeCall
        FoodAdapter.runtimeCall = { op, raw ->
            val reply = native(op, raw)
            if (op == "food.takeBack") null else reply
        }
        assertEquals(CoreStoreError.UnknownCommit, undo(token, receipt.revision).errorOrNull())
        assertEquals(receipt.revision + 1, FoodAdapter.currentRevision())
        reopen()
        assertTrue(projection().undoTokens.isEmpty())
        assertEquals(CoreStoreError.Refused, undo(token, FoodAdapter.currentRevision()).errorOrNull())
        assertEquals(CoreStoreError.Refused, save("take-back").errorOrNull())
        assertTrue(savedIds().isEmpty())
    }

    @Test fun missingReplyBeforeSaveCannotClaimAnIdenticalMeal() = runBlocking<Unit> {
        reopen()
        val original = requireNotNull(save("other").getOrNull())
        val native = FoodAdapter.runtimeCall
        FoodAdapter.runtimeCall = { op, raw -> if (op == "food.quick") null else native(op, raw) }
        val before = FoodAdapter.currentRevision()
        assertEquals(CoreStoreError.UnknownCommit, save("lost").errorOrNull())
        assertTrue(FoodAdapter.currentRevision() > before)
        reopen()
        assertEquals(listOf(original.undoToken), projection().undoTokens)
        assertEquals(original.actionReceiptIds.toSet(), savedIds())
        val retry = requireNotNull(save("lost").getOrNull())
        assertEquals((original.actionReceiptIds + retry.actionReceiptIds).toSet(), savedIds())
        reopen()
        val token = requireNotNull(retry.undoToken)
        assertTrue(undo(token, projection().sourceRevision) is Result.Ok)
        assertEquals(original.actionReceiptIds.toSet(), savedIds())
    }
}
