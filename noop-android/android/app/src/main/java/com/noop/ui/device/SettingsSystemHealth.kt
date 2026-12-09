package com.noop.ui.device

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.noop.ble.BackgroundHealth
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.GooseHealthDotTone
import com.noop.ui.GooseLogic
import com.noop.CrashCapture
import com.noop.ble.redactStrapLogPii
import com.noop.notif.StaleBatteryWorker
import com.noop.stability.GooseMaintenanceWorker
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthReport
import com.noop.widget.StressWidgetRefresh

/**
 * The one fix for every background limit `BackgroundHealth.restrictions` reports (R5-06 B2/B3): the battery
 * exemption prompt while not exempt, else this app's battery settings, where restriction and rationing are lifted.
 * Settings and Today's banner both call it, so a banner never offers an action that cannot clear it.
 */
internal fun openOsReadinessFix(context: Context) {
    val exempt = runCatching { BackgroundHealth.isBatteryExempt(context) }.getOrDefault(true)
    val target = if (!exempt) BackgroundHealth.batteryExemptionIntent(context) else BackgroundHealth.appBatterySettingsIntent(context)
    runCatching { context.startActivity(target) }.onFailure {
        runCatching { context.startActivity(BackgroundHealth.appBatterySettingsIntent(context)) }
    }
}

/** Leaves safe mode and puts the background workers it paused back on their schedules. */
internal fun exitGooseSafeMode(context: Context) {
    CrashCapture.clearSafeMode(context)
    GooseMaintenanceWorker.ensureScheduled(context)
    StaleBatteryWorker.ensureScheduled(context)
    StressWidgetRefresh.reconcileSchedule(context)
}

/** Safe mode: repeated crashes paused the optional background work. The data is intact; this is the way out. */
@Composable
internal fun GooseSafeModeStatus(onOpenBackup: () -> Unit, onViewCrashLog: () -> Unit, onExitSafeMode: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseSection(title = "Safe mode is on") {
        GooseStatusStrip(
            title = "Repeated crashes were detected within 60 s",
            detail = "Optional background workers are paused while your local data remains intact.",
            dotColor = tokens.signalWarning,
            detailMaxLines = 3,
        )
        GoosePrimaryButton(text = "Exit safe mode", onClick = onExitSafeMode)
        GooseTextDoor(text = "View crash log", onClick = onViewCrashLog)
        GooseTextDoor(text = "Back up first", onClick = onOpenBackup)
    }
}

/** The last crash trace, with personal details removed before it is shown or copied. */
@Composable
internal fun GooseCrashLogDialog(rawCrashText: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val shown = remember(rawCrashText) { redactStrapLogPii(rawCrashText) }
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text("Last captured crash log") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(shown, style = GooseType.Caption) }
            }
        },
        confirmButton = { GooseTextDoor(text = "Copy redacted", onClick = { clipboard.setText(AnnotatedString(shown)) }) },
        dismissButton = { GooseTextDoor(text = "Close", onClick = onDismiss) },
    )
}

/**
 * System health: each local check with its state, and for a check that is not fine, the one action that fixes it
 * (open the Strap Hub, back up, view or leave safe mode, fix the phone's battery settings).
 */
@Composable
internal fun SystemHealthStatus(
    report: SystemHealthReport?,
    refreshing: Boolean,
    onRunCheck: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onOpenBackupSync: () -> Unit,
    onViewCrashLog: () -> Unit,
    onExitSafeMode: () -> Unit,
    onFixOsReadiness: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val critical = report?.checks?.count { it.status == HealthStatus.CRITICAL } ?: 0
    val warn = report?.checks?.count { it.status == HealthStatus.WARN } ?: 0
    GooseSection(
        title = "System health",
        trailingDoor = if (refreshing) "Checking…" else "Run check",
        onTrailingClick = if (refreshing) null else onRunCheck,
    ) {
        if (report == null) {
            GooseStatusStrip(title = "Checking local databases and phone settings…")
            return@GooseSection
        }
        Text(
            "${report.checks.size} checks · " + when {
                critical > 0 -> "$critical critical"
                warn > 0 -> "$warn need attention"
                else -> "all fine"
            },
            style = GooseType.Caption.copy(color = if (critical > 0) tokens.signalRecoveryLow else if (warn > 0) tokens.signalWarning else tokens.contentSecondary),
        )
        report.checks.forEachIndexed { idx, item ->
            if (idx > 0) GooseHairlineDivider()
            val action: (() -> Unit)? = if (item.status == HealthStatus.OK) null else when (item.id) {
                HealthCheckId.SYNC_FRESHNESS -> onOpenStrapHub
                HealthCheckId.DB_INTEGRITY_STORAGE -> onOpenBackupSync
                HealthCheckId.BACKUP_FRESHNESS -> onOpenBackupSync
                HealthCheckId.CRASH_SAFE_MODE -> if (item.status == HealthStatus.CRITICAL) onExitSafeMode else onViewCrashLog
                HealthCheckId.OS_READINESS -> onFixOsReadiness
            }
            GooseRecordRow(
                title = item.title,
                subtitle = GooseLogic.formatDbStorageSummary(item, report.combinedDbMb, report.freeDiskMb),
                subtitleMaxLines = 3,
                leadingDotColor = when (GooseLogic.systemHealthDotTone(item)) {
                    GooseHealthDotTone.Ok -> tokens.signalRecoveryHigh
                    GooseHealthDotTone.Warn -> tokens.signalWarning
                    GooseHealthDotTone.Critical -> tokens.signalRecoveryLow
                    GooseHealthDotTone.Neutral -> tokens.contentTertiary
                },
                trailingText = item.actionHint.takeIf { action != null },
                showChevron = false,
                onClick = action,
            )
        }
    }
}
