@file:JvmName("GooseHostTokens")

package com.noop.ui.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import com.noop.R
import com.noop.biohack.twin.SchmittHysteresisResolver

fun GooseTokens.forRecovery(charge: Double?): Color = when {
    charge == null -> contentTertiary
    charge >= SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT -> signalRecoveryHigh
    charge >= SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT -> signalRecoveryMid
    else -> signalRecoveryLow
}

/**
 * Bundled SIL OFL 1.1 Space Grotesk static fonts (`res/font/space_grotesk_light.ttf`,
 * `res/font/space_grotesk_regular.ttf`), locked strictly to weights 300 and 400.
 */
val GooseSpaceGroteskFamily: FontFamily = FontFamily(
    Font(R.font.space_grotesk_light, FontWeight.Light),
    Font(R.font.space_grotesk_regular, FontWeight.Normal),
)

/**
 * Bundled SIL OFL 1.1 Plus Jakarta Sans static fonts (`res/font/plus_jakarta_sans_regular.ttf`,
 * `res/font/plus_jakarta_sans_medium.ttf`), weights 400 and 500.
 */
val GoosePlusJakartaFamily: FontFamily = FontFamily(
    Font(R.font.plus_jakarta_sans_regular, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans_medium, FontWeight.Medium),
)

/**
 * Bundled SIL OFL 1.1 Inter variable font (`res/font/inter.ttf`) set to real optical weights
 * 300..700. Zero raw `FontFamily.SansSerif` Roboto fallback.
 */
@OptIn(ExperimentalTextApi::class)
val GooseInterFamily: FontFamily = FontFamily(
    listOf(300, 400, 500, 600, 700).map { w ->
        Font(
            resId = R.font.inter,
            weight = FontWeight(w),
            variationSettings = FontVariation.Settings(FontVariation.weight(w)),
        )
    },
)

private val GooseMonoFontRes = R.font.roboto_mono

@OptIn(ExperimentalTextApi::class)
val GooseMonoFamily: FontFamily = FontFamily(
    listOf(400, 500, 600, 700).map { w ->
        Font(
            resId = GooseMonoFontRes,
            weight = FontWeight(w),
            variationSettings = FontVariation.Settings(FontVariation.weight(w)),
        )
    },
)
