package com.noop.ui.designsystem

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.R

/**
 * The goose logo (CreasyBear/goose): a slate goose on a bone disc with a sage cheek, the same mark as the
 * launcher icon. Drawn from `goose_logo_mark`, which `tools/build_goose_brand_icons.py` traces from the logo.
 */
@Composable
fun GooseBrandEmblem(
    size: Dp = 56.dp,
    modifier: Modifier = Modifier,
) {
    Image(
        painter = painterResource(R.drawable.goose_logo_mark),
        contentDescription = "Goose",
        modifier = modifier.size(size),
    )
}
