package com.noop.ui.goose.SpacetimeRenderTests

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.smoothCurvePath
import java.io.File

internal fun exportSpacetimeShot(compose: ComposeTestRule, view: View, fileName: String) {
    val dirPath = (System.getenv("GOOSE_SHOT_OUT_DIR") ?: System.getProperty("goose.shotOutDir"))
        ?.takeIf { it.isNotBlank() } ?: return
    val dir = File(dirPath).apply { mkdirs() }
    compose.runOnIdle {
        if (view.width > 0 && view.height > 0) {
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            File(dir, fileName).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
    }
}

@Composable
internal fun SpacetimeTopMetric(value: String, label: String, color: Color) {
    val tokens = GooseTheme.tokens
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = GooseType.Title.copy(color = color, fontWeight = FontWeight.SemiBold))
        Text(label, style = GooseType.Coordinate.copy(color = tokens.contentTertiary))
    }
}

@Composable
internal fun SpacetimeDueCard(title: String, dose: String, action: String, actionColor: Color, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .background(tokens.surfaceSlabWash, GooseShapes.Control)
            .border(0.75.dp, tokens.borderHairline, GooseShapes.Control)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
            Text(title, style = GooseType.Caption.copy(color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold), maxLines = 1)
            Text(dose, style = GooseType.Coordinate.copy(color = tokens.contentSecondary), maxLines = 1)
        }
        Text(action, style = GooseType.Coordinate.copy(color = actionColor), maxLines = 1)
    }
}

@Composable
internal fun SpacetimeUsualRow(name: String, dose: String, dotColor: Color) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Canvas(Modifier.size(7.dp)) { drawCircle(dotColor, radius = 3.5.dp.toPx()) }
            Text(name, style = GooseType.Body.copy(color = tokens.contentPrimary, fontWeight = FontWeight.Medium))
            Text(dose, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        Box(
            modifier = Modifier
                .background(tokens.surfaceVoid, GooseShapes.Control)
                .border(0.75.dp, tokens.borderGraticule, GooseShapes.Control)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Text("Log", style = GooseType.Caption.copy(color = tokens.contentPrimary, fontWeight = FontWeight.Medium))
        }
    }
}

@Composable
internal fun SpacetimePeltTrendLane(label: String, value: String, delta: String, color: Color, points: FloatArray) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
            Text(label, style = GooseType.Coordinate.copy(color = tokens.contentSecondary))
            Text(value, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary, fontWeight = FontWeight.SemiBold))
            Text(delta, style = GooseType.Coordinate.copy(color = color))
        }
        Canvas(modifier = Modifier.fillMaxWidth().height(26.dp)) {
            val w = size.width
            val h = size.height
            val lo = (points.minOrNull() ?: 0f) - 1f
            val hi = (points.maxOrNull() ?: 1f) + 1f
            val span = (hi - lo).coerceAtLeast(1e-3f)
            val offsets = points.mapIndexed { idx, v ->
                Offset(
                    x = (idx.toFloat() / (points.size - 1).coerceAtLeast(1)) * w,
                    y = h - 3.dp.toPx() - ((v - lo) / span) * (h - 6.dp.toPx()),
                )
            }
            val peltX = w * 0.54f
            drawLine(
                color = tokens.contentSecondary.copy(alpha = 0.55f),
                start = Offset(peltX, 0f),
                end = Offset(peltX, h),
                strokeWidth = 0.8.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5.dp.toPx(), 2.5.dp.toPx()), 0f),
            )
            val path = smoothCurvePath(offsets, Rect(0f, 0f, w, h))
            drawPath(path, color = color, style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round))
            for (pt in offsets) {
                drawCircle(tokens.surfaceVoid, radius = 2.4.dp.toPx(), center = pt)
                drawCircle(color, radius = 1.6.dp.toPx(), center = pt)
            }
        }
    }
}

@Composable
internal fun SpacetimeFiveTabFooter(activeTab: String) {
    val tokens = GooseTheme.tokens
    val tabs = listOf("Today" to "∿", "Doses" to "⬭", "Food" to "Ψ", "Trends" to "↗", "More" to "•••")
    Column(modifier = Modifier.fillMaxWidth().background(tokens.surfaceVoid)) {
        androidx.compose.foundation.layout.Spacer(Modifier.fillMaxWidth().height(0.5.dp).background(tokens.borderGraticuleFaint))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GooseSpacing.PageEdge, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { (name, glyph) ->
                val active = name == activeTab
                val c = if (active) tokens.contentPrimary else tokens.contentTertiary
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(glyph, style = GooseType.RowTitle.copy(color = c, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal))
                    Text(name, style = GooseType.Coordinate.copy(color = c, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal))
                }
            }
        }
    }
}
