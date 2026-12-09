package com.noop.core

import com.noop.analytics.SleepDebt
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Fork (DX23876), Android parity plan 2.3: the sleep-debt ledger from the shared core (`CoreSleepDebt`), worded as
 * the iPhone's card words it. Blocking; call off the main thread.
 */
object CoreSleepDebt {
    data class Ledger(
        val nightCount: Int, val onTarget: Boolean, val isDebt: Boolean, val deltas: List<Double>, val headline: String,
        val tag: String, val read: String, val balanceText: String, val needText: String, val tone: String,
        /** The ledger's signed balance in minutes (negative = debt), the number [balanceText] words. */
        val balanceMin: Double = 0.0,
        /** The personal sleep need in minutes the ledger was measured against, the number [needText] words. */
        val needMin: Double = 0.0,
        /** The balance as of the end of each day, oldest first; the last equals [balanceMin]. Empty for a ledger built outside the core. */
        val balanceByDay: List<DayBalance> = emptyList(),
    ) {
        /**
         * THE ledger as of [date], for every screen. One today rule: a [date] on or after the ledger's newest day (the
         * core's today) is the ledger as read, untouched. An earlier date takes that day's entry (balance, need, nights,
         * shortfalls) and rewords the rest from it; a date before the ledger's first day is null.
         */
        fun asOf(date: LocalDate): Ledger? {
            val last = balanceByDay.lastOrNull() ?: return this
            val iso = date.toString()
            if (iso >= last.day) return this
            val e = balanceByDay.lastOrNull { it.day <= iso } ?: return null
            val magnitude = abs(e.balanceMin)
            val onTarget = magnitude < SleepDebt.ON_TARGET_BAND_MIN
            val isDebt = e.balanceMin < 0
            val span = if (e.nightCount == 1) "the last night" else "the last ${e.nightCount} nights"
            return copy(
                nightCount = e.nightCount, onTarget = onTarget, isDebt = isDebt, deltas = e.deltas,
                headline = if (onTarget) "On target" else "≈${duration(magnitude)}",
                tag = if (!onTarget && isDebt) "sleep debt" else "balanced",
                read = if (onTarget || !isDebt) "You've effectively met your current sleep need across $span."
                else "Sleep about ${duration(magnitude)} more than your need tonight and this debt is gone. Short nights from longer ago count for less than recent ones.",
                balanceText = signed(e.balanceMin), needText = duration(e.needMin),
                tone = if (onTarget || !isDebt) "positive" else if (magnitude < 180) "warning" else "critical",
                balanceMin = e.balanceMin, needMin = e.needMin, balanceByDay = balanceByDay.filter { it.day <= iso },
            )
        }
    }

    /** The ledger as of the end of [day]: its balance, the sleep need that applied then, and the nights it held. */
    data class DayBalance(
        val day: String, val balanceMin: Double, val needMin: Double = 0.0,
        val nightCount: Int = 0, val deltas: List<Double> = emptyList(),
    )

    /**
     * The core ledger. [from] widens `balanceByDay` back to that date when it is older than the core's 120-day window
     * (a chart range); omit it for the headline ledger alone.
     */
    fun read(from: LocalDate? = null): Ledger? {
        if (!CoreRuntime.available) return null
        val args = if (from == null) "{}" else JSONObject().put("from", from.toString()).toString()
        return CoreRuntime.call("sleep.debt", args)?.let(::parse)
    }

    /** Mirrors Swift `CoreSleepDebt.duration`: "45m" or "1h 27m". */
    internal fun duration(minutes: Double): String {
        val m = maxOf(0, minutes.roundToInt())
        return if (m < 60) "${m}m" else "${m / 60}h ${m % 60}m"
    }

    /** Mirrors Swift `CoreSleepDebt.signed`: "+1h 20m", "−2h 10m", "0m". */
    internal fun signed(minutes: Double): String =
        if (abs(minutes) < 1) "0m" else "${if (minutes >= 0) "+" else "−"}${duration(abs(minutes))}"

    internal fun parse(json: String): Ledger? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!o.has("nightCount")) return null
        val d = o.optJSONArray("deltas")
        val b = o.optJSONArray("balanceByDay")
        return Ledger(o.getInt("nightCount"), o.optBoolean("onTarget"), o.optBoolean("isDebt"),
                      (0 until (d?.length() ?: 0)).map { d!!.getDouble(it) }, o.optString("headline"), o.optString("tag"),
                      o.optString("read"), o.optString("balanceText"), o.optString("needText"), o.optString("tone"),
                      o.optDouble("balanceMin", 0.0), o.optDouble("needMin", 0.0),
                      (0 until (b?.length() ?: 0)).map {
                          b!!.getJSONObject(it).let { e ->
                              val dl = e.optJSONArray("deltas")
                              DayBalance(e.getString("day"), e.getDouble("balanceMin"), e.optDouble("needMin", 0.0),
                                         e.optInt("nightCount", 0), (0 until (dl?.length() ?: 0)).map { i -> dl!!.getDouble(i) })
                          }
                      })
    }
}
