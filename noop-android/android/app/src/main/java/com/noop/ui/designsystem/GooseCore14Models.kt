@file:JvmName("GooseHostModels")

package com.noop.ui.designsystem

import com.noop.analytics.spacetime.MicroSleepStage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

typealias Slot = @Composable () -> Unit
typealias Send = (Event) -> Unit

@Immutable
data class Action(val id: String, val label: String, val enabled: Boolean = true, val selected: Boolean? = null)

enum class SpacetimeTrendWindow(val days: Int, val label: String) {
    D21(21, "21d"),
    D90(90, "90d"),
    ;

    companion object {
        fun forDays(days: Int): SpacetimeTrendWindow = if (days == D90.days) D90 else D21
    }
}

@Immutable
data class Event(val id: String, val command: Command) {
    sealed interface Command {
        data object Activate : Command
        data class Select(val optionId: String) : Command
        data class Edit(val text: String) : Command
        data class Adjust(val quantum: Long) : Command
        data class Scrub(val epochMs: Long?) : Command
        data class Push(val key: String) : Command
        data object Pop : Command
        data object Dismiss : Command
        data class Commit(val sessionId: String) : Command
        data class Undo(val receiptId: String) : Command
        data object Retry : Command
    }
}

internal fun Action.emit(send: Send, command: Event.Command = Event.Command.Activate) {
    if (enabled) send(Event(id, command))
}

enum class Tier { Void, Instrument, Slab, Elevated, Dock, GraphCanvas }

@Immutable
sealed interface Wash {
    data object None : Wash
    data class Hero(val signal: Signal) : Wash
    data class Active(val signal: Signal) : Wash
}

/** Core typography descriptors. Legacy text roles remain available on [GooseType]. */
@Immutable
sealed interface Core14Type {
    data class Focal(val sizeSp: Int) : Core14Type
    data class Title(
        val primary: String,
        val secondary: String = "",
        val sizeSp: Int = 28,
        val maxLines: Int = Int.MAX_VALUE,
        val softWrap: Boolean = true,
    ) : Core14Type
    data class Dense(val sizeSp: Int) : Core14Type
    data class Mono(val sizeSp: Int) : Core14Type

    /**
     * The main number of a small card, or the second large number of a card that already has a hero:
     * [GooseType.CaptureReadout] (Space Grotesk 400, 30 sp, tabular), its unit in the one unit style.
     */
    data object CardValue : Core14Type

    /**
     * A number inside a row, a list or a table: [GooseType.MetricNumber] (Inter 600, 20 sp, tabular), or
     * [GooseType.VitalNumber] (Inter 600, 18 sp) when [compact]; its unit in the one unit style.
     */
    data class RowValue(val compact: Boolean = false) : Core14Type
}

fun GooseType.Focal(sizeSp: Int) = Core14Type.Focal(sizeSp)
fun GooseType.Title(primary: String, secondary: String = "", sizeSp: Int = 28) = Core14Type.Title(primary, secondary, sizeSp)
fun GooseType.Dense(sizeSp: Int) = Core14Type.Dense(sizeSp)
fun GooseType.Mono(sizeSp: Int) = Core14Type.Mono(sizeSp)

@Immutable
data class OrbSpec(
    val kind: Kind,
    val glyph: String,
    val action: Action,
    val active: Boolean = false,
    val command: Event.Command = Event.Command.Activate,
    val dimWhenDisabled: Boolean = true,
) {
    enum class Kind { Navigation, Action, Capture, State }
}

@Immutable
data class PillSpec(
    val kind: Kind,
    val actions: List<Action>,
    val selectedId: String? = null,
    val dot: Signal? = null,
    val command: Event.Command = Event.Command.Activate,
    val icon: Icon? = null,
    /** An exact dot hue (a compound's plotted colour) that replaces [dot]'s signal ink, so chip and curve match. */
    val dotColor: Color? = null,
    /** Forces label text to stay on one line without mid-word wrapping (for scrollable chip rows / tabs). */
    val singleLine: Boolean = false,
) {
    enum class Kind { Primary, Glass, Destructive, Segmented, Chip }
    enum class Icon { Clock }
}

@Immutable
data class SeriesTint(val signal: Signal, val compoundSlot: Int? = null)

@Immutable
data class RowSpec(
    val mode: Mode,
    val title: String = "",
    val subtitle: String? = null,
    val timestamp: String? = null,
    val columns: List<Stat> = emptyList(),
    val accessory: Accessory = Accessory.None,
    val action: Action? = null,
    val command: Event.Command = Event.Command.Activate,
    val accent: SeriesTint? = null,
    val microTrack: MicroTrack? = null,
    val disclosureDetail: String? = null,
) {
    enum class Mode { Standard, Compact, StatColumns }
    enum class ProportionStyle { Led, Track }
    data class Stat(val label: String, val value: String)
    sealed interface MicroTrack {
        data class Proportion(val fraction: Double?, val signal: SeriesTint, val style: ProportionStyle) : MicroTrack
        data class Delta(val value: Double?, val domain: ClosedFloatingPointRange<Double>, val neutralZero: Double, val signal: SeriesTint) : MicroTrack
        data class WindowSpan(val startFraction: Double, val endFraction: Double, val nowFraction: Double?, val signal: SeriesTint) : MicroTrack
        data class Spark(val samples: List<Double?>, val highlightIndex: Int?, val signal: SeriesTint) : MicroTrack
    }
    sealed interface Accessory {
        data object None : Accessory
        data class Value(val label: String) : Accessory
        data object Chevron : Accessory
        data object Disclosure : Accessory
        data object ExpandedDisclosure : Accessory
        data class Switch(val checked: Boolean, val action: Action) : Accessory
        data class Stepper(val decrease: OrbSpec, val increase: OrbSpec) : Accessory
        data class Badge(val model: OrbSpec) : Accessory
    }
}

@Immutable
data class FieldSpec(
    val id: String,
    val kind: Kind,
    val value: String,
    val label: String,
    val unit: String? = null,
    val error: String? = null,
    val enabled: Boolean = true,
    val clearLabel: String = "Clear",
) {
    enum class Kind { Text, Numeric, Search, Barcode }
}

@Immutable
data class ScaleSpec(
    val mode: Mode,
    val axis: Axis,
    val min: Long,
    val max: Long,
    val value: Long,
    val step: Long,
    val fine: Boolean = false,
    val unit: String? = null,
    val choices: List<Choice> = emptyList(),
    val enabled: Boolean = true,
    val id: String,
    val label: String,
    val quantum: Double = 1.0,
    val selectedChoiceId: String? = null,
    val instantMs: Long? = null,
    val sessionId: String = id,
    val requiresChoice: Boolean = choices.isNotEmpty(),
    val cyclic: Boolean = false,
    val steppers: Boolean = true,
    val display: String? = null,
    val spoken: String? = null,
    val contextKey: String? = null,
    val controls: Controls = Controls(),
    val hapticsEnabled: Boolean = true,
    val visualHeight: Dp? = null,
    /**
     * VernierBar only: false draws the track, ticks and marker without the scale's own numeral, for a host that prints
     * the value itself (a Today tile). A vertical bar without its numeral then fills the height its host gives it.
     */
    val showsFocal: Boolean = true,
) {
    enum class Mode { PillRuler, RadialDial, VernierBar, DeltaSpectrum }
    enum class Axis { Horizontal, Vertical }
    data class Choice(
        val action: Action,
        val epochMs: Long,
        val contextKey: String? = null,
        val quantum: Long? = null,
    )
    data class Controls(
        val decrease: String = "Decrease",
        val increase: String = "Increase",
        val cancel: String = "Cancel",
        val apply: String = "Apply",
        val fine: String = "Fine 0.25×",
    )

    init {
        require(min <= max && value in min..max && step > 0)
        require(quantum.isFinite() && quantum > 0)
        require(mode != Mode.PillRuler || step % 4L == 0L) {
            "The ruler coarse step must comprise a whole number of quarter steps"
        }
    }
}

@Immutable
sealed interface BarMode {
    data class Top(val back: Action? = null) : BarMode
    data class Dock(val doors: List<Door>, val selectedId: String, val capture: Action? = null) : BarMode {
        init { require(doors.size == 4 && doors.map { it.action.id }.distinct().size == 4) }
    }
    data class Door(val destination: Destination, val action: Action)
    enum class Destination { Today, Journal, Trends, More }
}

enum class ScreenMode { Instrument, Utility }

@Immutable
data class SheetSpec(
    val kind: Kind,
    val sessionId: String,
    val stackKeys: List<String>,
    val dirty: Boolean,
    val keyboardInset: Dp,
    val canCommit: Boolean,
    val receiptId: String? = null,
    val expiryMs: Long? = null,
    val titles: Map<String, Core14Type.Title> = emptyMap(),
    val heightFraction: Float = if (kind == Kind.Confirm) 0.42f else 0.88f,
    val undoMessage: String = "Saved",
    val backLabel: String = "Back",
    val closeLabel: String = "Close",
    val undoLabel: String = "Undo",
    val scrollPane: Boolean = true,
    val undoEnabled: Boolean = true,
    val undoFloating: Boolean = true,
) {
    enum class Kind { Drawer, Confirm, Picker, Undo }
    init { require(stackKeys.distinct().size == stackKeys.size) }
}

enum class CalibrationLabelKind {
    BaselineNights,
    InterferometerNights,
    AlignedEvents,
    ProgramBaselineDays,
    JournalDays,
    LabDraws,
}

@Immutable
data class CalibrationArmsSpec(val withCount: Int, val withoutCount: Int)

@Immutable
data class CalibrationProgressSpec(
    val current: Int,
    val required: Int,
    val trusted: Int? = null,
    val isMet: Boolean,
    val arms: CalibrationArmsSpec? = null,
    val labelKind: CalibrationLabelKind,
)

@Immutable
data class StateSpec(
    val kind: Kind,
    val message: String,
    val action: Action? = null,
    val progress: Double? = null,
    val status: Status? = null,
    val calibration: CalibrationProgressSpec? = null,
    val emptyHint: String? = null,
) {
    enum class Kind { Empty, Loading, ErrorRetry, StatusBanner }
    enum class Status { Sample, Syncing, Calibration, Warning }
}

/** The 36-hour timeline entry on Today; it replaced a simulator strip, whose test tag it must not keep. */
internal const val TODAY_TIMELINE_ENTRY_TAG: String = "today_timeline_entry"

internal fun todayDialAngleDeg(secondOfDay: Int): Float {
    val turn = Math.floorMod(secondOfDay, 86_400) / 86_400f
    return ((90f - turn * 360f) % 360f + 360f) % 360f
}

data class TodayDialArc(val startAngleDeg: Float, val sweepDeg: Float, val stage: MicroSleepStage)

@Immutable
data class GooseStatCell(
    val label: String,
    val value: String,
    val sub: String? = null,
    val valueColor: Color? = null,
    val onClick: (() -> Unit)? = null,
)

@Immutable
data class GooseProportionShare(
    val fraction: Float,
    val color: Color,
    val hatched: Boolean = false,
    val outlined: Boolean = false,
    val dashed: Boolean = false,
)

const val PK_LUMINANCE_BIN_COUNT = 96

data class PkCurveSample(val low: Double, val nominal: Double, val high: Double)

class PkLuminanceLaneModel(
    val compoundId: String,
    val label: String,
    val alphas: FloatArray,
) {
    override fun equals(other: Any?): Boolean =
        other is PkLuminanceLaneModel && compoundId == other.compoundId && label == other.label &&
            alphas.contentEquals(other.alphas)

    override fun hashCode(): Int =
        arrayOf(compoundId, label, alphas.contentHashCode()).contentHashCode()
}

data class PkLuminanceStripModel(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val lanes: List<PkLuminanceLaneModel>,
    val bedtimeFraction: Float?,
    val isBedtimeCaution: Boolean,
)
