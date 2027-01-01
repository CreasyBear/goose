package com.noop.core

import com.noop.biohack.Bedtime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

/** The core's one answer to when the wearer goes to bed at the end of a day (`sleep.bedtime`, Swift `GooseBedtime`). */
object CoreBedtime {
    /**
     * [logged] is the bedtime logged for [day] and [planned] the bed-by the sleep planner shows. The core reads the nights itself. Null
     * when it could not answer. Blocking: off the main thread only.
     */
    fun read(day: LocalDate, zone: ZoneId, logged: Long?, planned: Long?): Bedtime? = runCatching {
        val at = Instant.ofEpochSecond(logged ?: planned ?: day.atTime(23, 0).atZone(zone).toEpochSecond())
        val args = JSONObject().put("dayIso", day.toString()).put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(zone, at)))
        logged?.let { args.put("loggedEpochSec", it) }
        planned?.let { args.put("plannedEpochSec", it) }
        CoreRecord.askNow("sleep.bedtime", args)?.let(::parse)
    }.getOrNull()

    internal fun parse(json: JSONObject): Bedtime = Bedtime(
        epochSec = json.getLong("epochSec"),
        source = when (val source = json.getString("source")) {
            "planned" -> Bedtime.Source.Planned
            "usual" -> Bedtime.Source.Usual
            "assumed" -> Bedtime.Source.Assumed
            else -> error("unknown bedtime source $source")
        },
        words = json.getString("words"),
    )
}
