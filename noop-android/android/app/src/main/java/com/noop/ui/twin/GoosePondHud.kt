package com.noop.ui.twin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.Info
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
import com.noop.ui.GooseLogic
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseGlossary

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
        val reflowGrid = !landscape && (density.fontScale > 1.15f || maxWidth < 360.dp)
        val dockWidth = with(density) { dockSize.width.toDp() }
        val dockHeight = with(density) { dockSize.height.toDp() }
        val statusMaxWidth = minOf(
            440.dp,
            (maxWidth - if (landscape) dockWidth + PondHudMargin else 0.dp).coerceAtLeast(GooseSpacing.TouchTarget),
        )
        GoosePondStatusBar(
            Modifier.align(Alignment.TopStart).widthIn(max = statusMaxWidth),
            plan.state,
            snapshot.chargePct,
            isNight,
            onDismiss,
        )
        val dockAlignment = if (landscape) AbsoluteAlignment.CenterRight else Alignment.BottomCenter
        GoosePondActionDock(
            Modifier.align(dockAlignment).onSizeChanged(onDockSize),
            landscape,
            reflowGrid,
            plan.state != TwinStateId.OFF_WRIST,
            weather,
            inspectOpen,
            onFeed,
            onHonk,
            onWeather,
            onInspect,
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
                    Modifier.widthIn(max = 440.dp).heightIn(max = safeHeight * 0.42f)
                        .pondHudSurface(shape = GooseShapes.Sheet)
                        .verticalScroll(rememberScrollState()).padding(PondHudMargin),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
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
        .background(tokens.surfaceVoid)
        .border(0.5.dp, tokens.borderGraticule, shape)
        .pointerInput(Unit) { detectTapGestures { } }
}

@Composable
private fun GoosePondStatusBar(
    modifier: Modifier,
    state: TwinStateId,
    charge: Double?,
    isNight: Boolean,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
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
    Row(
        modifier.pondHudSurface(shape = GooseShapes.Control).padding(start = GooseSpacing.S12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$mood · ${GooseGlossary.RECOVERY} ${GooseLogic.formatPercent(charge)} · ${if (isNight) "Night" else "Day"}",
            Modifier.weight(1f, fill = false).padding(vertical = GooseSpacing.S8),
            style = GooseType.Caption.copy(color = tokens.contentPrimary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        GoosePondAction("Close Pocket Pond", null, Icons.Default.Close, onClick = onDismiss)
    }
}

@Composable
private fun GoosePondActionDock(
    modifier: Modifier,
    landscape: Boolean,
    reflowGrid: Boolean,
    feedAndHonkEnabled: Boolean,
    weather: PondWeather,
    inspectOpen: Boolean,
    onFeed: () -> Unit,
    onHonk: () -> Unit,
    onWeather: () -> Unit,
    onInspect: () -> Unit,
) {
    val inspectStatus = if (inspectOpen) "Open" else "Closed"
    val surface = modifier.pondHudSurface(shape = GooseShapes.Control).padding(2.dp)
    if (landscape) {
        Column(
            surface.width(IntrinsicSize.Max),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GoosePondAction("Feed", "Feed", Icons.Default.Grain, feedAndHonkEnabled, modifier = Modifier.fillMaxWidth(), onClick = onFeed)
            GoosePondAction("Honk", "Honk", Icons.AutoMirrored.Filled.VolumeUp, feedAndHonkEnabled, modifier = Modifier.fillMaxWidth(), onClick = onHonk)
            GoosePondAction("Weather", weather.name, Icons.Default.WbCloudy, status = weather.name, modifier = Modifier.fillMaxWidth(), onClick = onWeather)
            GoosePondAction("Inspect", "Inspect", Icons.Default.Info, status = inspectStatus, modifier = Modifier.fillMaxWidth(), onClick = onInspect)
        }
    } else if (reflowGrid) {
        Column(surface.widthIn(max = 320.dp)) {
            Row(Modifier.fillMaxWidth()) {
                GoosePondAction("Feed", "Feed", Icons.Default.Grain, feedAndHonkEnabled, modifier = Modifier.weight(1f), onClick = onFeed)
                GoosePondAction("Honk", "Honk", Icons.AutoMirrored.Filled.VolumeUp, feedAndHonkEnabled, modifier = Modifier.weight(1f), onClick = onHonk)
            }
            Row(Modifier.fillMaxWidth()) {
                GoosePondAction("Weather", weather.name, Icons.Default.WbCloudy, status = weather.name, modifier = Modifier.weight(1f), onClick = onWeather)
                GoosePondAction("Inspect", "Inspect", Icons.Default.Info, status = inspectStatus, modifier = Modifier.weight(1f), onClick = onInspect)
            }
        }
    } else {
        Row(surface) {
            GoosePondAction("Feed", "Feed", Icons.Default.Grain, feedAndHonkEnabled, onClick = onFeed)
            GoosePondAction("Honk", "Honk", Icons.AutoMirrored.Filled.VolumeUp, feedAndHonkEnabled, onClick = onHonk)
            GoosePondAction("Weather", weather.name, Icons.Default.WbCloudy, status = weather.name, onClick = onWeather)
            GoosePondAction("Inspect", "Inspect", Icons.Default.Info, status = inspectStatus, onClick = onInspect)
        }
    }
}

@Composable
private fun GoosePondAction(
    name: String,
    label: String?,
    icon: ImageVector,
    enabled: Boolean = true,
    status: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val ink = if (enabled) tokens.contentPrimary else tokens.contentTertiary
    Box(
        modifier
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .clip(GooseShapes.Control)
            .semantics {
                contentDescription = name
                if (status != null) stateDescription = status
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = GooseSpacing.S8),
        contentAlignment = Alignment.Center,
    ) {
        if (label == null) {
            Icon(icon, null, Modifier.size(20.dp), tint = ink)
        } else {
            Text(
                label,
                style = GooseType.Caption.copy(color = ink),
                maxLines = 1,
                softWrap = false,
            )
        }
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
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Text(
            text = "$unlockedCount / ${PondLandmarkId.entries.size} landmarks",
            modifier = Modifier.weight(1f, fill = false),
            style = GooseType.Coordinate.copy(color = tokens.contentSecondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        GoosePondAction(
            name = "1-bit mode",
            label = if (mono) "1-bit on" else "1-bit off",
            icon = Icons.Default.Grain,
            status = if (mono) "On" else "Off",
            onClick = onToggleMono,
        )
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
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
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
    val borderColor = if (unlocked) tokens.borderGraticule else tokens.borderGraticuleFaint
    val textColor = if (unlocked) tokens.contentPrimary else tokens.contentTertiary
    val badge = if (unlocked) "Lv.$tier" else "Stake"
    Box(
        modifier = Modifier
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceVoid)
            .border(width = 0.5.dp, color = borderColor, shape = GooseShapes.Control)
            .clickable(
                role = Role.Button,
                onClickLabel = "Inspect ${landmark.displayName}",
                onClick = onClick,
            )
            .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "${landmark.shortLabel} · $badge",
            style = GooseType.Caption.copy(color = textColor),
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Sheet)
            .background(tokens.surfaceVoid)
            .border(0.5.dp, tokens.borderGraticule, GooseShapes.Sheet)
            .padding(GooseSpacing.S16),
    ) {
        PondInspectorHeaderRow(
            card = card,
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        Text(
            text = card.body,
            style = GooseType.Label.copy(color = tokens.contentPrimary),
        )
        Spacer(Modifier.height(GooseSpacing.S12))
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
        Spacer(Modifier.width(GooseSpacing.S12))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = card.kicker,
                style = GooseType.Coordinate.copy(color = tokens.signalWarning),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = card.title,
                style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = card.subtitle,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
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
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (portal != QuipPortal.NONE && !portalBadgeLabel.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceVoid)
                    .border(width = 0.5.dp, color = tokens.borderGraticule, shape = GooseShapes.Control)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Open $portalBadgeLabel",
                        onClick = { onNavigatePortal(portal) },
                    )
                    .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = portalBadgeLabel,
                    style = GooseType.LabelMedium.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                )
            }
        }
    }
}
