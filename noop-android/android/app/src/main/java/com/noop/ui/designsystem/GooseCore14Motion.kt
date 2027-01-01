package com.noop.ui.designsystem

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Immutable

enum class Level { L0, L1, L2, L2_5, L3 }

@Immutable
data class MotionPlan(
    val durationMs: Int?,
    val stiffness: Float? = null,
    val dampingRatio: Float? = null,
    val translationDp: Float = 0f,
    val scale: Float = 1f,
    val alpha: Float = 1f,
    val scrim: Float = 0f,
    val visiblePeekDp: Float = 0f,
    val progress: Float = 1f,
    val complete: Boolean = true,
)

fun GooseMotion.resolve(level: Level, reduced: Boolean, progress: Float? = null): MotionPlan {
    val p = if (reduced) 1f else progress?.takeUnless { it.isNaN() }?.coerceIn(0f, 1f) ?: 1f
    val plan = when (level) {
        Level.L0 -> MotionPlan(coreFade.durationMillis, alpha = p)
        Level.L1 -> MotionPlan(corePush.durationMillis, translationDp = GooseSpacing.coreShift.value * (1 - p))
        Level.L2 -> MotionPlan(null, coreRise.stiffness, coreRise.dampingRatio, translationDp = GooseSpacing.coreShift.value * (1 - p), scrim = coreScrimAlpha * p)
        Level.L2_5 -> MotionPlan(
            coreDeck.durationMillis,
            translationDp = -GooseSpacing.corePeek.value * p,
            scale = 1 - (1 - coreDeckScale) * p,
            scrim = p,
            visiblePeekDp = GooseSpacing.corePeek.value * p,
        )
        Level.L3 -> MotionPlan(coreFeedback.durationMillis, scale = 1 - (1 - PRESS_SCALE) * p)
    }
    return if (reduced) {
        plan.copy(durationMs = 0, stiffness = null, dampingRatio = null)
    } else plan.copy(progress = p, complete = p == 1f)
}

fun GooseMotion.detent(previous: Long, next: Long, elapsedMs: Long, enabled: Boolean): Boolean =
    enabled && previous != next && elapsedMs >= 55L

fun GooseMotion.drillTransition(isPush: Boolean): ContentTransform = if (isPush) {
    (slideInHorizontally(tween(180, easing = FastOutSlowInEasing)) { it / 12 } +
        fadeIn(tween(180, easing = FastOutSlowInEasing))) togetherWith
        fadeOut(tween(120, easing = FastOutSlowInEasing))
} else {
    fadeIn(tween(150, easing = FastOutSlowInEasing)) togetherWith
        (androidx.compose.animation.slideOutHorizontally(tween(150, easing = FastOutSlowInEasing)) { it / 10 } +
            fadeOut(tween(150, easing = FastOutSlowInEasing)))
}
