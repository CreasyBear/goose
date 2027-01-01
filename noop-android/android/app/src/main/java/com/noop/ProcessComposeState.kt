package com.noop

import androidx.annotation.MainThread
import com.noop.core.CoreCompoundPlaces
import com.noop.widget.DosesWidgetLive
import com.noop.widget.WidgetRevision

/**
 * Compose state that lives for the whole process is made here: once, on the main thread, before anything can compose.
 * Made on first touch by another thread, it cannot be read by a page that is already being composed, and the app ends.
 */
@MainThread
internal fun makeProcessComposeState(): List<Any> =
    // Naming an object makes it, and its state with it.
    listOf(CoreCompoundPlaces, DosesWidgetLive, WidgetRevision)
