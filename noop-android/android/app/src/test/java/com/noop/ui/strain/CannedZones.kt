package com.noop.ui.strain

import com.noop.core.CoreHeartZones

/** Canned `read.heartRateZones` answers, for tests of pages that draw zones. The limits are written out, not worked out. */
internal object CannedZones {
    private fun model(max: Double, resting: Double, vararg lowers: Double): GooseWorkoutHrMath.ZoneModel {
        val zones = lowers.mapIndexed { i, lower ->
            val upper = lowers.getOrElse(i + 1) { max }
            CoreHeartZones.Zone(
                number = i + 1, lower = lower, upper = upper, lowerShare = 0.5 + 0.1 * i, upperShare = 0.6 + 0.1 * i,
                firstBpm = kotlin.math.ceil(lower).toInt(), lastBpm = if (i == 4) max.toInt() else kotlin.math.ceil(upper).toInt() - 1,
            )
        }
        return GooseWorkoutHrMath.zoneModel(CoreHeartZones.Zones(zones, resting, max))
    }

    val OF_190 = model(190.0, 0.0, 95.0, 114.0, 133.0, 152.0, 171.0)
    val OF_200 = model(200.0, 0.0, 100.0, 120.0, 140.0, 160.0, 180.0)
    val REST_60_MAX_190 = model(190.0, 60.0, 125.0, 138.0, 151.0, 164.0, 177.0)
    val REST_54_MAX_190 = model(190.0, 54.0, 122.0, 135.6, 149.2, 162.8, 176.4)
    val REST_60_MAX_200 = model(200.0, 60.0, 130.0, 144.0, 158.0, 172.0, 186.0)
}
