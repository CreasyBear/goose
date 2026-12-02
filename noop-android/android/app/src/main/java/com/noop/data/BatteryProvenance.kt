package com.noop.data

/**
 * Battery sample source provenance & normalisation helpers (#98).
 *
 * Wire tags are durable SQLite primary-key components (`battery.source`) kept in lockstep with
 * Swift `WhoopProtocol.BatterySample.source*` constants. Never rename an existing tag.
 */
object BatteryProvenance {
    const val UNKNOWN: String = "unknown"
    const val EVENT: String = "battery_level_event"
    const val COMMAND: String = "command_response"
    const val STD_2A19: String = "std_2a19"

    /**
     * Normalise a raw SoC% reading into `[0.0, 100.0]`, returning `null` for absent, non-finite, or
     * negative values. Mirrors Swift `BatterySample.normalizedPct`.
     */
    fun normalizedPct(soc: Double?): Double? =
        soc?.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(100.0)

    /**
     * Change-only persistence gate for standard BLE Battery Service (`0x2A19`) whole-percent
     * readings: persists the first valid reading per link and whenever the whole percent changes.
     */
    fun shouldBank2a19(lastBankedPct: Int?, currentPct: Int): Boolean =
        currentPct in 0..100 && lastBankedPct != currentPct
}
