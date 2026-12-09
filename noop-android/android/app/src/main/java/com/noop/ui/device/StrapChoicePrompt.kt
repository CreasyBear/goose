package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.R
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.uiString

/**
 * More than one WHOOP answered a scan this install names no strap for, so nothing has connected yet
 * (`StrapClaim`). The wearer picks; the strongest signal is first.
 */
@Composable
fun StrapChoicePrompt(viewModel: AppViewModel, modifier: Modifier = Modifier) {
    val question by viewModel.strapChoice.collectAsStateWithLifecycle()
    val asked = question ?: return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        Text(uiString(R.string.cx_strap_choice_title), style = GooseType.RowTitle)
        Text(uiString(R.string.cx_strap_choice_body), style = GooseType.Body)
        asked.straps.forEach { strap ->
            GooseGhostButton(
                text = strap.name ?: uiString(R.string.cx_strap_choice_unnamed),
                onClick = { viewModel.pickStrap(asked.model, strap) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        GooseTextDoor(text = uiString(R.string.cx_strap_choice_later), onClick = { viewModel.dismissStrapChoice() })
    }
}
