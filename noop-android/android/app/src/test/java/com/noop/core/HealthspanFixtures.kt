package com.noop.core

/**
 * Synthetic core answers in the exact shapes `CoreAgeLess.swift` and `CoreRhythmAge.swift` encode (Swift omits a nil
 * optional). No personal data: every value is invented.
 */
object HealthspanFixtures {
    private fun measure(c: String, value: Double?, years: Double?, target: Double, pos: Double?, tpos: Double,
                        rising: Boolean?, better: Boolean?): String = buildString {
        append("""{"component":"$c","target":$target,"low":0,"high":100,"targetPosition":$tpos""")
        if (value != null) append(""","value":$value""")
        if (years != null) append(""","years":$years""")
        if (pos != null) append(""","position":$pos""")
        if (rising != null) append(""","trendRising":$rising""")
        if (better != null) append(""","trendBetter":$better""")
        append("}")
    }

    private val DOMAINS = """[
        {"domain":"sleep","years":-0.9,"measures":[
            ${measure("sleepDuration", 7.6, -0.7, 8.0, 0.7, 0.8, true, true)},
            ${measure("sleepConsistency", 81.0, -0.2, 90.0, 0.6, 0.85, null, null)}]},
        {"domain":"activity","years":-1.5,"measures":[
            ${measure("dailySteps", 9400.0, -0.6, 10000.0, 0.62, 0.7, true, true)},
            ${measure("zone13", 150.0, -0.5, 300.0, 0.4, 0.6, false, false)},
            ${measure("zone45", 30.0, -0.2, 75.0, 0.3, 0.5, null, null)},
            ${measure("strength", 40.0, -0.2, 60.0, 0.5, 0.7, null, null)}]},
        {"domain":"fitness","years":-0.5,"measures":[
            ${measure("vo2max", 44.5, -0.3, 48.0, 0.55, 0.7, true, true)},
            ${measure("restingHR", 55.0, -0.1, 52.0, 0.4, 0.3, false, true)},
            ${measure("leanMass", null, null, 80.0, null, 0.6, null, null)}]}
    ]"""

    private val WEEK_NO_PACE = """{"day":"2026-11-29","provisional":false,"coveredDays":182,"age":41.4,"actualAge":44.0,
        "delta":-2.6,"narrative":"youngerSteady","levers":[],"domains":$DOMAINS}"""

    private val WEEK_PROVISIONAL = """{"day":"2026-12-06","provisional":true,"coveredDays":120,"age":41.2,"actualAge":44.0,
        "delta":-2.8,"pace":0.82,"paceClass":"slowing","projectedAge":41.61,"narrative":"youngerSteady","helper":"sleepDuration",
        "lever":"restingHR","levers":[{"component":"restingHR","current":55,"next":52,"years":-0.4},
        {"component":"dailySteps","current":9400,"next":10400,"years":-0.15}],"leversYears":-0.62,"domains":$DOMAINS}"""

    /** Two weeks, oldest first: a full window without a pace yet, then a provisional week with pace and levers. */
    val AGELESS = """{"today":"2026-12-08","weeks":[$WEEK_NO_PACE,$WEEK_PROVISIONAL]}"""

    /** Only the week without a pace. */
    val AGELESS_NO_PACE = """{"today":"2026-12-08","weeks":[$WEEK_NO_PACE]}"""

    /**
     * Built from the pace (DESIGN-SPEC-R5 §5.3): 26 weekly ages ending Sun 6 Dec rising 0.82 y a year, with a
     * zero-sum ±0.03 y wiggle and one week the core could not price (the 13th) left out; actual age rises 1 y a year.
     */
    val AGELESS_26W: String = run {
        val end = java.time.LocalDate.of(2026, 12, 6)
        val wiggle = listOf(0.03, -0.03, -0.03, 0.03)
        val weeks = (0 until 26).filter { it != 13 }.map { k ->
            val n = 25 - k
            val age = if (n == 0) 41.2 else 41.2 - 0.82 * n / 52 + wiggle[k % 4]
            val actual = 43.0 - n / 52.0
            val tail = if (n == 0) ""","projectedAge":41.61,"domains":$DOMAINS""" else ""","domains":[]"""
            """{"day":"${end.minusWeeks(n.toLong())}","provisional":false,"coveredDays":168,"age":$age,"actualAge":$actual,""" +
                """"delta":${age - actual},"pace":0.82,"paceClass":"slowing","narrative":"youngerSteady","levers":[]$tail}"""
        }
        """{"today":"2026-12-08","weeks":[${weeks.joinToString(",")}]}"""
    }

    val AGELESS_BUILDING = """{"today":"2026-12-08","weeks":[],"gapNights":12,"gapMissingMask":5}"""

    private val HOURLY = (0 until 24).joinToString(",", "[", "]") { h -> if (h == 3) "null" else "${10 + h}.5" }
    private val TYPICAL = (0 until 24).joinToString(",", "[", "]") { h -> "${8 + h}.0" }

    val RHYTHM_READING = """{"state":"reading","day":"2026-12-07","advance":1.2,"sdYears":3.1,"hourly":$HOURLY,
        "typical":$TYPICAL,"movementLevel":1,"contrastLevel":2,"busiestStart":17,
        "daySentence":"You moved most in the early evening.","lever":"A walk before noon would lift your morning.",
        "history":[{"day":"2026-12-06","advance":1.4},{"day":"2026-12-07","advance":1.2}]}"""

    val RHYTHM_COLLECTING = """{"state":"collecting","collectedHours":10.5,"hourly":[],"typical":$TYPICAL,"history":[]}"""
}
