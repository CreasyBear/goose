package com.noop.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import com.noop.data.DeviceStatus
import com.noop.data.ImportSummary
import com.noop.data.PairedDeviceRow
import com.noop.data.SourceKind
import com.noop.data.WhoopLiveCapabilities

/**
 * Shared pure device-row, import-trace, and brand-mark helpers retained outside legacy screens
 * so `AppViewModel`, `OnboardingScreen`, and native Goose screens compile with zero Forge imports.
 */
internal fun displayName(device: PairedDeviceRow): String {
    device.nickname?.takeIf { it.isNotBlank() }?.let { return it }
    return if (device.model.contains(device.brand, ignoreCase = true)) device.model
    else "${device.brand} ${device.model}"
}

internal fun whoopPairedRow(
    strap: WhoopBleClient.DiscoveredWhoop,
    model: WhoopModel,
    nowSeconds: Long,
): PairedDeviceRow {
    val label = if (model == WhoopModel.WHOOP4) "4.0" else "5.0 MG"
    return PairedDeviceRow(
        id = "whoop-${strap.address}",
        brand = "WHOOP",
        model = label,
        nickname = strap.name?.takeIf { it.isNotBlank() },
        peripheralId = strap.address,
        sourceKind = SourceKind.liveBLE.name,
        capabilities = WhoopLiveCapabilities.encoded(label),
        status = DeviceStatus.paired.name,
        addedAt = nowSeconds,
        lastSeenAt = nowSeconds,
    )
}

/**
 * Emits Test Centre IMPORT trace lines when the IMPORT test mode is active. Counts and wire
 * categories only — never file names, paths, or biometric values.
 */
internal fun emitImportTrace(
    context: Context,
    vm: AppViewModel,
    summary: ImportSummary,
) {
    if (!com.noop.testcentre.TestCentre.from(context).active(com.noop.testcentre.TestDomain.IMPORT)) return
    if (summary.totalRows <= 0) return
    val kind = com.noop.analytics.ImportTrace.kindWire(summary.source)
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.parserVersionLine(kind, importerVersion = 1),
        com.noop.testcentre.TestDomain.IMPORT,
    )
    val skippedSpans = summary.counts["skippedSpans"] ?: 0
    for ((rawKey, count) in summary.counts) {
        if (rawKey == "skippedSpans") continue
        val category = com.noop.analytics.ImportTrace.categoryWire(summary.source, rawKey)
        vm.ble.externalLog(
            com.noop.analytics.ImportTrace.stageLineUnverified(category, rowsIn = count),
            com.noop.testcentre.TestDomain.IMPORT,
        )
    }
    if (summary.columnCoverage.isNotEmpty()) {
        vm.ble.externalLog(
            com.noop.analytics.ImportTrace.columnCoverageLine(
                stage = "cycles",
                rows = summary.columnCoverageRows,
                counts = summary.columnCoverage,
            ),
            com.noop.testcentre.TestDomain.IMPORT,
        )
    }
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.rejectLine(droppedRows = 0, skippedSpans = skippedSpans),
        com.noop.testcentre.TestDomain.IMPORT,
    )
    val dayKey = if (summary.counts.containsKey("appleDaily")) "appleDaily" else "dailyMetric"
    val days = summary.counts[dayKey] ?: summary.counts["days"] ?: 0
    val dayCategory = com.noop.analytics.ImportTrace.categoryWire(summary.source, dayKey)
    vm.ble.externalLog(
        com.noop.analytics.ImportTrace.dayDeltaLineUnverified(dayCategory, daysMapped = days),
        com.noop.testcentre.TestDomain.IMPORT,
    )
}

@Composable
internal fun BrandMark(size: Dp = 22.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val stroke = this.size.minDimension * 0.13f
        val radius = (this.size.minDimension - stroke) / 2f
        val topLeft = Offset(center.x - radius, center.y - radius)
        val arcSize = Size(radius * 2f, radius * 2f)
        val capStroke = Stroke(width = stroke, cap = StrokeCap.Round)

        drawCircle(
            color = Palette.hairline.copy(alpha = 0.5f),
            radius = radius,
            center = center,
            style = capStroke,
        )
        drawArc(
            color = Palette.chargeColor,
            startAngle = -90f,
            sweepAngle = 288f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = capStroke,
        )
        drawCircle(color = Color.White, radius = stroke * 0.62f, center = center)
    }
}
