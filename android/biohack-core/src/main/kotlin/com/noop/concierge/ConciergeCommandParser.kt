package com.noop.concierge

import java.util.Locale

/**
 * Result of matching a single conversational command clause in [ConciergeCommandParser].
 */
data class ParsedCommandMatch(
    val command: ConciergeCommand,
    val summaryTitle: String,
    val impactSubtitle: String,
    val matchedClause: String,
)

/**
 * Pure, deterministic, 100% offline parser for conversational app commands:
 * - Phone Smart Alarm (`SetPhoneAlarm`): `"set alarm 6:30"`, `"wake me up at 7:15 am on weekdays with a 20 minute window"`, `"turn off alarm"`.
 * - Rest Mode (`SetRestMode`): `"I'm sick, freeze my baseline"`, `"rest mode on/off"`, `"pause baseline for 3 days"`.
 * - Travel Mode (`SetTravelMode`): `"turn on travel mode"`, `"travel mode off"`.
 *
 * Hard safety invariants:
 * - Pure Kotlin JVM only; holds zero store or BLE references.
 * - Alarm commands ALWAYS target Phone Smart Alarm, never strap BLE writes (`KEY_STRAP_SETTING_WRITES`).
 */
object ConciergeCommandParser {

    // Calendar.DAY_OF_WEEK constants mirrored as plain ints to avoid java.util.Calendar dependency surprises.
    const val SUNDAY = 1
    const val MONDAY = 2
    const val TUESDAY = 3
    const val WEDNESDAY = 4
    const val THURSDAY = 5
    const val FRIDAY = 6
    const val SATURDAY = 7

    val WEEKDAYS: Set<Int> = setOf(MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY)
    val WEEKENDS: Set<Int> = setOf(SATURDAY, SUNDAY)
    val ALL_DAYS: Set<Int> = setOf(SUNDAY, MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY, SATURDAY)

    private val DOTTED_MERIDIEM_REGEX = Regex("""(?<=\d|\s)([ap])\.m\.(?!\w)""", RegexOption.IGNORE_CASE)
    private val CLAUSE_SPLIT_REGEX = Regex(
        """(?:\r?\n|[,;]|(?<!\d)\.(?!\d)|(?<=\d)\.(?!\d)|(?<!\d)\.(?=\d)|\bthen\b|\band\b(?!\s+(?:sun(?:days?)?|mon(?:days?)?|tue(?:s(?:days?)?)?|wed(?:nesdays?)?|thu(?:rs(?:days?)?)?|fri(?:days?)?|sat(?:urdays?)?|weekends?|weekdays?)\b))""",
        RegexOption.IGNORE_CASE,
    )

    // Alarm patterns
    private val ALARM_CUE_REGEX = Regex(
        """\b(?:(?:smart\s+)?alarm|wake\s+me(?:\s+up)?|wake[\s-]?up)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ALARM_OFF_REGEX = Regex(
        """\b(?:turn\s+off|switch\s+off|disable|cancel|stop|delete|clear|remove|no)\b.*\balarm\b|\balarm\s+(?:off|disabled|cancelled|canceled)\b|\bturn\s+(?:my\s+)?alarm\s+off\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK_12H_REGEX = Regex(
        """\b(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLOCK_24H_COLON_REGEX = Regex("""\b(\d{1,2}):(\d{2})\b""")
    private val CLOCK_AT_HOUR_REGEX = Regex(
        """\b(?:at|for)\s+(\d{1,2})\b(?!\s*(?:min|mins|minutes?|days?|hours?|hrs?|mg|g|kcal|%|/))""",
        RegexOption.IGNORE_CASE,
    )
    private val ALARM_WINDOW_REGEX = Regex(
        """(?:(?:with\s+(?:a\s+)?)?(\d{1,2})\s*[-]?\s*(?:min|mins|minutes?|m)\s+window|\bwindow\s+(?:of\s+)?(\d{1,2})\s*(?:min|mins|minutes?|m)?\b)""",
        RegexOption.IGNORE_CASE,
    )

    // Weekday patterns
    private val WEEKDAYS_REGEX = Regex("""\b(?:weekdays?|mon(?:day)?\s*(?:to|through|-|–)\s*fri(?:day)?)\b""", RegexOption.IGNORE_CASE)
    private val WEEKENDS_REGEX = Regex("""\bweekends?\b""", RegexOption.IGNORE_CASE)
    private val EVERYDAY_REGEX = Regex("""\b(?:every\s*day|daily|all\s+week)\b""", RegexOption.IGNORE_CASE)
    private val DAY_NAME_PATTERNS: List<Pair<Regex, Int>> = listOf(
        Regex("""\bsun(?:days?)?\b""", RegexOption.IGNORE_CASE) to SUNDAY,
        Regex("""\bmon(?:days?)?\b""", RegexOption.IGNORE_CASE) to MONDAY,
        Regex("""\btue(?:s(?:days?)?)?\b""", RegexOption.IGNORE_CASE) to TUESDAY,
        Regex("""\bwed(?:nesdays?)?\b""", RegexOption.IGNORE_CASE) to WEDNESDAY,
        Regex("""\bthu(?:rs(?:days?)?)?\b""", RegexOption.IGNORE_CASE) to THURSDAY,
        Regex("""\bfri(?:days?)?\b""", RegexOption.IGNORE_CASE) to FRIDAY,
        Regex("""\bsat(?:urdays?)?\b""", RegexOption.IGNORE_CASE) to SATURDAY,
    )

    // Rest mode & baseline freeze patterns
    private val REST_MODE_CUE_REGEX = Regex(
        """\b(?:rest\s+mode|freeze\s+(?:my\s+)?baselines?|unfreeze\s+(?:my\s+)?baselines?|pause\s+(?:my\s+)?baselines?|resume\s+(?:my\s+)?baselines?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val REST_MODE_OFF_REGEX = Regex(
        """\b(?:turn\s+off|switch\s+off|disable|exit|stop|end|cancel|leave)\b.*\brest\s+mode\b|\brest\s+mode\s+(?:off|disabled)\b|\bturn\s+rest\s+mode\s+off\b|\b(?:unfreeze|resume)\s+(?:my\s+)?baselines?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FREEZE_BASELINE_REGEX = Regex(
        """\b(?:freeze|pause)\s+(?:my\s+)?baselines?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ILLNESS_CONTEXT_REGEX = Regex(
        """\b(?:sick|ill|illness|fever|flu|unwell|migraine|headache|sore\s+throat|covid|infection)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DURATION_DAYS_REGEX = Regex(
        """\b(?:for\s+)?(\d{1,2})\s+days?\b""",
        RegexOption.IGNORE_CASE,
    )

    // Travel mode patterns
    private val TRAVEL_MODE_CUE_REGEX = Regex("""\btravel\s+mode\b""", RegexOption.IGNORE_CASE)
    private val TRAVEL_MODE_OFF_REGEX = Regex(
        """\b(?:turn\s+off|switch\s+off|disable|exit|stop|end|cancel|leave)\b.*\btravel\s+mode\b|\btravel\s+mode\s+(?:off|disabled)\b|\bturn\s+travel\s+mode\s+off\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NO_FREEZE_REGEX = Regex(
        """\b(?:don['’]?t|do\s+not|without)\s+freez(?:e|ing)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Parses every recognized conversational command in [sentence] in appearance order. */
    fun parseAll(sentence: String): List<ParsedCommandMatch> {
        if (sentence.isBlank()) return emptyList()
        val clauses = splitClauses(sentence)
        val hasSentenceIllness = ILLNESS_CONTEXT_REGEX.containsMatchIn(sentence)
        val out = mutableListOf<ParsedCommandMatch>()
        var seenAlarm = false
        var seenRest = false
        var seenTravel = false

        for (clause in clauses) {
            if (!seenTravel) {
                val travelMatch = parseTravelModeClause(clause)
                if (travelMatch != null) {
                    out.add(travelMatch)
                    seenTravel = true
                    continue
                }
            }
            if (!seenRest) {
                val restMatch = parseRestModeClause(clause, hasSentenceIllness)
                if (restMatch != null) {
                    out.add(restMatch)
                    seenRest = true
                    continue
                }
            }
            if (!seenAlarm) {
                val alarmMatch = parseAlarmClause(clause)
                if (alarmMatch != null) {
                    out.add(alarmMatch)
                    seenAlarm = true
                    continue
                }
            }
        }
        return out
    }

    /** Convenience wrapper returning the first parsed command, or `null` if none matched. */
    fun parseFirst(sentence: String): ParsedCommandMatch? = parseAll(sentence).firstOrNull()

    /**
     * Returns only the non-command clauses of [sentence] joined by `", "` so downstream check-in
     * or meal parsers do not leak command phrases into `unmatchedClauses`.
     */
    fun stripCommandClauses(sentence: String): String {
        if (sentence.isBlank()) return ""
        val clauses = splitClauses(sentence)
        val hasSentenceIllness = ILLNESS_CONTEXT_REGEX.containsMatchIn(sentence)
        val kept = clauses.filter { clause ->
            parseTravelModeClause(clause) == null &&
                parseRestModeClause(clause, hasSentenceIllness) == null &&
                parseAlarmClause(clause) == null
        }
        return kept.joinToString(", ")
    }

    internal fun splitClauses(sentence: String): List<String> {
        val normalized = DOTTED_MERIDIEM_REGEX.replace(sentence) { m -> "${m.groupValues[1]}m" }
        return CLAUSE_SPLIT_REGEX.split(normalized)
            .map { it.trim().trimEnd('.', ',', ';') }
            .filter { it.isNotEmpty() }
    }

    private fun parseAlarmClause(clause: String): ParsedCommandMatch? {
        if (!ALARM_CUE_REGEX.containsMatchIn(clause)) return null

        if (ALARM_OFF_REGEX.containsMatchIn(clause)) {
            val cmd = ConciergeCommand.SetPhoneAlarm(enabled = false)
            return ParsedCommandMatch(
                command = cmd,
                summaryTitle = "Turn Off Phone Alarm",
                impactSubtitle = "Disarms Phone Smart Alarm only (strap BLE settings remain untouched).",
                matchedClause = clause,
            )
        }

        val targetMinutes = extractAlarmTimeMinutes(clause)
        val windowMinutes = extractAlarmWindowMinutes(clause)
        val weekdays = extractWeekdays(clause)
        // Require either a time, window, weekdays, or an explicit on/set/arm/enable verb.
        val hasExplicitOnVerb = Regex(
            """\b(?:set|arm|enable|turn\s+on|switch\s+on|wake\s+me)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(clause)
        if (targetMinutes == null && windowMinutes == null && weekdays == null && !hasExplicitOnVerb) {
            return null
        }

        val cmd = ConciergeCommand.SetPhoneAlarm(
            enabled = true,
            targetMinutes = targetMinutes,
            windowMinutes = windowMinutes,
            weekdays = weekdays,
        )
        val timeText = targetMinutes?.let(::formatMinutes) ?: "existing time"
        val details = buildList {
            add("Arms Phone Smart Alarm for $timeText")
            if (windowMinutes != null) add("${windowMinutes}m smart window")
            if (weekdays != null) add(formatWeekdays(weekdays))
            add("phone-only · 0 strap BLE writes")
        }
        return ParsedCommandMatch(
            command = cmd,
            summaryTitle = if (targetMinutes != null) "Set Phone Alarm · $timeText" else "Enable Phone Alarm",
            impactSubtitle = details.joinToString(" · "),
            matchedClause = clause,
        )
    }

    private fun parseRestModeClause(clause: String, hasSentenceIllness: Boolean): ParsedCommandMatch? {
        if (!REST_MODE_CUE_REGEX.containsMatchIn(clause)) return null

        if (REST_MODE_OFF_REGEX.containsMatchIn(clause)) {
            val cmd = ConciergeCommand.SetRestMode(enabled = false)
            return ParsedCommandMatch(
                command = cmd,
                summaryTitle = "Turn Off Rest Mode",
                impactSubtitle = "Closes active Rest Mode window and resumes personal baseline updates.",
                matchedClause = clause,
            )
        }

        val isFreezePhrase = FREEZE_BASELINE_REGEX.containsMatchIn(clause)
        val isClauseIllness = ILLNESS_CONTEXT_REGEX.containsMatchIn(clause)
        val reason = when {
            isClauseIllness || (isFreezePhrase && hasSentenceIllness) -> "illness"
            isFreezePhrase -> "freeze_baseline"
            else -> "recovery"
        }
        val durationDays = DURATION_DAYS_REGEX.find(clause)
            ?.groupValues?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it in 1..30 }

        val cmd = ConciergeCommand.SetRestMode(
            enabled = true,
            reason = reason,
            durationDays = durationDays,
        )
        val reasonLabel = when (reason) {
            "illness" -> "illness"
            "freeze_baseline" -> "baseline freeze"
            else -> "recovery"
        }
        val durationPart = durationDays?.let { " for $it day${if (it == 1) "" else "s"}" }.orEmpty()
        return ParsedCommandMatch(
            command = cmd,
            summaryTitle = "Enable Rest Mode",
            impactSubtitle = "Freezes personal HRV/RHR baselines ($reasonLabel$durationPart) and pauses illness alerts.",
            matchedClause = clause,
        )
    }

    private fun parseTravelModeClause(clause: String): ParsedCommandMatch? {
        if (!TRAVEL_MODE_CUE_REGEX.containsMatchIn(clause)) return null

        if (TRAVEL_MODE_OFF_REGEX.containsMatchIn(clause)) {
            val cmd = ConciergeCommand.SetTravelMode(enabled = false, freezeBaseline = false)
            return ParsedCommandMatch(
                command = cmd,
                summaryTitle = "Turn Off Travel Mode",
                impactSubtitle = "Clears Travel Mode preference and resumes normal local-timezone baseline tracking.",
                matchedClause = clause,
            )
        }

        val freeze = !NO_FREEZE_REGEX.containsMatchIn(clause)
        val cmd = ConciergeCommand.SetTravelMode(enabled = true, freezeBaseline = freeze)
        return ParsedCommandMatch(
            command = cmd,
            summaryTitle = "Enable Travel Mode",
            impactSubtitle = if (freeze) {
                "Enables Travel Mode and freezes personal baselines during timezone shift."
            } else {
                "Enables Travel Mode without freezing personal baselines."
            },
            matchedClause = clause,
        )
    }

    private fun extractAlarmTimeMinutes(clause: String): Int? {
        CLOCK_12H_REGEX.find(clause)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val isPm = m.groupValues[3].lowercase(Locale.US).startsWith("p")
            if (rawHour !in 1..12 || minute !in 0..59) return null
            val hour24 = when {
                isPm && rawHour < 12 -> rawHour + 12
                !isPm && rawHour == 12 -> 0
                else -> rawHour
            }
            return hour24 * 60 + minute
        }
        CLOCK_24H_COLON_REGEX.find(clause)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null
            return hour * 60 + minute
        }
        CLOCK_AT_HOUR_REGEX.find(clause)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return null
            if (hour !in 0..23) return null
            return hour * 60
        }
        return null
    }

    private fun extractAlarmWindowMinutes(clause: String): Int? {
        val m = ALARM_WINDOW_REGEX.find(clause) ?: return null
        val raw = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
        return raw.toIntOrNull()?.takeIf { it in 0..60 }
    }

    private fun extractWeekdays(clause: String): Set<Int>? {
        if (EVERYDAY_REGEX.containsMatchIn(clause)) return ALL_DAYS
        if (WEEKDAYS_REGEX.containsMatchIn(clause)) return WEEKDAYS
        if (WEEKENDS_REGEX.containsMatchIn(clause)) return WEEKENDS
        val explicit = LinkedHashSet<Int>()
        for ((rx, dayInt) in DAY_NAME_PATTERNS) {
            if (rx.containsMatchIn(clause)) explicit.add(dayInt)
        }
        return explicit.takeIf { it.isNotEmpty() }
    }

    fun formatMinutes(totalMinutes: Int): String {
        val clamped = totalMinutes.coerceIn(0, 1439)
        return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
    }

    private fun formatWeekdays(days: Set<Int>): String = when (days) {
        WEEKDAYS -> "Mon–Fri"
        WEEKENDS -> "Sat–Sun"
        ALL_DAYS -> "Every day"
        else -> {
            val names = mapOf(
                SUNDAY to "Sun",
                MONDAY to "Mon",
                TUESDAY to "Tue",
                WEDNESDAY to "Wed",
                THURSDAY to "Thu",
                FRIDAY to "Fri",
                SATURDAY to "Sat",
            )
            days.sorted().mapNotNull { names[it] }.joinToString(", ")
        }
    }
}
