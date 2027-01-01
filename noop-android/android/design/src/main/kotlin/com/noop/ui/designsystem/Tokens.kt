package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

/*
 * The closed design system. Feature packages build from this package only; nothing here is open for per-screen
 * sizes, paddings, shapes or colours. [GooseTheme] is the single canonical theme provider for the app.
 */

val LocalGooseTokens = staticCompositionLocalOf { GooseDarkTokens }
val LocalGooseReducedMotion = staticCompositionLocalOf { false }
val LocalGoosePureOled = staticCompositionLocalOf { false }
val LocalGooseHighContrast = staticCompositionLocalOf { false }

/** Read the roles inside a composable as `GooseTheme.tokens`. */
object GooseTheme {
    val tokens: GooseTokens
        @Composable
        @ReadOnlyComposable
        get() = LocalGooseTokens.current

    val colors: GooseTokens
        @Composable
        @ReadOnlyComposable
        get() = LocalGooseTokens.current
}

const val MONUMENT_MAX_FONT_SCALE = 1.15f

/** Bottom clearance for the dock and contextual capture entry (128 dp). */
val GooseDockClearance = 96.dp + SpineSpacing.Section

fun clampedMonumentFontScale(fontScale: Float): Float = minOf(fontScale, MONUMENT_MAX_FONT_SCALE)

/**
 * The type roles a feature may use. A screen uses at most four sizes: Headline (34), a title (17 or 15), Body or
 * TabularSmall (13) and the 12 sp labels; Coordinate (12) and DiagnosticsMono (12) serve coordinates and diagnostics.
 */
object GooseType {
    // --- Neural-Cortex type ramp ---
    val Monument = SpineType.Monument
    val MonumentUnit = SpineType.MonumentUnit
    val Title = SpineType.Title
    val Label = SpineType.Label
    val LabelMedium = SpineType.LabelMedium
    val Coordinate = SpineType.Coordinate
    val DiagnosticsMono = SpineType.DiagnosticsMono

    // --- Backward-compatible roles ---
    /** The number a page is about: Space Grotesk Regular 34, tabular, slashed zero. */
    val Headline = SpineType.Headline
    val CaptureReadout = SpineType.CaptureReadout
    /** A headline's unit, in Space Grotesk beside the number. */
    val HeadlineUnit = SpineType.HeadlineUnit
    /** The 56 dp header title: Space Grotesk Regular 17. */
    val HeaderTitle = SpineType.HeaderTitle
    /** A sheet or block title at row size: Plus Jakarta Sans Medium 15. */
    val CardTitle = SpineType.CardTitle
    val Body = SpineType.Body
    val MetricNumber = SpineType.MetricNumber
    val VitalNumber = SpineType.VitalNumber
    val TabularSmall = SpineType.TabularSmall
    /** Section label and kicker: caps, tertiary. */
    val Overline = SpineType.Overline
    val Caption = SpineType.Caption

    // --- Ideal Future v2 public roles ---
    val PageTitle = SpineType.PageTitle
    val HeroDialClock = SpineType.HeroDialClock
    val HeroTime = SpineType.HeroTime
    val HeroFlux = SpineType.HeroFlux
    val HeroTile = SpineType.HeroTile
    val HeroRr = SpineType.HeroRr
    val HeroBedtime = SpineType.HeroBedtime
    val HeroDose = SpineType.HeroDose
    val HeroNight = SpineType.HeroNight
    val UnitMedium = SpineType.UnitMedium
    val SectionHeading = SpineType.SectionHeading
    val RowMedium = SpineType.RowMedium
    val AxisTabular = SpineType.AxisTabular

    // --- The Goose UI system: these nine, with PageTitle and Body above. Draw them with `GooseText` ---
    val FigureUnit = SpineType.FigureUnit
    val SectionTitle = SpineType.SectionTitle
    val Value = SpineType.Value
    val RowTitle = SpineType.RowTitle
    val Button = SpineType.Button
    val Choice = SpineType.Choice
    val Detail = SpineType.Detail
    val Axis = SpineType.Axis
    val Raw = SpineType.Raw
}

/**
 * The spacing steps. The Goose UI system uses 4, 8, 12, 16, 20, 24 and 40, and [PageMargin] at the sides. S32, PageEdge,
 * Group and Section belong to screens not rebuilt yet.
 */
object GooseSpacing {
    val Zero = 0.dp
    /** Stroke width for a washed slab's surface rim. */
    val SurfaceHairlineWidth = 0.5.dp
    val S4 = 4.dp
    val S8 = 8.dp
    val S12 = 12.dp
    val S16 = 16.dp
    val S20 = 20.dp
    val S24 = 24.dp
    val S32 = 32.dp
    val S40 = 40.dp
    val PageMargin = S20
    /** A thin proportion track (`6dp`): unchosen ruler tiers, the pace meter, split speed bars (DESIGN-SPEC-R5 §8 S1). */
    val TrackThin = 6.dp
    /** A thick proportion track (`10dp`): goal bars and the live zone track (DESIGN-SPEC-R5 §8 S1). */
    val TrackThick = 10.dp
    val PageEdge = S16
    val Group = S24
    val Section = S32
    /** Minimum accessible tap target (`48dp`). */
    val TouchTarget = 48.dp
    /** Undo overlay clearance above floating bottom dock (`88dp`). */
    val UndoBottomClearance = 88.dp
    /** Compact scrollable list maximum height inside a sheet (`192dp`). */
    val SheetListMax = 192.dp
    /** Bounded Spectral Field strip height (`160dp`). */
    val SpectralFieldHeight = 160.dp
    /** Bounded Aperture Dial diameter (`224dp`). */
    val ApertureDialSize = 224.dp
    /** Bounded chart or preview height (`256dp` / `288dp` / `304dp`). */
    val ChartSlabHeight = 256.dp
    val SheetPickerHeight = 288.dp
    val CameraViewportHeight = 304.dp
    /** Room under a root tab's last row so the dock never covers it. */
    val DockClearance = GooseDockClearance
    /**
     * The 5-door dock's own height over the navigation bar (8 dp band, 4 dp row inset and the 48 dp door, 73 dp at
     * 1.3x font) plus a little air: where a page that is itself a docked root tab (Doses, Food) ends.
     */
    val DockedPageClearance = S32 + S32 + S12

    val coreOrb = 48.dp
    val coreOrbIOS = 44.dp
    val coreField = 56.dp
    val coreCTA = 52.dp
    val coreRuler = 68.dp
    val coreTimeSlot = 52.dp
    val corePreview = 112.dp
    val corePreviewSmall = 32.dp
    val coreHeroMin = 460.dp
    val corePeek = 10.dp
    val coreShift = 24.dp
    val coreBentoGap = 9.dp
}

/** Shared minimum touch/visual height for onboarding & More source rows (kept out of [GooseSpacing] parity tokens). */
val GooseSourceRowMin = 66.dp

/** Corner radii. No capsule: a feature draws no pills, chips or badges. */
object GooseShapes {
    val Subtle = SpineShapes.Subtle
    val Control = SpineShapes.Control
    val CompactCard = SpineShapes.CompactCard
    val VitalTile = SpineShapes.VitalTile
    val Slab = SpineShapes.Slab
    val Sheet = SpineShapes.Sheet
    val HeroWell = SpineShapes.HeroWell
}

/** Corner radii: the Goose UI system's three, then the Core-14 renderers' own. Fully round is [SpineShapes.Pill]. */
object GooseRadius {
    val fieldCorner = 14.dp
    /** Card, notice and menu. */
    val cardCorner = 20.dp
    /** Top corners only. */
    val sheetCorner = 28.dp


    val coreHero = 30.dp
    val coreSheet = 29.dp
    val coreSlab = 24.dp
    val coreBento = 21.dp
    val coreField = 16.dp
}
