package com.noop.ui.goose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Reference-counted registry of active capture/logger/modal surfaces inside [GooseRoot].
 * Supports overlapping blockers of the same [GooseLandscapeBlocker] kind without premature clearing.
 */
@Stable
internal class GooseOverlayBlockerRegistry {
    private val counts = mutableStateMapOf<GooseLandscapeBlocker, Int>()

    fun acquire(blocker: GooseLandscapeBlocker) {
        counts[blocker] = (counts[blocker] ?: 0) + 1
    }

    fun release(blocker: GooseLandscapeBlocker) {
        val next = (counts[blocker] ?: 0) - 1
        if (next <= 0) {
            counts.remove(blocker)
        } else {
            counts[blocker] = next
        }
    }

    val activeBlockers: Set<GooseLandscapeBlocker>
        get() = counts.entries.mapNotNullTo(LinkedHashSet()) { (k, v) -> k.takeIf { v > 0 } }
}

internal val LocalGooseOverlayBlockerRegistry = staticCompositionLocalOf<GooseOverlayBlockerRegistry?> { null }

internal val LocalGooseLandscapeFullScreenActive = compositionLocalOf { false }

/**
 * Zero-local leaf effect registering an active capture, logger, or modal blocker for the
 * lifetime of the caller's composition, preventing landscape Daily Profile takeover and pinning
 * any enclosing lazy-layout item so viewport-height changes on rotation never dispose active state.
 */
@Composable
internal fun RegisterGooseLandscapeBlocker(blocker: GooseLandscapeBlocker) {
    val registry = LocalGooseOverlayBlockerRegistry.current
    val pinnableContainer = LocalPinnableContainer.current
    if (registry == null && pinnableContainer == null) return
    DisposableEffect(registry, blocker, pinnableContainer) {
        registry?.acquire(blocker)
        val pinHandle = pinnableContainer?.pin()
        onDispose {
            pinHandle?.release()
            registry?.release(blocker)
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Edge-to-edge immersive system-bar controller for full-screen landscape Daily Profile mode.
 *
 * When [immersiveActive] is true, hides `WindowInsetsCompat.Type.systemBars()` with
 * [WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE] and extends into short-edge
 * display cutouts so the obsidian instrument canvas fills 100% of the OLED panel.
 * Unconditionally restores system bars and cutout mode in `onDispose` (zero stuck-hidden-bars bugs).
 */
@Composable
internal fun GooseImmersiveSystemBarsEffect(immersiveActive: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    DisposableEffect(view, immersiveActive) {
        val window = view.context.findActivity()?.window
        val controller = if (window != null) WindowCompat.getInsetsController(window, view) else null
        val prevCutoutMode = if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode
        } else {
            null
        }

        if (immersiveActive && window != null && controller != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                prevCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            ) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }

        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (immersiveActive && window != null && prevCutoutMode != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = prevCutoutMode
                }
            }
        }
    }
}
