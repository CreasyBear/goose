package com.noop.ui.twin

import com.noop.domain.GooseLogic
import com.noop.ui.designsystem.GooseNumeral

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.PondInspectorCard
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkStatus
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinRenderPlan
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.corePondDockSurface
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
        GoosePondStatus(
            Modifier.align(Alignment.TopStart).widthIn(max = statusMaxWidth),
            plan.state,
            snapshot.chargePct,
            isNight,
            onDismiss,
        )
        val dockAlignment = if (landscape) AbsoluteAlignment.CenterRight else Alignment.BottomCenter
        GoosePondDockActions(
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
                        .corePondDockSurface()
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
private fun GoosePondStatus(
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
    val tokens = GooseTheme.tokens
    val scoreText = charge?.let { GooseLogic.formatPercent(it) } ?: "—"
    Row(
        modifier.corePondDockSurface().padding(start = GooseSpacing.S16, end = GooseSpacing.S4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Column(Modifier.weight(1f, fill = false).padding(vertical = GooseSpacing.S8)) {
            CoreText(
                "$mood \u00B7 ${GooseGlossary.RECOVERY} $scoreText \u00B7 ${if (isNight) "Night" else "Day"}",
                size = 12,
                color = tokens.contentPrimary,
                maxLines = 1,
            )
        }
        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "\u00D7", Action("close_pond", "Close Pocket Pond"))) {
            onDismiss()
        }
    }
}

@Composable
private fun GoosePondDockActions(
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
    val surface = modifier.corePondDockSurface().padding(GooseSpacing.S4)
    if (landscape) {
        Column(
            surface.width(IntrinsicSize.Max),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            GooseCoreActionPill(label = "Feed", enabled = feedAndHonkEnabled, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Feed" }, onClick = onFeed)
            GooseCoreActionPill(label = "Honk", enabled = feedAndHonkEnabled, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Honk" }, onClick = onHonk)
            GooseCoreActionPill(label = weather.name, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Weather" }, onClick = onWeather)
            GooseCoreActionPill(label = if (inspectOpen) "Hide" else "Inspect", modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Inspect" }, onClick = onInspect)
        }
    } else if (reflowGrid) {
        Column(surface.widthIn(max = 320.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseCoreActionPill(label = "Feed", enabled = feedAndHonkEnabled, modifier = Modifier.weight(1f).semantics { contentDescription = "Feed" }, onClick = onFeed)
                GooseCoreActionPill(label = "Honk", enabled = feedAndHonkEnabled, modifier = Modifier.weight(1f).semantics { contentDescription = "Honk" }, onClick = onHonk)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseCoreActionPill(label = weather.name, modifier = Modifier.weight(1f).semantics { contentDescription = "Weather" }, onClick = onWeather)
                GooseCoreActionPill(label = if (inspectOpen) "Hide" else "Inspect", modifier = Modifier.weight(1f).semantics { contentDescription = "Inspect" }, onClick = onInspect)
            }
        }
    } else {
        Row(surface, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            GooseCoreActionPill(label = "Feed", enabled = feedAndHonkEnabled, modifier = Modifier.semantics { contentDescription = "Feed" }, onClick = onFeed)
            GooseCoreActionPill(label = "Honk", enabled = feedAndHonkEnabled, modifier = Modifier.semantics { contentDescription = "Honk" }, onClick = onHonk)
            GooseCoreActionPill(label = weather.name, modifier = Modifier.semantics { contentDescription = "Weather" }, onClick = onWeather)
            GooseCoreActionPill(label = if (inspectOpen) "Hide" else "Inspect", modifier = Modifier.semantics { contentDescription = "Inspect" }, onClick = onInspect)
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        CoreText(
            text = "$unlockedCount / ${PondLandmarkId.entries.size} landmarks",
            modifier = Modifier.weight(1f, fill = false),
            size = 12,
            color = GooseTheme.colors.contentSecondary,
            maxLines = 2,
        )
        GooseCoreActionPill(
            label = if (mono) "1-bit on" else "1-bit off",
            onClick = onToggleMono,
        )
    }
    PondLandmarkOptions(landmarks, onSelectLandmark)
    PondInspectorFooter(card, plan, mono, onNavigatePortal)
}

@Composable
private fun PondLandmarkOptions(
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
            PondLandmarkItem(
                landmark = lm,
                tier = status?.tier ?: 0,
                onClick = { onSelectLandmark(lm) },
            )
        }
    }
}

@Composable
private fun PondLandmarkItem(
    landmark: PondLandmarkId,
    tier: Int,
    onClick: () -> Unit,
) {
    val badge = if (tier >= 1) "Lv.$tier" else "Stake"
    GooseCoreActionPill(label = "${landmark.shortLabel} · $badge", onClick = onClick)
}

@Composable
internal fun PondInspectorFooter(
    card: PondInspectorCard,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
    onNavigatePortal: (QuipPortal) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .corePondDockSurface()
            .padding(GooseSpacing.S16),
    ) {
        PondInspectorHeading(
            card = card,
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.height(GooseSpacing.S8))
        CoreText(
            text = card.body,
            size = 13,
            color = GooseTheme.colors.contentPrimary,
        )
        Spacer(Modifier.height(GooseSpacing.S12))
        PondInspectorActions(
            portal = card.portal,
            portalBadgeLabel = card.portalBadgeLabel,
            onNavigatePortal = onNavigatePortal,
        )
    }
}

@Composable
private fun PondInspectorHeading(
    card: PondInspectorCard,
    plan: TwinRenderPlan,
    monoLeica1Bit: Boolean,
) {
    val colors = GooseTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GooseTwinAvatarBezel(
            plan = plan,
            monoLeica1Bit = monoLeica1Bit,
        )
        Spacer(Modifier.width(GooseSpacing.S12))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            CoreText(text = card.kicker, size = 11, color = colors.signalWarning, maxLines = 1)
            CoreText(text = card.title, size = 15, color = colors.contentPrimary, maxLines = 2)
            CoreText(text = card.subtitle, size = 12, color = colors.contentSecondary, maxLines = 1)
        }
    }
}

@Composable
private fun PondInspectorActions(
    portal: QuipPortal,
    portalBadgeLabel: String?,
    onNavigatePortal: (QuipPortal) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (portal != QuipPortal.NONE && !portalBadgeLabel.isNullOrBlank()) {
            GooseCoreActionPill(
                label = portalBadgeLabel,
                onClick = { onNavigatePortal(portal) },
            )
        }
    }
}
