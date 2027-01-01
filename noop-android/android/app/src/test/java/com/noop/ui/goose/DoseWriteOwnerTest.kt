package com.noop.ui.goose

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.journalNotWritten
import com.noop.biohack.SaidRefusal
import com.noop.ui.biohack.*

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DoseWriteOwnerTest {
    /** An edit the core refuses says why. It used to read only "The journal could not save this change." */
    @Test fun aRefusedEditSaysWhy() = runTest {
        val owner = DoseWriteOwner()
        owner.submit({
            throw com.noop.core.CoreBiohackException(
                "biohack.doseWrite: refused", com.noop.core.CoreBiohack.DoseRefusalWire("expiredLot", "tirzepatide_sc", "Tirzepatide", "lot_a", "Vial A"),
            )
        }) { fail("a refused edit is not saved") }
        val shown = owner.state.value as DoseWriteState.Failed
        assertEquals("Not saved. Tirzepatide: Vial A has expired.", shown.reason)
    }

    /** `data-22`: the text of an error from the core or from SQLite is for the log. The page has one sentence. */
    @Test fun aFailedWriteNeverShowsTheTextOfTheError() = runTest {
        val ofSqlite = "biohack.commitDose: SQLite error 11: database disk image is malformed - while executing `SELECT compound_id`"
        for (error in listOf(com.noop.core.CoreBiohackException(ofSqlite), IllegalStateException(ofSqlite), IllegalArgumentException(ofSqlite))) {
            val owner = DoseWriteOwner()
            owner.submit({ throw error }) { fail("a failed write is not saved") }
            assertEquals(GooseFormatter.journalNotWritten, (owner.state.value as DoseWriteState.Failed).reason)
            assertEquals("Not saved. ${GooseFormatter.journalNotWritten}", notSavedWords(error))
        }
        val said = com.noop.core.CoreBiohackException("biohack.supplyWrite: Vial A already has this name", said = "Vial A already has this name")
        assertEquals("Not saved. Vial A already has this name", notSavedWords(said))
    }

    @Test fun deniedWriteKeepsDraftAndCaller() = runTest {
        for (action in listOf("save", "edit", "note", "delete")) {
            val owner = DoseWriteOwner()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var saved = 0
            var popped = 0
            val write = launch {
                owner.submit({ entered.complete(Unit); release.await(); throw SaidRefusal("Denied $action") }) { popped++ }
            }
            entered.await()
            assertEquals(DoseWriteState.Pending, owner.state.value)
            owner.submit({ saved++ }) { popped++ }
            assertEquals(0, saved)
            assertEquals(0, popped)
            release.complete(Unit)
            write.join()
            assertEquals(DoseWriteState.Failed("Denied $action"), owner.state.value)
            assertEquals(0, popped)
            owner.submit({ saved++ }) { popped++ }
            assertEquals(1, saved)
            assertEquals(1, popped)
        }
    }
}
