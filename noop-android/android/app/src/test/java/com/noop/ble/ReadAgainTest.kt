package com.noop.ble

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** One failed read of the store must not stand for as long as the service runs. */
class ReadAgainTest {
    @Test fun whatWasReadLastStandsUntilTheNextReadSucceeds() = runBlocking {
        var reads = 0
        val errors = mutableListOf<String>()
        val store = flow {
            reads += 1
            if (reads == 1) error("busy")
            emit(reads * 10)
            if (reads == 2) error("locked")
        }
        val seen = store.readAgain(none = 0, everyMs = 1L) { errors += it.message.orEmpty() }.take(4).toList()
        assertEquals(listOf(0, 20, 20, 30), seen)
        assertEquals(listOf("busy", "locked"), errors)
    }
}
