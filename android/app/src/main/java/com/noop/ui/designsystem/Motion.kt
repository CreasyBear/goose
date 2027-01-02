package com.noop.ui.designsystem

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Neural-Cortex motion specs, foveated attenuation constants, and reduced-motion helpers.
 */
object GooseMotion {
    val settle = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
    val lock = spring<Float>(dampingRatio = 1f, stiffness = 450f)
    val sheet = spring<Float>(dampingRatio = 0.85f, stiffness = 380f)
    val press = tween<Float>(durationMillis = 100, easing = FastOutSlowInEasing)
    val attenuate = tween<Float>(durationMillis = 160)
    val restore = tween<Float>(durationMillis = 220)

    const val PRESS_SCALE = 0.97f
    const val FOVEATED_PERIPHERAL_ALPHA = 0.32f
    const val FOVEATED_HIGH_CONTRAST_ALPHA = 0.75f
    const val FOCUS_PEER_ALPHA = 0.18f
    const val RAW_SAMPLE_ALPHA = 0.55f

    val coreRise = spring<Float>(dampingRatio = 0.88f, stiffness = 380f)
    val coreFade = tween<Float>(durationMillis = 160, easing = FastOutSlowInEasing)
    val corePush = tween<Float>(durationMillis = 260, easing = FastOutSlowInEasing)
    val coreDeck = tween<Float>(durationMillis = 240, easing = FastOutSlowInEasing)
    val coreFeedback = tween<Float>(durationMillis = 200, easing = FastOutSlowInEasing)

    const val coreDeckScale = 0.955f
    const val coreScrimAlpha = 0.62f
    const val coreHeroAlpha = 0.22f
    const val coreActiveAlpha = 0.14f

    fun <T> specOrSnap(reducedMotion: Boolean, spec: AnimationSpec<T>): AnimationSpec<T> =
        if (reducedMotion) snap() else spec

    fun peripheralAlpha(highContrast: Boolean): Float =
        if (highContrast) FOVEATED_HIGH_CONTRAST_ALPHA else FOVEATED_PERIPHERAL_ALPHA
}

private data class GoosePressScaleElement(
    val enabled: Boolean,
    val pressedScale: Float,
    val reducedMotion: Boolean,
) : ModifierNodeElement<GoosePressScaleNode>() {
    override fun create(): GoosePressScaleNode =
        GoosePressScaleNode(enabled, pressedScale, reducedMotion)

    override fun update(node: GoosePressScaleNode) {
        node.update(enabled, pressedScale, reducedMotion)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "goosePressScale"
        properties["enabled"] = enabled
        properties["pressedScale"] = pressedScale
        properties["reducedMotion"] = reducedMotion
    }
}

private class GoosePressScaleNode(
    private var enabled: Boolean,
    private var pressedScale: Float,
    private var reducedMotion: Boolean,
) : Modifier.Node(),
    PointerInputModifierNode,
    DrawModifierNode,
    CompositionLocalConsumerModifierNode {

    private var currentScale: Float = 1f
    private var isPressed: Boolean = false
    private var animJob: Job? = null

    fun update(enabled: Boolean, pressedScale: Float, reducedMotion: Boolean) {
        this.enabled = enabled
        this.pressedScale = pressedScale
        this.reducedMotion = reducedMotion
        if (!enabled && (isPressed || currentScale != 1f)) {
            isPressed = false
            animateTo(1f)
        }
    }

    private fun isReducedMotionActive(): Boolean =
        reducedMotion || (isAttached && currentValueOf(LocalGooseReducedMotion))

    private fun animateTo(target: Float) {
        if (!isAttached) {
            currentScale = target
            return
        }
        if (isReducedMotionActive()) {
            animJob?.cancel()
            animJob = null
            if (currentScale != target) {
                currentScale = target
                invalidateDraw()
            }
            return
        }
        if (currentScale == target && animJob?.isActive != true) return
        animJob?.cancel()
        animJob = coroutineScope.launch {
            val anim = Animatable(currentScale)
            anim.animateTo(
                targetValue = target,
                animationSpec = GooseMotion.specOrSnap(reducedMotion = false, spec = GooseMotion.press),
            ) {
                currentScale = value
                invalidateDraw()
            }
            currentScale = target
            invalidateDraw()
        }
    }

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (!enabled) return
        when (pass) {
            PointerEventPass.Initial -> {
                if (pointerEvent.type == PointerEventType.Press && !isPressed) {
                    if (pointerEvent.changes.any { it.pressed && !it.isConsumed }) {
                        isPressed = true
                        animateTo(pressedScale)
                    }
                }
            }
            PointerEventPass.Final -> {
                if (!isPressed) return
                when (pointerEvent.type) {
                    PointerEventType.Move -> {
                        if (pointerEvent.changes.any { it.isConsumed } ||
                            pointerEvent.changes.none { it.pressed }
                        ) {
                            isPressed = false
                            animateTo(1f)
                        }
                    }
                    PointerEventType.Release, PointerEventType.Exit -> {
                        if (pointerEvent.changes.none { it.pressed }) {
                            isPressed = false
                            animateTo(1f)
                        }
                    }
                }
            }
            PointerEventPass.Main -> Unit
        }
    }

    override fun onCancelPointerInput() {
        if (isPressed || currentScale != 1f) {
            isPressed = false
            animateTo(1f)
        }
    }

    override fun onDetach() {
        animJob?.cancel()
        animJob = null
        isPressed = false
        currentScale = 1f
    }

    override fun ContentDrawScope.draw() {
        val s = currentScale
        if (s == 1f) {
            drawContent()
        } else {
            scale(scaleX = s, scaleY = s) {
                this@draw.drawContent()
            }
        }
    }
}

/**
 * Zero-allocation press-down scale modifier using [ModifierNodeElement].
 * Starts animation immediately on [PointerEventPass.Initial] press and snaps when [reducedMotion] is true.
 */
fun Modifier.goosePressScale(
    enabled: Boolean = true,
    pressedScale: Float = GooseMotion.PRESS_SCALE,
    reducedMotion: Boolean = false,
): Modifier = this.then(
    GoosePressScaleElement(
        enabled = enabled,
        pressedScale = pressedScale,
        reducedMotion = reducedMotion,
    ),
)

/**
 * Combines [goosePressScale] with semantic [clickable].
 */
fun Modifier.goosePressable(
    enabled: Boolean = true,
    pressedScale: Float = GooseMotion.PRESS_SCALE,
    role: Role? = Role.Button,
    onClick: () -> Unit,
): Modifier = this
    .goosePressScale(enabled = enabled, pressedScale = pressedScale)
    .clickable(
        enabled = enabled,
        role = role,
        onClick = onClick,
    )

fun View.performGooseClockTick() {
    if (!com.noop.prefs.NoopPrefs.vibrationEnabled(context)) return
    performHapticFeedback(
        if (Build.VERSION.SDK_INT >= 21) HapticFeedbackConstants.CLOCK_TICK else HapticFeedbackConstants.KEYBOARD_TAP,
    )
}

fun View.performGooseGestureEnd() {
    if (!com.noop.prefs.NoopPrefs.vibrationEnabled(context)) return
    if (Build.VERSION.SDK_INT >= 30) {
        performHapticFeedback(HapticFeedbackConstants.GESTURE_END)
    }
}
