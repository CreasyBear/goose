package com.noop.ui.goose.twin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.WbCloudy
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.PondInspectorCard
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.goose.GooseLogic
import com.noop.ui.goose.GooseQuietSlab
import com.noop.ui.goose.GooseShapes
import com.noop.ui.goose.GooseTheme
import com.noop.ui.goose.GooseType

internal val PondHudMargin = 12.dp

@Composable
internal fun GoosePondHud(
    snapshot: GooseTwinSignalSnapshot,
    plan: TwinRenderPlan,
    isNight: Boolean,
    landscape: Boolean,
    inspectOpen: Boolean,
    weather: PondWeather,
    dockSize: IntSize,
    onDockSize: (IntSize) -> Unit,
    onFeed: () -> Unit,
    onHonk: () -> Unit,
    onWeather: () -> Unit,
    onInspect: () -> Unit,
    onDismiss: () -> Unit,
    inspect: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(PondHudMargin),
    ) {
        val safeHeight = maxHeight
        val compact = landscape || maxWidth < 340.dp || density.fontScale >= 1.3f
        val dockWidth = with(density) { dockSize.width.toDp() }
        val dockHeight = with(density) { dockSize.height.toDp() }
        GoosePondStatusPill(
            Modifier.align(Alignment.TopStart).widthIn(max = minOf(440.dp, (maxWidth -
                if (landscape) dockWidth + PondHudMargin else 0.dp).coerceAtLeast(48.dp))),
            plan.state, snapshot.chargePct, isNight, onDismiss,
        )
        val dockAlignment = if (landscape) AbsoluteAlignment.CenterRight else Alignment.BottomCenter
        GoosePondActionDock(
            Modifier.align(dockAlignment).onSizeChanged(onDockSize), landscape, compact,
            plan.state != TwinStateId.OFF_WRIST, weather, inspectOpen, onFeed, onHonk, onWeather, onInspect,
        )
        if (inspectOpen) {
            val panelAlignment = if (landscape) AbsoluteAlignment.BottomRight else Alignment.BottomCenter
            val panelPosition = if (landscape) {
                Modifier.absolutePadding(right = dockWidth + PondHudMargin)
            } else {
                Modifier.padding(bottom = dockHeight + PondHudMargin)
            }
            Box(Modifier.align(panelAlignment).then(panelPosition)) {
                Column(
                    Modifier.widthIn(max = 440.dp).heightIn(max = safeHeight * 0.4f)
                        .pondHudSurface(shape = GooseShapes.Card)
                        .verticalScroll(rememberScrollState()).padding(PondHudMargin),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    inspect()
                }
            }
        }
    }
}

@Composable
private fun Modifier.pondHudSurface(shape: Shape): Modifier {
    val tokens = GooseTheme.tokens
    return clip(shape)
        .background(tokens.surfaceSlab.copy(alpha = 0.88f))
        .border(1.dp, tokens.borderDockActive, shape)
        .pointerInput(Unit) { detectTapGestures { } }
}

@Composable
private fun GoosePondStatusPill(
    modifier: Modifier,
    state: TwinStateId,
    charge: Double?,
    isNight: Boolean,
    onDismiss: () -> Unit,
) {
    val mood = when (state) {
        TwinStateId.OFF_WRIST -> "Off wrist"
        TwinStateId.Z4_Z5_SPRINT -> "Sprinting"
        TwinStateId.BREATHWORK_FLOAT -> "Floating"
        TwinStateId.SAILING_REGATTA -> "Sailing"
        TwinStateId.BATEMAN_WIRED_EYE -> "Wide awake"
        TwinStateId.SLEEP_LOAF -> "Sleepy"
        TwinStateId.POST_MEAL_PECK_GULP -> "Well fed"
        TwinStateId.CAFFEINE_PEAK -> "Caffeinated"
        TwinStateId.IDLE_PERCH -> "Perched"
    }
    Row(modifier.pondHudSurface(shape = GooseShapes.Pill).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$mood · Charge ${GooseLogic.formatPercent(charge)} · ${if (isNight) "Night" else "Day"}",
            Modifier.weight(1f, fill = false),
            style = GooseType.MonoCaption.copy(color = GooseTheme.tokens.contentPrimary),
        )
        GoosePondAction("Close Pocket Pond", null, Icons.Default.Close, onClick = onDismiss)
    }
}

@Composable
private fun GoosePondActionDock(
    modifier: Modifier,
    landscape: Boolean,
    compact: Boolean,
    feedAndHonkEnabled: Boolean,
    weather: PondWeather,
    inspectOpen: Boolean,
    onFeed: () -> Unit,
    onHonk: () -> Unit,
    onWeather: () -> Unit,
    onInspect: () -> Unit,
) {
    val actions: @Composable () -> Unit = {
        GoosePondAction("Feed", "Feed".takeUnless { compact }, Icons.Default.Grain,
            feedAndHonkEnabled, onClick = onFeed)
        GoosePondAction("Honk", "Honk".takeUnless { compact }, Icons.AutoMirrored.Filled.VolumeUp,
            feedAndHonkEnabled, onClick = onHonk)
        GoosePondAction("Weather", weather.name.takeUnless { compact }, Icons.Default.WbCloudy,
            status = weather.name, onClick = onWeather)
        GoosePondAction("Inspect", "Inspect".takeUnless { compact }, Icons.Default.Info,
            status = if (inspectOpen) "Open" else "Closed", onClick = onInspect)
    }
    val surface = modifier.pondHudSurface(shape = GooseShapes.Pill).padding(2.dp)
    if (landscape) Column(surface, content = { actions() })
    else Row(surface, content = { actions() })
}

@Composable
private fun GoosePondAction(
    name: String,
    label: String?,
    icon: ImageVector,
    enabled: Boolean = true,
    status: String? = null,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val ink = if (enabled) tokens.contentPrimary else tokens.contentTertiary
    Box(
        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(GooseShapes.Pill)
            .semantics {
                contentDescription = name
                if (status != null) stateDescription = status
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (label == null) Icon(icon, null, Modifier.size(20.dp), tint = ink)
        else Text(label, style = GooseType.MonoLabel.copy(color = ink))
    }
}

@Composable
internal fun GoosePondInspectContent(
    card: PondInspectorCard,
    plan: TwinRenderPlan,
    mono: Boolean,
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    unlockedCount: Int,
    onToggleMono: () -> Unit,
    onSelectLandmark: (PondLandmarkId) -> Unit,
    onNavigatePortal: (QuipPortal) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$unlockedCount / ${PondLandmarkId.entries.size} landmarks",
            style = GooseType.MonoCaption.copy(color = GooseTheme.tokens.contentPrimary))
        GoosePondAction("1-bit mode", if (mono) "1-bit on" else "1-bit off", Icons.Default.Grain,
            status = if (mono) "On" else "Off", onClick = onToggleMono)
    }
    PondLandmarkQuickStrip(landmarks, onSelectLandmark)
    PondInspectorFooter(card, plan, mono, onNavigatePortal)
}

@Composable
private fun PondLandmarkQuickStrip(
    landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    onSelectLandmark: (PondLandmarkId) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (lm in PondLandmarkId.entries) {
            val status = landmarks[lm]
            PondLandmarkSlotChip(
                landmark = lm,
                tier = status?.tier ?: 0,
                onClick = { onSelectLandmark(lm) },
            )
        }
    }
}

@Composable
private fun PondLandmarkSlotChip(
    landmark: PondLandmarkId,
    tier: Int,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val unlocked = tier >= 1
    val borderColor = if (unlocked) tokens.borderDockActive else tokens.borderHairline
    val textColor = if (unlocked) tokens.contentPrimary else tokens.contentTertiary
    val badge = if (unlocked) "LV.$tier" else "STAKE"
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceElevated)
            .border(width = 1.dp, color = borderColor, shape = GooseShapes.Control)
            .clickable(
                role = Role.Button,
                onClickLabel = "Inspect ${landmark.displayName}",
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "${landmark.shortLabel} · $badge",
            style = GooseType.MonoCaption.copy(color = textColor),
            maxLines = 1,
        )
    }
}

@Composable
internal fun PondInspectorFooter(
    card: PondInspectorCard,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    onNavigatePortal: (QuipPortal) -> Unit,
) {
    val tokens = GooseTheme.tokens
    GooseQuietSlab {
        PondInspectorHeaderRow(
            card = card,
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = card.body,
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
        )
        Spacer(Modifier.height(10.dp))
        PondInspectorActionRow(
            portal = card.portal,
            portalBadgeLabel = card.portalBadgeLabel,
            onNavigatePortal = onNavigatePortal,
        )
    }
}

@Composable
private fun PondInspectorHeaderRow(
    card: PondInspectorCard,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseTwinAvatarBezel(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = card.kicker,
                style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = card.title,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = card.subtitle,
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PondInspectorActionRow(
    portal: QuipPortal,
    portalBadgeLabel: String?,
    onNavigatePortal: (QuipPortal) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (portal != QuipPortal.NONE && !portalBadgeLabel.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(GooseShapes.Pill)
                    .background(tokens.surfaceInstrument)
                    .border(width = 1.dp, color = tokens.borderDockActive, shape = GooseShapes.Pill)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Open $portalBadgeLabel",
                        onClick = { onNavigatePortal(portal) },
                    )
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = portalBadgeLabel,
                    style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }
    }
}
