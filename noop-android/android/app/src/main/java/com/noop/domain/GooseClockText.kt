package com.noop.domain

import com.noop.biohack.format.GooseFormatter
import java.time.LocalTime
import java.time.ZoneId

/**
 * The one way a time of day is written: 24 hour, `21:07`, on every page, chart, widget and notification, whatever the
 * phone is set to. It has no setting and reads none. A new surface writes its times through here, or through
 * `GooseDateFormats`, which does.
 */
object GooseClockText {
    fun of(hour: Int, minute: Int): String = GooseFormatter.time(minutesAfterMidnight = hour * 60 + minute)

    fun of(time: LocalTime): String = of(time.hour, time.minute)

    fun of(epochSec: Long, zone: ZoneId): String = GooseFormatter.time(epochSec, zone)
}
