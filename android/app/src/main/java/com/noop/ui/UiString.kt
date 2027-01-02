@file:JvmName("GooseDesignBootstrap")

package com.noop.ui

import com.noop.NoopApplication
import com.noop.ui.designsystem.GooseInterFamily
import com.noop.ui.designsystem.GooseMonoFamily
import com.noop.ui.designsystem.GoosePlusJakartaFamily
import com.noop.ui.designsystem.GooseSpaceGroteskFamily
import com.noop.ui.designsystem.drawWidgetPlot

private val appDesign = GooseDesignHost(
    spaceGrotesk = GooseSpaceGroteskFamily,
    plusJakarta = GoosePlusJakartaFamily,
    inter = GooseInterFamily,
    mono = GooseMonoFamily,
    string = { id, args -> NoopApplication.localizedString(id, *args) },
    drawPlot = { plot, width, colors -> drawWidgetPlot(plot, width, colors) },
)

/** Attach before composing or serving Glance. No Activity, Resources or translated value is retained. */
fun installGooseDesign() = GooseDesignHost.install(appDesign)
