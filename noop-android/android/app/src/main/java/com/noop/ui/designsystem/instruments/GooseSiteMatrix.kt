package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseDotMatrixText
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** One coordinate zone inside the Braun/Slava 6-zone rotation matrix (zero anatomical torso). */
@Immutable
data class SiteZoneSpec(
    val code: String,
    val label: String,
    val daysSinceLast: Int?,
    val cooldownDays: Int = 7,
    val isReady: Boolean,
    val isRecommended: Boolean = false,
) {
    val remainingCooldownDays: Int? get() = daysSinceLast?.let { (cooldownDays - it).coerceAtLeast(0) }
}

/** Pure immutable spec for Core-21 Instrument 5A — **GooseSiteMatrix**. */
@Immutable
data class SiteMatrixSpec(
    val id: String,
    val spoken: String,
    val zones: List<SiteZoneSpec>,
    val viewerLeftLabel: String = "R · Viewer left",
    val viewerRightLabel: String = "Viewer right · L",
)

/**
 * Core-21 Instrument 5A — **GooseSiteMatrix**.
 * Braun/Slava 6-zone coordinate rotation grid (`UR / UL / LR / LL / RQ / LQ`),
 * recessed matte cooling cells with 7-pip LED cooldown bars, elevated ready cell,
 * edge-lit mint-washed recommended cell with crisp `5×7` dot-matrix rest days.
 * ZERO anatomical torso SVGs.
 */
@Composable
fun GooseSiteMatrix(
    spec: SiteMatrixSpec,
    modifier: Modifier = Modifier,
    onSelectZone: ((String) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = spec.spoken },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(spec.viewerLeftLabel, style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
            Text(spec.viewerRightLabel, style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
        }
        val rows = spec.zones.chunked(2)
        rows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            ) {
                pair.forEach { zone ->
                    SiteZoneCell(
                        zone = zone,
                        modifier = Modifier.weight(1f),
                        onClick = onSelectZone?.let { cb -> { cb(zone.code) } },
                    )
                }
                if (pair.size == 1) {
                    Box(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SiteZoneCell(
    zone: SiteZoneSpec,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val shape = RoundedCornerShape(GooseRadius.coreField)
    val bgModifier = when {
        zone.isRecommended -> Modifier
            .background(
                Brush.linearGradient(
                    listOf(tokens.coreRecess, tokens.sigMint.copy(alpha = 0.20f)),
                ),
                shape,
            )
            .border(
                1.dp,
                Brush.linearGradient(
                    listOf(tokens.core21.rimMintTop, tokens.core21.rimMintBottom),
                ),
                shape,
            )
        zone.isReady -> Modifier
            .background(tokens.surfaceElevated, shape)
            .border(1.dp, tokens.coreRimTop, shape)
        else -> Modifier
            .background(tokens.coreRecess, shape)
    }
    val clickMod = if (onClick == null) Modifier else Modifier
        .clickable(role = Role.Button, onClick = onClick)
        .clearAndSetSemantics {
            val daysWord = zone.daysSinceLast?.let { "$it days since last use" } ?: "no recorded use"
            val stateWord = when {
                zone.daysSinceLast == null -> "No record"
                zone.isRecommended -> "Recommended, ready"
                zone.isReady -> "Ready"
                else -> "Cooling, ${zone.remainingCooldownDays ?: 0} days left"
            }
            contentDescription = "${zone.label}, $daysWord, $stateWord"
            role = Role.Button
        }

    Column(
        modifier = modifier
            .clip(shape)
            .then(bgModifier)
            .then(clickMod)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                zone.code,
                style = GooseType.AxisTabular.copy(
                    color = when {
                        zone.isRecommended -> tokens.sigMint
                        zone.isReady -> tokens.contentPrimary
                        else -> tokens.contentSecondary
                    },
                    fontWeight = FontWeight.Bold,
                ),
            )
            val daysText = zone.daysSinceLast?.let { "${it}d" } ?: "—"
            if (zone.isRecommended && zone.daysSinceLast != null) {
                GooseDotMatrixText(
                    text = daysText,
                    style = GooseType.CaptureReadout,
                    color = tokens.sigMint,
                    semanticText = "${zone.daysSinceLast} days",
                )
            } else {
                Text(
                    daysText,
                    style = GooseType.DiagnosticsMono.copy(
                        color = if (zone.isReady) tokens.contentPrimary else tokens.contentSecondary,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }
        // 7-pip LED cooldown bar
        val pipCount = zone.cooldownDays.coerceIn(1, 14)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            for (i in 0 until pipCount) {
                val lit = zone.daysSinceLast != null && i < zone.daysSinceLast
                val pipColor = when {
                    lit && zone.isReady -> tokens.sigMint
                    lit -> tokens.sigCaffeine
                    else -> tokens.coreInkTertiary.copy(alpha = 0.22f)
                }
                Box(
                    Modifier
                        .weight(1f)
                        .height(GooseSpacing.S4)
                        .clip(RoundedCornerShape(2.dp))
                        .background(pipColor),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(zone.label, style = GooseType.Caption.copy(color = tokens.coreInkTertiary), maxLines = 1)
            val statusText = when {
                zone.daysSinceLast == null -> "NO RECORD"
                zone.isRecommended -> "REC · READY"
                zone.isReady -> "READY"
                else -> "COOL · ${zone.remainingCooldownDays ?: 0}d"
            }
            val statusColor = when {
                zone.isRecommended -> tokens.sigMint
                zone.isReady -> tokens.contentSecondary
                else -> tokens.coreInkTertiary
            }
            Text(statusText, style = GooseType.AxisTabular.copy(color = statusColor, fontWeight = FontWeight.SemiBold), maxLines = 1)
        }
    }
}
