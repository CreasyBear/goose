package com.noop.ui.device

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.noop.R
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/**
 * Shown once while the core adopts an earlier build's Room store (`CoreRoomAdoption`);
 * the app restarts when it is done.
 */
@Composable
fun DataUpdateScreen() {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceCanvas)
            .padding(GooseSpacing.Group),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = tokens.contentDoor)
        Spacer(Modifier.height(GooseSpacing.Group))
        Text(
            stringResource(R.string.forge_data_update_title),
            style = GooseType.HeaderTitle,
            color = tokens.contentPrimary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(GooseSpacing.S12))
        Text(
            stringResource(R.string.forge_data_update_body),
            style = GooseType.Body,
            color = tokens.contentSecondary,
            textAlign = TextAlign.Center,
        )
    }
}
