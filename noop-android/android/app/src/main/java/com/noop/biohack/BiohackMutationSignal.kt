package com.noop.biohack

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object BiohackMutationSignal {
    private val _generation = MutableStateFlow(0L)
    val generation: StateFlow<Long> = _generation.asStateFlow()

    /**
     * A write of the dose journal has landed. Every write that can open or close the slot of a dose says so here before it returns.
     * The pages, the widget and the reminder then read the journal again. The core has ended the snooze of a dose that was taken or skipped.
     */
    fun noteCommitted() = _generation.update { it + 1 }
}
