package com.noop.ui.goose

import com.noop.ui.biohack.*

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DoseWriteOwnerTest {
    @Test fun earlierDetailCannotPublishAfterANewerReadOrFoodRevision() = kotlinx.coroutines.test.runTest {
        val owner = DoseDetailReadOwner()
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        var foodRevision = 1
        val a = launch { owner.refresh({ foodRevision == 1 }) {
            waiting.await()
            DoseDetailLoadState(DoseDetailState.Unavailable("older"))
        } }
        testScheduler.runCurrent()
        foodRevision++
        owner.refresh({ true }) { DoseDetailLoadState(DoseDetailState.Unavailable("current")) }
        waiting.complete(Unit)
        a.join()
        assertEquals(DoseDetailState.Unavailable("current"), owner.state.value.state)
        owner.refresh({ false }) { DoseDetailLoadState(DoseDetailState.Failed) }
        assertEquals(DoseDetailState.Unavailable("current"), owner.state.value.state)
    }

    @Test fun deniedWriteKeepsDraftAndCaller() = runTest {
        for (action in listOf("save", "edit", "note", "delete")) {
            val owner = DoseWriteOwner()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var saved = 0
            var popped = 0
            val write = launch {
                owner.submit({ entered.complete(Unit); release.await(); error("Denied $action") }) { popped++ }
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
