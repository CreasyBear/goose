package com.noop.ui.today

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import com.noop.domain.GooseSessionClocks
import kotlinx.coroutines.delay

/** Calls [ask] once, just after [atEpochSec]: the moment the core said its due phases or counts next change. */
@Composable
internal fun AskAgainAt(atEpochSec: Long?, ask: () -> Unit) {
    val latest by rememberUpdatedState(ask)
    LaunchedEffect(atEpochSec) {
        val at = atEpochSec ?: return@LaunchedEffect
        delay((at * 1_000L - GooseSessionClocks.current().nowMs()).coerceAtLeast(0L) + 1_000L)
        latest()
    }
}
