package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.noop.ui.goose.GooseDockClearance
import com.noop.ui.goose.GooseShapes as SpineShapes
import com.noop.ui.goose.GooseType as SpineType

/*
 * The closed design system. Feature packages build from this package only; nothing here is open for per-screen
 * sizes, paddings, shapes or colours. Values live once in the goose spine (GooseTheme.kt, GooseComponents.kt, whose
 * source guards pin them there) and this package is the public face, so a feature reaches only the closed set.
 */

/** The semantic colour roles: 4 slate surfaces, 3 greys (15.8 / 8.7 / 6.1 : 1 on canvas), one hue per signal. */
typealias GooseTokens = com.noop.ui.goose.GooseTokens

/** Read the roles inside a composable as `GooseTheme.tokens`. */
typealias GooseTheme = com.noop.ui.goose.GooseTheme

val LocalGooseReducedMotion = com.noop.ui.goose.LocalGooseReducedMotion
val LocalGoosePureOled = com.noop.ui.goose.LocalGoosePureOled
val LocalGooseHighContrast = com.noop.ui.goose.LocalGooseHighContrast

@Composable
fun GooseTheme(
    pureOled: Boolean = false,
    highContrast: Boolean = false,
    reducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) = com.noop.ui.goose.GooseTheme(
    pureOled = pureOled,
    highContrast = highContrast,
    reducedMotion = reducedMotion,
    content = content,
)

const val MONUMENT_MAX_FONT_SCALE = 1.15f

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
    /** A headline's unit, in Space Grotesk beside the number. */
    val HeadlineUnit = SpineType.HeadlineUnit
    /** The 56 dp header title: Space Grotesk Regular 17. */
    val HeaderTitle = SpineType.HeaderTitle
    /** A record row's title: Plus Jakarta Sans Medium 15. */
    val RowTitle = SpineType.CardTitle
    /** A sheet or block title at row size: Plus Jakarta Sans Medium 15. */
    val CardTitle = SpineType.CardTitle
    val Body = SpineType.Body
    val MetricNumber = SpineType.MetricNumber
    val TabularSmall = SpineType.TabularSmall
    /** Section label and kicker: caps, tertiary. */
    val Overline = SpineType.Overline
    val Caption = SpineType.Caption
}

/** The 8 dp-anchored spacing steps. One left edge: [PageEdge]. */
object GooseSpacing {
    val Zero = 0.dp
    val S4 = 4.dp
    val S8 = 8.dp
    val S12 = 12.dp
    val S16 = 16.dp
    val S24 = 24.dp
    val S32 = 32.dp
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
}

/** Corner radii. No capsule: a feature draws no pills, chips or badges. */
object GooseShapes {
    val Subtle = SpineShapes.Subtle
    val Control = SpineShapes.Control
    val Sheet = SpineShapes.Sheet
}
