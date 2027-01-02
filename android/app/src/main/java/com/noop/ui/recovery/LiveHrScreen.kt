package com.noop.ui.recovery

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.domain.GooseSessionClocks
import com.noop.ui.AppViewModel
import com.noop.ui.LiveHRPage
import com.noop.ui.LiveHRPageIntent
import com.noop.ui.StressRead
import com.noop.ui.VitalPoint
import com.noop.ui.VitalsScaffold
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.rememberVitalsSource
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.awaitCancellation

@Composable
fun GooseLiveHrStressScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStress: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val read = liveHeartRead(viewModel, enabled = true)
    VitalsScaffold("Live heart rate", onBack) {
        LiveHRPage(read) {
            when (it) {
                LiveHRPageIntent.Stress -> onOpenStress()
                LiveHRPageIntent.Breathe -> onOpenBreathe()
                LiveHRPageIntent.Strap -> if (!read.sample) onOpenStrapHub()
            }
        }
    }
}

/** One request per active consumer. Leaving composition, stopping the activity,
 * switching source or stopping breathing all cancel the same lease. */
@Composable
internal fun liveHeartRead(viewModel: AppViewModel, enabled: Boolean): StressRead {
    val source = rememberVitalsSource()
    if (source.sample) return StressRead("Sample · Live heart rate is unavailable", sample = true)
    if (!source.canUseHardware) return StressRead("Live heart rate unavailable")
    if (!enabled) return StressRead("Works without a strap")
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    var denied by remember(viewModel, source) { mutableStateOf(false) }
    var armed by remember(viewModel, source) { mutableStateOf(false) }
    LaunchedEffect(viewModel, owner, source) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (GooseSampleSandbox.isSampleActive(context)) return@repeatOnLifecycle
            denied = Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            if (denied) return@repeatOnLifecycle
            // requestRealtimeHr increments the consumer count before touching BLE.
            try {
                viewModel.requestRealtimeHr()
                armed = true
                awaitCancellation()
            } catch (_: SecurityException) {
                denied = true
            } finally {
                armed = false
                try { viewModel.releaseRealtimeHr() } catch (_: SecurityException) { denied = true }
            }
        }
    }
    if (denied) return StressRead("Bluetooth permission denied")
    if (!armed) return StressRead("Waiting for the strap")
    val live by viewModel.live.collectAsStateWithLifecycle()
    val heart by viewModel.liveHeart.collectAsStateWithLifecycle()
    if (!live.connected) return StressRead("Not connected")
    val bpm = heart.bpm?.takeIf { it > 0 } ?: return StressRead("Waiting for a fresh heart rate")
    return StressRead(
        source = "Strap · Live heart rate", bpm = bpm,
        timeZone = GooseSessionClocks.current().zone,
        heart = heart.stretches.map { segment -> segment.map { VitalPoint(it.atMs, it.bpm.toDouble()) } },
        hrvMs = heart.hrvMs,
        hrv = heart.hrvMs?.takeIf { it.isFinite() }?.let { GooseMetricKey.Hrv.formatValue(it) },
        note = if (heart.hrvMs == null) "Not enough clean beats" else "From recent beat intervals",
    )
}
