package com.noop.ui.designsystem.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseDoorIsActive
import com.noop.ui.designsystem.LocalGooseReducedMotion
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.delay

/** One part of a breath and how long it lasts. A part of 0 seconds is left out. */
@Immutable
data class GooseBreathPhase(val kind: Kind, val seconds: Int) {
    enum class Kind { In, Hold, Out }
}

@Immutable
sealed interface GooseBreathState {
    /** Not started. */
    data object Ready : GooseBreathState

    /** [since] is on the clock of `now`: what lies between them is how long the user has breathed. */
    data class Running(val since: Long) : GooseBreathState

    /** [after] so many seconds of breathing. */
    data class Paused(val after: Double) : GooseBreathState

    data class Done(val minutes: Int) : GooseBreathState
}

/**
 * Where a breath is after some seconds. The same arithmetic as `GooseBreathClock` in `GooseBreath.swift`. It knows only the
 * clock, so after a call or a locked phone it is right.
 */
internal object GooseBreathClock {
    /**
     * [number] counts the parts since the start, so that each change has a number of its own. [left] is whole seconds, from the
     * length of the part down to 1. [size] is 0 at the smallest ring and 1 at the largest.
     */
    data class Place(val phase: GooseBreathPhase, val number: Int, val left: Int, val size: Double)

    /** Null for a pattern that lasts no time at all. */
    fun place(pattern: List<GooseBreathPhase>, after: Double): Place? {
        val parts = pattern.filter { it.seconds > 0 }
        val whole = parts.sumOf { it.seconds }
        if (whole <= 0) return null
        val seconds = if (after.isFinite()) after.coerceAtLeast(0.0) else 0.0
        val rounds = floor(seconds / whole)
        var into = seconds - rounds * whole
        var index = 0
        while (index < parts.lastIndex && into >= parts[index].seconds) {
            into -= parts[index].seconds
            index += 1
        }
        val part = parts[index]
        return Place(
            phase = part,
            number = rounds.toInt() * parts.size + index,
            left = ceil(part.seconds - into).toInt().coerceIn(1, part.seconds),
            size = size(parts, index, into),
        )
    }

    /**
     * Breathing in grows the ring and breathing out takes it back. Parts of one kind in a row share the way, also from the end
     * of one breath into the start of the next. A hold stands where the part before it ended.
     */
    private fun size(parts: List<GooseBreathPhase>, index: Int, into: Double): Double {
        val kind = parts[index].kind
        if (kind == GooseBreathPhase.Kind.Hold) {
            for (step in 1..parts.size) {
                when (parts[(index - step + parts.size) % parts.size].kind) {
                    GooseBreathPhase.Kind.In -> return 1.0
                    GooseBreathPhase.Kind.Out -> return 0.0
                    GooseBreathPhase.Kind.Hold -> Unit
                }
            }
            return 0.0
        }
        var before = 0
        var after = 0
        if (parts.all { it.kind == kind }) {
            // Nothing turns it round, so it starts anew with each breath.
            before = parts.take(index).sumOf { it.seconds }
            after = parts.drop(index + 1).sumOf { it.seconds }
        } else {
            var step = index + parts.size - 1
            while (parts[step % parts.size].kind == kind) before += parts[step-- % parts.size].seconds
            step = index + 1
            while (parts[step % parts.size].kind == kind) after += parts[step++ % parts.size].seconds
        }
        val share = ((before + into) / (before + parts[index].seconds + after)).coerceIn(0.0, 1.0)
        return if (kind == GooseBreathPhase.Kind.In) share else 1 - share
    }
}

/**
 * Which parts the page has still to hear of. The same rule as `GooseBreathCues` in `GooseBreath.swift`.
 *
 * Each part is told once, when it begins. A guide that starts, or is first shown while it runs, tells the part it stands in.
 * One that was paused or hidden tells nothing of the time between, and the part it comes back in only if it has not been told.
 */
internal class GooseBreathCues {
    private var told: Int? = null

    /** The last look was at this same run, with nothing hidden between. */
    private var unbroken = false
    private var state: GooseBreathState = GooseBreathState.Ready
    private var pattern: List<GooseBreathPhase> = emptyList()

    /** [number] is the part it stands in now, or null while it is not running or cannot be seen. */
    fun next(pattern: List<GooseBreathPhase>, state: GooseBreathState, number: Int?): List<GooseBreathPhase> {
        if (isNewSession(state) || pattern != this.pattern) {
            told = null
            unbroken = false
        }
        this.state = state
        this.pattern = pattern
        val parts = pattern.filter { it.seconds > 0 }
        if (state !is GooseBreathState.Running || number == null || parts.isEmpty()) {
            unbroken = false
            return emptyList()
        }
        val last = told
        val whole = unbroken
        told = number
        unbroken = true
        // A slow frame can step over a part. It is told all the same.
        if (whole && last != null && number > last) return (last + 1..number).map { parts[it % parts.size] }
        return if (number == last) emptyList() else listOf(parts[number % parts.size])
    }

    private fun isNewSession(next: GooseBreathState): Boolean {
        val was = state
        return when (next) {
            GooseBreathState.Ready, is GooseBreathState.Done -> true
            is GooseBreathState.Running -> was is GooseBreathState.Running && was.since != next.since
            is GooseBreathState.Paused -> false
        }
    }
}

private val BreathHeight = 232.dp
private val SmallestRing = 128.dp
private val LargestRing = 216.dp
private val RingWidth = 3.dp

/** Often enough for the seconds, when the ring does not move. */
private const val STILL_MS = 100L

/**
 * A guide to breathe with, on Stress: a ring that grows while the user breathes in, stands still while they hold, and goes
 * back while they breathe out. The twin of `GooseBreath.swift`: same name, same parameters, same sizes. It holds no data, so
 * it has no glow and no fill.
 *
 * - [pattern]: one breath, from its first part.
 * - [now]: seconds on the clock of `Running.since`, with their fraction. To go on after a pause without a jump, let
 *   `now() - since` start at the seconds in `Paused.after`.
 * - [changed]: called once for each part as it begins, the first one included, for the tap and the sound. See
 *   [GooseBreathCues].
 *
 * The buttons, the tap, the sound and the end of the session are the page's. While it runs the screen stays on. When it cannot
 * be seen, because the user went back, to another tab or out of the app, it stops at once: no call, no word from TalkBack, and
 * the phone may lock. The time goes on by the clock, so it is right when they come back, unless the page paused it.
 *
 * With reduced motion the ring stands still at its largest, and the word, the seconds and the tap do the work.
 *
 * The words stand inside the ring when every text a session shows fits in it at its smallest: the pattern, and each word with
 * its longest count. Otherwise, with a long pattern, a long part or larger text, they stand under it for the whole session. So
 * the ring never crosses them, and they never change places while it runs.
 */
@Composable
fun GooseBreath(
    pattern: List<GooseBreathPhase>,
    state: GooseBreathState,
    now: () -> Double,
    changed: (GooseBreathPhase) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalGooseReducedMotion.current
    val latestNow by rememberUpdatedState(now)
    val latestChanged by rememberUpdatedState(changed)
    // Read inside the loop, so that a change of the setting does not break off the run.
    val latestReduced by rememberUpdatedState(reducedMotion)
    fun placeNow(): GooseBreathClock.Place? = when (state) {
        // The ring is at its smallest before the start and at the end.
        GooseBreathState.Ready, is GooseBreathState.Done -> null
        is GooseBreathState.Running -> GooseBreathClock.place(pattern, latestNow() - state.since)
        is GooseBreathState.Paused -> GooseBreathClock.place(pattern, state.after)
    }
    var place by remember(pattern, state) { mutableStateOf(placeNow()) }
    val cues = remember { GooseBreathCues() }
    val view = LocalView.current
    // A page that goes is told so at once, and stops one frame later. It makes no sound in that frame.
    val doorIsActive = LocalGooseDoorIsActive.current
    val latestDoorIsActive by rememberUpdatedState(doorIsActive)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(pattern, state, lifecycle, view) {
        cues.next(pattern, state, number = null)
        if (state !is GooseBreathState.Running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            view.keepScreenOn = true
            try {
                while (true) {
                    val here = placeNow() ?: break
                    if (latestDoorIsActive) place = here
                    cues.next(pattern, state, here.number.takeIf { latestDoorIsActive }).forEach { latestChanged(it) }
                    if (latestReduced) delay(STILL_MS) else withInfiniteAnimationFrameNanos {}
                }
            } finally {
                view.keepScreenOn = false
                cues.next(pattern, state, number = null)
            }
        }
    }

    // Only the ring reads every frame. The words change with the part, and the number with the second.
    val left by remember(pattern, state) { derivedStateOf { place?.left } }
    val kind by remember(pattern, state) { derivedStateOf { place?.phase?.kind } }
    val words = breathWords(pattern, state, kind)
    val tokens = GooseTheme.tokens
    Layout(
        modifier = modifier
            .fillMaxWidth()
            // Each word is said once as it changes, and no seconds.
            .clearAndSetSemantics {
                contentDescription = words
                if (doorIsActive) liveRegion = LiveRegionMode.Polite
            },
        content = {
            Canvas(Modifier.size(LargestRing)) {
                fun ring(across: Float, width: Float) = Stroke(width) to (across - width) / 2
                val smallest = SmallestRing.toPx()
                val largest = LargestRing.toPx()
                for (across in listOf(smallest, largest)) {
                    val (stroke, radius) = ring(across, 1.dp.toPx())
                    drawCircle(tokens.faintLine, radius, style = stroke)
                }
                val size = if (reducedMotion) 1f else (place?.size ?: 0.0).toFloat()
                val (stroke, radius) = ring(smallest + (largest - smallest) * size, RingWidth.toPx())
                drawCircle(tokens.textPrimary, radius, style = stroke)
            }
            BreathText(words, left)
            // What else the session shows, for the room it needs. It is only asked for its size.
            sessionTexts(pattern).forEach { (words, left) -> BreathText(words, left) }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val high = BreathHeight.roundToPx()
        val gap = GooseSpacing.S12.roundToPx()
        val clear = (SmallestRing - RingWidth * 2).toPx()
        val widest = (SmallestRing - RingWidth * 2 - 10.dp).roundToPx()
        val texts = measurables.drop(1)
        // All of them inside the circle, corners too. A line of text has 4 empty above and below its letters.
        val inside = texts.all {
            val across = min(it.maxIntrinsicWidth(Constraints.Infinity), widest)
            hypot(across / 2f, (it.minIntrinsicHeight(widest) / 2f - 4.dp.toPx()).coerceAtLeast(0f)) <= clear / 2
        }
        val ring = measurables[0].measure(Constraints())
        val text = measurables[1].measure(Constraints(maxWidth = if (inside) widest else width))
        val below = max(text.height, texts.maxOf { it.minIntrinsicHeight(width) })
        layout(width, if (inside) high else high + gap + below) {
            ring.place((width - ring.width) / 2, (high - ring.height) / 2)
            text.place((width - text.width) / 2, if (inside) (high - text.height) / 2 else high + gap)
        }
    }
}

@Composable
private fun BreathText(words: String, left: Int?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        GooseText(words, GooseType.RowTitle.copy(textAlign = TextAlign.Center))
        left?.let { GooseText(it.toString(), GooseType.PageTitle, digits = true) }
    }
}

/** "4 in, 6 out" */
private fun readyWords(pattern: List<GooseBreathPhase>): String = pattern.filter { it.seconds > 0 }.joinToString(", ") {
    val word = when (it.kind) {
        GooseBreathPhase.Kind.In -> "in"
        GooseBreathPhase.Kind.Hold -> "hold"
        GooseBreathPhase.Kind.Out -> "out"
    }
    "${it.seconds} $word"
}

private fun breathWords(pattern: List<GooseBreathPhase>, state: GooseBreathState, kind: GooseBreathPhase.Kind?): String = when (state) {
    GooseBreathState.Ready -> readyWords(pattern)
    is GooseBreathState.Done -> "${GooseFormatter.duration(state.minutes.toDouble()).text} done"
    is GooseBreathState.Running, is GooseBreathState.Paused -> kind?.let(::breathWord).orEmpty()
}

private fun breathWord(kind: GooseBreathPhase.Kind): String = when (kind) {
    GooseBreathPhase.Kind.In -> "Breathe in"
    GooseBreathPhase.Kind.Hold -> "Hold"
    GooseBreathPhase.Kind.Out -> "Breathe out"
}

/** Every text a session shows before its end, each count at its longest. */
private fun sessionTexts(pattern: List<GooseBreathPhase>): List<Pair<String, Int?>> =
    listOf(readyWords(pattern) to null) + GooseBreathPhase.Kind.entries.mapNotNull { kind ->
        pattern.filter { it.kind == kind && it.seconds > 0 }.maxOfOrNull { it.seconds }?.let { breathWord(kind) to it }
    }
