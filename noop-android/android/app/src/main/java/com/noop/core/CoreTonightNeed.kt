package com.noop.core

import org.json.JSONObject

/**
 * How much sleep tonight needs, in minutes, and what that is made of (Swift `TonightNeed`):
 * base, plus strain, plus the part of the debt that is paid back tonight, less the naps.
 */
data class TonightNeed(
    val baseMinutes: Int,
    /** What a hard day adds; null while the core has no figure for it. */
    val strainMinutes: Int? = null,
    /** The part of the debt paid back tonight; null when too few nights are known. That is not a debt of 0. */
    val debtMinutes: Int?,
    val napMinutes: Int = 0,
    val totalMinutes: Int,
    /** The base is the usual one for everybody, because too few nights are known. */
    val baseIsDefault: Boolean = false,
    val nights: Int,
)

/** The core's one answer to how much sleep tonight needs (`sleep.tonightNeed`), for every page, card and reminder. */
object CoreTonightNeed {
    /** Null when the core could not read it; whoever plans with it then keeps what it had. Blocking: off the main thread only. */
    fun read(): TonightNeed? = runCatching { CoreRecord.askNow("sleep.tonightNeed", JSONObject())?.let(::parse) }.getOrNull()

    internal fun parse(json: JSONObject): TonightNeed {
        fun minutes(key: String): Int? = if (json.isNull(key)) null else Math.round(json.getDouble(key)).toInt()
        val base = checkNotNull(minutes("baseMinutes"))
        val total = checkNotNull(minutes("totalMinutes"))
        val strain = minutes("strainMinutes")
        val naps = minutes("napMinutes") ?: 0
        return TonightNeed(
            baseMinutes = base, strainMinutes = strain,
            // In whole minutes the parts still add up: the debt part takes the minute that rounding leaves over.
            debtMinutes = minutes("debtPartMinutes")?.let { (total - base - (strain ?: 0) + naps).coerceAtLeast(0) },
            napMinutes = naps, totalMinutes = total,
            baseIsDefault = json.getBoolean("baseIsDefault"), nights = json.getInt("nights"),
        )
    }
}
