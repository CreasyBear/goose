package com.noop.widget

import android.content.Context
import androidx.compose.ui.graphics.Color
import com.noop.prefs.NoopPrefs

/**
 * Widget appearance & Nordic Slate palette (`RC-H14`).
 *
 * Goose is an always-dark Nordic Slate telemetry instrument, so `"system"` (and unset default)
 * resolves to `dark = true` even when the host OS is in daytime light mode, preventing home-screen
 * widgets from flipping to legacy warm-paper beige during the day. An explicit `"light"` override
 * in `noop_prefs` (`theme.appearance`) is still honored.
 */
internal object WidgetTheme {

    fun isDark(context: Context): Boolean = runCatching {
        when (NoopPrefs.of(context).getString("theme.appearance", "dark")) {
            "light" -> false
            else -> true
        }
    }.getOrDefault(true)

    fun surfaceColor(dark: Boolean): Color =
        if (dark) Color(0xFF1C232E) else Color(0xFFE7ECF2)

    fun trackColor(dark: Boolean): Color =
        if (dark) Color(0xFF283342) else Color(0xFFD2DCE8)

    fun textPrimaryColor(dark: Boolean): Color =
        if (dark) Color(0xFFE7ECF2) else Color(0xFF131820)

    fun textSecondaryColor(dark: Boolean): Color =
        if (dark) Color(0xFF94A3B8) else Color(0xFF44546B)

    fun recoveryBandColor(recovery: Int, dark: Boolean): Color = when {
        recovery >= 67 -> if (dark) Color(0xFF48C78E) else Color(0xFF1F8A5B)
        recovery >= 34 -> if (dark) Color(0xFFE0B65E) else Color(0xFFA8791E)
        else -> if (dark) Color(0xFFEA7B7B) else Color(0xFFC04242)
    }

    fun strainColor(dark: Boolean): Color =
        if (dark) Color(0xFF65ADE8) else Color(0xFF246FB0)

    fun hrAccentColor(dark: Boolean): Color =
        if (dark) Color(0xFFEA7B7B) else Color(0xFFC04242)

    fun stressCalmColor(dark: Boolean): Color =
        if (dark) Color(0xFF65ADE8) else Color(0xFF246FB0)

    fun stressSteadyColor(dark: Boolean): Color =
        if (dark) Color(0xFF4EC2B4) else Color(0xFF1D8478)

    fun stressTenseColor(dark: Boolean): Color =
        if (dark) Color(0xFFE0B65E) else Color(0xFFA8791E)

    fun briefAccentColor(dark: Boolean): Color =
        if (dark) Color(0xFF48C78E) else Color(0xFF1F8A5B)
}
