package com.noop.ui

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontFamily
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.PlotSpec

/**
 * Installed when the application attaches, before the first type role or widget is read.
 * Resolve each string at use time so a language change never leaves cached translations behind.
 */
class GooseDesignHost(
    internal val spaceGrotesk: FontFamily,
    internal val plusJakarta: FontFamily,
    internal val inter: FontFamily,
    internal val mono: FontFamily,
    internal val string: (Int, Array<out Any>) -> String,
    internal val drawPlot: DrawScope.(PlotSpec, Int, GooseTokens) -> Unit,
) {
    companion object {
        @Volatile
        internal var installed: GooseDesignHost? = null
            private set

        internal val current: GooseDesignHost
            get() = checkNotNull(installed) { "Goose design host is not attached" }

        fun install(host: GooseDesignHost) {
            installed = host
        }
    }
}

/** Resource lookup outside composition. Requires an attached host, just like a widget render. */
fun uiString(@StringRes id: Int, vararg formatArgs: Any): String =
    GooseDesignHost.current.string(id, formatArgs)
