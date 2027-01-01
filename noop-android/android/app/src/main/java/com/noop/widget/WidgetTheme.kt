package com.noop.widget

import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.WidgetSpec

import android.content.Context
import androidx.compose.ui.graphics.Color
import com.noop.prefs.NoopPrefs

/**
 * Widget appearance & Optical Obsidian OLED void palette aligned with `GooseDarkTokens`.
 *
 * Goose is an always-dark OLED telemetry instrument, so `"system"` (and unset default)
 * resolves to `dark = true` even when the host OS is in daytime light mode, preventing home-screen
 * widgets from flipping to legacy warm-paper beige during the day. An explicit `"light"` override
 * in `noop_prefs` (`theme.appearance`) is still honored.
 */
internal object WidgetTheme {
    /** The appearance the app itself is using: Pure OLED, high contrast and the numeral style, read once per render. */
    fun spec(
        context: Context,
        family: WidgetSpec.Family,
        snapshot: WidgetSpec.Snapshot?,
        locked: Boolean = false,
        hideCompounds: Boolean = false,
    ): WidgetSpec = WidgetSpec(
        family = family,
        snapshot = snapshot,
        rendering = WidgetSpec.Rendering.FullColor,
        locked = locked,
        hideCompounds = hideCompounds,
        numeralStyle = if (runCatching { NoopPrefs.numeralStyleTabular(context) }.getOrDefault(false)) {
            GooseNumeralStyle.TABULAR
        } else {
            GooseNumeralStyle.DOT_MATRIX
        },
        pureOled = runCatching { NoopPrefs.pureOled(context) }.getOrDefault(false),
        highContrast = runCatching { NoopPrefs.highContrast(context) }.getOrDefault(false),
    )


    fun isDark(context: Context): Boolean = runCatching {
        when (NoopPrefs.of(context).getString("theme.appearance", "dark")) {
            "light" -> false
            else -> true
        }
    }.getOrDefault(true)

    /** [pureOled] is the app's Pure OLED setting ([NoopPrefs.pureOled]); only the doses widget follows it so far. */
    fun surfaceColor(dark: Boolean, pureOled: Boolean = false): Color = when {
        dark && pureOled -> Color(0xFF000000)
        dark -> Color(0xFF030406)
        else -> Color(0xFFF4F5F7)
    }

    fun trackColor(dark: Boolean): Color =
        if (dark) Color(0xFF141820) else Color(0xFFD2DCE8)

    fun textPrimaryColor(dark: Boolean): Color =
        if (dark) Color(0xFFECEFF3) else Color(0xFF111418)

    fun textSecondaryColor(dark: Boolean): Color =
        if (dark) Color(0xFFADB1B9) else Color(0xFF44546B)

    fun recoveryBandColor(recovery: Int, dark: Boolean): Color = when {
        recovery >= 67 -> if (dark) Color(0xFF68D7A1) else Color(0xFF1F8A5B)
        recovery >= 34 -> if (dark) Color(0xFFEBC669) else Color(0xFFA8791E)
        else -> if (dark) Color(0xFFF07F77) else Color(0xFFC04242)
    }

    fun strainColor(dark: Boolean): Color =
        if (dark) Color(0xFF64BCED) else Color(0xFF246FB0)

    fun hrAccentColor(dark: Boolean): Color =
        if (dark) Color(0xFFF07F77) else Color(0xFFC04242)

    fun stressCalmColor(dark: Boolean): Color =
        if (dark) Color(0xFF64BCED) else Color(0xFF246FB0)

    fun stressSteadyColor(dark: Boolean): Color =
        if (dark) Color(0xFF4EC2B4) else Color(0xFF1D8478)

    /** The one warning amber: a tense stress reading, an overdue dose, a supply running low. */
    fun warningColor(dark: Boolean): Color =
        if (dark) Color(0xFFEBC669) else Color(0xFF9A6A10)

    /** The doses widget's action fill: the ink at 0.12, so the action stays neutral and never borrows a state colour. */
    fun actionFillColor(dark: Boolean): Color = textPrimaryColor(dark).copy(alpha = 0.12f)

    fun briefAccentColor(dark: Boolean): Color =
        if (dark) Color(0xFF68D7A1) else Color(0xFF1F8A5B)
}
