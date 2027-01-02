package com.noop.screenprobe

import androidx.compose.runtime.Composable
import com.noop.readmodel.LoadState
import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

@Composable
fun Probe() {
    GooseText(text = "Goose", role = GooseType.Body)
    GooseText(
        text = label(LoadState.Loaded(GooseNumeralStyle.DOT_MATRIX.name + com.noop.readmodel.MetricId.Hrv.name)),
        role = GooseType.Body,
    )
}

fun label(state: LoadState<String>): String = when (state) {
    LoadState.Loading -> ""
    is LoadState.Loaded -> state.rows
    is LoadState.Unavailable -> "unavailable"
}
