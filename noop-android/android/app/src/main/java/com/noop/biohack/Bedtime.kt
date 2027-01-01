package com.noop.biohack

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import java.time.LocalDate
import java.time.ZoneId

/**
 * When the wearer goes to bed at the end of a day: the moment behind every "at bed". The core says it (`CoreBedtime`), the same on both
 * phones: the one the wearer set for that night, else the usual one of the last 14 nights that were recorded, else 23:00.
 */
data class Bedtime(
    val epochSec: Long,
    val source: Source,
    /** Where it is from, to stand beside a figure at bedtime: `Planned bedtime`, `Usual bedtime, from 12 nights`, `23:00 assumed`. */
    val words: String,
) {
    enum class Source { Planned, Usual, Assumed }

    /** Null when nobody planned it and too few nights are known. */
    val known: Long? get() = epochSec.takeIf { source != Source.Assumed }

    companion object {
        /** What can be said while the core gives no answer, without the nights: the bedtime that was set, else 23:00, said as assumed. */
        fun withoutNights(day: LocalDate, zone: ZoneId, logged: Long?, planned: Long? = null): Bedtime {
            val window = BiologicalDayWindow.of(day, zone)
            (window.bedtimeOfDay(logged, zone) ?: window.bedtimeOfDay(planned, zone))?.let {
                return Bedtime(it, Source.Planned, GooseFormatter.bedtimeFrom(null))
            }
            val assumed = BiologicalDayWindow.assumedBedtime(day, zone)
            val time = GooseReadout(listOf(GooseReadoutPart(number = GooseFormatter.time(assumed, zone))))
            return Bedtime(assumed, Source.Assumed, GooseFormatter.assumed(time).text)
        }
    }
}
