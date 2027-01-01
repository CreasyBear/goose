package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseHuggingChoice

/**
 * The old name for tabs at the end of a header row, for screens not rebuilt yet: `Now` and `Programs` in Doses. It draws the
 * same line of text as `GooseChoice`, as wide as its options. New code calls `GooseChoice`.
 */
@Composable
fun GooseCompactSwitch(
    options: List<Action>,
    selectedId: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) = GooseHuggingChoice(
    options = options.map { GooseChoiceOption(it.id, it.label, it.enabled) },
    selected = selectedId,
    select = onSelect,
    modifier = modifier,
    tag = { "$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.$it" },
)

/** Each segment's tag is this, a dot, then its option id. */
const val GOOSE_COMPACT_SWITCH_SEGMENT_TAG = "goose_compact_switch"
