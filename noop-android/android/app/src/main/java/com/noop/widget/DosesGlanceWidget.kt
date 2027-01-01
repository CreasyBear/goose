package com.noop.widget

import com.noop.domain.GooseSessionClocks
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Resources
import androidx.annotation.Keep
import androidx.annotation.StringRes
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
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionSendBroadcast
import android.content.Intent
import com.noop.notif.DoseDueActionReceiver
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
import com.noop.biohack.JournalShutException
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreBiohack
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.biohack.formatConsumerCompoundName
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface DosesWidgetAction {
    /** [drawn] is [DueDose.drawn] of the dose that the card shows. */
    data class Take(val drawn: String) : DosesWidgetAction
    data object Undo : DosesWidgetAction
    data class Open(val uri: String) : DosesWidgetAction
}

/** What one widget shows when several things are true: the first that applies (DESIGN-SPEC-R5 §3.2 ladder). */
internal enum class DoseWidgetState { DUE, OVERDUE, MULTI, LOGGED, LOW, NEXT, NONE, PLACEHOLDER }

/** The doses widget's and notifications' clock: the app's one clock ([GooseClockText]) and the days beside it. */
internal class DoseClock(private val locale: Locale, val zone: ZoneId) {
    fun time(sec: Long): String = com.noop.domain.GooseClockText.of(sec, zone)
    fun weekday(sec: Long): String = format("EEE", sec)
    fun dayMonth(sec: Long): String = DateTimeFormatter.ofPattern("d MMM", locale).format(Instant.ofEpochSecond(sec).atZone(zone))

    private fun format(pattern: String, sec: Long): String = android.icu.text.SimpleDateFormat(pattern, locale)
        .apply { timeZone = android.icu.util.TimeZone.getTimeZone(zone.id) }
        .format(Date(sec * 1_000L))

    companion object {
        fun of(zone: ZoneId = com.noop.domain.GooseSessionClocks.current().zone) = DoseClock(Locale.getDefault(), zone)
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
    val generation: Long = 0L,
    val offer: DoseOffer? = null,
    val undo: UndoToken? = null,
    val hidden: Boolean = true,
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

/** The dose journal does not open: the core's words, no dose, and nothing to take. The tap opens the app. */
internal fun dosesShut(hold: CoreBiohack.JournalHoldWire, nowMs: Long): DosesWidgetModel = DosesWidgetModel(
    DoseWidgetState.PLACEHOLDER, tight = hold.outsideMessage, line1 = hold.outsideTitle, line2 = hold.outsideMessage,
    lineA = hold.outsideTitle, lineB = hold.outsideMessage, tapUri = GooseWidgetDeepLinks.substances, atMs = nowMs,
)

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
        val overdue = single.isOverdue
        val uri = if (hideNames) GooseWidgetDeepLinks.LOG_DOSE else GooseWidgetDeepLinks.doseDue(sug.compoundId)
        // Taken only when the store would accept this exact slot, and the card names the dose; otherwise the action opens the logger on it.
        val action = if (state.takeable == single && !hideNames) DosesWidgetAction.Take(single.drawn) else DosesWidgetAction.Open(uri)
        return DosesWidgetModel(
            state = if (overdue) DoseWidgetState.OVERDUE else DoseWidgetState.DUE,
            tight = res.getString(if (overdue) R.string.doses_w_tight_late else R.string.doses_w_tight_due, clock.time(at)),
            line1 = res.getString(if (overdue) R.string.doses_w_overdue else R.string.doses_w_dose_due),
            line2 = clock.time(at), smallAction = action,
            lineA = res.getString(if (overdue) R.string.doses_w_a_overdue else R.string.doses_w_a_due, clock.time(at)), lineAWarn = overdue,
            lineB = if (hideNames) res.getQuantityString(R.plurals.doses_w_b_n_doses, 1, 1) else single.name,
            detail = if (hideNames) null else GooseFormatter.amount(sug.quantity.amount, sug.quantity.unit).text,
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
            line2 = clock.time(since), smallAction = open,
            lineA = res.getString(R.string.doses_w_a_since, clock.time(since)),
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
            line2 = clock.time(at), smallAction = DosesWidgetAction.Undo,
            lineA = res.getString(R.string.doses_w_a_logged, clock.time(at)),
            lineB = logged.name?.takeIf { !hideNames } ?: res.getString(R.string.doses_w_b_dose_logged),
            detail = res.getString(R.string.doses_w_c_until, clock.time(until)),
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
                DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next, clock.time(nextAt)),
                line1 = res.getString(R.string.doses_w_next), line2 = clock.time(nextAt),
                lineA = res.getString(R.string.doses_w_a_next, clock.time(nextAt)), lineB = name,
                detail = res.getString(R.string.doses_w_c_nothing_due_now), tapUri = substances,
            )
            !day.isAfter(today.plusDays(7)) -> clock.weekday(nextAt).let { weekday ->
                DosesWidgetModel(
                    DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next, weekday),
                    line1 = res.getString(R.string.doses_w_next_day, weekday), line2 = clock.time(nextAt),
                    lineA = res.getString(R.string.doses_w_a_next, "$weekday ${clock.time(nextAt)}"), lineB = name,
                    detail = nothingElse, tapUri = substances,
                )
            }
            else -> DosesWidgetModel(
                DoseWidgetState.NEXT, tight = res.getString(R.string.doses_w_tight_next_later),
                line1 = res.getString(R.string.doses_w_next), line2 = clock.dayMonth(nextAt),
                lineA = res.getString(R.string.doses_w_a_next, "${clock.dayMonth(nextAt)} ${clock.time(nextAt)}"), lineB = name,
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
        line2 = res.getQuantityString(R.plurals.doses_w_n_items, low.size, low.size), smallAction = null,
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
        val previous = model.value
        if (previous == null || next.generation > previous.generation ||
            next.generation == previous.generation && next.atMs >= previous.atMs) model.value = next
    }

    /** The newer of what was last published and what this session computed when it started. */
    fun newest(cold: DosesWidgetModel): DosesWidgetModel = model.value?.takeIf {
        it.generation > cold.generation || it.generation == cold.generation && it.atMs >= cold.atMs
    } ?: cold
}

/**
 * Home-screen doses widget: when the next dose is due and one action (DESIGN-SPEC-R5 §3). The 2×1 says when, never
 * what; the 4×2 may name the dose. Taken logs through the in-app scheduled-dose path ([DoseDueSlots.take]). Reads
 * the local dose store only.
 */
class DosesGlanceWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(setOf(TIGHT, TWO_LINE, TWO_LINE_ACTION, WIDE, WIDE_3X2))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val read = GooseSessionClocks.current().capture()
        val generationAtRead = DoseDueLoop.currentGeneration(context)
        val cold = runCatchingCancellable { DoseDueLoop.widgetModel(context, read.epochMs, read.zone) }.getOrElse { failure ->
            if (failure is JournalShutException) dosesShut(failure.hold, read.epochMs).copy(generation = generationAtRead)
            else dosesPlaceholder(context.resources).copy(generation = generationAtRead)
        }
        provideContent {
            val generation = DoseDueLoop.currentGeneration(context)
            val model = DosesWidgetLive.newest(cold)
            val safe = model.takeIf {
                !DoseDueLoop.isSourceUnavailable(context) && it.generation == generation && (it.hidden || !DoseLoopPrefs.hideCompoundNames(context))
            } ?: dosesPlaceholder(context.resources).copy(generation = generation)
            DosesWidgetBody(WidgetState(generation, WidgetTheme.isDark(context), doses = safe,
                pureOled = runCatchingCancellable { NoopPrefs.pureOled(context) }.getOrDefault(false)), LocalSize.current)
        }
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

/** Keep the reflected names for installed pre-token RemoteViews. These taps can only refresh. */
@Keep
class DoseTakenAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val deadline = DoseActionDeadline.fromBudgetMs()
        if (DoseDueLoop.awaitActionAdmission(context, deadline) == ColdActionAdmission.Sample) return
        DoseDueLoop.requestReconcileOrFallbackAlarm(context, deadline)
        sayNothingDone(context, R.string.doses_n_not_logged, R.string.doses_n_out_of_date)
    }
}

/** A tap on a widget or a bar that did nothing is answered: what, and why. */
internal suspend fun sayNothingDone(context: Context, @StringRes what: Int, @StringRes why: Int) {
    if (DoseDueLoop.isSampleContext(context)) return
    val said = "${context.getString(what)}. ${context.getString(why)}"
    withContext(Dispatchers.Main.immediate) { android.widget.Toast.makeText(context, said, android.widget.Toast.LENGTH_LONG).show() }
}

@Keep
class DoseUndoAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val deadline = DoseActionDeadline.fromBudgetMs()
        if (DoseDueLoop.awaitActionAdmission(context, deadline) == ColdActionAdmission.Sample) return
        DoseDueLoop.requestReconcileOrFallbackAlarm(context, deadline)
        sayNothingDone(context, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text)
    }
}

private class DosesInk(dark: Boolean) {
    val primary = ColorProvider(WidgetTheme.textPrimaryColor(dark))
    val secondary = ColorProvider(WidgetTheme.textSecondaryColor(dark))
    val warning = ColorProvider(WidgetTheme.warningColor(dark))
    val fill = ColorProvider(WidgetTheme.actionFillColor(dark))
}

@Composable
internal fun DosesWidgetBody(state: WidgetState, size: DpSize) {
    val context = LocalContext.current
    val model = state.doses ?: dosesPlaceholder(context.resources)
    val dark = state.dark
    val pureOled = state.pureOled
    val ink = DosesInk(dark)
    Box(
        modifier = GlanceModifier.fillMaxSize().background(ColorProvider(WidgetTheme.surfaceColor(dark, pureOled))).cornerRadius(16.dp)
            .clickable(GooseWidgetDeepLinks.action(context, model.tapUri, state.generation)),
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
            }
        }
        val action = model.smallAction
        if (showAction && action != null) SmallAction(action, model, ink)
    }
}

/** The 40 × 36 dp square-cornered action: a check, a counter-clockwise arrow, or › when the tap must open the app. */
@Composable
private fun SmallAction(action: DosesWidgetAction, model: DosesWidgetModel, ink: DosesInk) {
    val context = LocalContext.current
    Box(
        modifier = GlanceModifier.size(40.dp, 36.dp).background(ink.fill).cornerRadius(8.dp).clickable(glanceAction(context, action, model)),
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
                        .padding(horizontal = 12.dp).clickable(glanceAction(context, action, model)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(context.getString(label), style = TextStyle(color = ink.primary, fontSize = 14.sp, fontWeight = FontWeight.Medium))
                }
            }
        }
    }
}

/** Glance reuses a PendingIntent for the same view. Its filter identity must change with the command,
 * even when a launcher has kept a previous RemoteViews or a callback is delivered after a restart. */
internal object DoseWidgetCommand {
    private const val TAKE = "com.noop.widget.TAKE"
    private const val UNDO = "com.noop.widget.UNDO"

    fun handles(intent: Intent): Boolean = intent.action == TAKE || intent.action == UNDO

    fun intent(context: Context, model: DosesWidgetModel, action: DosesWidgetAction): Intent? {
        val (verb, identity) = when (action) {
            is DosesWidgetAction.Take -> TAKE to (model.offer?.publication ?: return null)
            DosesWidgetAction.Undo -> UNDO to (model.undo?.wire ?: return null)
            is DosesWidgetAction.Open -> return null
        }
        return Intent(context, DoseDueActionReceiver::class.java).setAction(verb)
            .addCategory("com.noop.widget.$identity")
            .putExtra("operation", identity).putExtra("generation", model.generation)
    }

    suspend fun handle(
        context: Context,
        intent: Intent,
        admissionTimeoutMs: Long = DoseDueLoop.RECEIVER_ACTION_BUDGET_MS,
        deadline: DoseActionDeadline = DoseActionDeadline.fromBudgetMs(admissionTimeoutMs),
    ): Boolean {
        if (!handles(intent)) return false
        when (DoseDueLoop.awaitActionAdmission(context, deadline)) {
            ColdActionAdmission.Sample -> return true
            ColdActionAdmission.Refused,
            ColdActionAdmission.TimedOut -> {
                if (intent.action == TAKE) {
                    sayNothingDone(context, R.string.doses_n_not_logged, R.string.doses_n_not_saved)
                } else {
                    sayNothingDone(context, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text)
                }
                return true
            }
            ColdActionAdmission.Admitted -> Unit
        }
        val generation = intent.getLongExtra("generation", -1L)
        val identity = intent.getStringExtra("operation")
        if (identity == null || !intent.hasCategory("com.noop.widget.$identity") || generation != DoseDueLoop.currentGeneration(context)) {
            DoseDueLoop.requestReconcileOrFallbackAlarm(context, deadline)
            if (intent.action == TAKE) {
                sayNothingDone(context, R.string.doses_n_not_logged, R.string.doses_n_out_of_date)
            } else {
                sayNothingDone(context, R.string.doses_n_not_undone, R.string.doses_n_out_of_date)
            }
            return true
        }
        if (intent.action == TAKE) {
            val offer = DoseOffer(generation, identity, false)
            suspend fun deliverWidgetTake(outcome: DoseReceiverTakeOutcome) {
                when (outcome) {
                    DoseReceiverTakeOutcome.Sample,
                    DoseReceiverTakeOutcome.CommitInProgress,
                    DoseReceiverTakeOutcome.AlreadyCommittedByOffer -> Unit
                    DoseReceiverTakeOutcome.VerificationNeeded ->
                        sayNothingDone(context, R.string.doses_n_check_logged, R.string.doses_n_check_logged_text)
                    DoseReceiverTakeOutcome.TimedOut,
                    DoseReceiverTakeOutcome.Refused ->
                        sayNothingDone(context, R.string.doses_n_not_logged, R.string.doses_n_not_saved)
                    is DoseReceiverTakeOutcome.Finished -> if (outcome.result == DoseTakeResult.JournalShut) {
                        sayNothingDone(context, R.string.doses_n_not_logged, R.string.doses_n_not_saved)
                    } else {
                        outcome.whyNot?.let { sayNothingDone(context, R.string.doses_n_not_logged, it) }
                    }
                }
            }
            val outcome = DoseDueLoop.takeFromReceiver(context, offer, deadline) { detachedFailure ->
                deliverWidgetTake(detachedFailure)
            }
            deliverWidgetTake(outcome)
        } else {
            val token = UndoToken.parse(identity)?.takeIf { it.generation == generation } ?: run {
                DoseDueLoop.requestReconcileOrFallbackAlarm(context, deadline)
                sayNothingDone(context, R.string.doses_n_not_undone, R.string.doses_n_out_of_date)
                return true
            }
            suspend fun deliverWidgetUndo(outcome: DoseReceiverUndoOutcome) {
                when (outcome) {
                    DoseReceiverUndoOutcome.Sample,
                    DoseReceiverUndoOutcome.CommitInProgress -> Unit
                    is DoseReceiverUndoOutcome.TimedOut,
                    is DoseReceiverUndoOutcome.Refused ->
                        sayNothingDone(context, R.string.doses_n_not_undone, R.string.doses_n_not_undone_text)
                    is DoseReceiverUndoOutcome.Completed ->
                        outcome.result.whyNot?.let { (what, why) -> sayNothingDone(context, what, why) }
                }
            }
            val outcome = DoseDueLoop.undoFromReceiver(context, token, deadline) { detachedFailure ->
                deliverWidgetUndo(detachedFailure)
            }
            deliverWidgetUndo(outcome)
        }
        return true
    }
}

@OptIn(androidx.glance.ExperimentalGlanceApi::class)
private fun glanceAction(context: Context, action: DosesWidgetAction, model: DosesWidgetModel): Action {
    val command = DoseWidgetCommand.intent(context, model, action)
    return if (command != null) actionSendBroadcast(command)
    else GooseWidgetDeepLinks.action(context, GooseWidgetDeepLinks.LOG_DOSE, model.generation)
}
