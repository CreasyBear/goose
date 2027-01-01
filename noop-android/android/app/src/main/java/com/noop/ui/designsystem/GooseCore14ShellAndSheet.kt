package com.noop.ui.designsystem

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseStrapState
import com.noop.ui.StrapStatusChrome
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseButtonPair
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseNoticeBox
import com.noop.ui.designsystem.components.GoosePlaceholder
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetCorner
import com.noop.ui.designsystem.components.GooseSheetPanel
import com.noop.ui.designsystem.components.GooseSheetScroll
import com.noop.ui.designsystem.components.GooseText
import kotlinx.coroutines.delay

internal data class SheetCommitPolicy(val sessionId: String, val enabled: Boolean)

internal val LocalSheetCommitPolicy = staticCompositionLocalOf<SheetCommitPolicy?> { null }

@Composable
fun GooseBar(
    mode: BarMode,
    title: Core14Type?,
    leading: Slot,
    trailing: Slot,
    modifier: Modifier = Modifier,
    send: Send,
) {
    val colors = GooseTheme.colors
    when (mode) {
        is BarMode.Top -> Row(
            modifier.fillMaxWidth().heightIn(min = 56.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            mode.back?.let { GooseOrb(OrbSpec(OrbSpec.Kind.Navigation, "<", it, command = Event.Command.Pop), send = send) }
            leading()
            Box(Modifier.weight(1f)) {
                if (title is Core14Type.Title) {
                    // A bar title may wrap to two lines ("Dose Calendar December") rather than truncate.
                    val wrapped = title.copy(maxLines = title.maxLines.coerceAtLeast(2), softWrap = true)
                    GooseNumeral("", null, wrapped, listOf(title.primary, title.secondary).filter(String::isNotBlank).joinToString(" "))
                }
            }
            trailing()
        }
        is BarMode.Dock -> {
            val capture = mode.capture
            Row(
                modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).corePerimeter(colors.surfaceDock, CircleShape).padding(vertical = 4.dp)
                        .selectableGroup(),
                ) {
                    mode.doors.forEachIndexed { index, (destination, action) ->
                        val active = action.id == mode.selectedId
                        Column(
                            Modifier.weight(1f).heightIn(min = GooseSpacing.TouchTarget)
                                .drawBehind {
                                    if (active) {
                                        val first = index == 0
                                        val last = index == mode.doors.lastIndex
                                        val left = if (if (layoutDirection == LayoutDirection.Ltr) first else last) 4.dp.toPx() else 0f
                                        val right = if (if (layoutDirection == LayoutDirection.Ltr) last else first) 4.dp.toPx() else 0f
                                        drawRoundRect(colors.surfaceDockActive, Offset(left, 0f),
                                            Size((size.width - left - right).coerceAtLeast(0f), size.height),
                                            CornerRadius(size.height / 2))
                                    }
                                }
                                .selectable(active, action.enabled, Role.Tab) { action.emit(send, Event.Command.Select(action.id)) }
                                .padding(vertical = 5.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            DockGlyph(destination, active)
                            CoreText(action.label, size = 12, color = if (active) colors.contentPrimary else colors.coreMeta)
                        }
                    }
                }
                capture?.let { GooseOrb(OrbSpec(OrbSpec.Kind.Capture, "+", it), Modifier.testTag(GOOSE_DOCK_CAPTURE_TAG), send) }
            }
        }
    }
}

@Composable
private fun DockGlyph(destination: BarMode.Destination, active: Boolean) {
    val colors = GooseTheme.colors
    val ink = if (active) colors.contentPrimary else colors.coreMeta
    val hole = colors.surfaceDockActive.compositeOver(colors.surfaceDock.copy(alpha = 1f))
    Canvas(Modifier.size(17.dp)) {
        val strokeW = 1.4.dp.toPx()
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color = ink, width: Float = strokeW) {
            drawLine(color, Offset(x1 * size.width, y1 * size.height), Offset(x2 * size.width, y2 * size.height), width, StrokeCap.Round)
        }
        when (destination) {
            BarMode.Destination.Today -> {
                if (active) {
                    val house = Path().apply {
                        moveTo(size.width * .08f, size.height * .45f)
                        lineTo(size.width * .50f, size.height * .08f)
                        lineTo(size.width * .92f, size.height * .45f)
                        lineTo(size.width * .81f, size.height * .45f)
                        lineTo(size.width * .81f, size.height * .90f)
                        lineTo(size.width * .19f, size.height * .90f)
                        lineTo(size.width * .19f, size.height * .45f)
                        close()
                    }
                    drawPath(house, ink, style = Fill)
                    drawPath(house, ink, style = Stroke(strokeW * 0.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    line(.5f, .60f, .5f, .90f, color = hole, width = 2.2.dp.toPx())
                } else {
                    line(.08f, .45f, .5f, .08f)
                    line(.5f, .08f, .92f, .45f)
                    line(.19f, .39f, .19f, .9f)
                    line(.81f, .39f, .81f, .9f)
                    line(.19f, .9f, .81f, .9f)
                    line(.5f, .63f, .5f, .9f)
                }
            }
            BarMode.Destination.Journal -> {
                if (active) {
                    drawRoundRect(
                        color = ink,
                        topLeft = Offset(size.width * .16f, size.height * .10f),
                        size = Size(size.width * .68f, size.height * .80f),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                    line(.38f, .12f, .38f, .88f, color = hole, width = 1.4.dp.toPx())
                    line(.51f, .35f, .72f, .35f, color = hole, width = 1.3.dp.toPx())
                    line(.51f, .56f, .72f, .56f, color = hole, width = 1.3.dp.toPx())
                } else {
                    drawRect(ink, Offset(size.width * .18f, size.height * .1f), Size(size.width * .65f, size.height * .8f), style = Stroke(strokeW))
                    line(.4f, .1f, .4f, .9f)
                    line(.53f, .34f, .72f, .34f)
                    line(.53f, .55f, .72f, .55f)
                }
            }
            BarMode.Destination.Trends -> {
                if (active) {
                    val area = Path().apply {
                        moveTo(size.width * .07f, size.height * .82f)
                        lineTo(size.width * .43f, size.height * .40f)
                        lineTo(size.width * .60f, size.height * .58f)
                        lineTo(size.width * .91f, size.height * .18f)
                        lineTo(size.width * .91f, size.height * .88f)
                        lineTo(size.width * .07f, size.height * .88f)
                        close()
                    }
                    drawPath(area, ink.copy(alpha = 0.28f), style = Fill)
                    val trendStroke = 2.0.dp.toPx()
                    line(.07f, .82f, .43f, .4f, width = trendStroke)
                    line(.43f, .4f, .6f, .58f, width = trendStroke)
                    line(.6f, .58f, .91f, .18f, width = trendStroke)
                    line(.64f, .18f, .91f, .18f, width = trendStroke)
                    line(.91f, .18f, .91f, .45f, width = trendStroke)
                } else {
                    line(.07f, .82f, .43f, .4f)
                    line(.43f, .4f, .6f, .58f)
                    line(.6f, .58f, .91f, .18f)
                    line(.64f, .18f, .91f, .18f)
                    line(.91f, .18f, .91f, .45f)
                }
            }
            BarMode.Destination.More -> {
                val barW = if (active) 2.4.dp.toPx() else strokeW
                for (i in 1..3) line(.12f, i * .25f, .88f, i * .25f, width = barW)
            }
        }
    }
}

@Composable
fun GooseScreen(
    mode: ScreenMode,
    top: Slot,
    hero: Slot,
    body: Slot,
    dock: Slot,
    modifier: Modifier = Modifier,
    bottomDockClearance: Dp = GooseScrollDockClearance,
) {
    val colors = GooseTheme.colors
    BoxWithConstraints(modifier.fillMaxSize().background(colors.surfaceCanvas).safeDrawingPadding()) {
        val heroHeight = maxOf(GooseSpacing.coreHeroMin, maxHeight / 2)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = GooseSpacing.PageEdge).padding(bottom = bottomDockClearance),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.coreBentoGap),
        ) {
            top()
            if (mode == ScreenMode.Instrument) {
                Box(Modifier.fillMaxWidth().heightIn(min = heroHeight)) { hero() }
            }
            body()
        }
        GooseFloatingDock(Modifier.align(Alignment.BottomCenter), dock)
    }
}

/**
 * Scroll-end clearance under a floating dock: the dock's 64 dp pill, its 8 dp lift and its fade, plus a full row of
 * air, so the last vitals row and a plot's legend always scroll fully clear of it (never less than 132 dp).
 */
val GooseScrollDockClearance: Dp = GooseDockClearance + GooseSpacing.S8

/** The tallest the void fade behind a floating dock may be: the dock's own height, never a band over the page. */
val GooseDockScrimMax: Dp = 88.dp

/**
 * The floating dock and the void fade behind it. The fade is sized to the dock as measured: an empty dock slot draws
 * no fade at all, and a real dock's fade never exceeds [GooseDockScrimMax], so the page above is never dimmed.
 */
@Composable
private fun GooseFloatingDock(modifier: Modifier, dock: Slot) {
    val canvas = GooseTheme.colors.surfaceCanvas
    val brush = remember(canvas) {
        Brush.verticalGradient(0f to canvas.copy(alpha = 0f), .45f to canvas.copy(alpha = .72f), 1f to canvas)
    }
    SubcomposeLayout(modifier.fillMaxWidth()) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val docks = subcompose("dock") { Box(Modifier.padding(bottom = 8.dp)) { dock() } }.map { it.measure(loose) }
        val dockHeight = docks.maxOfOrNull { it.height }?.takeIf { it > 8.dp.roundToPx() } ?: 0
        // The fade is composed only for a real dock, and never taller than the dock or [GooseDockScrimMax].
        val scrimHeight = minOf(dockHeight, GooseDockScrimMax.roundToPx())
        val scrim = if (scrimHeight == 0) emptyList() else subcompose("scrim") {
            Spacer(Modifier.fillMaxWidth().background(brush).testTag(GOOSE_DOCK_SCRIM_TAG))
        }.map { it.measure(Constraints.fixed(constraints.maxWidth, scrimHeight)) }
        layout(constraints.maxWidth, dockHeight) {
            scrim.forEach { it.place(0, dockHeight - scrimHeight) }
            if (dockHeight > 0) docks.forEach { it.place((constraints.maxWidth - it.width) / 2, dockHeight - it.height) }
        }
    }
}

internal const val GOOSE_DOCK_SCRIM_TAG = "goose_dock_scrim"

internal val LocalCoreHeroHeight = staticCompositionLocalOf { GooseSpacing.coreHeroMin }

@Composable
internal fun GooseScreen(
    mode: ScreenMode,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    stream: LazyListScope.() -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize().background(GooseTheme.colors.surfaceCanvas).safeDrawingPadding()) {
        val heroHeight = if (mode == ScreenMode.Instrument) maxOf(GooseSpacing.coreHeroMin, maxHeight / 2) else 0.dp
        CompositionLocalProvider(LocalCoreHeroHeight provides heroHeight) {
            LazyColumn(
                state = listState, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = GooseScrollDockClearance),
                content = stream,
            )
        }
    }
}

/** Two equal instrument tiles with single-column reflow when width or font scale requires it. */
@Composable
internal fun GooseScreen(
    listState: LazyListState,
    modifier: Modifier,
    contentPadding: PaddingValues,
    stream: LazyListScope.() -> Unit,
) {
    LazyColumn(state = listState, modifier = modifier.fillMaxWidth(), contentPadding = contentPadding, content = stream)
}

@Composable
internal fun GooseBentoPair(first: Slot, second: Slot, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val fontScale = density.fontScale
    BoxWithConstraints(modifier) {
        if (maxWidth < 320.dp || fontScale > MONUMENT_MAX_FONT_SCALE) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.coreBentoGap)) {
                first()
                second()
            }
        } else {
            var firstHeightPx by remember(maxWidth, fontScale) { mutableIntStateOf(0) }
            var secondHeightPx by remember(maxWidth, fontScale) { mutableIntStateOf(0) }
            val minRowHeight = with(density) { maxOf(firstHeightPx, secondHeightPx).toDp() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.coreBentoGap)) {
                val heightMod = if (minRowHeight > 0.dp) Modifier.heightIn(min = minRowHeight) else Modifier
                Box(
                    Modifier.weight(1f).onSizeChanged { firstHeightPx = it.height }.then(heightMod),
                    propagateMinConstraints = true,
                ) { first() }
                Box(
                    Modifier.weight(1f).onSizeChanged { secondHeightPx = it.height }.then(heightMod),
                    propagateMinConstraints = true,
                ) { second() }
            }
        }
    }
}

/** The old call, in the look of the new [com.noop.ui.designsystem.components.GooseSheet]. It closes as its caller says, and asks nothing: no new callers. */
@Composable
fun GooseSheet(
    model: SheetSpec,
    pane: @Composable (String) -> Unit,
    footer: Slot,
    modifier: Modifier = Modifier,
    preview: Slot? = null,
    send: Send,
) {
    BoxWithConstraints(modifier) {
        if (maxHeight == Dp.Infinity && model.kind != SheetSpec.Kind.Undo) {
            Dialog(onDismissRequest = {
                val command = if (model.stackKeys.size > 1) Event.Command.Pop else Event.Command.Dismiss
                send(Event(model.sessionId, command))
            }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                CoreSheetScene(model, pane, footer, preview, send)
            }
        } else {
            CoreSheetScene(model, pane, footer, preview, send)
        }
    }
}

@Composable
private fun CoreSheetScene(model: SheetSpec, pane: @Composable (String) -> Unit, footer: Slot, preview: Slot?, send: Send) {
    val colors = GooseTheme.colors
    val reduced = LocalGooseReducedMotion.current
    val action = Action(model.sessionId, model.closeLabel)
    if (model.kind == SheetSpec.Kind.Undo) {
        CoreUndoScene(model, send)
        return
    }
    val active = model.stackKeys.lastOrNull() ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val actualIme = with(density) { WindowInsets.ime.getBottom(density).toDp() }
    val inset = maxOf(actualIme, model.keyboardInset)
    val close = {
        when {
            inset > 0.dp -> keyboard?.hide()
            model.stackKeys.size > 1 -> action.emit(send, Event.Command.Pop)
            else -> action.emit(send, Event.Command.Dismiss)
        }
        Unit
    }
    BackHandler(onBack = close)
    val sceneHeight = model.heightFraction.takeIf(Float::isFinite)?.coerceIn(.25f, 1f) ?: .88f
    val rise = remember(model.sessionId) { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(model.sessionId, reduced) {
        if (reduced) rise.snapTo(1f) else rise.animateTo(1f, GooseMotion.coreRise)
    }
    val stateHolder = key(model.sessionId) { rememberSaveableStateHolder() }
    val previewHeight by animateFloatAsState(
        if (inset > 0.dp || model.kind == SheetSpec.Kind.Picker) GooseSpacing.corePreviewSmall.value else GooseSpacing.corePreview.value,
        GooseMotion.specOrSnap(reduced, GooseMotion.coreDeck), label = "sheet preview",
    )
    Box(Modifier.fillMaxSize()) {
        val scrimInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier.matchParentSize().graphicsLayer { alpha = rise.value }
                .background(colors.coreScrim)
                .clickable(scrimInteraction, indication = null, onClick = close)
                .clearAndSetSemantics {},
        )
        val title = model.titles[active] ?: GooseType.Title(active)
        val policy = SheetCommitPolicy(model.sessionId, model.canCommit)
        GooseSheetPanel(
            title = listOf(title.primary, title.secondary).filter(String::isNotBlank).joinToString(" "),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(sceneHeight)
                .graphicsLayer { translationY = size.height * (1 - rise.value) },
            back = if (model.stackKeys.size > 1) GooseSheetCorner(label = model.backLabel, run = close) else null,
            close = GooseSheetCorner(label = model.closeLabel) {
                if (inset > 0.dp) keyboard?.hide() else action.emit(send, Event.Command.Dismiss)
            },
            insets = WindowInsets.ime.union(WindowInsets.navigationBars).union(WindowInsets(bottom = model.keyboardInset)),
            footer = { CompositionLocalProvider(LocalSheetCommitPolicy provides policy, content = footer) },
        ) {
            if (preview != null) Box(Modifier.fillMaxWidth().height(previewHeight.dp)) { preview() }
            key(active) {
                val shown: @Composable () -> Unit = {
                    stateHolder.SaveableStateProvider(active) {
                        CompositionLocalProvider(LocalInsideGooseSurface provides false, LocalSheetCommitPolicy provides policy) { pane(active) }
                    }
                }
                if (model.scrollPane) GooseSheetScroll(Arrangement.spacedBy(GooseSpacing.S8)) { shown() }
                else Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) { shown() }
            }
        }
    }
}

/** The old undo toast: the box of a [GooseNotice], with the caller's own clock. */
@Composable
private fun CoreUndoScene(model: SheetSpec, send: Send) {
    val colors = GooseTheme.colors
    val latestSend by rememberUpdatedState(send)
    val receipt = model.receiptId ?: return
    val expiry = model.expiryMs ?: remember(receipt) { SystemClock.elapsedRealtime() + 5_000L }
    var visible by remember(receipt, expiry) { mutableStateOf(SystemClock.elapsedRealtime() < expiry) }
    LaunchedEffect(receipt, expiry) {
        delay((expiry - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        visible = false
    }
    if (!visible) return
    val toast: @Composable () -> Unit = {
        GooseNoticeBox(
            undo = GooseAction(label = model.undoLabel, enabled = model.undoEnabled) {
                if (model.undoEnabled && visible && SystemClock.elapsedRealtime() < expiry) {
                    visible = false
                    latestSend(Event(model.sessionId, Event.Command.Undo(receipt)))
                }
            },
            modifier = Modifier.testTag("undo_toast_banner"),
            undoModifier = Modifier.testTag("undo_toast_action"),
        ) {
            GooseText(model.undoMessage, GooseType.RowTitle)
        }
    }
    if (!model.undoFloating) {
        Box(Modifier.fillMaxWidth()) { toast() }
        return
    }
    val scrimBrush = remember(colors.page) {
        Brush.verticalGradient(0.0f to colors.page.copy(alpha = 0f), 0.12f to colors.page, 1.0f to colors.page)
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(GooseSpacing.UndoBottomClearance + 76.dp)
                .background(scrimBrush),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = GooseSpacing.S16, end = GooseSpacing.S16, top = GooseSpacing.S8, bottom = GooseSpacing.UndoBottomClearance),
        ) { toast() }
    }
}

internal const val GOOSE_DOCK_CAPTURE_TAG = "goose_dock_capture"

/**
 * The old deck, drawn by [GooseSheet]'s own panel: as high as its content, with a slot beside the title. The words above the
 * title are the line under it now. The washes, and the edges of cards behind it, are not drawn any more. No new callers.
 */
@Composable
fun GoosePeekingSheetDeck(
    eyebrow: String,
    title: Core14Type.Title,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") wash: Wash = Wash.Active(Signal.Oxygen),
    @Suppress("UNUSED_PARAMETER") rimAccent: Signal? = null,
    @Suppress("UNUSED_PARAMETER") peekCount: Int = 2,
    closeLabel: String = "Close",
    scrollable: Boolean = true,
    trailing: Slot = {},
    footer: Slot = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    GooseSheetPanel(
        title = listOf(title.primary, title.secondary).filter(String::isNotBlank).joinToString(" "),
        modifier = modifier.fillMaxWidth(),
        paneLine = eyebrow.takeIf(String::isNotBlank),
        close = GooseSheetCorner(label = closeLabel, run = onDismiss),
        hugs = true,
        insets = WindowInsets.navigationBars,
        trailing = trailing,
        footer = footer,
    ) {
        CompositionLocalProvider(LocalInsideGooseSurface provides false) {
            if (scrollable) GooseSheetScroll(Arrangement.spacedBy(GooseSpacing.S12), content)
            else Column(
                Modifier.weight(1f, fill = false).fillMaxWidth()
                    .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S24),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                content = content,
            )
        }
    }
}

private fun Action.modalButton(kind: GooseButtonKind, send: Send) =
    GooseSheetButton(GooseAction(label, enabled = enabled) { emit(send) }, kind)

@Composable
fun GooseConfirmModal(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String = "Cancel",
    destructive: Boolean = false,
    /** Back, or a tap beside it. Give it where [onDismiss] is an answer, which neither of the two is. */
    onClose: () -> Unit = onDismiss,
) {
    Dialog(onDismissRequest = onClose) {
        val colors = GooseTheme.colors
        val buttons = buildList {
            if (dismissLabel.isNotBlank()) {
                add(Action("confirm_modal_cancel", dismissLabel).modalButton(GooseButtonKind.Secondary) { onDismiss() })
            }
            if (confirmLabel.isNotBlank()) {
                val kind = if (destructive) GooseButtonKind.Destructive else GooseButtonKind.Main
                add(Action("confirm_modal_ok", confirmLabel).modalButton(kind) { onConfirm() })
            }
        }
        GooseSurface(
            tier = Tier.Elevated,
            wash = if (destructive) Wash.Active(Signal.Danger) else Wash.None,
            cornerMark = false,
        ) {
            // In a short window even the stacked buttons may need to scroll with the warning.
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(GooseSpacing.S24),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                if (title.isNotBlank()) CoreText(title, size = 18, color = colors.contentPrimary)
                CoreText(message, size = 14, color = colors.contentSecondary)
                if (buttons.isNotEmpty()) {
                    Spacer(Modifier.height(GooseSpacing.S4))
                    GooseButtonPair(buttons)
                }
            }
        }
    }
}

@Composable
internal fun GooseCustomModal(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismissRequest) {
        GooseSurface(tier = Tier.Elevated, wash = Wash.None, cornerMark = false) {
            Column(
                Modifier.fillMaxWidth().padding(GooseSpacing.S24),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                content = content,
            )
        }
    }
}

@Composable
internal fun GooseModalDrawer(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    footer: Slot = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        GooseSheet(
            model = SheetSpec(
                kind = SheetSpec.Kind.Drawer,
                sessionId = title,
                stackKeys = listOf("main"),
                dirty = false,
                keyboardInset = 0.dp,
                canCommit = true,
                titles = mapOf("main" to GooseType.Title(title, subtitle.orEmpty(), 22)),
                heightFraction = 0.86f,
                closeLabel = "Close drawer",
            ),
            pane = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
                    content = content,
                )
            },
            footer = footer,
            modifier = modifier,
        ) { event ->
            if (event.command == Event.Command.Dismiss || event.command == Event.Command.Pop) onDismiss()
        }
    }
}

@Composable
internal fun <T> GooseCoreTabRow(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    val actions = remember(items) { items.map { (id, label) -> Action(id.toString(), label) } }
    GoosePill(
        model = PillSpec(
            kind = PillSpec.Kind.Segmented,
            actions = actions,
            selectedId = selected?.toString(),
            singleLine = scrollable,
        ),
        modifier = modifier,
    ) { ev ->
        val cmd = ev.command as? Event.Command.Select ?: return@GoosePill
        items.firstOrNull { (id, _) -> id.toString() == cmd.optionId }?.let { (id, _) -> onSelect(id) }
    }
}

@Composable
internal fun GooseCoreStatRow(
    cells: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = GooseSpacing.S4),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        cells.forEach { (label, value) ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText(label, size = 11, color = GooseTheme.colors.contentSecondary)
                CoreText(value, size = 16, tabular = true, color = GooseTheme.colors.contentPrimary)
            }
        }
    }
}

@Composable
internal fun GooseCoreStatusRow(
    title: String,
    detail: String? = null,
    dotColor: Color? = null,
    modifier: Modifier = Modifier,
) {
    GooseRow(
        model = RowSpec(
            mode = RowSpec.Mode.Standard,
            title = title,
            subtitle = detail,
        ),
        modifier = modifier,
        leading = {
            if (dotColor != null) {
                Box(Modifier.size(8.dp).background(dotColor, CircleShape))
            }
        },
        trailing = {},
    ) {}
}

@Composable
internal fun GooseUtilityScreen(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    trailing: Slot = {},
    stream: LazyListScope.() -> Unit,
) {
    GooseScreen(mode = ScreenMode.Utility, listState = listState, modifier = modifier) {
        if (showHeader) {
            item(key = "utility_top_bar", contentType = "top_bar") {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
                    GooseBar(
                        mode = BarMode.Top(back = Action("back", "Back")),
                        title = Core14Type.Title(title, subtitle.orEmpty(), 22, maxLines = 1, softWrap = true),
                        leading = {},
                        trailing = trailing,
                    ) { ev ->
                        if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) onBack()
                    }
                }
            }
        }
        stream()
    }
}

@Composable
internal fun GooseCoreActionPill(
    label: String,
    solid: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val kind = when {
        destructive -> PillSpec.Kind.Destructive
        solid -> PillSpec.Kind.Primary
        else -> PillSpec.Kind.Glass
    }
    GoosePill(
        PillSpec(kind, listOf(Action(label, label, enabled = enabled))),
        modifier = modifier,
    ) { if (enabled) onClick() }
}

@Composable
internal fun GooseCoreSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    GooseRow(
        model = RowSpec(
            mode = RowSpec.Mode.Standard,
            title = title,
            subtitle = subtitle,
            accessory = RowSpec.Accessory.Switch(checked, Action(title, title, enabled = enabled)),
            action = Action(title, title, enabled = enabled),
        ),
        leading = {},
        trailing = {},
    ) { ev ->
        if (!enabled) return@GooseRow
        when (val cmd = ev.command) {
            is Event.Command.Select -> onCheckedChange(cmd.optionId == "on")
            Event.Command.Activate -> onCheckedChange(!checked)
            else -> Unit
        }
    }
}

@Composable
internal fun GooseCoreNavRow(
    title: String,
    subtitle: String? = null,
    valueText: String? = null,
    chevron: Boolean = false,
    leadingDotColor: Color? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    belowContent: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val accessory = when {
        valueText != null -> RowSpec.Accessory.Value(valueText)
        chevron && onClick != null -> RowSpec.Accessory.Chevron
        else -> RowSpec.Accessory.None
    }
    GooseRow(
        model = RowSpec(
            mode = RowSpec.Mode.Standard,
            title = title,
            subtitle = subtitle,
            accessory = accessory,
            action = onClick?.let { Action(title, title, enabled = enabled) },
        ),
        modifier = modifier,
        leading = {
            if (leadingDotColor != null) {
                Box(Modifier.size(8.dp).background(leadingDotColor, CircleShape))
            }
        },
        trailing = {},
        below = belowContent,
    ) {
        if (enabled && onClick != null) onClick()
    }
}

@Composable
internal fun <T> WeekEntryPage(entries: List<T>, key: Long?, title: String): List<T> {
    val perPage = 4
    if (entries.size <= perPage) return entries
    var requested by rememberSaveable(key) { mutableIntStateOf(0) }
    val last = entries.lastIndex / perPage
    val page = requested.coerceIn(0, last)
    val start = page * perPage
    val end = minOf(start + perPage, entries.size)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        CoreText("$title · ${start + 1}–$end of ${entries.size}", Modifier.weight(1f), size = 12, color = GooseTheme.colors.coreMeta)
        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "<", Action("prev_page", "Previous $title", enabled = page > 0), dimWhenDisabled = true)) {
            if (page > 0) requested = page - 1
        }
        GooseOrb(OrbSpec(OrbSpec.Kind.Action, ">", Action("next_page", "Next $title", enabled = page < last), dimWhenDisabled = true)) {
            if (page < last) requested = page + 1
        }
    }
    return entries.subList(start, end)
}

/** The old snackbar: the box of a [GooseNotice], where its caller puts it and for as long as it does. No new callers. */
@Composable
fun GooseUndoSnackbar(
    message: String,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    undoLabel: String = "Undo",
) = GooseNoticeBox(undo = GooseAction(label = undoLabel, run = onUndo), modifier = modifier) {
    GooseText(message, GooseType.RowTitle)
}

@Composable
internal fun GooseCoreStepperRow(
    title: String,
    subtitle: String? = null,
    valueText: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    GooseRow(
        model = RowSpec(
            mode = RowSpec.Mode.Standard,
            title = title,
            subtitle = subtitle,
            timestamp = valueText,
            accessory = RowSpec.Accessory.Stepper(
                decrease = OrbSpec(OrbSpec.Kind.Action, "−", Action("${title}_dec", "Decrease $title", enabled = canDecrement), command = Event.Command.Adjust(-1)),
                increase = OrbSpec(OrbSpec.Kind.Action, "+", Action("${title}_inc", "Increase $title", enabled = canIncrement), command = Event.Command.Adjust(1)),
            ),
        ),
        leading = {},
        trailing = {},
    ) { ev ->
        val cmd = ev.command as? Event.Command.Adjust ?: return@GooseRow
        if (cmd.quantum < 0 && canDecrement) onDecrement()
        else if (cmd.quantum > 0 && canIncrement) onIncrement()
    }
}

private fun calibrationUnitWord(kind: CalibrationLabelKind): String = when (kind) {
    CalibrationLabelKind.BaselineNights, CalibrationLabelKind.InterferometerNights -> "nights"
    CalibrationLabelKind.AlignedEvents -> "events"
    CalibrationLabelKind.ProgramBaselineDays, CalibrationLabelKind.JournalDays -> "days"
    CalibrationLabelKind.LabDraws -> "draws"
}

/**
 * The old state box. `Empty` is a call to [GooseEmptyState], and `Loading` draws still bars. The others are frozen: no new
 * callers.
 */
@Composable
fun GooseState(model: StateSpec, send: Send) {
    val colors = GooseTheme.colors
    val calibration = model.calibration
    if (calibration != null && calibration.isMet) return
    if (model.kind == StateSpec.Kind.Empty && calibration == null && model.status == null) {
        // Many callers give the same words twice. They are said once.
        val sentence = model.emptyHint?.trim().orEmpty()
        val title = model.message.ifBlank { sentence }
        GooseEmptyState(
            title = title,
            sentence = if (sentence == title) "" else sentence,
            button = model.action?.let { action ->
                GooseAction(label = action.label, enabled = action.enabled) { send(Event(action.id, Event.Command.Activate)) }
            },
        )
        return
    }
    val hint = model.emptyHint?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
    GooseSurface(Tier.Slab, Wash.None, false) {
        when {
            calibration != null -> {
                val required = calibration.required.coerceAtLeast(1)
                val current = calibration.current.coerceIn(0, required)
                val unitWord = calibrationUnitWord(calibration.labelKind)
                val pips = required.coerceIn(1, 120)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val dotSignal = when (model.status) {
                            StateSpec.Status.Sample, StateSpec.Status.Syncing -> Signal.Strain
                            StateSpec.Status.Warning -> Signal.Danger
                            StateSpec.Status.Calibration, null -> Signal.Warning
                        }
                        Box(Modifier.size(7.dp).background(colors.signal(dotSignal), CircleShape))
                        if (model.message.isNotBlank()) {
                            CoreText(model.message, role = GooseType.TabularSmall, modifier = Modifier.weight(1f), color = colors.contentPrimary)
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        CoreText("$current / $required $unitWord", role = GooseType.DiagnosticsMono, color = colors.coreMeta)
                        model.action?.let {
                            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(it), command = Event.Command.Activate), send = send)
                        }
                    }
                    GooseMeter(
                        MeterSpec(
                            mode = MeterSpec.Mode.Led,
                            samples = listOf(current.toDouble()),
                            domain = 0.0..required.toDouble(),
                            signal = Signal.Warning,
                            spoken = "$current of $required $unitWord",
                            pips = pips,
                            height = 9.dp,
                        ),
                    )
                    calibration.arms?.let { arms ->
                        val withClamped = arms.withCount.coerceIn(0, required)
                        val withoutClamped = arms.withoutCount.coerceIn(0, required)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoreText("With", role = GooseType.Caption, modifier = Modifier.widthIn(min = 52.dp), color = colors.coreMeta)
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Led,
                                    samples = listOf(withClamped.toDouble()),
                                    domain = 0.0..required.toDouble(),
                                    signal = Signal.Strain,
                                    spoken = "With $withClamped of $required",
                                    pips = pips,
                                    height = 9.dp,
                                ),
                                Modifier.weight(1f),
                            )
                            CoreText("$withClamped/$required", role = GooseType.DiagnosticsMono, color = colors.coreMeta)
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoreText("Without", role = GooseType.Caption, modifier = Modifier.widthIn(min = 52.dp), color = colors.coreMeta)
                            GooseMeter(
                                MeterSpec(
                                    mode = MeterSpec.Mode.Led,
                                    samples = listOf(withoutClamped.toDouble()),
                                    domain = 0.0..required.toDouble(),
                                    signal = Signal.Neutral,
                                    spoken = "Without $withoutClamped of $required",
                                    pips = pips,
                                    height = 9.dp,
                                ),
                                Modifier.weight(1f),
                            )
                            CoreText("$withoutClamped/$required", role = GooseType.DiagnosticsMono, color = colors.coreMeta)
                        }
                    }
                    hint?.let {
                        CoreText(it, role = GooseType.Caption, color = colors.coreMeta)
                    }
                }
            }
            model.kind == StateSpec.Kind.Loading -> {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp).clearAndSetSemantics {
                        contentDescription = model.message
                        val progress = model.progress?.takeIf(Double::isFinite)
                        progressBarRangeInfo = if (progress == null) ProgressBarRangeInfo.Indeterminate
                            else ProgressBarRangeInfo(progress.coerceIn(0.0, 1.0).toFloat(), 0f..1f)
                    },
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    // The share of the width wins over `width`, which only a value of its own needs.
                    for (fraction in listOf(1f, .6f)) GoosePlaceholder(width = 0.dp, modifier = Modifier.fillMaxWidth(fraction))
                }
            }
            else -> Row(
                Modifier.fillMaxWidth().heightIn(min = if (model.action == null) 36.dp else 56.dp)
                    .padding(horizontal = 16.dp, vertical = if (model.action == null) 4.dp else 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                model.status?.let {
                    val signal = when (it) {
                        StateSpec.Status.Sample, StateSpec.Status.Syncing -> Signal.Strain
                        StateSpec.Status.Calibration -> Signal.Warning
                        StateSpec.Status.Warning -> Signal.Danger
                    }
                    Box(Modifier.size(7.dp).background(colors.signal(signal), CircleShape))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    CoreText(model.message, size = 14)
                    hint?.let {
                        CoreText(it, role = GooseType.Caption, color = colors.coreMeta)
                    }
                }
                if (model.status != StateSpec.Status.Syncing) model.action?.let {
                    val command = if (model.kind == StateSpec.Kind.ErrorRetry) Event.Command.Retry else Event.Command.Activate
                    GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(it), command = command), send = send)
                }
            }
        }
    }
}

internal fun Modifier.predictiveBackPreview(progress: () -> Float): Modifier = graphicsLayer {
    val p = progress().coerceIn(0f, 1f)
    val scale = 1f - 0.08f * p
    scaleX = scale
    scaleY = scale
    alpha = 1f - 0.25f * p
}

@Composable
internal fun Modifier.coreVoidHairlineSurface(
    borderColor: Color = GooseTheme.colors.borderGraticule,
): Modifier {
    val colors = GooseTheme.colors
    val shape = RoundedCornerShape(GooseRadius.coreSlab)
    return clip(shape)
        .background(colors.surfaceVoid)
        .border(0.5.dp, borderColor, shape)
}

@Composable
internal fun Modifier.corePondDockSurface(shape: Shape = RoundedCornerShape(GooseRadius.coreSlab)): Modifier {
    val colors = GooseTheme.colors
    return corePerimeter(colors.surfaceDock, shape)
        .pointerInput(Unit) { detectTapGestures { } }
}

internal val DrawScope.corePixelHairlinePx: Float
    get() = 0.5.dp.toPx()

internal fun DrawScope.corePixelDpPx(dpValue: Float): Float = dpValue.dp.toPx()

@Composable
internal fun GoosePixelSurface(
    contentDescription: String,
    modifier: Modifier = Modifier,
    cacheKey: Any? = Unit,
    onDraw: DrawScope.() -> Unit,
) {
    Box(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .graphicsLayer()
            .semantics { this.contentDescription = contentDescription }
            .drawWithCache {
                onDrawBehind { onDraw() }
            },
    )
}

@Composable
fun GoosePageTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitleDoor: String? = null,
    onSubtitleClick: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(GooseTheme.colors.surfaceCanvas)
            .statusBarsPadding()
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
    ) {
        GooseBar(
            mode = BarMode.Top(back = onBack?.let { Action("back", "Back") }),
            title = Core14Type.Title(title, subtitleDoor.orEmpty(), 22, maxLines = 1, softWrap = false),
            leading = {},
            trailing = { trailing?.invoke() },
        ) { ev ->
            if (ev.command == Event.Command.Pop || ev.command == Event.Command.Dismiss) {
                onBack?.invoke()
            } else if (ev.command == Event.Command.Activate) {
                onSubtitleClick?.invoke()
            }
        }
    }
}

/** The strap pill's words and dot, shared by every door: never an unlabeled glyph, never `•••`. */
@Immutable
data class GooseStrapWording(val text: String, val signal: Signal) {
    companion object {
        /** The one strap state ([StrapStatusChrome.state]); nothing here decides again. */
        fun state(chrome: StrapStatusChrome, isSample: Boolean = false): GooseStrapState = chrome.state(isSample)

        /** A strap that is looked for reads `Not connected`. */
        fun of(chrome: StrapStatusChrome, isSample: Boolean = false): GooseStrapWording = of(state(chrome, isSample))

        /** The state's name and its dot. A name says nothing about what was saved, so it is never `Synced`. */
        private fun of(state: GooseStrapState): GooseStrapWording = GooseStrapWording(
            state.text,
            when (state) {
                is GooseStrapState.Connected -> Signal.Recovery
                GooseStrapState.Sample -> Signal.Caffeine
                GooseStrapState.NotConnected, GooseStrapState.NonePaired -> Signal.Neutral
                else -> Signal.Warning
            },
        )
    }
}

/**
 * The one worded strap pill every door's header carries (`• Offline`, `• Connected · 82%`, `• Sample`), identical to
 * Today's masthead pill. The offline recency stays in the spoken description, never as a second chrome style.
 */
@Composable
fun GooseStrapStatusDot(
    chrome: StrapStatusChrome,
    onClick: () -> Unit,
    @Suppress("UNUSED_PARAMETER") provenanceNote: String? = null,
    modifier: Modifier = Modifier,
    isSample: Boolean = false,
) {
    val wording = GooseStrapWording.of(chrome, isSample)
    // One spoken label for the whole pill, in the state's own words: `Strap Not connected`, `Strap Connected 82%`.
    val spoken = "Strap ${wording.text}"
    val open = onClick
    Box(
        modifier.testTag(GOOSE_STRAP_PILL_TAG).clearAndSetSemantics {
            contentDescription = spoken
            role = Role.Button
            onClick(label = null, action = { open(); true })
        },
    ) {
        GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("strap.status", wording.text)), dot = wording.signal)) { onClick() }
    }
}

internal const val GOOSE_STRAP_PILL_TAG = "goose_strap_pill"

@Composable
fun GooseTopBar(
    chrome: StrapStatusChrome,
    titleOverride: String? = null,
    dateLabel: String = "Today",
    canGoNextDay: Boolean = false,
    showDivider: Boolean = false,
    onPrevDay: (() -> Unit)? = null,
    onNextDay: (() -> Unit)? = null,
    onResetToday: (() -> Unit)? = null,
    onOpenStrapHub: () -> Unit,
    statusText: String? = null,
    onStatusClick: (() -> Unit)? = null,
    provenanceNote: String? = null,
    isSample: Boolean = false,
) {
    val colors = GooseTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceCanvas)
            .statusBarsPadding(),
    ) {
        Layout(modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S8), content = {
            Box(contentAlignment = Alignment.Center) {
                if (titleOverride != null) {
                    CoreText(titleOverride, size = 19, color = colors.contentPrimary, maxLines = 1, modifier = Modifier.semantics { heading() })
                } else {
                    var swipeAccum by remember { mutableFloatStateOf(0f) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.pointerInput(canGoNextDay, onPrevDay, onNextDay) {
                            detectHorizontalDragGestures(
                                onDragStart = { swipeAccum = 0f },
                                onHorizontalDrag = { _, dragAmount -> swipeAccum += dragAmount },
                                onDragEnd = {
                                    if (swipeAccum > 56f) onPrevDay?.invoke()
                                    else if (swipeAccum < -56f && canGoNextDay) onNextDay?.invoke()
                                    swipeAccum = 0f
                                },
                                onDragCancel = { swipeAccum = 0f },
                            )
                        },
                    ) {
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "<", Action("prev_day", "Previous day", enabled = onPrevDay != null), dimWhenDisabled = true)) {
                            onPrevDay?.invoke()
                        }
                        CoreText(
                            text = dateLabel,
                            size = 15,
                            color = colors.contentPrimary,
                            weight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .clickable(enabled = onResetToday != null) { onResetToday?.invoke() }
                                .padding(horizontal = GooseSpacing.S4, vertical = GooseSpacing.S8),
                        )
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, ">", Action("next_day", "Next day", enabled = canGoNextDay && onNextDay != null), dimWhenDisabled = true)) {
                            if (canGoNextDay) onNextDay?.invoke()
                        }
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (statusText != null) {
                    GooseCoreActionPill(label = statusText, onClick = { onStatusClick?.invoke() })
                }
                GooseStrapStatusDot(
                    chrome = chrome,
                    onClick = onOpenStrapHub,
                    provenanceNote = provenanceNote,
                    modifier = Modifier.weight(1f, fill = false),
                    isSample = isSample,
                )
            }
        }) { children, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val date = children[0].measure(loose)
            val right = children[1].measure(loose)
            val width = constraints.maxWidth
            val stacked = date.width + 2 * (right.width + 8.dp.roundToPx()) > width
            val toolsHeight = maxOf(48.dp.roundToPx(), right.height)
            val height = if (stacked) toolsHeight + date.height else maxOf(56.dp.roundToPx(), toolsHeight, date.height)
            layout(width, height) {
                val sideHeight = if (stacked) toolsHeight else height
                right.placeRelative(width - right.width, (sideHeight - right.height) / 2)
                date.placeRelative((width - date.width) / 2, if (stacked) toolsHeight else (height - date.height) / 2)
            }
        }
        if (showDivider) {
            Spacer(Modifier.fillMaxWidth().height(0.5.dp).background(GooseTheme.colors.borderGraticuleFaint))
        }
    }
}

internal fun Modifier.gooseDockClearance(asTab: Boolean, dockClearance: Dp = GooseScrollDockClearance): Modifier =
    (if (asTab) padding(bottom = dockClearance) else this).navigationBarsPadding()

internal fun keepClausesWhole(line: String): String =
    if (" · " !in line) line else line.split(" · ").joinToString(" · ") { it.replace(' ', '\u00A0') }

@Composable
fun GooseBottomDockScrim(
    modifier: Modifier = Modifier,
) {
    val colors = GooseTheme.colors
    val scrimBrush = remember(colors.surfaceCanvas) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.Transparent,
                0.44f to colors.surfaceCanvas.copy(alpha = 0.35f),
                0.78f to colors.surfaceCanvas,
                1.00f to colors.surfaceCanvas,
            ),
        )
    }
    Column(modifier = modifier.fillMaxWidth().background(scrimBrush)) {
        Spacer(Modifier.height(60.dp))
        Spacer(Modifier.navigationBarsPadding())
    }
}
