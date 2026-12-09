package com.noop.ui.goose


import com.noop.ui.GooseLogic
import com.noop.ui.RecoveryTier
import android.app.Activity
import android.provider.Settings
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
import androidx.compose.ui.unit.Dp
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
    // Neural-Cortex §1.1–1.4 — Void, ambient fields, graticule, and horizon
    val PureOledBlack = Color(0xFF000000)
    val PureOledScrimMid = Color(0xEB000000)
    val Void = Color(0xFF030406)
    val VoidScrimMid = Color(0xEB030406)
    val FieldLunar = Color(0xFF2A3350)
    val FieldPrism = Color(0xFF4A2E55)
    val FieldOchre = Color(0xFF55402A)
    val Graticule = Color(0x38FFFFFF)
    val GraticuleFaint = Color(0x17FFFFFF)
    val GraticuleWash = Color(0x0AFFFFFF)
    val GraticuleOptimal = Color(0x12FFFFFF)
    val GraticuleMask = Color(0x1AFFFFFF)
    val Horizon = Color(0xFFECEFF3)
    val BedPlane = Color(0xFF9EA4E9)
    val BedPlaneBand = Color(0x339EA4E9)

    // Ink ramp
    val Ink100 = Color(0xFFECEFF3)
    val Ink300 = Color(0xFFADB1B9)
    val Ink500 = Color(0xFF878C95)
    val Ink500HC = Color(0xFFA3A8B0)

    // Signals
    val RecoveryHigh = Color(0xFF68D7A1)
    val RecoveryMid = Color(0xFFEBC669)
    val RecoveryLow = Color(0xFFF07F77)
    val Amber = Color(0xFFFFA659)
    val AmberBand = Color(0x33FFA659)
    val NeutralSilver = Color(0xFFC0C4CB)
    val FoodWarm = Color(0xFFEEB97B)
    val BurnCool = Color(0xFF64BCED)
    val Protein = Color(0xFFA7B5E8)
    val LabGlacier = Color(0xFF4EC2B4)
    val DestructiveRose = Color(0xFFF27FA3)
    val DoorCyan = Color(0xFF6CCBE0)

    // Sleep stages
    val StageDeep = Color(0xFF6568B6)
    val StageLight = Color(0xFF8E9AD7)
    val StageRem = Color(0xFF7FCBDE)
    val StageAwake = Color(0xFFEDC793)
    val StageUnknownSlate = Color(0xFF5E6673)
    val GapOffWrist = Color(0x3D5E6673)

    // HR zones (Z1..Z5)
    val Zone1 = Color(0xFF7E8CA3)
    val Zone2 = Color(0xFF3D9BB8)
    val Zone3 = Color(0xFFA9CF6B)
    val Zone4 = Color(0xFFF28B3D)
    val Zone5 = Color(0xFFE5566F)

    // 12 molecular light slots (compoundPalette order)
    val CompoundTirzepatide = Color(0xFFED48BB)
    val CompoundCaffeine = Color(0xFF7C8EFF)
    val CompoundEthanol = Color(0xFFE06828)
    val CompoundMagnesium = Color(0xFF73DFDF)
    val CompoundVitaminD3 = Color(0xFFB0B6FE)
    val CompoundCreatine = Color(0xFF6A7587)
    val CompoundSemaglutide = Color(0xFF6EAC46)
    val CompoundMelatonin = Color(0xFF8071C8)
    val CompoundLTheanine = Color(0xFFB276CD)
    val CompoundNicotine = Color(0xFFB47E60)
    val CompoundOmega3 = Color(0xFF43A6C3)
    val CompoundAshwagandha = Color(0xFFBEF2DE)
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
    /** Tappable text ("doors": Day clock ›, + Activity). Used for nothing static. */
    val contentDoor: Color,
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
    /** Destructive actions (Delete, Remove). Never the warning colour. */
    val signalDestructive: Color,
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
    // HR Zones (Z1..Z5): their own ramp, no hue shared with a signal role
    val zoneColors: List<Color>,
    /** Palette the compound resolver (`GooseCompoundColors`) draws from; one colour per compound. */
    val compoundPalette: List<Color>,
    // Neural-Cortex additive tokens (defaulted for backwards compatibility)
    val surfaceVoid: Color = GoosePrimitives.Void,
    val borderGraticule: Color = GoosePrimitives.Graticule,
    val borderGraticuleFaint: Color = GoosePrimitives.GraticuleFaint,
    val ambientLunar: Color = GoosePrimitives.FieldLunar,
    val ambientPrism: Color = GoosePrimitives.FieldPrism,
    val ambientOchre: Color = GoosePrimitives.FieldOchre,
    val signalAmber: Color = GoosePrimitives.Amber,
    val signalNeutralSilver: Color = GoosePrimitives.NeutralSilver,
    val signalFoodWarm: Color = GoosePrimitives.FoodWarm,
    val signalBurnCool: Color = GoosePrimitives.BurnCool,
    val signalProtein: Color = GoosePrimitives.Protein,
    val contentTertiaryHighContrast: Color = GoosePrimitives.Ink500HC,
    val lineNow: Color = GoosePrimitives.Horizon,
    val lineBedtime: Color = GoosePrimitives.BedPlane,
) {
    fun forRecovery(charge: Double?): Color = when (GooseLogic.recoveryTier(charge)) {
        RecoveryTier.High -> signalRecoveryHigh
        RecoveryTier.Medium -> signalRecoveryMid
        RecoveryTier.Low -> signalRecoveryLow
        RecoveryTier.Calibrating -> contentTertiary
    }
}

val GooseDarkTokens = GooseTokens(
    surfaceCanvas = GoosePrimitives.Void,
    surfaceInstrument = GoosePrimitives.Void,
    surfaceSlab = GoosePrimitives.Void,
    surfaceSlabWash = GoosePrimitives.GraticuleWash,
    surfaceElevated = GoosePrimitives.Void,
    surfaceDock = GoosePrimitives.Void,
    surfaceDockActive = GoosePrimitives.GraticuleMask,
    surfaceScrimBottomMid = GoosePrimitives.VoidScrimMid,
    surfaceScrimBottomSolid = GoosePrimitives.Void,
    surfaceActionPrimary = GoosePrimitives.Ink100,
    contentPrimary = GoosePrimitives.Ink100,
    contentSecondary = GoosePrimitives.Ink300,
    contentTertiary = GoosePrimitives.Ink500,
    contentDockInactive = GoosePrimitives.Ink500,
    contentDoor = GoosePrimitives.DoorCyan,
    contentOnPrimarySurface = GoosePrimitives.Void,
    contentOnActionPrimary = GoosePrimitives.Void,
    borderHairline = GoosePrimitives.GraticuleFaint,
    borderGridRule = GoosePrimitives.Graticule,
    borderDock = GoosePrimitives.GraticuleFaint,
    borderDockActive = GoosePrimitives.Graticule,
    trackSubtle = GoosePrimitives.GraticuleFaint,
    trackMicroTickUnlit = GoosePrimitives.GraticuleFaint,
    signalRecoveryHigh = GoosePrimitives.RecoveryHigh,
    signalRecoveryMid = GoosePrimitives.RecoveryMid,
    signalRecoveryLow = GoosePrimitives.RecoveryLow,
    signalStrain = GoosePrimitives.BurnCool,
    signalSleep = GoosePrimitives.BedPlane,
    signalLabActive = GoosePrimitives.LabGlacier,
    signalWarning = GoosePrimitives.Amber,
    signalDestructive = GoosePrimitives.DestructiveRose,
    stageAwake = GoosePrimitives.StageAwake,
    stageRem = GoosePrimitives.StageRem,
    stageLight = GoosePrimitives.StageLight,
    stageDeep = GoosePrimitives.StageDeep,
    stageUnknown = GoosePrimitives.StageUnknownSlate,
    stageUnscored = GoosePrimitives.StageUnknownSlate,
    stageUnsureRule = GoosePrimitives.Ink300,
    stageAsleep = GoosePrimitives.BedPlane,
    trackTrace = GoosePrimitives.Ink300,
    chartBandOptimal = GoosePrimitives.GraticuleOptimal,
    chartBandSleep = GoosePrimitives.BedPlaneBand,
    chartBandActivity = GoosePrimitives.AmberBand,
    chartBandActivityMask = GoosePrimitives.GraticuleMask,
    chartGapOffWrist = GoosePrimitives.GapOffWrist,
    chartSwatchSleep = GoosePrimitives.BedPlane.copy(alpha = 0.80f),
    chartSwatchActivity = GoosePrimitives.Amber.copy(alpha = 0.86f),
    chartCrosshair = GoosePrimitives.Ink300.copy(alpha = 0.82f),
    chartHaloKnockout = GoosePrimitives.Void,
    zoneColors = listOf(
        GoosePrimitives.Zone1,
        GoosePrimitives.Zone2,
        GoosePrimitives.Zone3,
        GoosePrimitives.Zone4,
        GoosePrimitives.Zone5,
    ),
    compoundPalette = listOf(
        GoosePrimitives.CompoundTirzepatide,
        GoosePrimitives.CompoundCaffeine,
        GoosePrimitives.CompoundEthanol,
        GoosePrimitives.CompoundMagnesium,
        GoosePrimitives.CompoundVitaminD3,
        GoosePrimitives.CompoundCreatine,
        GoosePrimitives.CompoundSemaglutide,
        GoosePrimitives.CompoundMelatonin,
        GoosePrimitives.CompoundLTheanine,
        GoosePrimitives.CompoundNicotine,
        GoosePrimitives.CompoundOmega3,
        GoosePrimitives.CompoundAshwagandha,
    ),
)

val LocalGooseTokens = staticCompositionLocalOf { GooseDarkTokens }
val LocalGooseReducedMotion = staticCompositionLocalOf { false }
val LocalGoosePureOled = staticCompositionLocalOf { false }
val LocalGooseHighContrast = staticCompositionLocalOf { false }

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
    val Destructive = GooseDarkTokens.signalDestructive
    val Door = GooseDarkTokens.contentDoor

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

/**
 * The one bundled mono face for numbers, units, axis ticks, times and table figures: Roboto Mono (SIL OFL 1.1,
 * variable weight, `res/font/roboto_mono.ttf`, licence in `assets/licenses/RobotoMono-OFL.txt`), chosen by a
 * blind specimen pick (`DECISIONS.md` row 19). Its zero is always slashed and its figures always tabular.
 * Swapping the face is this one line plus the font file. The platform monospace is retired everywhere.
 */
private val GooseMonoFontRes = R.font.roboto_mono

/** No ligatures or contextual alternates in numbers. */
private const val MONO_FEATURES = "liga 0, calt 0"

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

/**
 * The type scale: every role a screen may use. Space Grotesk carries monuments and titles;
 * Plus Jakarta Sans carries body and labels; Inter carries coordinates, captions and numeric tables;
 * [GooseMonoFamily] carries diagnostics only.
 * Screens do not override sizes: a size that is not here is a new role, added here once.
 */
object GooseType {
    // --- Neural-Cortex type ramp ---
    val Monument = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Light,
        fontSize = 84.sp,
        lineHeight = 77.sp,
        letterSpacing = (-4.2).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val MonumentUnit = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 21.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Muted,
    )
    val Title = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 26.sp,
        lineHeight = 30.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    val Label = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Muted,
    )
    val LabelMedium = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    val Coordinate = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Tertiary,
    )
    val DiagnosticsMono = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = MONO_FEATURES,
        color = GooseColors.Bone,
    )

    // --- Backward-compatible roles mapped onto Space Grotesk / Plus Jakarta Sans / Inter ---
    val Headline = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 34.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum, zero",
        color = GooseColors.Bone,
    )
    /** The Charge dial's number: Space Grotesk Light at dial size. */
    val HeroLight = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Light,
        fontSize = 48.sp,
        lineHeight = 52.sp,
        letterSpacing = (-0.96).sp,
        fontFeatureSettings = "tnum, zero",
        color = GooseColors.Bone,
    )
    /** A headline's unit (ms, bpm, %): Space Grotesk Normal at half headline size, secondary. */
    val HeadlineUnit = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Muted,
    )
    /** Display text in Space Grotesk (Welcome, privacy page): words, not numbers. */
    val HeroMedium = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 34.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    val EditorialTitle = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    /** The page header title (56 dp header band, LAYOUT-GRAMMAR 2.2). */
    val HeaderTitle = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )

    /** Section label and kicker: caps, Inter, tertiary. The one section-label style. */
    val Overline = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Tertiary,
    )
    /** The goose dial's number (inside the aperture; untouched by the spine). */
    val DialNumber = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val MetricNumber = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val CardTitle = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    val Body = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Muted,
    )
    val Caption = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Tertiary,
    )
    val TabularSmall = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )

    const val MIN_READABLE_SP = 12f

    /** Every live role by name, for the scale test and the report. */
    val roles: Map<String, TextStyle> = linkedMapOf(
        "Monument" to Monument,
        "MonumentUnit" to MonumentUnit,
        "Title" to Title,
        "Label" to Label,
        "LabelMedium" to LabelMedium,
        "Coordinate" to Coordinate,
        "DiagnosticsMono" to DiagnosticsMono,
        "Headline" to Headline,
        "HeroLight" to HeroLight,
        "HeadlineUnit" to HeadlineUnit,
        "HeroMedium" to HeroMedium,
        "EditorialTitle" to EditorialTitle,
        "HeaderTitle" to HeaderTitle,
        "Overline" to Overline,
        "DialNumber" to DialNumber,
        "MetricNumber" to MetricNumber,
        "CardTitle" to CardTitle,
        "Body" to Body,
        "Caption" to Caption,
        "TabularSmall" to TabularSmall,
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

/**
 * The spacing scale: 4, 8, 12, 16, 24, 32. Screens take every gap from these steps; hand-typed values retire.
 * - [S4] inside a value and its unit or label;
 * - [S8] between a label row and its first row;
 * - [S12] between rows' own parts;
 * - [S16] module padding and the page edge;
 * - [Group] between groups (never less than 16);
 * - [Section] between a module's content and the next module's.
 */
object GooseSpacing {
    val S4 = 4.dp
    val S8 = 8.dp
    val S12 = 12.dp
    val S16 = 16.dp
    val S24 = 24.dp
    val S32 = 32.dp

    /** Gap between groups on a page. At least 16 dp; 24 dp. */
    val Group = S24
    /** Gap between two modules' content. */
    val Section = S32
    /** The page's left and right edge. */
    val PageEdge = S16

    val PanelGap = S16
    val PanelInsetH = S16
    val PanelInsetV = S16

    @Deprecated("6 dp is off the scale; use S8", ReplaceWith("S8"))
    val S6 = S8
    @Deprecated("10 dp is off the scale; use S12", ReplaceWith("S12"))
    val S10 = S12
    @Deprecated("14 dp is off the scale; use S16", ReplaceWith("S16"))
    val S14 = S16

    /** The scale, in dp, in order. */
    val steps: List<Dp> = listOf(S4, S8, S12, S16, S24, S32)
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

internal fun resolveGooseTokens(
    tokens: GooseTokens = GooseDarkTokens,
    pureOled: Boolean = false,
    highContrast: Boolean = false,
): GooseTokens {
    val oledTokens = if (pureOled) {
        tokens.copy(
            surfaceCanvas = GoosePrimitives.PureOledBlack,
            surfaceVoid = GoosePrimitives.PureOledBlack,
            surfaceInstrument = GoosePrimitives.PureOledBlack,
            surfaceSlab = GoosePrimitives.PureOledBlack,
            surfaceElevated = GoosePrimitives.PureOledBlack,
            surfaceDock = GoosePrimitives.PureOledBlack,
            surfaceScrimBottomMid = GoosePrimitives.PureOledScrimMid,
            surfaceScrimBottomSolid = GoosePrimitives.PureOledBlack,
            chartHaloKnockout = GoosePrimitives.PureOledBlack,
            contentOnPrimarySurface = GoosePrimitives.PureOledBlack,
            contentOnActionPrimary = GoosePrimitives.PureOledBlack,
        )
    } else {
        tokens
    }
    return if (highContrast) {
        oledTokens.copy(
            contentTertiary = oledTokens.contentTertiaryHighContrast,
            contentDockInactive = oledTokens.contentTertiaryHighContrast,
        )
    } else {
        oledTokens
    }
}

@Composable
fun GooseTheme(
    tokens: GooseTokens = GooseDarkTokens,
    pureOled: Boolean = false,
    highContrast: Boolean = false,
    reducedMotion: Boolean? = null,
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
    val resolvedReducedMotion = reducedMotion ?: if (!view.isInEditMode) {
        runCatching {
            Settings.Global.getFloat(
                view.context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    } else {
        false
    }
    val resolvedTokens = resolveGooseTokens(tokens, pureOled, highContrast)
    CompositionLocalProvider(
        LocalGooseTokens provides resolvedTokens,
        LocalGooseReducedMotion provides resolvedReducedMotion,
        LocalGoosePureOled provides pureOled,
        LocalGooseHighContrast provides highContrast,
    ) {
        MaterialTheme(
            colorScheme = gooseColorScheme(resolvedTokens),
            typography = Typography(
                displayLarge = GooseType.HeroLight,
                headlineMedium = GooseType.HeroMedium,
                titleMedium = GooseType.CardTitle,
                bodyLarge = GooseType.Body.copy(color = resolvedTokens.contentPrimary),
                bodyMedium = GooseType.Body,
                bodySmall = GooseType.Caption,
                labelMedium = GooseType.TabularSmall,
                labelSmall = GooseType.Overline,
            ),
            content = content,
        )
    }
}
