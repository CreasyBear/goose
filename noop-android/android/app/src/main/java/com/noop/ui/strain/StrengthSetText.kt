package com.noop.ui.strain

import com.noop.ui.designsystem.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal object StrengthSetText {
    fun formatSignedKgDelta(deltaKg: Double): String {
        val sign = if (deltaKg >= 0.0) "+" else "−"
        val mag = abs(deltaKg)
        val roundedInt = mag.roundToInt()
        val body = if (abs(mag - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", mag)
        }
        return "$sign$body kg"
    }

    fun formatRpe(rpe: Double): String {
        val roundedInt = rpe.roundToInt()
        return if (abs(rpe - roundedInt.toDouble()) < 0.05) {
            roundedInt.toString()
        } else {
            String.format(Locale.US, "%.1f", rpe)
        }
    }

    /** Exact mirror of SwiftCore `OneRepMax.forSet` (`1..12` effective reps with optional RPE 6..10 RIR). */
}
