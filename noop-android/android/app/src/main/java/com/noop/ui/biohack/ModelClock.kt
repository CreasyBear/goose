package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.util.Locale

/**
 * The clock the substances and food model text is written in. A screen binds the phone's own 12 / 24 hour formatter
 * with [BindModelClock] before it builds its models, so model-built lines ("Peaks around 10:56 AM") match the rest of
 * the page. With no screen bound (a pure JVM caller) the text falls back to a 24-hour clock.
 */
object ModelClock {
    @Volatile
    var formats: GooseDateFormats = GooseDateFormats(is24Hour = false, locale = Locale.getDefault())
        internal set
}

/** Binds the phone's date and time formatter for model-built text; returns it for the screen's own use. */
@Composable
fun BindModelClock(): GooseDateFormats = rememberGooseDateFormats().also { ModelClock.formats = it }
