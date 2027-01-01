package com.noop.ui.designsystem.components

import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.predictiveBackPreview
import com.noop.ui.findActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** What stands at the top of a sheet beside its title. */
sealed interface GooseSheetLeading {
    data object Close : GooseSheetLeading

    /** A pane inside the sheet: back stands in place of close. */
    data class Back(val run: () -> Unit) : GooseSheetLeading
}

/** The page above a sheet that fills the screen. */
private val SheetTopGap = 8.dp

/** Pulled down this far, or let go this fast, the sheet is to close. */
private val PullToClose = 120.dp
private val FlingToClose = 1_000.dp

/**
 * The one sheet. The twin of `GooseSheet.swift`. It opens over everything, in a window of its own.
 *
 * - [paneLine] says which dose or compound a pane is for: `For 0.25 mg Semaglutide (SC Weekly)`. [paneMark] is that
 *   compound's mark before it.
 * - [action]: one quiet button at the right of the title, such as "Add vial" with [actionIcon] before it. Without room it goes under
 *   the title, at the left.
 * - [content] scrolls, 20 from the sides and 24 under the title. [footer] is pinned, normally a [GooseSheetFooter]. With the
 *   keyboard open it stands on top of it.
 *
 * **It never closes by itself.** The close button, a swipe down, a tap outside and system back all call [dismiss], once.
 * When something was typed, [dismiss] sets [question]. Otherwise it takes the sheet away. While [question] stands, each of
 * the four gives its safe answer instead, so nothing typed is lost without a yes. In a pane, system back goes back a pane.
 */
@Composable
fun GooseSheet(
    title: String,
    dismiss: () -> Unit,
    footer: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    paneLine: String? = null,
    paneMark: GooseMark? = null,
    leading: GooseSheetLeading = GooseSheetLeading.Close,
    action: GooseAction? = null,
    actionIcon: GooseIcon? = null,
    question: GooseSheetQuestion? = null,
    content: @Composable () -> Unit,
) {
    val closing by rememberUpdatedState(GooseSheetClosing(question, dismiss))
    val back = leading as? GooseSheetLeading.Back
    val goBack by rememberUpdatedState(newValue = { if (question == null && back != null) back.run() else closing.close() })
    Dialog(
        onDismissRequest = { goBack() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SheetWindow()
        // True for what is there when the sheet opens. Saved, so turning the phone is not another opening.
        var opens by rememberSaveable { mutableStateOf(true) }
        LaunchedEffect(Unit) { opens = false }
        var backProgress by remember { mutableFloatStateOf(0f) }
        PredictiveBackHandler { progress ->
            try {
                progress.collect { backProgress = it.progress }
                backProgress = 0f
                goBack()
            } catch (cancelled: CancellationException) {
                backProgress = 0f
                throw cancelled
            }
        }

        val reduced = LocalGooseReducedMotion.current
        val rise = remember { Animatable(if (reduced) 1f else 0f) }
        LaunchedEffect(Unit) { rise.animateTo(1f, GooseMotion.specOrSnap(reduced, GooseMotion.sheet)) }

        var pulled by remember { mutableFloatStateOf(0f) }
        val density = LocalDensity.current
        val settle: suspend (Float) -> Unit = { velocity ->
            if (pulled > with(density) { PullToClose.toPx() } || (pulled > 0f && velocity > with(density) { FlingToClose.toPx() })) closing.close()
            // It goes back up. When the caller took the sheet away, there is nothing left to see of this.
            animate(pulled, 0f, animationSpec = GooseMotion.specOrSnap(reduced, GooseMotion.sheet)) { value, _ -> pulled = value }
        }
        val latestSettle by rememberUpdatedState(settle)
        val pull = remember {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.Drag || available.y >= 0f || pulled <= 0f) return Offset.Zero
                    val before = pulled
                    pulled = (pulled + available.y).coerceAtLeast(0f)
                    return Offset(0f, pulled - before)
                }

                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.Drag || available.y <= 0f) return Offset.Zero
                    pulled += available.y
                    return Offset(0f, available.y)
                }

                override suspend fun onPreFling(available: Velocity): Velocity {
                    if (pulled <= 0f) return Velocity.Zero
                    latestSettle(available.y)
                    return available
                }
            }
        }

        Box(modifier.fillMaxSize()) {
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = rise.value.coerceIn(0f, 1f) }
                    .background(GooseTheme.tokens.coreScrim)
                    .clickable(remember { MutableInteractionSource() }, indication = null) { closing.close() }
                    .clearAndSetSemantics {},
            )
            GooseSheetPanel(
                title = title,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .statusBarsPadding()
                    .padding(top = SheetTopGap)
                    .fillMaxSize()
                    .graphicsLayer { translationY = size.height * (1f - rise.value) + pulled }
                    .predictiveBackPreview { backProgress }
                    .nestedScroll(pull)
                    .draggable(
                        rememberDraggableState { delta -> pulled = (pulled + delta).coerceAtLeast(0f) },
                        Orientation.Vertical,
                        onDragStopped = { velocity -> settle(velocity) },
                    ),
                paneLine = paneLine,
                paneMark = paneMark,
                back = back?.let { GooseSheetCorner(run = it.run) },
                close = if (back == null) GooseSheetCorner(run = { closing.close() }) else null,
                action = action,
                actionIcon = actionIcon,
                question = question,
                insets = WindowInsets.ime.union(WindowInsets.navigationBars),
                footer = footer,
            ) {
                GooseSheetScroll { CompositionLocalProvider(LocalGooseSheetOpens provides opens) { content() } }
            }
        }
    }
}

/**
 * What reads this is there as its sheet opens. Only then may a field take the keyboard by itself: nobody is typing yet. False on a
 * page, in a pane that comes later, and for a view that goes and comes back.
 */
internal val LocalGooseSheetOpens = compositionLocalOf { false }

/** The sheet's panel gives it, and what scrolls in the sheet says in it whether it has. */
private val LocalSheetScrolled = compositionLocalOf<MutableState<Boolean>?> { null }

/** What every way of closing a sheet does. There is one, so none of them can skip the question. */
internal class GooseSheetClosing(private val question: GooseSheetQuestion?, private val dismiss: () -> Unit) {
    fun close() {
        if (question == null) dismiss() else question.safe?.run?.invoke()
    }
}

/** The sheet draws its own dimming and its own way in, so the window adds none. */
@Composable
private fun SheetWindow() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    SideEffect {
        window.setDimAmount(0f)
        // Below Android 11 the keyboard reports its height only to a window that makes room for it.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
}

/** Back or close, at a top corner of the sheet. */
internal class GooseSheetCorner(val label: String? = null, val enabled: Boolean = true, val run: () -> Unit)

// The drawing

/** The text above a question stays readable: 4.5 to 1 and more for what is in primary. */
private const val DIMMED = 0.6f

/** Two taps in a row are this far apart at most. */
private const val SECOND_TAP_MS = 350L

private val GrabberWidth = 36.dp
private val GrabberHeight = 5.dp
private val HeaderHeight = 44.dp

/** The title and a first row stay in view above a tall footer. */
private val LeastAbove = 120.dp

private enum class SheetPart { Above, Footer, Question, Inset, Cover }

/**
 * The one drawing of a sheet, for [GooseSheet] in both its calls and for the old deck. With [hugs] it is as high as its
 * content and not as high as the room it gets. [insets] is what stands under it: the system bar, or the keyboard. The bar is
 * measured here as well, see [sheetOverBar].
 *
 * Once its content has scrolled, a hairline stands under the title.
 *
 * The bottom is measured first and gets the room it wants, so its buttons are in view on any phone, with the keyboard open
 * and at any text size. The content gets what is left.
 */
@Composable
internal fun GooseSheetPanel(
    title: String,
    modifier: Modifier = Modifier,
    paneLine: String? = null,
    paneMark: GooseMark? = null,
    back: GooseSheetCorner? = null,
    close: GooseSheetCorner? = null,
    action: GooseAction? = null,
    actionIcon: GooseIcon? = null,
    question: GooseSheetQuestion? = null,
    hugs: Boolean = false,
    insets: WindowInsets,
    trailing: @Composable () -> Unit = {},
    footer: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val asks = question != null
    val scrolled = remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    // The question's buttons stand where the footer's stood. The second tap of two must not land on the other: "Keep editing"
    // would then save.
    var settledFor by remember { mutableStateOf(asks) }
    LaunchedEffect(asks) {
        if (asks) {
            keyboard?.hide()
            focus.clearFocus()
        }
        if (settledFor != asks) {
            delay(SECOND_TAP_MS)
            settledFor = asks
        }
    }
    val settling = settledFor != asks
    val shape = RoundedCornerShape(topStart = GooseRadius.sheetCorner, topEnd = GooseRadius.sheetCorner)
    val bottomInsets = insets.union(WindowInsets(bottom = sheetOverBar())).only(WindowInsetsSides.Bottom)
    Layout(
        content = {
            Column(
                Modifier
                    .layoutId(SheetPart.Above)
                    .alpha(if (asks) DIMMED else 1f)
                    // Under a question nothing here can be tapped, and TalkBack goes to the question.
                    .then(if (asks) Modifier.clearAndSetSemantics {} else Modifier),
            ) {
                SheetHeader(title, paneLine, paneMark, back, close, action, actionIcon, { scrolled.value }, trailing)
                CompositionLocalProvider(
                    LocalSheetScrolled provides scrolled,
                    LocalGoosePlotGround provides GooseTheme.tokens.sheet,
                ) { content() }
            }
            // It stays while the sheet asks, so the ring comes back to the button that was tapped.
            Box(Modifier.layoutId(SheetPart.Footer)) { footer() }
            if (question != null) {
                GooseSheetAsk(question, Modifier.layoutId(SheetPart.Question), Modifier.windowInsetsPadding(bottomInsets))
            }
            Spacer(Modifier.layoutId(SheetPart.Inset).windowInsetsPadding(bottomInsets))
            // Takes the taps and leaves a swipe to the sheet.
            if (asks || settling) Box(Modifier.layoutId(SheetPart.Cover).pointerInput(Unit) {})
        },
        modifier = modifier
            .clip(shape)
            .background(GooseTheme.tokens.sheet)
            // Nothing under the sheet gets a tap that lands on it.
            .pointerInput(Unit) {}
            .semantics { paneTitle = title },
    ) { measurables, constraints ->
        fun part(id: SheetPart) = measurables.firstOrNull { it.layoutId == id }
        val width = constraints.maxWidth
        val bounded = constraints.hasBoundedHeight
        fun room(taken: Int) =
            if (bounded) (constraints.maxHeight - LeastAbove.roundToPx() - taken).coerceAtLeast(0) else Constraints.Infinity
        val side = GooseSpacing.PageMargin.roundToPx()
        val over = GooseSpacing.S8.roundToPx()
        val under = GooseSpacing.S16.roundToPx()

        val inset = part(SheetPart.Inset)!!.measure(Constraints()).height
        val asked = part(SheetPart.Question)?.measure(Constraints(minWidth = width, maxWidth = width, maxHeight = room(0)))
        val inside = (width - 2 * side).coerceAtLeast(0)
        val foot = part(SheetPart.Footer)!!.measure(
            Constraints(minWidth = inside, maxWidth = inside, maxHeight = room(over + under + inset)),
        )
        val bottom = when {
            asked != null -> asked.height
            // A sheet with no footer has no space for one either.
            foot.height > 0 -> over + foot.height + under + inset
            else -> inset
        }
        val left = if (bounded) (constraints.maxHeight - bottom).coerceAtLeast(0) else Constraints.Infinity
        val above = part(SheetPart.Above)!!.measure(
            Constraints(minWidth = width, maxWidth = width, minHeight = if (hugs || !bounded) 0 else left, maxHeight = left),
        )
        val height = if (hugs || !bounded) above.height + bottom else constraints.maxHeight
        // Over the title and the content while the sheet asks. For a moment after each change, over all of it.
        val cover = part(SheetPart.Cover)?.measure(Constraints.fixed(width, if (settling) height else (height - bottom).coerceAtLeast(0)))
        layout(width, height) {
            above.placeRelative(0, 0)
            if (asked != null) asked.placeRelative(0, height - bottom)
            else if (foot.height > 0) foot.placeRelative(side, height - bottom + over)
            cover?.placeRelative(0, 0)
        }
    }
}

/**
 * How far the window this is drawn in lies over the system bar at the bottom, in pixels.
 *
 * A dialog gets a window as high as the screen without its status bar, and lies over the bar at the bottom, while its own
 * insets say 0 there. The activity's window knows the bar. So it is measured on the screen: where the drawing ends, against
 * where the bar begins. A window that already ends above the bar gets 0. It is looked at before each frame, because a window
 * can move, and the bar can change between gestures and buttons, without a new layout.
 */
@Composable
private fun sheetOverBar(): Int {
    val view = LocalView.current
    val activity = remember(view) { view.context.findActivity()?.window }
    var over by remember(view) { mutableIntStateOf(0) }
    DisposableEffect(view, activity) {
        val place = IntArray(2)
        fun bottomOnScreen(of: View): Int {
            of.getLocationOnScreen(place)
            return place[1] + of.height
        }
        val look = ViewTreeObserver.OnPreDrawListener {
            val page = activity?.decorView
            val bar = page?.let { ViewCompat.getRootWindowInsets(it) }?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            over = if (page == null || bar == 0) 0 else (bottomOnScreen(view) - (bottomOnScreen(page) - bar)).coerceIn(0, bar)
            true
        }
        view.viewTreeObserver.addOnPreDrawListener(look)
        onDispose { view.viewTreeObserver.removeOnPreDrawListener(look) }
    }
    return over
}

@Composable
private fun SheetHeader(
    title: String,
    paneLine: String?,
    paneMark: GooseMark?,
    back: GooseSheetCorner?,
    close: GooseSheetCorner?,
    action: GooseAction?,
    actionIcon: GooseIcon?,
    scrolled: () -> Boolean,
    trailing: @Composable () -> Unit,
) {
    // Back, the title with what stands beside it, and close.
    val titleLine: @Composable (@Composable RowScope.() -> Unit) -> Unit = { words ->
        Row(Modifier.fillMaxWidth().heightIn(min = HeaderHeight), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) SheetCorner(back, GooseIcon.Back, "Back", Alignment.CenterStart)
            words()
            trailing()
            if (close != null) SheetCorner(close, GooseIcon.Close, "Close", Alignment.CenterEnd)
        }
    }
    // 28, then 24, then 20, then two lines at 20: it can be a compound's name, and that is never cut.
    val whole: @Composable () -> Unit = {
        titleLine { Box(Modifier.weight(1f)) { GooseShrinkingTitle(title, Modifier.semantics { heading() }) } }
    }
    val tokens = GooseTheme.tokens
    Column(
        // Nothing that has scrolled shows behind it.
        Modifier.zIndex(1f).fillMaxWidth().background(tokens.sheet)
            .drawWithContent {
                drawContent()
                if (scrolled()) {
                    val line = GooseSpacing.SurfaceHairlineWidth.toPx()
                    drawRect(tokens.line, Offset(0f, size.height - line), Size(size.width, line))
                }
            }.padding(
                start = GooseSpacing.PageMargin, end = GooseSpacing.PageMargin,
                top = GooseSpacing.S8, bottom = GooseSpacing.S4,
            ),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .size(GrabberWidth, GrabberHeight)
                .background(GooseTheme.tokens.textTertiary.copy(alpha = DIMMED), CircleShape),
        )
        if (action == null) {
            whole()
        } else {
            val button: @Composable () -> Unit = { GooseButton(action, GooseButtonKind.Quiet, icon = actionIcon) }
            FirstThatFits(
                Modifier.fillMaxWidth(),
                listOf<@Composable () -> Unit>(
                    {
                        titleLine {
                            GooseText(title, GooseType.PageTitle, Modifier.weight(1f).padding(end = GooseSpacing.S12).semantics { heading() })
                            button()
                        }
                    },
                    { Column(Modifier.fillMaxWidth()) { whole(); button() } },
                ),
            )
        }
        if (paneLine != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                if (paneMark != null && paneMark.isDrawn) {
                    val line = with(LocalDensity.current) { GooseType.Detail.lineHeight.toDp() }
                    Box(Modifier.height(line), contentAlignment = Alignment.Center) { GooseCompoundMark(mark = paneMark) }
                }
                GooseText(paneLine, GooseType.Detail)
            }
        }
    }
}

/** The icon stands on the margin, and the 48 a finger needs goes inwards. */
@Composable
private fun SheetCorner(corner: GooseSheetCorner, icon: GooseIcon, label: String, alignment: Alignment) {
    val source = remember { MutableInteractionSource() }
    val tokens = GooseTheme.tokens
    Box(
        Modifier
            .size(GooseSpacing.TouchTarget)
            .clickable(source, indication = null, enabled = corner.enabled, role = Role.Button, onClick = corner.run)
            .semantics { contentDescription = corner.label ?: label }
            .goosePress(source),
        contentAlignment = alignment,
    ) {
        GooseIconView(icon = icon, color = if (corner.enabled) tokens.textPrimary else tokens.textTertiary)
    }
}

/** What scrolls in a sheet: 24 under the title, 20 from the sides, and it fades out over 24 above the footer. */
@Composable
internal fun ColumnScope.GooseSheetScroll(
    arrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheet = GooseTheme.tokens.sheet
    val scroll = rememberScrollState()
    val told = LocalSheetScrolled.current
    LaunchedEffect(scroll, told) { snapshotFlow { scroll.value > 0 }.collect { told?.value = it } }
    Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S24),
            verticalArrangement = arrangement,
            content = content,
        )
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(GooseSpacing.S24)
                .background(Brush.verticalGradient(listOf(sheet.copy(alpha = 0f), sheet))),
        )
    }
}
