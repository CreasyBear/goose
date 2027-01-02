package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** Classification tier for Core-21 bloodwork reference-band bullets. */
enum class BloodworkStatus(val displayLabel: String) {
    OPTIMAL("Optimal"),
    STANDARD("Standard"),
    OUT_OF_RANGE("Out of range"),
    QUALITATIVE("Qualitative"),
}

/** Pure immutable spec for Core-21 Instrument 5D — **GooseBloodworkBullet**. */
@Immutable
data class BloodworkBulletSpec(
    val id: String,
    val label: String,
    val valueText: String,
    val status: BloodworkStatus,
    val fraction: Float? = null,
    val optimalStart: Float = 0.32f,
    val optimalEnd: Float = 0.72f,
    val standardStart: Float? = null,
    val standardEnd: Float? = null,
    val minLabel: String? = null,
    val maxLabel: String? = null,
    val qualitativePillText: String? = null,
    val thresholdText: String? = null,
    val drawDateText: String? = null,
)

/**
 * Core-21 Instrument 5D — **GooseBloodworkBullet**.
 * Reference-band bullet gauge supporting human-readable `Optimal / Standard / Out of range` plus qualitative pill.
 */
@Composable
fun GooseBloodworkBullet(
    spec: BloodworkBulletSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val statusColor = when (spec.status) {
        BloodworkStatus.OPTIMAL -> tokens.sigMint
        BloodworkStatus.STANDARD -> tokens.sigYellow
        BloodworkStatus.OUT_OF_RANGE -> tokens.sigDanger
        BloodworkStatus.QUALITATIVE -> tokens.contentSecondary
    }
    val badgeText = spec.qualitativePillText ?: spec.status.displayLabel

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = "${spec.label} ${spec.valueText} $badgeText"
            },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                spec.label,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary, fontWeight = FontWeight.Medium),
                maxLines = 1,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (spec.fraction != null || spec.valueText != badgeText) {
                    Text(spec.valueText, style = GooseType.DiagnosticsMono.copy(color = tokens.contentPrimary), maxLines = 1)
                }
                if (spec.fraction == null) {
                    Text(
                        badgeText,
                        style = GooseType.AxisTabular.copy(color = statusColor, fontWeight = FontWeight.Bold),
                        modifier = Modifier
                            .clip(RoundedCornerShape(GooseRadius.coreField))
                            .background(statusColor.copy(alpha = 0.14f))
                            .border(GooseSpacing.SurfaceHairlineWidth, statusColor.copy(alpha = 0.45f), RoundedCornerShape(GooseRadius.coreField))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                } else {
                    Text(badgeText, style = GooseType.AxisTabular.copy(color = statusColor, fontWeight = FontWeight.Bold), maxLines = 1)
                }
            }
        }
        val f = spec.fraction
        if (f != null && f.isFinite()) {
            Canvas(Modifier.fillMaxWidth().height(20.dp)) {
                val trackH = 8.dp.toPx()
                val trackY = (size.height - trackH) / 2f
                val ox1 = size.width * spec.optimalStart.coerceIn(0f, 1f)
                val ox2 = size.width * spec.optimalEnd.coerceIn(spec.optimalStart, 1f)
                val vx = size.width * f.coerceIn(0.03f, 0.97f)
                drawRoundRect(tokens.contentPrimary.copy(alpha = 0.08f), Offset(0f, trackY), Size(size.width, trackH), CornerRadius(4.dp.toPx()))
                if (spec.standardStart != null && spec.standardEnd != null && spec.standardEnd > spec.standardStart) {
                    val sx1 = size.width * spec.standardStart.coerceIn(0f, 1f)
                    val sx2 = size.width * spec.standardEnd.coerceIn(spec.standardStart, 1f)
                    drawRoundRect(tokens.sigYellow.copy(alpha = 0.22f), Offset(sx1, trackY), Size((sx2 - sx1).coerceAtLeast(4.dp.toPx()), trackH), CornerRadius(4.dp.toPx()))
                }
                drawRoundRect(tokens.sigMint.copy(alpha = 0.28f), Offset(ox1, trackY), Size((ox2 - ox1).coerceAtLeast(4.dp.toPx()), trackH), CornerRadius(4.dp.toPx()))
                val innerW = (ox2 - ox1 - 12.dp.toPx()).coerceAtLeast(6.dp.toPx())
                drawRoundRect(tokens.sigMint.copy(alpha = 0.54f), Offset(ox1 + 6.dp.toPx(), trackY + 2.dp.toPx()), Size(innerW, 4.dp.toPx()), CornerRadius(2.dp.toPx()))
                drawLine(statusColor, Offset(vx, 1.dp.toPx()), Offset(vx, size.height - 1.dp.toPx()), strokeWidth = 2.6.dp.toPx(), cap = StrokeCap.Round)
            }
            if (!spec.minLabel.isNullOrBlank() || !spec.maxLabel.isNullOrBlank()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(spec.minLabel.orEmpty(), style = GooseType.Coordinate.copy(color = tokens.coreInkTertiary.copy(alpha = 0.78f)), maxLines = 1)
                    Text(spec.maxLabel.orEmpty(), style = GooseType.Coordinate.copy(color = tokens.coreInkTertiary.copy(alpha = 0.78f)), maxLines = 1)
                }
            }
        }
        if (!spec.thresholdText.isNullOrBlank() || !spec.drawDateText.isNullOrBlank()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(spec.thresholdText.orEmpty(), style = GooseType.Coordinate.copy(color = tokens.coreInkTertiary), maxLines = 1)
                Text(spec.drawDateText.orEmpty(), style = GooseType.Coordinate.copy(color = tokens.coreInkTertiary), maxLines = 1)
            }
        }
    }
}
