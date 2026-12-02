package com.noop.ui.goose

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.noop.R

/**
 * Layer 1 — Raw color primitives (neutral scale names, zero semantic meaning).
 *
 * Strictly `private` to `GooseTheme.kt` so screens, components, and agents cannot reference raw
 * hex values or primitives directly. All UI surfaces consume role-based semantic tokens via
 * [GooseTheme.tokens] (or the [GooseColors] semantic facade backed by [GooseDarkTokens]).
 */
private object GoosePrimitives {
    // Palette B — Nordic Slate architectural surface & border ramp (zero harsh pure black)
    val Nordic950 = Color(0xFF131820)
    val Nordic950Alpha92 = Color(0xEB131820)
    val Nordic920 = Color(0xFF171D27)
    val Nordic900 = Color(0xFF1C232E)
    val Nordic900Alpha95 = Color(0xF21C232E)
    val Nordic850 = Color(0xFF252F3D)
    val Nordic820 = Color(0xFF283342)
    val Nordic780 = Color(0xFF313D4E)
    val Nordic760 = Color(0xFF334052)
    val Nordic720 = Color(0xFF3B495E)
    val Nordic680 = Color(0xFF44546B)
    val Nordic600 = Color(0xFF5E6B7E)
    val Nordic600Alpha24 = Color(0x3D5E6B7E)

    // Crisp fog & cool slate neutral ink scale
    val Fog50 = Color(0xFFE7ECF2)
    val Fog50Alpha04 = Color(0x0AE7ECF2)
    val Fog50Alpha14 = Color(0x24E7ECF2)
    val Fog50Alpha26 = Color(0x42E7ECF2)
    val Fog100 = Color(0xFFDCE4EE)
    val Slate300 = Color(0xFF94A3B8)
    val Slate400 = Color(0xFF8695AA)
    val SlateLabel = Color(0xFF8D9DB2)
    val Slate500 = Color(0xFF76859B)

    // Desaturated instrument telemetry chromatics (WCAG AA >= 4.5:1 across all slate surfaces)
    val Sage400 = Color(0xFF48C78E)
    val Teal400 = Color(0xFF4EC2B4)
    val Amber400 = Color(0xFFE0B65E)
    val Amber400Alpha20 = Color(0x33E0B65E)
    val Copper400 = Color(0xFFDF9358)
    val Copper400Alpha18 = Color(0x2EDF9358)
    val Coral400 = Color(0xFFEA7B7B)
    val Sky400 = Color(0xFF65ADE8)
    val Sky400Alpha12 = Color(0x1F65ADE8)
    val Indigo300 = Color(0xFF8CA6D8)
    val Indigo300Alpha20 = Color(0x338CA6D8)
    val Violet300 = Color(0xFFA694DE)
}

/**
 * Layer 2 — Role-based semantic tokens for Goose C -> A -> B Progressive Precision
 * (`docs/architecture/DESIGN.md`).
 *
 * Provided via [LocalGooseTokens] and read inside Composables via [GooseTheme.tokens] so future
 * palettes (e.g., high-contrast daylight sailing mode) swap primitives behind semantic roles with
 * zero per-screen theme branches.
 */
@Immutable
data class GooseTokens(
    // Surfaces
    val surfaceCanvas: Color,
    val surfaceInstrument: Color,
    val surfaceSlab: Color,
    val surfaceSlabWash: Color,
    val surfaceElevated: Color,
    val surfaceDock: Color,
    val surfaceDockActive: Color,
    val surfaceScrimBottomMid: Color,
    val surfaceScrimBottomSolid: Color,
    val surfaceActionPrimary: Color,
    // Content / Ink
    val contentPrimary: Color,
    val contentSecondary: Color,
    val contentTertiary: Color,
    val contentDockInactive: Color,
    val contentOnPrimarySurface: Color,
    val contentOnActionPrimary: Color,
    // Borders / Rules / Tracks
    val borderHairline: Color,
    val borderGridRule: Color,
    val borderDock: Color,
    val borderDockActive: Color,
    val trackSubtle: Color,
    val trackMicroTickUnlit: Color,
    // Signals / Biometrics
    val signalRecoveryHigh: Color,
    val signalRecoveryMid: Color,
    val signalRecoveryLow: Color,
    val signalStrain: Color,
    val signalSleep: Color,
    val signalLabActive: Color,
    val signalWarning: Color,
    // Sleep Stages
    val stageAwake: Color,
    val stageRem: Color,
    val stageLight: Color,
    val stageDeep: Color,
    val stageUnknown: Color,
    val stageUnscored: Color,
    val stageUnsureRule: Color,
    val stageAsleep: Color,
    val trackTrace: Color,
    // Chart Bands & Swatches
    val chartBandOptimal: Color,
    val chartBandSleep: Color,
    val chartBandActivity: Color,
    val chartBandActivityMask: Color,
    val chartGapOffWrist: Color,
    val chartSwatchSleep: Color,
    val chartSwatchActivity: Color,
    val chartCrosshair: Color,
    val chartHaloKnockout: Color,
    // HR Zones (Z1..Z5)
    val zoneColors: List<Color>,
) {
    fun forRecovery(charge: Double?): Color = when (GooseLogic.recoveryTier(charge)) {
        RecoveryTier.High -> signalRecoveryHigh
        RecoveryTier.Medium -> signalRecoveryMid
        RecoveryTier.Low -> signalRecoveryLow
        RecoveryTier.Calibrating -> contentTertiary
    }
}

val GooseDarkTokens = GooseTokens(
    surfaceCanvas = GoosePrimitives.Nordic950,
    surfaceInstrument = GoosePrimitives.Nordic920,
    surfaceSlab = GoosePrimitives.Nordic900,
    surfaceSlabWash = GoosePrimitives.Fog50Alpha04,
    surfaceElevated = GoosePrimitives.Nordic850,
    surfaceDock = GoosePrimitives.Nordic900Alpha95,
    surfaceDockActive = GoosePrimitives.Fog50Alpha14,
    surfaceScrimBottomMid = GoosePrimitives.Nordic950Alpha92,
    surfaceScrimBottomSolid = GoosePrimitives.Nordic950,
    surfaceActionPrimary = GoosePrimitives.Fog100,
    contentPrimary = GoosePrimitives.Fog50,
    contentSecondary = GoosePrimitives.Slate300,
    contentTertiary = GoosePrimitives.SlateLabel,
    contentDockInactive = GoosePrimitives.Slate400,
    contentOnPrimarySurface = GoosePrimitives.Nordic950,
    contentOnActionPrimary = GoosePrimitives.Nordic950,
    borderHairline = GoosePrimitives.Nordic780,
    borderGridRule = GoosePrimitives.Nordic720,
    borderDock = GoosePrimitives.Nordic680,
    borderDockActive = GoosePrimitives.Fog50Alpha26,
    trackSubtle = GoosePrimitives.Nordic820,
    trackMicroTickUnlit = GoosePrimitives.Nordic760,
    signalRecoveryHigh = GoosePrimitives.Sage400,
    signalRecoveryMid = GoosePrimitives.Amber400,
    signalRecoveryLow = GoosePrimitives.Coral400,
    signalStrain = GoosePrimitives.Sky400,
    signalSleep = GoosePrimitives.Indigo300,
    signalLabActive = GoosePrimitives.Teal400,
    signalWarning = GoosePrimitives.Copper400,
    stageAwake = GoosePrimitives.Copper400,
    stageRem = GoosePrimitives.Violet300,
    stageLight = GoosePrimitives.Indigo300,
    stageDeep = GoosePrimitives.Sky400,
    stageUnknown = GoosePrimitives.Nordic600,
    stageUnscored = GoosePrimitives.Nordic600,
    stageUnsureRule = GoosePrimitives.Slate300,
    stageAsleep = GoosePrimitives.Indigo300,
    trackTrace = GoosePrimitives.Slate300,
    chartBandOptimal = GoosePrimitives.Sky400Alpha12,
    chartBandSleep = GoosePrimitives.Indigo300Alpha20,
    chartBandActivity = GoosePrimitives.Amber400Alpha20,
    chartBandActivityMask = GoosePrimitives.Copper400Alpha18,
    chartGapOffWrist = GoosePrimitives.Nordic600Alpha24,
    chartSwatchSleep = GoosePrimitives.Indigo300.copy(alpha = 0.80f),
    chartSwatchActivity = GoosePrimitives.Amber400.copy(alpha = 0.86f),
    chartCrosshair = GoosePrimitives.Slate300.copy(alpha = 0.82f),
    chartHaloKnockout = GoosePrimitives.Nordic920,
    zoneColors = listOf(
        GoosePrimitives.Slate500,
        GoosePrimitives.Indigo300,
        GoosePrimitives.Teal400,
        GoosePrimitives.Amber400,
        GoosePrimitives.Coral400,
    ),
)

val LocalGooseTokens = staticCompositionLocalOf { GooseDarkTokens }

object GooseTheme {
    val tokens: GooseTokens
        @Composable
        @ReadOnlyComposable
        get() = LocalGooseTokens.current
}

/**
 * Pure semantic delegation facade backed by [GooseDarkTokens].
 *
 * Keeps non-Composable helpers, [GooseType] defaults, and existing callers source-compatible while
 * ensuring zero raw hex values or [GoosePrimitives] references escape Layer 1.
 */
object GooseColors {
    // Surfaces & structural rules
    val Canvas = GooseDarkTokens.surfaceCanvas
    val CanvasInstrument = GooseDarkTokens.surfaceInstrument
    val Slab = GooseDarkTokens.surfaceSlab
    val SlabWash = GooseDarkTokens.surfaceSlabWash
    val SlabElevated = GooseDarkTokens.surfaceElevated
    val Surface2 = GooseDarkTokens.surfaceElevated
    val DockFrosted = GooseDarkTokens.surfaceDock
    val DockRim = GooseDarkTokens.borderDock
    val DockActiveGlass = GooseDarkTokens.surfaceDockActive
    val DockActiveRim = GooseDarkTokens.borderDockActive
    val DockInactive = GooseDarkTokens.contentDockInactive
    val Hairline = GooseDarkTokens.borderHairline
    val GridRule = GooseDarkTokens.borderGridRule

    // Warm bone-white ink ramp & calm button stone
    val Bone = GooseDarkTokens.contentPrimary
    val ButtonStone = GooseDarkTokens.surfaceActionPrimary
    val ButtonOnStone = GooseDarkTokens.contentOnActionPrimary
    val Muted = GooseDarkTokens.contentSecondary
    val Tertiary = GooseDarkTokens.contentTertiary
    val OnBone = GooseDarkTokens.contentOnPrimarySurface

    // Back-compat aliases pointing strictly to the semantic token roles
    val Background = GooseDarkTokens.surfaceCanvas
    val Chrome = GooseDarkTokens.surfaceCanvas
    val Card = GooseDarkTokens.surfaceSlab
    val Elevated = GooseDarkTokens.surfaceElevated
    val Border = GooseDarkTokens.borderGridRule
    val BorderSubtle = GooseDarkTokens.borderHairline
    val TextPrimary = GooseDarkTokens.contentPrimary
    val TextSecondary = GooseDarkTokens.contentSecondary
    val TextTertiary = GooseDarkTokens.contentTertiary
    val TextMuted = GooseDarkTokens.contentTertiary
    val OnBrightInk = GooseDarkTokens.contentOnPrimarySurface

    // Chart & trace band overlays
    val OptimalBandTint = GooseDarkTokens.chartBandOptimal
    val SleepBandTint = GooseDarkTokens.chartBandSleep
    val ActivityBandTint = GooseDarkTokens.chartBandActivity

    // Restrained semantic pillar signals (never neon decorative blobs)
    val RecoveryHigh = GooseDarkTokens.signalRecoveryHigh
    val RecoveryMed = GooseDarkTokens.signalRecoveryMid
    val RecoveryLow = GooseDarkTokens.signalRecoveryLow
    val Strain = GooseDarkTokens.signalStrain
    val Sleep = GooseDarkTokens.signalSleep
    val LabActive = GooseDarkTokens.signalLabActive
    val Teal = GooseDarkTokens.signalLabActive
    val Warning = GooseDarkTokens.signalWarning

    // Sleep stage palette (refined dark-room luminance)
    val StageAwake = GooseDarkTokens.stageAwake
    val StageRem = GooseDarkTokens.stageRem
    val StageLight = GooseDarkTokens.stageLight
    val StageDeep = GooseDarkTokens.stageDeep
    val StageUnknown = GooseDarkTokens.stageUnknown

    // HR zone palette (Z1..Z5)
    val ZoneColors = GooseDarkTokens.zoneColors

    fun forRecovery(charge: Double?): Color = GooseDarkTokens.forRecovery(charge)
}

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

val GooseMonoFamily: FontFamily = FontFamily.Monospace

object GooseType {
    // --- Layer C: Editorial Dawn ---
    val HeroLight = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Light,
        fontSize = 48.sp,
        lineHeight = 52.sp,
        letterSpacing = (-1.5).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroMedium = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 34.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.8).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val EditorialTitle = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
        color = GooseColors.Bone,
    )

    // --- Layer A: Obsidian Athletic Instrument ---
    val Overline = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.2.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Muted,
    )
    val DialNumber = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroNumber = HeroLight
    val MetricNumber = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 23.sp,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val CardTitle = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.1).sp,
        color = GooseColors.Bone,
    )
    val Body = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = GooseColors.Muted,
    )
    val Caption = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Tertiary,
    )
    val TabularSmall = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )

    // --- Layer B: Braun / Leica Telemetry Grid (Monospace tabular) ---
    val MonoHero = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 36.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.8).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val MonoMetric = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val MonoValue = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 17.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val MonoLabel = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.1.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Muted,
    )
    val MonoCaption = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Tertiary,
    )
}

/**
 * Layer 2 — Semantic corner-radius shape tokens for Goose C -> A -> B surfaces.
 */
object GooseShapes {
    val Hairline = RoundedCornerShape(2.dp)
    val Subtle = RoundedCornerShape(4.dp)
    val Control = RoundedCornerShape(6.dp)
    val Card = RoundedCornerShape(8.dp)
    val Panel = RoundedCornerShape(10.dp)
    val Sheet = RoundedCornerShape(14.dp)
    val Pill = RoundedCornerShape(999.dp)
}

internal fun gooseColorScheme(tokens: GooseTokens) = darkColorScheme(
    primary = tokens.contentPrimary,
    onPrimary = tokens.contentOnPrimarySurface,
    secondary = tokens.signalStrain,
    onSecondary = tokens.contentPrimary,
    tertiary = tokens.signalSleep,
    background = tokens.surfaceCanvas,
    onBackground = tokens.contentPrimary,
    surface = tokens.surfaceSlab,
    onSurface = tokens.contentPrimary,
    surfaceVariant = tokens.surfaceElevated,
    onSurfaceVariant = tokens.contentSecondary,
    surfaceTint = Color.Transparent,
    scrim = tokens.surfaceCanvas.copy(alpha = 0.78f),
    surfaceContainerLowest = tokens.surfaceCanvas,
    surfaceContainerLow = tokens.surfaceInstrument,
    surfaceContainer = tokens.surfaceSlab,
    surfaceContainerHigh = tokens.surfaceElevated,
    surfaceContainerHighest = tokens.surfaceElevated,
    outline = tokens.borderGridRule,
    outlineVariant = tokens.borderHairline,
    error = tokens.signalRecoveryLow,
    onError = tokens.contentPrimary,
)

@Composable
fun GooseTheme(
    tokens: GooseTokens = GooseDarkTokens,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
    }
    CompositionLocalProvider(LocalGooseTokens provides tokens) {
        MaterialTheme(
            colorScheme = gooseColorScheme(tokens),
            typography = Typography(
                displayLarge = GooseType.HeroLight,
                headlineMedium = GooseType.HeroMedium,
                titleMedium = GooseType.CardTitle,
                bodyLarge = GooseType.Body.copy(color = tokens.contentPrimary),
                bodyMedium = GooseType.Body,
                bodySmall = GooseType.Caption,
                labelMedium = GooseType.TabularSmall,
                labelSmall = GooseType.Overline,
            ),
            content = content,
        )
    }
}
