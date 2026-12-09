package com.noop.ui.nutrition

import androidx.compose.runtime.Composable
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.rememberGooseDateFormats
import java.util.Locale

internal object NutritionClock {
    @Volatile
    var formats: GooseDateFormats = GooseDateFormats(is24Hour = false, locale = Locale.US)
}

@Composable
internal fun BindNutritionClock(): GooseDateFormats =
    rememberGooseDateFormats().also { NutritionClock.formats = it }
