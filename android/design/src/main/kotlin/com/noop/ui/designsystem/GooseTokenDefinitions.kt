package com.noop.ui.designsystem

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.ui.GooseDesignHost

/**
 * Layer 1 — Raw color primitives (neutral scale names, zero semantic meaning).
 *
 * Strictly `private` so screens, components, and agents cannot reference raw hex values or primitives directly.
 * All UI surfaces consume role-based semantic tokens via [GooseTheme.tokens].
 */
private object GoosePrimitives {
    // Stepped Cool-Obsidian surfaces (Standard & Pure OLED)
    val PureOledBlack = Color(0xFF000000)
    val PureOledScrimMid = Color(0xEB000000)
    val PureOledInstrument = Color(0xFF05070A)
    val PureOledSlab = Color(0xFF0B0E14)
    val PureOledSlabWash = Color(0x0FFFFFFF)
    val PureOledElevated = Color(0xFF121720)
    val PureOledDock = Color(0xEB0D1118)
    val PureOledHairlineRim = Color(0x26FFFFFF)
    val PureOledDockRim = Color(0x33FFFFFF)

    val Void = Color(0xFF030406)
    val VoidScrimMid = Color(0xEB030406)
    val SurfaceInstrument = Color(0xFF090C11)
    val SurfaceSlab = Color(0xFF10141C)
    val SurfaceSlabWash = Color(0x12FFFFFF)
    val SurfaceElevated = Color(0xFF161C27)
    val SurfaceDock = Color(0xEB131822)
    val SurfaceDockActive = Color(0x1AFFFFFF)
    val HairlineRim = Color(0x22FFFFFF)
    val DockRim = Color(0x2EFFFFFF)

    val FieldLunar = Color(0xFF2A3350)
    val FieldPrism = Color(0xFF4A2E55)
    val FieldOchre = Color(0xFF55402A)
    val Graticule = Color(0x38FFFFFF)
    val GraticuleFaint = Color(0x19FFFFFF)
    val GraticuleWash = Color(0x0AFFFFFF)
    val GraticuleOptimal = Color(0x12FFFFFF)
    val GraticuleMask = Color(0x1AFFFFFF)
    val Horizon = Color(0xFFECEFF3)
    val BedPlane = Color(0xFF9EA4E9)
    val BedPlaneBand = Color(0x339EA4E9)

    // Ink ramp
    val Ink100 = Color(0xFFECEFF3)
    val Ink300 = Color(0xFFADB5C3)
    val Ink500 = Color(0xFF98A2B3)
    val Ink500HC = Color(0xFFC0C4CB)

    // Signals
    val RecoveryHigh = Color(0xFF68D7A1)
    val RecoveryMid = Color(0xFFEBC669)
    val RecoveryLow = Color(0xFFF07F77)
    val Amber = Color(0xFFFFA659)
    val AmberBand = Color(0x33FFA659)
    val NeutralSilver = Color(0xFFC0C4CB)
    val SleepLavender = Color(0xFFA8AEF5)
    val FoodWarm = Color(0xFFEEB97B)
    val BurnCool = Color(0xFF64BCED)
    val Protein = Color(0xFFA8AEF5)
    val LabGlacier = Color(0xFF59D2C4)
    val DestructiveRose = Color(0xFFF27FA3)
    val DoorCyan = Color(0xFF6CCBE0)

    // Scrubbing & instrument readhead / dropout
    val InstrumentNeedle = Color(0xFFFF564C)
    val InstrumentIndex = Color(0xFFFFDA69)
    val InstrumentGap = Color(0xFF222934)

    // Sleep stages
    val StageDeep = Color(0xFF777ACE)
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

    // The four compound colours (`colour.md`, "Compounds"), checked against each other for colour-blind and normal vision
    // and against the bed beam. Check again before changing one.
    val Compound1 = Color(0xFFFFB057)
    val Compound2 = Color(0xFFEF4F9C)
    val Compound3 = Color(0xFF4CD3E0)
    val Compound4 = Color(0xFF4F7DFF)

    val coreRimTop = Color(0x2AFFFFFF)
    val coreRimBottom = Color(0x14FFFFFF)
    val coreRimStrong = Color(0x66FFFFFF)
    val coreRimOrb = Color(0x28FFFFFF)
    val coreGlass = Color(0xFF141923)
    val coreField = Color(0xFF0C1017)
    val coreRecess = Color(0xFF040507)
    val coreTitleTail = Color(0xFF8C96A8)
    val coreMeta = Color(0xFFA6B0C1)
    val coreMark = Color(0xFF8591A4)
    val coreNeedle = Color(0xFFFF453A)
    val coreVeil = Color(0x66030406)
    val coreScrim = Color(0x9E030406)
    val coreSwitchWell = Color(0xFF252D3B)
    val coreBadge = Color(0xFF193531)
    val ObsidianGraph = Color(0xFF06080C)
    val CoreInkTertiary = Color(0xFF838D9E)
    val CoreGraphGridRule = Color(0x26C4CCD8)
    val SleepPeriwinkle = Color(0xFF9D9BFF)
    val SemaRose = Color(0xFFE879B8)
    val MelatoninLavender = Color(0xFF8FA0FF)
    val CoreSilver = Color(0xFFC4CCD8)

    // The Goose UI system (`.claude/skills/goose-ui/references/colour.md`), one primitive for each role of the same
    // name in [GooseCore21Tokens].
    val Page = Color(0xFF000000)
    val Sheet = Color(0xFF10141B)
    val Raised = Color(0xFF171C25)
    val Pressed = Color(0xFF262D39)
    val Line = Color(0x29C4D0E2)
    val FaintLine = Color(0x17C4D0E2)
    val TextPrimary = Color(0xFFECEFF3)
    val TextSecondary = Color(0xFFA6B0C1)
    val TextTertiary = Color(0xFF8B95A6)
    val TextOnMain = Color(0xFF06080B)
    val Good = Color(0xFF68D7A1)
    val Middle = Color(0xFFEBC669)
    val Low = Color(0xFFF4776B)
    val Sleep = Color(0xFF9D9BFF)
    val Strain = Color(0xFF64BCED)
    val NightAwake = Color(0xFFEDC793)
    val NightRem = Color(0xFF7FCBDE)
    val NightLight = Color(0xFF8E9AD7)
    val NightDeep = Color(0xFF777ACE)
    val NowBeam = Color(0xFFFFFFFF)
    val BedBeam = Color(0xFF9EA4E9)
    val BedWord = Color(0xFFB9BDF2)
    val PondWater = Color(0xFF265C56)
    val PondSky = Color(0xFFD6DEE8)

    object HighContrast {
        val coreMeta = Color(0xFFD3DCE8)
        val coreMark = Color(0xFFD9DEE9)
    }
}

/**
 * Nested immutable Core-21 graph & semantic signal palette, split out of [GooseTokens]' primary constructor
 * so `GooseTokens.<init>` stays safely below ART's `max_locals < 200` bytecode ceiling.
 */
@Immutable
data class GooseCore21Tokens(
    val coreIndex: Color = GoosePrimitives.InstrumentIndex,
    val coreFocus: Color = GoosePrimitives.DoorCyan,
    val coreDanger: Color = GoosePrimitives.DestructiveRose,
    val coreDivider: Color = GoosePrimitives.GraticuleFaint,
    val surfaceGraphCanvas: Color = GoosePrimitives.ObsidianGraph,
    val coreInkTertiary: Color = GoosePrimitives.CoreInkTertiary,
    val coreGraphGridRule: Color = GoosePrimitives.CoreGraphGridRule,
    val sigMint: Color = GoosePrimitives.RecoveryHigh,
    val sigSleep: Color = GoosePrimitives.SleepPeriwinkle,
    val sigOxygen: Color = GoosePrimitives.DoorCyan,
    val sigCaffeine: Color = GoosePrimitives.Amber,
    val sigSema: Color = GoosePrimitives.SemaRose,
    val sigMelatonin: Color = GoosePrimitives.MelatoninLavender,
    val sigYellow: Color = GoosePrimitives.InstrumentIndex,
    val sigCrimson: Color = GoosePrimitives.coreNeedle,
    val sigDanger: Color = GoosePrimitives.DestructiveRose,
    val sigSilver: Color = GoosePrimitives.CoreSilver,
    // The Goose UI system: surfaces and lines, text, status, domains, the two beams.
    val page: Color = GoosePrimitives.Page,
    val sheet: Color = GoosePrimitives.Sheet,
    val raised: Color = GoosePrimitives.Raised,
    val pressed: Color = GoosePrimitives.Pressed,
    val line: Color = GoosePrimitives.Line,
    val faintLine: Color = GoosePrimitives.FaintLine,
    val textPrimary: Color = GoosePrimitives.TextPrimary,
    val textSecondary: Color = GoosePrimitives.TextSecondary,
    val textTertiary: Color = GoosePrimitives.TextTertiary,
    val textOnMain: Color = GoosePrimitives.TextOnMain,
    val good: Color = GoosePrimitives.Good,
    val middle: Color = GoosePrimitives.Middle,
    val low: Color = GoosePrimitives.Low,
    val sleep: Color = GoosePrimitives.Sleep,
    val strain: Color = GoosePrimitives.Strain,
    val nightAwake: Color = GoosePrimitives.NightAwake,
    val nightRem: Color = GoosePrimitives.NightRem,
    val nightLight: Color = GoosePrimitives.NightLight,
    val nightDeep: Color = GoosePrimitives.NightDeep,
    val nowBeam: Color = GoosePrimitives.NowBeam,
    val bedBeam: Color = GoosePrimitives.BedBeam,
    val bedWord: Color = GoosePrimitives.BedWord,
    val pondWater: Color = GoosePrimitives.PondWater,
    val pondSky: Color = GoosePrimitives.PondSky,
    val pondGlow: Color = GoosePrimitives.Amber,
) {
    val rimTail: Color get() = Color(red = 255, green = 255, blue = 255, alpha = 13)
    val sheetFront: Color get() = Color(red = 17, green = 22, blue = 32)
    val rimDangerTop: Color get() = sigDanger.copy(alpha = 0.65f)
    val rimDangerBottom: Color get() = sigDanger.copy(alpha = 0.22f)
    val rimMintTop: Color get() = sigMint.copy(alpha = 0.62f)
    val rimMintBottom: Color get() = sigMint.copy(alpha = 0.16f)

    companion object {
        const val HERO_WASH_ALPHA: Float = 0.20f
        const val BENTO_WASH_ALPHA: Float = 0.13f
        const val NONE_WASH_ALPHA: Float = 0.0f
    }
}

/**
 * Layer 2 — Role-based semantic tokens for Goose C -> A -> B Progressive Precision
 * (`docs/architecture/DESIGN.md`).
 *
 * Provided via [LocalGooseTokens] and read inside Composables via [GooseTheme.tokens].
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
    /** The colour of each compound place (`GooseCompoundColors`): entry n is place n. Four colours, repeated for the four marks. */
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
    /** 1 physical pixel inset perimeter rim (#22FFFFFF standard, #26FFFFFF Pure OLED), separate from faint graticules. */
    val surfaceHairlineRim: Color = GoosePrimitives.HairlineRim,
    val signalOxygen: Color = GoosePrimitives.DoorCyan,
    val instrumentNeedle: Color = GoosePrimitives.InstrumentNeedle,
    val instrumentIndex: Color = GoosePrimitives.InstrumentIndex,
    val instrumentGap: Color = GoosePrimitives.InstrumentGap,
    val signalMacroProtein: Color = GoosePrimitives.SleepLavender,
    val signalMacroCarbs: Color = GoosePrimitives.LabGlacier,
    val signalMacroFat: Color = GoosePrimitives.FoodWarm,
    val signalMacroFiber: Color = GoosePrimitives.DoorCyan,
    val signalPkCaffeine: Color = GoosePrimitives.Amber,
    val signalPkLTheanine: Color = GoosePrimitives.LabGlacier,
    val signalPkTirzepatide: Color = GoosePrimitives.SleepLavender,
    val coreRimTop: Color = GoosePrimitives.coreRimTop,
    val coreRimBottom: Color = GoosePrimitives.coreRimBottom,
    val coreRimStrong: Color = GoosePrimitives.coreRimStrong,
    val coreRimOrb: Color = GoosePrimitives.coreRimOrb,
    val coreGlass: Color = GoosePrimitives.coreGlass,
    val coreField: Color = GoosePrimitives.coreField,
    val coreRecess: Color = GoosePrimitives.coreRecess,
    val coreTitleTail: Color = GoosePrimitives.coreTitleTail,
    val coreMeta: Color = GoosePrimitives.coreMeta,
    val coreMark: Color = GoosePrimitives.coreMark,
    val coreNeedle: Color = GoosePrimitives.coreNeedle,
    val coreVeil: Color = GoosePrimitives.coreVeil,
    val coreScrim: Color = GoosePrimitives.coreScrim,
    val coreSwitchWell: Color = GoosePrimitives.coreSwitchWell,
    val coreBadge: Color = GoosePrimitives.coreBadge,
    val core21: GooseCore21Tokens = GooseCore21Tokens(),
) {
    val coreIndex: Color get() = core21.coreIndex
    val coreFocus: Color get() = core21.coreFocus
    val coreDanger: Color get() = core21.coreDanger
    val coreDivider: Color get() = core21.coreDivider
    val surfaceGraphCanvas: Color get() = core21.surfaceGraphCanvas
    val coreInkTertiary: Color get() = core21.coreInkTertiary
    val coreGraphGridRule: Color get() = core21.coreGraphGridRule
    val sigMint: Color get() = core21.sigMint
    val sigSleep: Color get() = core21.sigSleep
    val sigOxygen: Color get() = core21.sigOxygen
    val sigCaffeine: Color get() = core21.sigCaffeine
    val sigSema: Color get() = core21.sigSema
    val sigMelatonin: Color get() = core21.sigMelatonin
    val sigYellow: Color get() = core21.sigYellow
    val sigCrimson: Color get() = core21.sigCrimson
    val sigDanger: Color get() = core21.sigDanger
    val sigSilver: Color get() = core21.sigSilver

    // The Goose UI system
    val page: Color get() = core21.page
    val sheet: Color get() = core21.sheet
    val raised: Color get() = core21.raised
    val pressed: Color get() = core21.pressed
    val line: Color get() = core21.line
    val faintLine: Color get() = core21.faintLine
    val textPrimary: Color get() = core21.textPrimary
    val textSecondary: Color get() = core21.textSecondary
    val textTertiary: Color get() = core21.textTertiary
    val textOnMain: Color get() = core21.textOnMain
    val good: Color get() = core21.good
    val middle: Color get() = core21.middle
    val low: Color get() = core21.low
    val sleep: Color get() = core21.sleep
    val strain: Color get() = core21.strain
    val nightAwake: Color get() = core21.nightAwake
    val nightRem: Color get() = core21.nightRem
    val nightLight: Color get() = core21.nightLight
    val nightDeep: Color get() = core21.nightDeep
    val nowBeam: Color get() = core21.nowBeam
    val bedBeam: Color get() = core21.bedBeam
    val bedWord: Color get() = core21.bedWord
    val pondWater: Color get() = core21.pondWater
    val pondSky: Color get() = core21.pondSky
    val pondGlow: Color get() = core21.pondGlow
}

val GooseDarkTokens = GooseTokens(
    surfaceCanvas = GoosePrimitives.Void,
    surfaceInstrument = GoosePrimitives.SurfaceInstrument,
    surfaceSlab = GoosePrimitives.SurfaceSlab,
    surfaceSlabWash = GoosePrimitives.SurfaceSlabWash,
    surfaceElevated = GoosePrimitives.SurfaceElevated,
    surfaceDock = GoosePrimitives.SurfaceDock,
    surfaceDockActive = GoosePrimitives.SurfaceDockActive,
    surfaceScrimBottomMid = GoosePrimitives.VoidScrimMid,
    surfaceScrimBottomSolid = GoosePrimitives.Void,
    surfaceActionPrimary = GoosePrimitives.Ink100,
    contentPrimary = GoosePrimitives.Ink100,
    contentSecondary = GoosePrimitives.Ink300,
    contentTertiary = GoosePrimitives.Ink500,
    contentDockInactive = GoosePrimitives.Ink500,
    contentDoor = GoosePrimitives.DoorCyan,
    contentOnPrimarySurface = GoosePrimitives.Void,
    contentOnActionPrimary = GoosePrimitives.SurfaceInstrument,
    borderHairline = GoosePrimitives.HairlineRim,
    borderGridRule = GoosePrimitives.Graticule,
    borderDock = GoosePrimitives.DockRim,
    borderDockActive = GoosePrimitives.Graticule,
    trackSubtle = GoosePrimitives.GraticuleFaint,
    trackMicroTickUnlit = GoosePrimitives.GraticuleFaint,
    signalRecoveryHigh = GoosePrimitives.RecoveryHigh,
    signalRecoveryMid = GoosePrimitives.RecoveryMid,
    signalRecoveryLow = GoosePrimitives.RecoveryLow,
    signalStrain = GoosePrimitives.BurnCool,
    signalSleep = GoosePrimitives.SleepLavender,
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
    stageAsleep = GoosePrimitives.SleepLavender,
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
        GoosePrimitives.Compound1, GoosePrimitives.Compound2, GoosePrimitives.Compound3, GoosePrimitives.Compound4,
        GoosePrimitives.Compound1, GoosePrimitives.Compound2, GoosePrimitives.Compound3, GoosePrimitives.Compound4,
        GoosePrimitives.Compound1, GoosePrimitives.Compound2, GoosePrimitives.Compound3, GoosePrimitives.Compound4,
        GoosePrimitives.Compound1, GoosePrimitives.Compound2, GoosePrimitives.Compound3, GoosePrimitives.Compound4,
    ),
    surfaceVoid = GoosePrimitives.Void,
    borderGraticule = GoosePrimitives.Graticule,
    borderGraticuleFaint = GoosePrimitives.GraticuleFaint,
    ambientLunar = GoosePrimitives.FieldLunar,
    ambientPrism = GoosePrimitives.FieldPrism,
    ambientOchre = GoosePrimitives.FieldOchre,
    signalAmber = GoosePrimitives.Amber,
    signalNeutralSilver = GoosePrimitives.NeutralSilver,
    signalFoodWarm = GoosePrimitives.FoodWarm,
    signalBurnCool = GoosePrimitives.BurnCool,
    signalProtein = GoosePrimitives.Protein,
    contentTertiaryHighContrast = GoosePrimitives.Ink500HC,
    lineNow = GoosePrimitives.Horizon,
    lineBedtime = GoosePrimitives.BedPlane,
    surfaceHairlineRim = GoosePrimitives.HairlineRim,
    signalOxygen = GoosePrimitives.DoorCyan,
    instrumentNeedle = GoosePrimitives.InstrumentNeedle,
    instrumentIndex = GoosePrimitives.InstrumentIndex,
    instrumentGap = GoosePrimitives.InstrumentGap,
    signalMacroProtein = GoosePrimitives.SleepLavender,
    signalMacroCarbs = GoosePrimitives.LabGlacier,
    signalMacroFat = GoosePrimitives.FoodWarm,
    signalMacroFiber = GoosePrimitives.DoorCyan,
    signalPkCaffeine = GoosePrimitives.Amber,
    signalPkLTheanine = GoosePrimitives.LabGlacier,
    signalPkTirzepatide = GoosePrimitives.SleepLavender,
)

/**
 * Pure semantic delegation facade backed by [GooseDarkTokens], used for token type defaults.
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

    // The Goose UI system's text colours, for its type roles
    val InkPrimary = GooseDarkTokens.textPrimary
    val InkSecondary = GooseDarkTokens.textSecondary
    val InkTertiary = GooseDarkTokens.textTertiary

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

    // Stepped Cool-Obsidian v2 instrument & nutrition roles
    val HairlineRim = GooseDarkTokens.surfaceHairlineRim
    val Oxygen = GooseDarkTokens.signalOxygen
    val InstrumentNeedle = GooseDarkTokens.instrumentNeedle
    val InstrumentIndex = GooseDarkTokens.instrumentIndex
    val InstrumentGap = GooseDarkTokens.instrumentGap
    val MacroProtein = GooseDarkTokens.signalMacroProtein
    val MacroCarbs = GooseDarkTokens.signalMacroCarbs
    val MacroFat = GooseDarkTokens.signalMacroFat
    val MacroFiber = GooseDarkTokens.signalMacroFiber
    val PkCaffeine = GooseDarkTokens.signalPkCaffeine
    val PkLTheanine = GooseDarkTokens.signalPkLTheanine
    val PkTirzepatide = GooseDarkTokens.signalPkTirzepatide
}

/** No ligatures or contextual alternates in numbers. */
private const val MONO_FEATURES = "liga 0, calt 0"

object SpineType {
    // A standalone client can render every role before an application supplies bundled faces.
    private val fonts = GooseDesignHost.installed
    private val GooseSpaceGroteskFamily = fonts?.spaceGrotesk ?: FontFamily.SansSerif
    private val GoosePlusJakartaFamily = fonts?.plusJakarta ?: FontFamily.SansSerif
    private val GooseInterFamily = fonts?.inter ?: FontFamily.SansSerif
    private val GooseMonoFamily = fonts?.mono ?: FontFamily.Monospace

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
    val CaptureReadout = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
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
    val VitalNumber = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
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
    /** Sentences, row values that are words, units beside a [Value]. A role of the Goose UI system. */
    val Body = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkSecondary,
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

    // --- Ideal Future v2 type roles ---
    /** Page and sheet titles. A role of the Goose UI system. */
    val PageTitle = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.56).sp,
        color = GooseColors.InkPrimary,
    )
    val HeroDialClock = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 35.sp,
        lineHeight = 35.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroTime = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 38.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroFlux = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 39.sp,
        lineHeight = 39.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroTile = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 42.sp,
        lineHeight = 42.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroRr = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 44.sp,
        lineHeight = 44.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroBedtime = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 46.sp,
        lineHeight = 46.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroDose = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 50.sp,
        lineHeight = 50.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val HeroNight = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 52.sp,
        lineHeight = 52.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val UnitMedium = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Muted,
    )
    val SectionHeading = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        color = GooseColors.Bone,
    )
    val RowMedium = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Bone,
    )
    val AxisTabular = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.Tertiary,
    )

    // --- The Goose UI system (`.claude/skills/goose-ui/references/type.md`), with PageTitle and Body above ---
    // Tabular digits are on for FigureUnit, Value and Axis only: `tnum` also widens Inter's hyphen, which breaks names.
    /** Beside the figure. */
    val FigureUnit = TextStyle(
        fontFamily = GooseSpaceGroteskFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.InkSecondary,
    )
    /** Starts a section. */
    val SectionTitle = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
        color = GooseColors.InkPrimary,
    )
    /** A measured value in a row. Its unit is [Body]. */
    val Value = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.22).sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.InkPrimary,
    )
    /** First line of a row, title of a card. */
    val RowTitle = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkPrimary,
    )
    /** Main, secondary and destructive buttons. */
    val Button = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkPrimary,
    )
    /** Tabs, ranges, options, quiet buttons, the date. */
    val Choice = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkPrimary,
    )
    /** Comparison, route, source, key, chip. */
    val Detail = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkSecondary,
    )
    /** Labels inside a plot or the dial. Dock labels. */
    val Axis = TextStyle(
        fontFamily = GooseInterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
        color = GooseColors.InkTertiary,
    )
    /** Strap logs, lot codes and file names only. */
    val Raw = TextStyle(
        fontFamily = GooseMonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
        color = GooseColors.InkSecondary,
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
        "CaptureReadout" to CaptureReadout,
        "HeroLight" to HeroLight,
        "HeadlineUnit" to HeadlineUnit,
        "HeroMedium" to HeroMedium,
        "EditorialTitle" to EditorialTitle,
        "HeaderTitle" to HeaderTitle,
        "Overline" to Overline,
        "DialNumber" to DialNumber,
        "MetricNumber" to MetricNumber,
        "VitalNumber" to VitalNumber,
        "CardTitle" to CardTitle,
        "Body" to Body,
        "Caption" to Caption,
        "TabularSmall" to TabularSmall,
        "PageTitle" to PageTitle,
        "HeroDialClock" to HeroDialClock,
        "HeroTime" to HeroTime,
        "HeroFlux" to HeroFlux,
        "HeroTile" to HeroTile,
        "HeroRr" to HeroRr,
        "HeroBedtime" to HeroBedtime,
        "HeroDose" to HeroDose,
        "HeroNight" to HeroNight,
        "UnitMedium" to UnitMedium,
        "SectionHeading" to SectionHeading,
        "RowMedium" to RowMedium,
        "AxisTabular" to AxisTabular,
        "FigureUnit" to FigureUnit,
        "SectionTitle" to SectionTitle,
        "Value" to Value,
        "RowTitle" to RowTitle,
        "Button" to Button,
        "Choice" to Choice,
        "Detail" to Detail,
        "Axis" to Axis,
        "Raw" to Raw,
    )
}

object SpineShapes {
    val Hairline = RoundedCornerShape(2.dp)
    val Subtle = RoundedCornerShape(10.dp)
    val Control = RoundedCornerShape(14.dp)
    val Card = RoundedCornerShape(18.dp)
    val Panel = RoundedCornerShape(20.dp)
    val CompactCard = RoundedCornerShape(16.dp)
    val VitalTile = RoundedCornerShape(18.dp)
    val Slab = RoundedCornerShape(20.dp)
    val Sheet = RoundedCornerShape(24.dp)
    val HeroWell = RoundedCornerShape(26.dp)
    val Pill = RoundedCornerShape(999.dp)
}

object SpineSpacing {
    val S4 = 4.dp
    val S8 = 8.dp
    val S12 = 12.dp
    val S16 = 16.dp
    val S20 = 20.dp
    val S24 = 24.dp
    val S32 = 32.dp
    val S40 = 40.dp

    /** The side margin of every page, card list and sheet in the Goose UI system. [PageEdge] is the old one. */
    val PageMargin = S20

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
    val steps: List<Dp> = listOf(S4, S8, S12, S16, S20, S24, S32, S40)
}

fun gooseColorScheme(tokens: GooseTokens) = darkColorScheme(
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

fun resolveGooseTokens(
    tokens: GooseTokens = GooseDarkTokens,
    pureOled: Boolean = false,
    highContrast: Boolean = false,
): GooseTokens {
    val oledTokens = if (pureOled) {
        tokens.copy(
            surfaceCanvas = GoosePrimitives.PureOledBlack,
            surfaceVoid = GoosePrimitives.PureOledBlack,
            surfaceInstrument = GoosePrimitives.PureOledInstrument,
            surfaceSlab = GoosePrimitives.PureOledSlab,
            surfaceSlabWash = GoosePrimitives.PureOledSlabWash,
            surfaceElevated = GoosePrimitives.PureOledElevated,
            surfaceDock = GoosePrimitives.PureOledDock,
            surfaceHairlineRim = GoosePrimitives.PureOledHairlineRim,
            borderHairline = GoosePrimitives.PureOledHairlineRim,
            borderDock = GoosePrimitives.PureOledDockRim,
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
            coreRimTop = GoosePrimitives.coreRimStrong,
            coreRimBottom = GoosePrimitives.coreRimStrong,
            coreRimOrb = GoosePrimitives.coreRimStrong,
            coreTitleTail = GoosePrimitives.Ink500HC,
            coreMeta = GoosePrimitives.HighContrast.coreMeta,
            coreMark = GoosePrimitives.HighContrast.coreMark,
            core21 = oledTokens.core21.copy(
                textSecondary = GoosePrimitives.HighContrast.coreMeta,
                textTertiary = GoosePrimitives.Ink500HC,
                line = GoosePrimitives.coreRimStrong,
                faintLine = GoosePrimitives.coreRimStrong,
            ),
        )
    } else {
        oledTokens
    }
}

fun GooseTokens.signal(signal: Signal): Color = when (signal) {
    Signal.Neutral -> contentPrimary
    Signal.Recovery -> signalRecoveryHigh
    Signal.Sleep -> signalSleep
    Signal.Strain -> coreFocus
    Signal.Warning -> coreIndex
    Signal.Danger -> coreDanger
    Signal.Caffeine -> signalPkCaffeine
    Signal.Sema -> sigSema
    Signal.Oxygen -> sigOxygen
    Signal.Melatonin -> sigMelatonin
}
