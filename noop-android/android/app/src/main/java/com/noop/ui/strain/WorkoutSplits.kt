package com.noop.ui.strain

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.noop.prefs.UnitSystem
import com.noop.ui.UnitFormatter
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.util.Locale
import kotlin.math.roundToInt

/** Each zone's share (zones 1 to 5, in order) of [totalS] seconds; a track never claims more than the whole. */
internal fun zoneFractions(zoneSeconds: List<Double>, totalS: Double): List<Float> =
    if (totalS <= 0.0) List(5) { 0f } else List(5) { z -> ((zoneSeconds.getOrNull(z) ?: 0.0) / totalS).toFloat().coerceIn(0f, 1f) }

/** "Km 3" for a full split, the remainder's own distance ("0.4 km") for the closing part split. */
internal fun splitLabel(split: WorkoutSplitMath.Split, system: UnitSystem): String =
    if (split.full) "${UnitFormatter.distanceUnit(system).replaceFirstChar { it.uppercase() }} ${split.index}"
    else UnitFormatter.distanceFromMeters(split.distanceM, system)

/** Zone fractions as proportion-track shares in the theme's zone colours. */
internal fun zoneShares(fractions: List<Float>, zoneColors: List<androidx.compose.ui.graphics.Color>): List<GooseProportionShare> =
    fractions.mapIndexed { z, f -> GooseProportionShare(f, zoneColors[z]) }

/** The zone (1 to 5) holding the most time, or null when none holds any. */
internal fun dominantZone(zoneSeconds: List<Double>): Int? =
    zoneSeconds.indices.maxByOrNull { zoneSeconds[it] }?.takeIf { zoneSeconds[it] > 0.0 }?.plus(1)

// ---- Detail splits (DESIGN-SPEC-R5 §6.2) ----

/** A closing part split shorter than this is not a row; its distance stays in the total. */
internal const val MIN_PARTIAL_SPLIT_M = 100.0

/** Distance moved while paused past this is named under the splits, so the header and the table never silently disagree. */
internal const val PAUSED_DISTANCE_NOTE_M = 10.0

private const val SPLITS_HEAD = 3
private const val SPLITS_TAIL = 10

/** The splits that get a row: every full split and a closing part split of at least [MIN_PARTIAL_SPLIT_M]. */
internal fun shownSplits(result: WorkoutSplitMath.Result): List<WorkoutSplitMath.Split> =
    result.splits.filter { it.full || it.distanceM >= MIN_PARTIAL_SPLIT_M }

/** One line of the split list: a split, or the inline cut that stands for the hidden middle. */
internal sealed interface SplitLine {
    data class One(val split: WorkoutSplitMath.Split) : SplitLine
    data class Cut(val hidden: List<WorkoutSplitMath.Split>) : SplitLine
}

/**
 * Collapse the middle, never the tail (A11): more than 14 rows show the first 3, one cut row and the last 10, so a
 * marathon is 14 lines, not 42. Up to 14 rows there is at most one split to hide, so all are shown.
 */
internal fun splitLines(splits: List<WorkoutSplitMath.Split>, expanded: Boolean): List<SplitLine> {
    val middle = splits.size - SPLITS_HEAD - SPLITS_TAIL
    // Hiding one split behind a cut row of the same height saves nothing (R4 B1).
    if (expanded || middle <= 1) return splits.map { SplitLine.One(it) }
    return splits.take(SPLITS_HEAD).map { SplitLine.One(it) } +
        SplitLine.Cut(splits.subList(SPLITS_HEAD, SPLITS_HEAD + middle)) +
        splits.takeLast(SPLITS_TAIL).map { SplitLine.One(it) }
}

private val WorkoutSplitMath.Split.speed: Double get() = if (durationS > 0.0) distanceM / durationS else 0.0

/**
 * The neutral speed bar's length (display mapping only): `(v − 0.7·vmin) / (vmax − 0.7·vmin)`, kept in 0.05..1 so a
 * slow split still shows. All splits at one speed (or no speed) read as full bars.
 */
internal fun splitSpeedFraction(speed: Double, vMin: Double, vMax: Double): Float {
    val floor = 0.7 * vMin
    val span = vMax - floor
    if (!(span > 0.0) || !speed.isFinite()) return 1f
    return ((speed - floor) / span).toFloat().coerceIn(0.05f, 1f)
}

/** "148 · Z3": the split's rounded BPM and its dominant zone; "148" with no zone model; "—" with no heart rate. */
internal fun splitHrText(split: WorkoutSplitMath.Split): String {
    val bpm = WorkoutSplitMath.splitBpm(split) ?: return "—"
    return dominantZone(split.zoneSeconds)?.let { "$bpm · Z$it" } ?: "$bpm"
}

/** The index column: `1`, `2`, … for full splits; the part split's own distance in the unit (`0.23`). */
internal fun splitIndexText(split: WorkoutSplitMath.Split, system: UnitSystem): String =
    if (split.full) "${split.index}"
    else String.format(Locale.US, "%.2f", split.distanceM / WorkoutSplitMath.unitMeters(system))

/** "KM · PACE /km · BPM · ZONE": the column header, which is also the zone key. */
internal fun splitColumnHeader(system: UnitSystem): String {
    val unit = UnitFormatter.distanceUnit(system)
    return "${unit.uppercase()} · PACE /$unit · BPM · ZONE"
}

/** The footer rows under the splits: key, value, and the delta that says what the value means. */
internal fun splitFooterRows(
    result: WorkoutSplitMath.Result,
    workoutDistanceM: Double?,
    system: UnitSystem,
): List<Triple<String, String, String?>> = buildList {
    add(Triple("Moving distance", UnitFormatter.distanceFromMeters(result.totalDistanceM, system), null))
    // B6 b: GPS keeps counting displacement during a pause; the splits do not. Name the difference.
    val paused = (workoutDistanceM ?: 0.0) - result.totalDistanceM
    if (paused > PAUSED_DISTANCE_NOTE_M) {
        add(Triple("Moved while paused", UnitFormatter.distanceFromMeters(paused, system), "not in splits"))
    }
    result.decoupling?.let(WorkoutSplitMath::decouplingText)?.let { add(Triple("Pa:HR drift", it, "first half vs second half")) }
}

/** "… 29 middle splits ›" and "km 4–32 · fastest 4:48 at km 18" for the cut row. */
internal fun splitCutText(hidden: List<WorkoutSplitMath.Split>, system: UnitSystem): Pair<String, String> {
    val unit = UnitFormatter.distanceUnit(system)
    val fastest = hidden.filter { it.full }.minByOrNull { it.paceSecPerKm ?: Double.MAX_VALUE }
    val range = "$unit ${hidden.first().index}–${hidden.last().index}"
    val sub = fastest?.let { "$range · fastest ${paceFigure(it, system)} at $unit ${it.index}" } ?: range
    return "… ${hidden.size} middle splits ›" to sub
}

/** "5:12": the pace without its unit; the column header carries the unit. */
private fun paceFigure(split: WorkoutSplitMath.Split, system: UnitSystem): String =
    UnitFormatter.paceFromSecPerKm(split.paceSecPerKm, system).substringBefore(' ')

/**
 * The split table of a GPS session (one question per element, A10): pace per kilometre or mile, the split's BPM and
 * dominant zone as text, and one neutral speed bar. A route that came without times says so once and shows no row
 * that would contradict the header's distance (B6 a).
 */
/**
 * Why there is no split row: an imported route without times can't be split; a timed route that moved under 100 m
 * (or not at all) is too short. Never the first claim for a phone-recorded route (R4 A1).
 */
internal fun splitsEmptyCaption(result: WorkoutSplitMath.Result?, untimedRoute: Boolean): String = when {
    untimedRoute -> "This route came without times, so it can’t be split"
    result != null && result.totalDistanceM > 0.0 -> "Under 100 m · too short to split"
    else -> "Too short to split"
}

@Composable
internal fun WorkoutSplits(
    result: WorkoutSplitMath.Result?,
    unitSystem: UnitSystem,
    workoutDistanceM: Double?,
    untimedRoute: Boolean,
) {
    val tokens = GooseTheme.tokens
    val unit = UnitFormatter.distanceUnit(unitSystem)
    val rows = result?.let(::shownSplits).orEmpty()
    GooseSection(
        title = "Splits",
        trailingDoor = listOfNotNull("Per $unit", result?.let { UnitFormatter.distanceFromMeters(it.totalDistanceM, unitSystem) }).joinToString(" · "),
    ) {
        if (result == null || rows.isEmpty()) {
            Text(splitsEmptyCaption(result, untimedRoute), style = GooseType.Caption.copy(color = tokens.contentTertiary))
            return@GooseSection
        }
        var expanded by rememberSaveable(result.splits.size) { mutableStateOf(false) }
        val full = rows.filter { it.full }.ifEmpty { rows }
        val vMin = full.minOf { it.speed }
        val vMax = full.maxOf { it.speed }
        val fastest = full.takeIf { it.size >= 2 }?.maxByOrNull { it.speed }
        val slowest = full.takeIf { it.size >= 2 }?.minByOrNull { it.speed }?.takeIf { it != fastest }
        Text(splitColumnHeader(unitSystem), style = GooseType.Caption.copy(color = tokens.contentTertiary))
        splitLines(rows, expanded).forEach { line ->
            when (line) {
                is SplitLine.Cut -> {
                    val (title, sub) = splitCutText(line.hidden, unitSystem)
                    GooseRecordRow(title = title, subtitle = sub, onClick = { expanded = true }, showChevron = false)
                }
                is SplitLine.One -> {
                    val s = line.split
                    val zone = WorkoutSplitMath.splitBpm(s)?.let { dominantZone(s.zoneSeconds) }
                    GooseRecordRow(
                        title = paceFigure(s, unitSystem),
                        timeText = splitIndexText(s, unitSystem),
                        subtitle = when (s) { fastest -> "fastest"; slowest -> "slowest"; else -> null },
                        subtitleColor = if (s == fastest) tokens.contentPrimary else tokens.contentTertiary,
                        trailingContent = {
                            val text = splitHrText(s)
                            Text(
                                buildAnnotatedString {
                                    if (zone == null) append(text) else {
                                        append(text.substringBefore("Z$zone"))
                                        withStyle(SpanStyle(color = tokens.zoneColors[zone - 1])) { append("Z$zone") }
                                    }
                                },
                                style = GooseType.TabularSmall.copy(color = if (zone == null && text == "—") tokens.contentTertiary else tokens.contentPrimary),
                            )
                        },
                        belowContent = {
                            GooseProportionTrack(
                                shares = listOf(GooseProportionShare(splitSpeedFraction(s.speed, vMin, vMax), tokens.contentSecondary)),
                                thickness = GooseSpacing.TrackThin,
                            )
                        },
                        showChevron = false,
                    )
                }
            }
        }
        splitFooterRows(result, workoutDistanceM, unitSystem).forEach { (key, value, delta) ->
            GooseKeyValueRow(key = key, value = value, delta = delta, showRule = false)
        }
    }
}

// ---- Live time in zone (DESIGN-SPEC-R5 §6.3) ----

/** The live screen's readout: the newest full split and the session's time in each zone so far. */
internal data class LiveSplitState(
    val lastSplit: String?,
    val zoneFractions: List<Float>,
    val zoneMinutes: List<Double>,
    /** False until the first heart-rate sample: the zones then read `—`, never zero minutes. */
    val hasHr: Boolean = true,
)

internal fun liveSplitState(
    points: List<com.noop.location.RoutePoint>,
    samples: List<com.noop.ui.goose.TimedDatum>,
    windowStartS: Long,
    nowS: Long,
    zoneModel: GooseWorkoutHrMath.ZoneModel,
    system: UnitSystem,
): LiveSplitState {
    val splits = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(system), samples, zoneModel)
    val slices = WorkoutZoneMath.computeActiveZoneSlicesFromSamples(
        samples, com.noop.ui.goose.EpochWindow(windowStartS, nowS), zoneModel,
    )
    val minutes = slices.map { it.minutes }
    val total = minutes.sum()
    return LiveSplitState(
        lastSplit = WorkoutSplitMath.lastSplitLine(splits, system),
        zoneFractions = zoneFractions(minutes, total),
        zoneMinutes = minutes,
        hasHr = samples.isNotEmpty(),
    )
}

/** The five zone cells: `12m`, an hour or more as `1:05`, and `—` for every zone while waiting for heart rate. */
internal fun liveZoneCellValues(state: LiveSplitState): List<String> = List(5) { z ->
    if (!state.hasHr) return@List "—"
    val m = (state.zoneMinutes.getOrNull(z) ?: 0.0).roundToInt()
    if (m >= 60) "${m / 60}:${(m % 60).toString().padStart(2, '0')}" else "${m}m"
}

/** `TIME IN ZONE` · `MOSTLY Z3`: one zone track, five zone cells and the newest split. Waiting draws an empty outline. */
@Composable
internal fun LiveTimeInZone(state: LiveSplitState) {
    val tokens = GooseTheme.tokens
    val dominant = if (state.hasHr) dominantZone(state.zoneMinutes) else null
    GooseSection(title = "Time in zone", trailingDoor = dominant?.let { "Mostly Z$it" }) {
        GooseProportionTrack(
            shares = if (state.hasHr) zoneShares(state.zoneFractions, tokens.zoneColors)
            else listOf(GooseProportionShare(1f, tokens.contentTertiary, outlined = true)),
            thickness = GooseSpacing.TrackThick,
        )
        GooseStatStrip(
            cells = liveZoneCellValues(state).mapIndexed { z, v ->
                GooseStatCell(label = "Z${z + 1}", value = v, valueColor = if (state.hasHr) tokens.zoneColors[z] else tokens.contentTertiary)
            },
            showTopRule = false,
            showBottomRule = false,
        )
        state.lastSplit?.let { GooseKeyValueRow(key = "Last split", value = it, showRule = false) }
    }
}
