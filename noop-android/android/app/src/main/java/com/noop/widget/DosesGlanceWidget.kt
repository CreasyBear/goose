package com.noop.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Resources
import androidx.annotation.Keep
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.noop.R
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.ClockPrefs
import com.noop.ui.biohack.formatConsumerCompoundName
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

internal sealed interface DosesWidgetAction {
    data class Take(val scheduleId: String, val dayKey: String) : DosesWidgetAction
    data object Undo : DosesWidgetAction
    data class Open(val uri: String) : DosesWidgetAction
}

/** What one widget shows when several things are true: the first that applies (DESIGN-SPEC-R5 §3.2 ladder). */
internal enum class DoseWidgetState { DUE, OVERDUE, MULTI, LOGGED, LOW, NEXT, NONE, PLACEHOLDER }

/**
 * The doses surfaces' clock, in the reader's 12 / 24 hour choice ([ClockPrefs]). Three widths: [full] for the 4×2 and
 * notifications, [digits] + [meridiem] for the two-line 2×1, and [narrow] for the tight 2×1, whose 10 characters
 * cannot hold `Due 8:00 AM` (ICU's narrow meridiem gives `Due 8:00a`).
 */
internal class DoseClock(val is24: Boolean, private val locale: Locale, val zone: ZoneId) {
    fun digits(sec: Long): String = format(if (is24) "HH:mm" else "h:mm", sec)
    fun meridiem(sec: Long): String? = if (is24) null else format("a", sec)
    fun full(sec: Long): String = meridiem(sec)?.let { "${digits(sec)}\u00A0$it" } ?: digits(sec)
    fun narrow(sec: Long): String = format(if (is24) "HH:mm" else "h:mmaaaaa", sec)
    fun weekday(sec: Long): String = format("EEE", sec)
    fun dayMonth(sec: Long): String = DateTimeFormatter.ofPattern("d MMM", locale).format(Instant.ofEpochSecond(sec).atZone(zone))

    private fun format(pattern: String, sec: Long): String = android.icu.text.SimpleDateFormat(pattern, locale)
        .apply { timeZone = android.icu.util.TimeZone.getTimeZone(zone.id) }
        .format(Date(sec * 1_000L))

    companion object {
        fun of(context: Context, zone: ZoneId = ZoneId.systemDefault()) = DoseClock(ClockPrefs.uses24Hour(context), Locale.getDefault(), zone)
    }
}

/**
 * Everything the doses widget draws in each of its compositions, decided off the composition so the ladder, the
 * privacy rule and the character budgets are testable. The 2×1 ([tight], [line1]/[line2]) never carries a name or an
 * amount; only [lineB] and [lowNamed] may, and only with names shown.
 */
internal data class DosesWidgetModel(
    /** What the 2×1 shows. Low supply takes the 2×1 only when nothing is due or just logged. */
    val state: DoseWidgetState,
    val tight: String,
    val line1: String,
    val line2: String,
    /** `AM` / `PM` after [line2]'s digits on a 12-hour clock, at line 1's size. */
    val meridiem: String? = null,
    /** The two-line 2×1's action, drawn only at 140 dp wide or more. */
    val smallAction: DosesWidgetAction? = null,
    val lineA: String,
    val lineAWarn: Boolean = false,
    val lineB: String,
    /** Row C's left text in the 4×2 (`5 g`, `until 08:17`, `Nothing else today`). */
    val detail: String? = null,
    /** Low supply in row C: the named list (names shown only) and the count form it falls back to. */
    val lowNamed: String? = null,
    val lowCount: String? = null,
    val wideAction: DosesWidgetAction? = null,
    val tapUri: String,
    /** When this was decided, so a running session never swaps a newer model for an older one. */
    val atMs: Long = 0L,
) {
    val smallWarn: Boolean get() = state == DoseWidgetState.OVERDUE || state == DoseWidgetState.LOW
}

/** The store could not be read: open the app, name nothing. */
internal fun dosesPlaceholder(res: Resources): DosesWidgetModel {
    val doses = res.getString(R.string.doses_w_title)
    return DosesWidgetModel(
        DoseWidgetState.PLACEHOLDER, tight = doses, line1 = doses, line2 = res.getString(R.string.doses_w_open),
        lineA = doses, lineB = res.getString(R.string.doses_w_b_tap_to_open), tapUri = GooseWidgetDeepLinks.substances,
    )
}

/** The last surface Taken while it can still be undone: when, and (names shown only) what. */
internal data class DoseLoggedReceipt(val atMs: Long, val name: String?)

internal fun dosesWidgetModel(
    res: Resources,
    state: DoseDueState,
    hideNames: Boolean,
    logged: DoseLoggedReceipt?,
    nowMs: Long,
    clock: DoseClock,
): DosesWidgetModel {
    val nowSec = nowMs / 1_000L
    val substances = GooseWidgetDeepLinks.substances
    val low = state.lowSupply
    val lowCount = low.takeIf { it.isNotEmpty() }?.let { res.getQuantityString(R.plurals.doses_w_c_low_count, it.size, it.size) }
    val lowNamed = low.takeIf { it.isNotEmpty() && !hideNames }?.let { items ->
        res.getString(R.string.doses_w_c_low_named, items.joinToString(", ") { it.name })
    }
    val single = state.due.singleOrNull()
    if (single != null) {
        val sug = single.suggestion
        val at = single.dueAtSec
        val overdue = single.isOverdue(nowSec)
        val uri = GooseWidgetDeepLinks.doseDue(sug.compoundId)
        // Taken only when the store would accept this exact slot; otherwise the action opens the logger on it.
        val action = if (state.takeable == single) DosesWidgetAction.Take(sug.scheduleId, state.dayKey) else DosesWidgetAction.Open(uri)
        return DosesWidgetModel(
            state = if (overdue) DoseWidgetState.OVERDUE else DoseWidgetState.DUE,
            tight = res.getString(if (overdue) R.string.doses_w_tight_late else R.string.doses_w_tight_due, clock.narrow(at)),
            line1 = res.getString(if (overdue) R.string.doses_w_overdue else R.string.doses_w_dose_due),
            line2 = clock.digits(at), meridiem = clock.meridiem(at), smallAction = action,
            lineA = res.getString(if (overdue) R.string.doses_w_a_overdue else R.string.doses_w_a_due, clock.full(at)), lineAWarn = overdue,
            lineB = if (hideNames) res.getQuantityString(R.plurals.doses_w_b_n_doses, 1, 1) else single.name,
            detail = if (hideNames) null else sug.quantity.formatCompact(),
            lowNamed = lowNamed, lowCount = lowCount, wideAction = action, tapUri = uri, atMs = nowMs,
        )
    }
    val n = state.due.size
    if (n > 1) {
        val since = state.due.minOf { it.dueAtSec }
        val open = DosesWidgetAction.Open(substances)
        return DosesWidgetModel(
            state = DoseWidgetState.MULTI,
            tight = res.getString(R.string.doses_w_tight_multi, n),
            line1 = res.getQuantityString(R.plurals.doses_w_n_doses_due, n, n),
            line2 = clock.digits(since), meridiem = clock.meridiem(since), smallAction = open,
            lineA = res.getString(R.string.doses_w_a_since, clock.full(since)),
            lineB = if (hideNames) res.getQuantityString(R.plurals.doses_w_n_doses_due, n, n)
            else res.getString(R.string.doses_w_b_more, state.due.first().name, n - 1),
            lowNamed = lowNamed, lowCount = lowCount, wideAction = open, tapUri = substances, atMs = nowMs,
        )
    }
    // Nothing due: a live Undo outranks low supply, which outranks the quiet state on the 2×1.
    if (logged != null) {
        val at = logged.atMs / 1_000L
        val until = (logged.atMs + DoseLoopPrefs.UNDO_WINDOW_MS) / 1_000L
        return DosesWidgetModel(
            state = DoseWidgetState.LOGGED,
            tight = res.getString(R.string.doses_w_tight_logged),
            line1 = res.getString(R.string.doses_w_logged),
            line2 = clock.digits(at), meridiem = clock.meridiem(at), smallAction = DosesWidgetAction.Undo,
            lineA = res.getString(R.string.doses_w_a_logged, clock.full(at)),
            lineB = logged.name?.takeIf { !hideNames } ?: res.getString(R.string.doses_w_b_dose_logged),
            detail = res.getString(R.string.doses_w_c_until, clock.full(until)),
            lowNamed = lowNamed, lowCount = lowCount, wideAction = DosesWidgetAction.Undo, tapUri = substances, atMs = nowMs,
        )
    }
    val next = state.next
    val nextAt = state.nextAtSec
    val quiet = if (next != null && nextAt != null) {
        val today = Instant.ofEpochSecond(nowSec).atZone(clock.zone).toLocalDate()
        val day = Instant.ofEpochSecond(nextAt).atZone(clock.zone).toLocalDate()
        val name = if (hideNames) res.getString(R.string.doses_w_b_next_dose) else formatConsumerCompoundName(next.compoundId, next.compoundName)
        val nothingElse = res.getString(R.string.doses_w_c_nothing_else_today)
        // Clock times, never "in N hours": the widget redraws only when the due set changes, so a countdown would freeze.
        when {
            !day.isAfter(today) -> DosesWidgetModel(
                DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next, clock.narrow(nextAt)),
                line1 = res.getString(R.string.doses_w_next), line2 = clock.digits(nextAt), meridiem = clock.meridiem(nextAt),
                lineA = res.getString(R.string.doses_w_a_next, clock.full(nextAt)), lineB = name,
                detail = res.getString(R.string.doses_w_c_nothing_due_now), tapUri = substances,
            )
            !day.isAfter(today.plusDays(7)) -> clock.weekday(nextAt).let { weekday ->
                DosesWidgetModel(
                    DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next, weekday),
                    line1 = res.getString(R.string.doses_w_next_day, weekday), line2 = clock.digits(nextAt), meridiem = clock.meridiem(nextAt),
                    lineA = res.getString(R.string.doses_w_a_next, "$weekday ${clock.full(nextAt)}"), lineB = name,
                    detail = nothingElse, tapUri = substances,
                )
            }
            else -> DosesWidgetModel(
                DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next_later),
                line1 = res.getString(R.string.doses_w_next), line2 = clock.dayMonth(nextAt),
                lineA = res.getString(R.string.doses_w_a_next, "${clock.dayMonth(nextAt)} ${clock.full(nextAt)}"), lineB = name,
                detail = nothingElse, tapUri = substances,
            )
        }
    } else {
        DosesWidgetModel(
            DoseWidgetState.NONE, tight = res.getString(R.string.doses_w_tight_none),
            line1 = res.getString(R.string.doses_w_title), line2 = res.getString(R.string.doses_w_none),
            lineA = res.getString(R.string.doses_w_title), lineB = res.getString(R.string.doses_w_b_no_schedule),
            wideAction = DosesWidgetAction.Open(substances), tapUri = substances,
        )
    }
    val withLow = quiet.copy(lowNamed = lowNamed, lowCount = lowCount, atMs = nowMs)
    if (low.isEmpty()) return withLow
    return withLow.copy(
        state = DoseWidgetState.LOW,
        tight = res.getString(R.string.doses_w_tight_low, low.size),
        line1 = res.getString(R.string.doses_w_running_low),
        line2 = res.getQuantityString(R.plurals.doses_w_n_items, low.size, low.size), meridiem = null, smallAction = null,
    )
}

/** Which composition a launcher size gets (DESIGN-SPEC-R5 §3.3–3.4). A 3×1 is a wide two-line; a 3×2 is a 4×2. */
internal enum class DosesLayout { TIGHT, TWO_LINE, WIDE }

internal fun dosesLayout(size: DpSize): DosesLayout = when {
    size.height < 48.dp -> DosesLayout.TIGHT
    size.height < 100.dp || size.width < 180.dp -> DosesLayout.TWO_LINE
    else -> DosesLayout.WIDE
}

internal fun dosesShowsSmallAction(size: DpSize): Boolean = size.width >= 140.dp

/**
 * Row C's low-supply line at this width and font scale: the named list when it fits on the lines row C has left,
 * otherwise the count form, which is fixed copy and never truncates. 11 sp Inter averages about 0.6 em a character.
 */
internal fun dosesLowLine(model: DosesWidgetModel, width: Dp, fontScale: Float): String? {
    val named = model.lowNamed ?: return model.lowCount
    val actionDp = if (model.wideAction != null) 72f else 0f
    val perLine = ((width.value - 24f - actionDp - 8f) / (11f * fontScale * 0.6f)).toInt()
    val lines = if (model.detail == null) 2 else 1
    return if (named.length <= perLine * lines) named else model.lowCount
}

/**
 * What a running Glance session draws. `updateAll` on a live session recomposes it without calling `provideGlance`
 * again, so a model captured there would keep showing what the session started with (the trap [WidgetRevision]
 * documents). This is snapshot state the composition reads, so publishing it recomposes.
 */
internal object DosesWidgetLive {
    val model = mutableStateOf<DosesWidgetModel?>(null)

    /** Monotonic: a reconcile that read the store before a Taken but publishes after it cannot put the old model back. */
    fun publish(next: DosesWidgetModel) = Snapshot.withMutableSnapshot {
        if (next.atMs >= (model.value?.atMs ?: 0L)) model.value = next
    }

    /** The newer of what was last published and what this session computed when it started. */
    fun newest(cold: DosesWidgetModel): DosesWidgetModel = model.value?.takeIf { it.atMs >= cold.atMs } ?: cold
}

/**
 * Home-screen doses widget: when the next dose is due and one action (DESIGN-SPEC-R5 §3). The 2×1 says when, never
 * what; the 4×2 may name the dose. Taken logs through the in-app scheduled-dose path ([DoseDueSlots.take]). Reads
 * the local dose store only.
 */
class DosesGlanceWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(setOf(TIGHT, TWO_LINE, TWO_LINE_ACTION, WIDE, WIDE_3X2))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val cold = runCatchingCancellable { DoseDueLoop.widgetModel(context, System.currentTimeMillis()) }.getOrNull()
            ?: dosesPlaceholder(context.resources)
        val dark = WidgetTheme.isDark(context)
        val pureOled = runCatching { NoopPrefs.pureOled(context) }.getOrDefault(false)
        provideContent { DosesWidgetContent(DosesWidgetLive.newest(cold), dark, pureOled) }
    }

    override fun onCompositionError(context: Context, glanceId: GlanceId, appWidgetId: Int, throwable: Throwable) {
        runCatching {
            val rv = android.widget.RemoteViews(context.packageName, R.layout.noop_widget_error)
            AppWidgetManager.getInstance(context).updateAppWidget(appWidgetId, rv)
        }
    }

    private companion object {
        val TIGHT = DpSize(110.dp, 40.dp)
        val TWO_LINE = DpSize(110.dp, 48.dp)
        val TWO_LINE_ACTION = DpSize(140.dp, 48.dp)
        val WIDE = DpSize(180.dp, 110.dp)
        val WIDE_3X2 = DpSize(230.dp, 110.dp)
    }
}

internal val SCHEDULE_ID_KEY = ActionParameters.Key<String>("scheduleId")
internal val DAY_KEY = ActionParameters.Key<String>("dayKey")

/** The widget's Taken. Writes only if that slot is still the one due dose when the tap lands. Glance builds it by
 *  reflection, and R8 full mode would otherwise drop the no-arg constructor. */
@Keep
class DoseTakenAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        DoseDueLoop.take(context, parameters[SCHEDULE_ID_KEY] ?: return, parameters[DAY_KEY] ?: return)
    }
}

@Keep
class DoseUndoAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        DoseDueLoop.undoLast(context)
    }
}

private class DosesInk(dark: Boolean) {
    val primary = ColorProvider(WidgetTheme.textPrimaryColor(dark))
    val secondary = ColorProvider(WidgetTheme.textSecondaryColor(dark))
    val warning = ColorProvider(WidgetTheme.warningColor(dark))
    val fill = ColorProvider(WidgetTheme.actionFillColor(dark))
}

@Composable
private fun DosesWidgetContent(model: DosesWidgetModel, dark: Boolean, pureOled: Boolean) {
    val context = LocalContext.current
    val size = LocalSize.current
    val ink = DosesInk(dark)
    Box(
        modifier = GlanceModifier.fillMaxSize().background(ColorProvider(WidgetTheme.surfaceColor(dark, pureOled))).cornerRadius(16.dp)
            .clickable(GooseWidgetDeepLinks.action(context, model.tapUri)),
        contentAlignment = Alignment.CenterStart,
    ) {
        when (dosesLayout(size)) {
            DosesLayout.TIGHT -> TightContent(model, ink)
            DosesLayout.TWO_LINE -> TwoLineContent(model, ink, dosesShowsSmallAction(size))
            DosesLayout.WIDE -> WideContent(model, ink, dosesLowLine(model, size.width, context.resources.configuration.fontScale))
        }
    }
}

/** 2×1 under 48 dp: the goose mark and one line; the whole widget is the tap target. */
@Composable
private fun TightContent(model: DosesWidgetModel, ink: DosesInk) {
    val context = LocalContext.current
    Row(GlanceModifier.fillMaxSize().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(
            provider = ImageProvider(R.drawable.ic_widget_goose),
            contentDescription = context.getString(R.string.doses_w_goose_mark),
            modifier = GlanceModifier.width(11.dp).height(12.dp),
            colorFilter = ColorFilter.tint(ink.primary),
        )
        Spacer(GlanceModifier.width(6.dp))
        Text(
            model.tight, maxLines = 1,
            style = TextStyle(color = if (model.smallWarn) ink.warning else ink.primary, fontSize = 12.sp, fontWeight = FontWeight.Medium),
        )
    }
}

/** 2×1 at 48 dp and up (and the 3×1): state word over a large time, and the action from 140 dp wide. */
@Composable
private fun TwoLineContent(model: DosesWidgetModel, ink: DosesInk, showAction: Boolean) {
    Row(GlanceModifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(GlanceModifier.defaultWeight()) {
            Text(
                model.line1, maxLines = 1,
                style = TextStyle(color = if (model.smallWarn) ink.warning else ink.secondary, fontSize = 11.sp, fontWeight = FontWeight.Medium),
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(model.line2, maxLines = 1, style = TextStyle(color = ink.primary, fontSize = 16.sp, fontWeight = FontWeight.Medium))
                model.meridiem?.let {
                    Spacer(GlanceModifier.width(2.dp))
                    Text(it, maxLines = 1, style = TextStyle(color = ink.primary, fontSize = 11.sp, fontWeight = FontWeight.Medium))
                }
            }
        }
        val action = model.smallAction
        if (showAction && action != null) SmallAction(action, ink)
    }
}

/** The 40 × 36 dp square-cornered action: a check, a counter-clockwise arrow, or › when the tap must open the app. */
@Composable
private fun SmallAction(action: DosesWidgetAction, ink: DosesInk) {
    val context = LocalContext.current
    Box(
        modifier = GlanceModifier.size(40.dp, 36.dp).background(ink.fill).cornerRadius(8.dp).clickable(glanceAction(context, action)),
        contentAlignment = Alignment.Center,
    ) {
        when (action) {
            is DosesWidgetAction.Open -> Text(
                context.getString(R.string.doses_w_open_chevron),
                modifier = GlanceModifier.semantics { contentDescription = context.getString(R.string.doses_w_open_description) },
                style = TextStyle(color = ink.primary, fontSize = 18.sp, fontWeight = FontWeight.Medium),
            )
            else -> Image(
                provider = ImageProvider(if (action is DosesWidgetAction.Undo) R.drawable.ic_widget_undo else R.drawable.ic_widget_taken),
                contentDescription = context.getString(if (action is DosesWidgetAction.Undo) R.string.doses_w_undo else R.string.doses_w_taken),
                modifier = GlanceModifier.size(18.dp),
                colorFilter = ColorFilter.tint(ink.primary),
            )
        }
    }
}

/** 4×2 and 3×2: line A (when), line B (what), and row C with the detail, low supply and a labelled action. */
@Composable
private fun WideContent(model: DosesWidgetModel, ink: DosesInk, low: String?) {
    val context = LocalContext.current
    Column(GlanceModifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(
            model.lineA, maxLines = 1,
            style = TextStyle(color = if (model.lineAWarn) ink.warning else ink.secondary, fontSize = 11.sp, fontWeight = FontWeight.Medium),
        )
        // Only a name can run long here; it is the consumer short name already, so it ellipsizes last.
        Text(model.lineB, maxLines = 1, style = TextStyle(color = ink.primary, fontSize = 16.sp, fontWeight = FontWeight.Medium))
        Spacer(GlanceModifier.defaultWeight())
        Row(GlanceModifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight()) {
                model.detail?.let { Text(it, maxLines = 1, style = TextStyle(color = ink.secondary, fontSize = 11.sp)) }
                low?.let { Text(it, maxLines = if (model.detail == null) 2 else 1, style = TextStyle(color = ink.warning, fontSize = 11.sp)) }
            }
            model.wideAction?.let { action ->
                Spacer(GlanceModifier.width(8.dp))
                val label = when (action) {
                    is DosesWidgetAction.Take -> R.string.doses_w_taken
                    DosesWidgetAction.Undo -> R.string.doses_w_undo
                    is DosesWidgetAction.Open -> R.string.doses_w_log
                }
                Box(
                    modifier = GlanceModifier.height(36.dp).background(ink.fill).cornerRadius(8.dp)
                        .padding(horizontal = 12.dp).clickable(glanceAction(context, action)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(context.getString(label), style = TextStyle(color = ink.primary, fontSize = 14.sp, fontWeight = FontWeight.Medium))
                }
            }
        }
    }
}

private fun glanceAction(context: Context, action: DosesWidgetAction): Action = when (action) {
    is DosesWidgetAction.Take -> actionRunCallback<DoseTakenAction>(
        actionParametersOf(SCHEDULE_ID_KEY to action.scheduleId, DAY_KEY to action.dayKey),
    )
    DosesWidgetAction.Undo -> actionRunCallback<DoseUndoAction>()
    is DosesWidgetAction.Open -> GooseWidgetDeepLinks.action(context, action.uri)
}
