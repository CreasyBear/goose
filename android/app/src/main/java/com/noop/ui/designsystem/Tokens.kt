@file:JvmName("GooseHostTheme")

package com.noop.ui.designsystem

import android.app.Activity
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.noop.prefs.NoopPrefs
import com.noop.ui.installGooseDesign

@Composable
fun GooseTheme(
    tokens: GooseTokens = GooseDarkTokens,
    pureOled: Boolean = false,
    highContrast: Boolean = false,
    reducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
    }
    val resolvedReducedMotion = reducedMotion ?: if (!view.isInEditMode) {
        runCatching {
            Settings.Global.getFloat(
                view.context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    } else {
        false
    }
    val platform = LocalHapticFeedback.current
    val haptics = remember(view, platform) {
        object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                if (!view.isInEditMode && NoopPrefs.vibrationEnabled(view.context)) {
                    platform.performHapticFeedback(hapticFeedbackType)
                }
            }
        }
    }
    // The tactile engine also checks the host view before using a hardware composition.
    if (!view.isInEditMode) {
        val enabled by remember(view) { NoopPrefs.vibrationEnabledFlow(view.context) }
            .collectAsState(initial = NoopPrefs.vibrationEnabled(view.context))
        if (!enabled) DisposableEffect(view) {
            val original = view.isHapticFeedbackEnabled
            view.isHapticFeedbackEnabled = false
            onDispose { view.isHapticFeedbackEnabled = original }
        }
    }
    val resolvedTokens = resolveGooseTokens(tokens, pureOled, highContrast)
    CompositionLocalProvider(
        LocalHapticFeedback provides haptics,
        LocalGooseTokens provides resolvedTokens,
        LocalGooseReducedMotion provides resolvedReducedMotion,
        LocalGoosePureOled provides pureOled,
        LocalGooseHighContrast provides highContrast,
    ) {
        MaterialTheme(
            colorScheme = gooseColorScheme(resolvedTokens),
            typography = Typography(
                displayLarge = SpineType.HeroLight,
                headlineMedium = SpineType.HeroMedium,
                titleMedium = SpineType.CardTitle,
                bodyLarge = MaterialBody.copy(color = resolvedTokens.contentPrimary),
                bodyMedium = MaterialBody,
                bodySmall = SpineType.Caption,
                labelMedium = SpineType.TabularSmall,
                labelSmall = SpineType.Overline,
            ),
            content = content,
        )
    }
}

/**
 * What a Material `Text` with no style draws: 14/20 in the old secondary grey, as before [SpineType.Body] became 15/21.
 * Screens rebuilt on the Goose UI system use `GooseText`, so this goes with the last Material `Text`.
 */
private val MaterialBody = run {
    // A preview or a Compose test can enter the app theme without creating NoopApplication.
    installGooseDesign()
    SpineType.Body.copy(
        color = GooseDarkTokens.contentSecondary,
        fontSize = SpineType.RowMedium.fontSize,
        lineHeight = SpineType.CardTitle.lineHeight,
    )
}
