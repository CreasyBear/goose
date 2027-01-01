package com.noop.ui.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseCompoundMark
import com.noop.ui.designsystem.components.GooseFieldFace
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseIconView
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseMarkSize
import com.noop.ui.designsystem.components.GooseOption
import com.noop.ui.designsystem.components.GooseRowFace
import com.noop.ui.designsystem.components.GooseRowText
import com.noop.ui.designsystem.components.GooseSwitch
import com.noop.ui.designsystem.components.GooseSwitchFace
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.ToggleRowHeight
import com.noop.ui.designsystem.components.gooseKeyboard
import com.noop.ui.designsystem.components.gooseRowHeight
import com.noop.ui.designsystem.components.gooseRowPress
import com.noop.ui.designsystem.components.wordsOnly
import kotlin.math.roundToLong

@Composable
private fun Modifier.corePress(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val reduced = LocalGooseReducedMotion.current
    val scale by animateFloatAsState(
        if (pressed) GooseMotion.PRESS_SCALE else 1f,
        GooseMotion.specOrSnap(reduced, GooseMotion.press), label = "hardware press",
    )
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

internal fun Modifier.coreUniformScale(scale: Float): Modifier =
    graphicsLayer { scaleX = scale; scaleY = scale }

@Composable
fun GooseOrb(model: OrbSpec, modifier: Modifier = Modifier, send: Send) {
    val colors = GooseTheme.colors
    val source = remember { MutableInteractionSource() }
    val reduced = LocalGooseReducedMotion.current
    val oled = LocalGoosePureOled.current
    val state = model.kind == OrbSpec.Kind.State
    val capture = model.kind == OrbSpec.Kind.Capture
    val illumination by animateFloatAsState(
        if (state && model.active) 1f else 0f,
        GooseMotion.specOrSnap(reduced, GooseMotion.coreFeedback), label = "orb illumination",
    )
    val fill = if (capture) colors.contentPrimary else lerp(colors.coreGlass, lerp(colors.coreBadge, colors.signalRecoveryHigh, .29f), illumination)
    val ink = if (capture) colors.surfaceInstrument else colors.contentPrimary
    val rim = if (LocalGooseHighContrast.current) colors.coreRimStrong
        else lerp(colors.coreRimOrb, colors.signalRecoveryHigh.copy(alpha = .7f), illumination)
    val lens = Modifier.drawWithCache {
        val radius = size.minDimension / 2
        val opticalCenter = Offset(size.width / 2, size.height / 2)
        val edge = if (capture) colors.surfaceInstrument else colors.contentPrimary
        val brush = Brush.radialGradient(
            .0f to edge.copy(alpha = 0f),
            .74f to edge.copy(alpha = 0f),
            1f to edge.copy(alpha = if (capture) .13f else .05f),
            center = opticalCenter,
            radius = radius.coerceAtLeast(1f),
        )
        onDrawBehind { if (!oled) drawCircle(brush, radius) }
    }
    val halo = Modifier.drawWithCache {
        val lensRadius = size.minDimension / 2
        val glowRadius = lensRadius + 7.dp.toPx()
        val center = Offset(size.width / 2, size.height / 2)
        val bloom = Brush.radialGradient(
            0f to colors.signalRecoveryHigh.copy(alpha = .12f),
            lensRadius / glowRadius to colors.signalRecoveryHigh.copy(alpha = .17f),
            1f to colors.signalRecoveryHigh.copy(alpha = 0f),
            center = center,
            radius = glowRadius,
        )
        onDrawBehind {
            if (!oled && illumination > 0f) drawCircle(bloom, glowRadius, alpha = illumination)
        }
    }
    val interaction = if (state && !model.action.enabled) Modifier else Modifier.clickable(
        interactionSource = source, indication = null, enabled = model.action.enabled,
        role = Role.Button, onClickLabel = model.action.label,
    ) { model.action.emit(send, model.command) }
    Box(
        modifier.size(GooseSpacing.coreOrb)
            .semantics {
                contentDescription = model.action.label
                if (state) stateDescription = model.glyph
            }
            .then(interaction)
            .corePress(source)
            .then(halo)
            .alpha(if (model.action.enabled || state || !model.dimWhenDisabled) 1f else 0.55f)
            .corePerimeter(fill, CircleShape, solidRim = rim)
            .then(lens),
        contentAlignment = Alignment.Center,
    ) {
        if (state) {
            CoreText(model.glyph, Modifier.clearAndSetSemantics {}, size = 12, weight = FontWeight.Bold)
        } else {
            CoreGlyph(if (capture) "+" else model.glyph, ink, Modifier.size(22.dp))
        }
    }
}

@Composable
private fun CoreGlyph(glyph: String, ink: Color, modifier: Modifier) {
    if (glyph !in listOf("<", "‹", ">", "›", "×", "✓", "+", "−", "-", "•••")) {
        CoreText(glyph, Modifier.clearAndSetSemantics {}, color = ink)
        return
    }
    Canvas(modifier) {
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(
            ink, Offset(x1 * size.width, y1 * size.height), Offset(x2 * size.width, y2 * size.height),
            1.7.dp.toPx(), StrokeCap.Round,
        )
        when (glyph) {
            "<", "‹" -> { line(.63f, .22f, .34f, .5f); line(.34f, .5f, .63f, .78f) }
            ">", "›" -> { line(.37f, .22f, .66f, .5f); line(.66f, .5f, .37f, .78f) }
            "×" -> { line(.25f, .25f, .75f, .75f); line(.75f, .25f, .25f, .75f) }
            "✓" -> { line(.12f, .51f, .39f, .77f); line(.39f, .77f, .88f, .24f) }
            "+", "−", "-" -> {
                line(.12f, .5f, .88f, .5f)
                if (glyph == "+") line(.5f, .12f, .5f, .88f)
            }
            else -> for (i in 1..3) drawCircle(ink, 1.dp.toPx(), Offset(i * size.width / 4, size.height / 2))
        }
    }
}

/**
 * The row chevron `›`, the one every pushed-page row ends with: an 18 dp box, two 1.7 dp round-capped strokes in
 * `coreMeta`, no semantics of its own (the row speaks). [GooseRow] draws its `Chevron` accessory with it; a feature row
 * that ends in a chevron calls it rather than drawing its own.
 */
@Composable
internal fun CoreChevron(modifier: Modifier = Modifier) = CoreGlyph("›", GooseTheme.colors.coreMeta, modifier.size(18.dp))

/**
 * The old name for a button and a choice, for screens not rebuilt yet. New code calls the part itself.
 *
 * - Primary, glass and destructive draw a [GooseButton]: same action, same label, same rule for when it is off, and the
 *   height they have today.
 * - A glass pill that is on or off draws a [GooseOption].
 * - Segmented draws a [GooseChoice].
 * - A chip, and a glass pill with a dot or a clock, have no match in the Goose UI system. They keep their old drawing until
 *   their last caller goes: no fixes, no new callers.
 */
@Composable
fun GoosePill(model: PillSpec, modifier: Modifier = Modifier, send: Send) {
    if (model.actions.isEmpty()) return
    if (model.kind == PillSpec.Kind.Segmented) {
        GooseChoice(
            options = model.actions.map { GooseChoiceOption(it.id, it.label, it.enabled) },
            selected = model.selectedId ?: model.actions.firstOrNull { it.selected == true }?.id,
            select = { id -> model.actions.firstOrNull { it.id == id }?.emit(send, Event.Command.Select(id)) },
            modifier = modifier,
            layout = GooseChoiceLayout.Range,
        )
        return
    }
    // A button that commits a sheet is also off while the sheet cannot be committed.
    val policy = LocalSheetCommitPolicy.current
    val commit = model.command as? Event.Command.Commit
    val configured = model.actions.single()
    val action = if (policy != null && commit?.sessionId == policy.sessionId) {
        configured.copy(enabled = configured.enabled && policy.enabled)
    } else configured
    val press = { action.emit(send, model.command) }
    val chosen = action.selected
    when {
        model.kind == PillSpec.Kind.Primary -> GooseButton(
            action.label, GooseButtonKind.Main, oldHeight = GooseSpacing.coreCTA, modifier = modifier, enabled = action.enabled, press = press,
        )
        model.kind == PillSpec.Kind.Destructive -> GooseButton(
            action.label, GooseButtonKind.Destructive, oldHeight = GooseSpacing.coreCTA, modifier = modifier.fillMaxWidth(),
            enabled = action.enabled, press = press,
        )
        model.kind == PillSpec.Kind.Chip || model.dot != null || model.dotColor != null || model.icon != null ->
            OldChip(model, action, modifier, send)
        chosen != null -> GooseOption(action.label, chosen, press, modifier, enabled = action.enabled)
        else -> GooseButton(
            action.label, GooseButtonKind.Secondary, oldHeight = GooseSpacing.TouchTarget, modifier = modifier, enabled = action.enabled,
            press = press,
        )
    }
}

/** Frozen: the old drawing of a chip. */
@Composable
private fun OldChip(model: PillSpec, action: Action, modifier: Modifier, send: Send) {
    val colors = GooseTheme.colors
    val source = remember { MutableInteractionSource() }
    val hasLeading = model.dot != null || model.dotColor != null || model.icon == PillSpec.Icon.Clock
    Row(
        modifier
            .defaultMinSize(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .clickable(source, indication = null, enabled = action.enabled, role = Role.Button) { action.emit(send, model.command) }
            .corePress(source)
            .alpha(if (action.enabled) 1f else 0.55f)
            .corePerimeter(colors.surfaceElevated, CircleShape, solidRim = if (action.selected == true) colors.coreMark else null)
            .semantics(mergeDescendants = true) {
                if (!action.enabled) disabled()
                action.selected?.let { selected = it }
            }
            .padding(start = if (hasLeading) 12.dp else 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        (model.dotColor ?: model.dot?.let { colors.signal(it) })?.let { Box(Modifier.size(7.dp).background(it, CircleShape)) }
        if (model.icon == PillSpec.Icon.Clock) {
            Canvas(Modifier.size(14.dp)) {
                drawCircle(colors.coreMeta, radius = size.minDimension / 2 - 1.dp.toPx(), style = Stroke(1.3.dp.toPx()))
                val hand = center.copy(y = size.height * .23f)
                drawLine(colors.coreMeta, hand, center, 1.2.dp.toPx(), StrokeCap.Round)
                drawLine(colors.coreMeta, center, Offset(size.width * .74f, size.height * .62f), 1.2.dp.toPx(), StrokeCap.Round)
            }
        }
        CoreText(action.label, size = 14, color = colors.contentPrimary, weight = FontWeight.SemiBold,
            maxLines = if (model.singleLine) 1 else 2, softWrap = !model.singleLine, textAlign = TextAlign.Center)
    }
}

internal fun GooseTokens.resolve(tint: SeriesTint): Color =
    tint.compoundSlot?.let { slot ->
        if (compoundPalette.isNotEmpty()) compoundPalette[Math.floorMod(slot, compoundPalette.size)] else null
    } ?: signal(tint.signal)

@Composable
fun GooseRow(model: RowSpec, leading: Slot, trailing: Slot, modifier: Modifier = Modifier, send: Send) =
    GooseRow(model, modifier, leading, trailing, send = send)

/**
 * The old name for a row, for screens not rebuilt yet. A standard and a compact row draw what `GooseListRow` draws: same
 * action, same label, off in the same cases. They keep what stands before the title and at the right, because the old call can
 * put any view there. New code calls `GooseListRow`.
 *
 * - The old call says itself whether there is a chevron, so a row here can still open something without one.
 * - [subtitleMaxLines] and [titleMaxLines] count only for a frozen row. Here a name and its line always wrap.
 * - Stat columns, a stepper, a disclosure and a micro track have no match in the Goose UI system. They keep their old drawing
 *   until their last caller goes: no fixes, no new callers.
 */
@Composable
internal fun GooseRow(
    model: RowSpec,
    modifier: Modifier,
    leading: Slot,
    trailing: Slot,
    below: Slot? = null,
    horizontalPadding: androidx.compose.ui.unit.Dp = GooseSpacing.PageEdge,
    subtitleColor: Color = GooseTheme.colors.coreMeta,
    subtitleMaxLines: Int = Int.MAX_VALUE,
    titleMaxLines: Int = Int.MAX_VALUE,
    minHeight: androidx.compose.ui.unit.Dp? = null,
    send: Send,
) {
    val frozen = model.mode == RowSpec.Mode.StatColumns || model.microTrack != null || !model.disclosureDetail.isNullOrBlank() ||
        model.accessory is RowSpec.Accessory.Stepper || model.accessory == RowSpec.Accessory.Disclosure ||
        model.accessory == RowSpec.Accessory.ExpandedDisclosure
    if (frozen) {
        FrozenRow(model, modifier, leading, trailing, below, horizontalPadding, subtitleColor, subtitleMaxLines, titleMaxLines, minHeight, send)
        return
    }
    val colors = GooseTheme.colors
    val action = model.action
    val switch = model.accessory as? RowSpec.Accessory.Switch
    val wholeRowSwitch = switch?.takeIf { action != null && action.id == it.action.id }
    val source = remember { MutableInteractionSource() }
    val interaction = when {
        wholeRowSwitch != null && action != null -> Modifier.toggleable(
            wholeRowSwitch.checked, source, indication = null, enabled = action.enabled, role = Role.Switch,
        ) { wholeRowSwitch.action.emit(send, Event.Command.Select(if (it) "on" else "off")) }
        action != null -> Modifier.clickable(
            source, indication = null, enabled = action.enabled, onClickLabel = action.label, role = Role.Button,
        ) { action.emit(send, model.command) }
        else -> Modifier
    }
    val subtitle = model.subtitle?.takeIf(String::isNotBlank)
    GooseRowFace(
        title = model.title,
        muted = action?.enabled == false || switch?.action?.enabled == false,
        lines = listOfNotNull(subtitle?.let { GooseRowText(it, color = subtitleColor.takeIf { ink -> ink != colors.coreMeta }) }),
        minHeight = minHeight ?: if (switch != null) ToggleRowHeight else gooseRowHeight(if (subtitle == null) 1 else 2, inSheet = false),
        modifier = modifier.then(interaction).gooseRowPress(source, inSheet = true, reach = GooseSpacing.Zero).padding(horizontal = horizontalPadding),
        centresLead = true,
        lead = {
            model.accent?.let { tint ->
                val place = tint.compoundSlot
                if (place != null) GooseCompoundMark(GooseMark.Place(place))
                else Box(Modifier.size(GooseMarkSize).background(colors.resolve(tint), CircleShape))
            }
            leading()
            model.timestamp?.let { GooseText(it, GooseType.Detail, Modifier.widthIn(min = GooseSpacing.coreTimeSlot), digits = true) }
        },
        under = { below?.invoke() },
    ) {
        when (val accessory = model.accessory) {
            is RowSpec.Accessory.Value -> GooseText(
                accessory.label, GooseType.Body,
                color = if (accessory.label == GooseFormatter.noValue) colors.textTertiary else colors.textPrimary,
            )
            RowSpec.Accessory.Chevron -> GooseIconView(GooseIcon.Forward, color = colors.textTertiary)
            is RowSpec.Accessory.Switch -> RowSwitch(accessory, send, interactive = wholeRowSwitch == null)
            is RowSpec.Accessory.Badge -> GooseOrb(accessory.model, send = send)
            else -> Unit
        }
        trailing()
    }
}

/** The one switch, in an old row: its own control, or only drawn when the whole row flips it. */
@Composable
private fun RowSwitch(model: RowSpec.Accessory.Switch, send: Send, interactive: Boolean) {
    if (interactive) {
        GooseSwitch(
            isOn = model.checked, spoken = model.action.label,
            change = { model.action.emit(send, Event.Command.Select(if (it) "on" else "off")) }, enabled = model.action.enabled,
        )
    } else {
        GooseSwitchFace(model.checked, enabled = model.action.enabled)
    }
}

/** Frozen: the old drawing of a row. */
@Composable
private fun FrozenRow(
    model: RowSpec,
    modifier: Modifier,
    leading: Slot,
    trailing: Slot,
    below: Slot?,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    subtitleColor: Color,
    subtitleMaxLines: Int,
    titleMaxLines: Int,
    minHeight: androidx.compose.ui.unit.Dp?,
    send: Send,
) {
    val colors = GooseTheme.colors
    val compact = model.mode == RowSpec.Mode.Compact && model.action == null &&
        (model.accessory == RowSpec.Accessory.None || model.accessory is RowSpec.Accessory.Value)
    val height = minHeight ?: if (compact) 40.dp else 56.dp
    if (model.mode == RowSpec.Mode.StatColumns) {
        require(model.columns.size in 2..4)
        Row(modifier.fillMaxWidth().heightIn(min = height).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            model.columns.forEachIndexed { index, stat ->
                if (index > 0) Box(Modifier.height(34.dp).width(0.5.dp).background(colors.coreDivider))
                Column(Modifier.weight(1f).padding(horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CoreText(stat.label, size = 12, color = colors.coreMeta)
                    CoreText(stat.value, size = 15, weight = FontWeight.SemiBold)
                }
            }
        }
        return
    }
    val hasDisclosure = !model.disclosureDetail.isNullOrBlank()
    var disclosureExpanded by remember(model.disclosureDetail) {
        mutableStateOf(model.accessory == RowSpec.Accessory.ExpandedDisclosure)
    }
    val action = model.action
    val switchAcc = model.accessory as? RowSpec.Accessory.Switch
    val wholeRowSwitch = switchAcc?.takeIf { action != null && action.id == it.action.id }
    val interaction = when {
        wholeRowSwitch != null && action != null -> Modifier.toggleable(
            value = wholeRowSwitch.checked,
            enabled = action.enabled,
            role = Role.Switch,
        ) {
            wholeRowSwitch.action.emit(send, Event.Command.Select(if (it) "on" else "off"))
        }
        action != null && hasDisclosure -> Modifier.clickable(enabled = action.enabled, role = Role.Button, onClickLabel = action.label) {
            disclosureExpanded = !disclosureExpanded
            action.emit(send, model.command)
        }
        action != null -> Modifier.clickable(enabled = action.enabled, role = Role.Button, onClickLabel = action.label) {
            action.emit(send, model.command)
        }
        hasDisclosure -> Modifier.clickable(role = Role.Button, onClickLabel = if (disclosureExpanded) "Collapse" else "Expand") {
            disclosureExpanded = !disclosureExpanded
        }
        else -> Modifier
    }
    val disclosureSemantics = if (!hasDisclosure) Modifier else Modifier.semantics {
        stateDescription = if (disclosureExpanded) "Expanded" else "Collapsed"
        if (disclosureExpanded) collapse { disclosureExpanded = false; true }
        else expand { disclosureExpanded = true; true }
    }
    val fontScale = LocalDensity.current.fontScale
    val stackedTime = model.timestamp != null && fontScale > 1.15f
    val microTrackMissing = when (val mt = model.microTrack) {
        is RowSpec.MicroTrack.Proportion -> mt.fraction?.takeIf { it.isFinite() } == null
        is RowSpec.MicroTrack.Spark -> mt.samples.none { it?.isFinite() == true }
        is RowSpec.MicroTrack.Delta, is RowSpec.MicroTrack.WindowSpan, null -> false
    }

    val rowContent: @Composable (Modifier) -> Unit = { rowModifier ->
        Row(
            rowModifier.fillMaxWidth().heightIn(min = height)
                .padding(horizontal = horizontalPadding, vertical = if (model.accessory is RowSpec.Accessory.Badge) 10.dp else 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            model.accent?.let { tint ->
                val accentInk = colors.resolve(tint)
                if (model.mode == RowSpec.Mode.Compact) {
                    Box(Modifier.size(8.dp).background(accentInk, CircleShape))
                } else {
                    Box(Modifier.width(3.dp).height(if (model.microTrack != null) 34.dp else 24.dp).background(accentInk, RoundedCornerShape(1.5.dp)))
                }
            }
            leading()
            if (!stackedTime) model.timestamp?.let {
                val width = if (it.any(Char::isLetter)) 76.dp else GooseSpacing.coreTimeSlot
                CoreText(it, Modifier.width(width), size = 14, weight = FontWeight.SemiBold, maxLines = 1)
            }
            Column(Modifier.weight(1f)) {
                if (stackedTime) model.timestamp?.let { CoreText(it, size = 12, color = colors.coreMeta, maxLines = 1) }
                val dim = (model.accessory as? RowSpec.Accessory.Switch)?.action?.enabled == false
                val disabledInk = colors.contentTertiary.copy(alpha = .55f)
                CoreText(model.title, size = 14, mono = compact, weight = FontWeight.Medium,
                    color = if (dim) disabledInk else colors.contentPrimary, maxLines = titleMaxLines)
                model.subtitle?.takeIf(String::isNotBlank)?.let {
                    CoreText(it, size = 12, color = if (dim) disabledInk else subtitleColor, maxLines = subtitleMaxLines)
                }
                model.microTrack?.let { track ->
                    Spacer(Modifier.height(4.dp))
                    RowMicroTrack(track, model.title, Modifier.fillMaxWidth())
                }
                below?.invoke()
            }
            if (hasDisclosure && (model.accessory == RowSpec.Accessory.None ||
                    model.accessory == RowSpec.Accessory.Disclosure ||
                    model.accessory == RowSpec.Accessory.ExpandedDisclosure)) {
                CoreGlyph(if (disclosureExpanded) "⌃" else "⌄", colors.coreMeta, Modifier.size(18.dp))
            } else {
                when (val accessory = model.accessory) {
                    RowSpec.Accessory.None -> if (microTrackMissing) {
                        CoreText("—", role = GooseType.TabularSmall, color = colors.coreMeta)
                    }
                    is RowSpec.Accessory.Value -> CoreText(accessory.label, size = 14, mono = compact)
                    RowSpec.Accessory.Chevron -> CoreChevron()
                    RowSpec.Accessory.Disclosure -> CoreGlyph("⌄", colors.coreMeta, Modifier.size(18.dp))
                    RowSpec.Accessory.ExpandedDisclosure -> CoreGlyph("⌃", colors.coreMeta, Modifier.size(18.dp))
                    is RowSpec.Accessory.Switch -> RowSwitch(accessory, send, interactive = wholeRowSwitch == null)
                    is RowSpec.Accessory.Badge -> GooseOrb(accessory.model, send = send)
                    is RowSpec.Accessory.Stepper -> {
                        GooseOrb(accessory.decrease, send = send)
                        GooseOrb(accessory.increase, send = send)
                    }
                }
            }
            trailing()
        }
    }

    if (!hasDisclosure) {
        rowContent(modifier.then(interaction))
    } else {
        Column(modifier.fillMaxWidth().then(interaction).then(disclosureSemantics)) {
            rowContent(Modifier)
            if (disclosureExpanded) {
                SelectionContainer {
                    CoreText(
                        model.disclosureDetail!!,
                        role = GooseType.TabularSmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = horizontalPadding, end = horizontalPadding, bottom = 10.dp),
                        color = colors.contentSecondary,
                        weight = FontWeight.Normal,
                        maxLines = 12,
                    )
                }
            }
        }
    }
}

@Composable
private fun RowMicroTrack(track: RowSpec.MicroTrack, title: String, modifier: Modifier = Modifier) {
    val colors = GooseTheme.colors
    when (track) {
        is RowSpec.MicroTrack.Proportion -> {
            val ink = colors.resolve(track.signal)
            val valid = track.fraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
            val mode = if (track.style == RowSpec.ProportionStyle.Led) MeterSpec.Mode.Led else MeterSpec.Mode.Track
            GooseMeter(
                MeterSpec(
                    mode = mode,
                    samples = listOf(valid),
                    domain = 0.0..1.0,
                    signal = track.signal.signal,
                    spoken = if (valid == null) "$title —" else title,
                    height = 9.dp,
                    colorOverride = ink,
                ),
                modifier.fillMaxWidth(),
            )
        }
        is RowSpec.MicroTrack.Delta -> {
            val ink = colors.resolve(track.signal)
            val valid = track.value?.takeIf { it.isFinite() }
            val span = (track.domain.endInclusive - track.domain.start).takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            val quantum = when {
                span >= 20.0 -> 1.0
                span >= 2.0 -> 0.1
                else -> (span / 100.0).coerceAtLeast(0.001)
            }
            val minL = ((track.domain.start - track.neutralZero) / quantum).roundToLong()
            val maxL = ((track.domain.endInclusive - track.neutralZero) / quantum).roundToLong().coerceAtLeast(minL)
            val valL = (((valid ?: track.neutralZero) - track.neutralZero) / quantum).roundToLong().coerceIn(minL, maxL)
            GooseScale(
                ScaleSpec(
                    mode = ScaleSpec.Mode.DeltaSpectrum,
                    axis = ScaleSpec.Axis.Horizontal,
                    min = minL,
                    max = maxL,
                    value = valL,
                    step = 1L,
                    enabled = false,
                    id = "row.delta.$title",
                    label = title,
                    quantum = quantum,
                    display = if (valid == null) "—" else null,
                    showsFocal = false,
                ),
                modifier.fillMaxWidth(),
                accentColor = ink,
            ) {}
        }
        is RowSpec.MicroTrack.WindowSpan -> {
            val ink = colors.resolve(track.signal)
            val start = track.startFraction.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
            val end = track.endFraction.takeIf { it.isFinite() }?.coerceIn(start, 1.0) ?: start
            val now = track.nowFraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
            GooseMeter(
                MeterSpec(
                    mode = MeterSpec.Mode.Track,
                    samples = emptyList(),
                    domain = 0.0..1.0,
                    signal = track.signal.signal,
                    spoken = title,
                    height = 9.dp,
                    colorOverride = ink,
                    span = start..end,
                    nowFraction = now,
                ),
                modifier.fillMaxWidth(),
            )
        }
        is RowSpec.MicroTrack.Spark -> {
            val ink = colors.resolve(track.signal)
            val finite = track.samples.filterNotNull().filter { it.isFinite() }
            if (finite.isEmpty()) {
                GooseMeter(
                    MeterSpec(
                        mode = MeterSpec.Mode.Spark,
                        samples = listOf(null),
                        domain = 0.0..1.0,
                        signal = track.signal.signal,
                        spoken = "$title —",
                        height = 20.dp,
                        colorOverride = ink,
                    ),
                    modifier.fillMaxWidth(),
                )
            } else {
                val lo = finite.min()
                val hi = finite.max()
                val domain = if (hi > lo) lo..hi else (lo - 1.0)..(hi + 1.0)
                GooseMeter(
                    MeterSpec(
                        mode = MeterSpec.Mode.Spark,
                        samples = track.samples.map { it?.takeIf(Double::isFinite) },
                        domain = domain,
                        signal = track.signal.signal,
                        spoken = title,
                        height = 20.dp,
                        colorOverride = ink,
                        highlightIndex = track.highlightIndex,
                    ),
                    modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
fun GooseField(model: FieldSpec, send: Send) = GooseField(model, Modifier, send = send)

/**
 * The old call of `GooseField`, for screens not rebuilt yet. Its one text was both the label and the grey words inside. Now
 * it stands above the field, or inside a search. One with a number in it was an example: it is only read aloud.
 */
@Composable
internal fun GooseField(model: FieldSpec, inputModifier: Modifier, showClear: Boolean = true, send: Send) {
    val search = model.kind == FieldSpec.Kind.Search
    val action = Action(model.id, model.label, model.enabled)
    val kind = when (model.kind) {
        FieldSpec.Kind.Text -> GooseFieldKind.Text
        FieldSpec.Kind.Numeric -> GooseFieldKind.Number
        FieldSpec.Kind.Search -> GooseFieldKind.Search
        FieldSpec.Kind.Barcode -> GooseFieldKind.Barcode
    }
    GooseFieldFace(
        id = model.id, label = model.label, text = model.value, change = { action.emit(send, Event.Command.Edit(it)) },
        modifier = Modifier, showsLabel = !search && model.label.wordsOnly().isNotBlank(),
        placeholder = if (search) model.label else "", unit = model.unit, mistake = model.error, kind = kind,
        enabled = model.enabled, onPage = search, keyboardOptions = gooseKeyboard(kind), keyboardActions = KeyboardActions.Default,
        inputModifier = inputModifier,
        clear = if (showClear) ({ action.emit(send, Event.Command.Edit("")) }) else null, clearLabel = model.clearLabel,
    )
}

@Composable
fun GooseCameraFrame(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = GooseTheme.colors
    val frameShape = RoundedCornerShape(GooseRadius.coreField)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(frameShape)
            .border(GooseSpacing.SurfaceHairlineWidth, colors.surfaceHairlineRim, frameShape),
    ) {
        content()
    }
}

/** The old name of `GooseField` with a label above or grey words inside, for screens not rebuilt yet. */
@Composable
fun GooseTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    suffix: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) = GooseFieldFace(
    id = "text", label = label ?: placeholder.orEmpty(), text = value, change = onValueChange, modifier = Modifier,
    showsLabel = label != null, placeholder = placeholder.orEmpty(), unit = suffix, mistake = null, kind = GooseFieldKind.Text,
    enabled = true, onPage = false, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, inputModifier = modifier,
    singleLine = singleLine, minLines = minLines, maxLines = maxLines,
)

/** The old name of `GooseField` with kind `Search`, for screens not rebuilt yet. */
@Composable
fun GooseSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String = "Search",
    onClear: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) = GooseFieldFace(
    id = "search", label = placeholder, text = query, change = onQueryChange, modifier = Modifier, showsLabel = false,
    placeholder = placeholder, unit = null, mistake = null, kind = GooseFieldKind.Search, enabled = true, onPage = true,
    keyboardOptions = gooseKeyboard(GooseFieldKind.Search), keyboardActions = KeyboardActions.Default, inputModifier = modifier,
    clear = onClear, clearLabel = "Clear search",
)
