package com.noop.ui.twin

import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.TwinStateId
import kotlin.math.roundToInt

/**
 * The twin's one-line readout, the Kotlin twin of `GooseBiohack/Twin/TwinStateReadout.swift`. Every `SM-25` state
 * (`P0..P8`) and the four states the machine does not model (no data, calibrating, stale baseline, past day) has one
 * calm sentence of at most [MAX_LENGTH] characters and a spoken form for TalkBack. Pure and deterministic: the same
 * state and signals give the same two strings on both platforms, and neither string ever carries an enum name.
 *
 * @property text The compact line under the twin, for example `Calm baseline · HR 58 · Sleep 7h 42m`.
 * @property accessibilityLabel The same facts in full words.
 */
data class TwinStateReadout(val text: String, val accessibilityLabel: String) {

    /** Both strings pass every rule. */
    val isValid: Boolean
        get() = violations(text).isEmpty() && violations(accessibilityLabel, maxLength = null).isEmpty()

    /** The readings a readout may quote. A missing or implausible reading is left out, never guessed. */
    data class Signals(
        val heartRateBpm: Int? = null,
        val restingHrBpm: Int? = null,
        val sleepMinutes: Double? = null,
        val workoutZone: Int? = null,
        val caffeineActiveMg: Double? = null,
        val caffeineAtBedtimeMg: Double? = null,
        val lastMealKcal: Int? = null,
        val sailingTacks: Int? = null,
        val inSleepWindow: Boolean = false,
        val restModeActive: Boolean = false,
    ) {
        constructor(snap: GooseTwinSignalSnapshot) : this(
            heartRateBpm = snap.liveBpm,
            restingHrBpm = snap.restingHrBpm,
            sleepMinutes = snap.sleepMinutes,
            workoutZone = snap.activeWorkoutZone,
            caffeineActiveMg = snap.caffeineActiveNowMg,
            caffeineAtBedtimeMg = snap.caffeineAtBedtimeMg,
            lastMealKcal = snap.lastMealKcal,
            sailingTacks = snap.sailingTackCountToday,
            inSleepWindow = snap.inSleepWindow,
            restModeActive = snap.restModeActive,
        )
    }

    enum class Violation { EMPTY, TOO_LONG, ILLEGAL_CHARACTER, SNAKE_CASE, ENUM_TOKEN, BANNED_TERM, CHEERLEADING }

    companion object {
        const val MAX_LENGTH = 56

        /** The line for a live `SM-25` state. */
        fun live(state: TwinStateId, signals: Signals = Signals()): TwinStateReadout = when (state) {
            TwinStateId.OFF_WRIST -> compose(phrase("Strap off wrist", "The strap is off the wrist"), listOf(phrase("No live reading")))
            TwinStateId.Z4_Z5_SPRINT -> compose(phrase("Hard effort"), listOf(heartRate(signals.heartRateBpm), zone(signals.workoutZone)))
            TwinStateId.BREATHWORK_FLOAT -> compose(phrase("Breathwork"), listOf(heartRate(signals.heartRateBpm)))
            TwinStateId.SAILING_REGATTA -> compose(phrase("Sailing"), listOf(heartRate(signals.heartRateBpm), tacks(signals.sailingTacks)))
            TwinStateId.BATEMAN_WIRED_EYE -> compose(
                phrase("Caffeine near bedtime"),
                listOf(
                    caffeine(signals.caffeineAtBedtimeMg, "at bed", "of caffeine at bedtime")
                        ?: caffeine(signals.caffeineActiveMg, "active", "of caffeine active"),
                ),
            )
            TwinStateId.SLEEP_LOAF -> compose(
                when {
                    signals.inSleepWindow -> phrase("Sleep window", "In the sleep window")
                    signals.restModeActive -> phrase("Rest mode")
                    else -> phrase("Low recovery")
                },
                listOf(heartRate(signals.heartRateBpm)),
            )
            TwinStateId.POST_MEAL_PECK_GULP -> compose(phrase("After a meal"), listOf(kcal(signals.lastMealKcal), heartRate(signals.heartRateBpm)))
            TwinStateId.CAFFEINE_PEAK -> compose(
                phrase("Caffeine peak"),
                listOf(caffeine(signals.caffeineActiveMg, "active", "of caffeine active"), heartRate(signals.heartRateBpm)),
            )
            TwinStateId.IDLE_PERCH -> compose(phrase("Calm baseline"), listOf(heartRate(signals.heartRateBpm), sleep(signals.sleepMinutes)))
        }

        /** No night and no source yet. */
        val day0Empty: TwinStateReadout = compose(phrase("No data yet"), listOf(phrase("Connect a source", "Connect a source to begin")))

        /** Recovery is withheld while the baseline seeds: [night] valid nights of the [of] it needs. */
        fun calibrating(night: Int, of: Int): TwinStateReadout {
            val target = of.coerceIn(1, MAX_COUNT)
            return compose(phrase("Calibrating"), listOf(phrase("Night ${night.coerceIn(0, target)} of $target")))
        }

        /** The baseline has had no valid night for [nightsSinceUpdate] nights. */
        fun stale(nightsSinceUpdate: Int): TwinStateReadout {
            val n = nightsSinceUpdate.coerceIn(0, MAX_COUNT)
            return compose(
                phrase("Baseline stale", "The baseline is stale"),
                listOf(phrase("No valid night in $n nights", "No valid night in the last $n nights")),
            )
        }

        /** A day that is over: its resting heart rate and sleep, never a live reading. */
        fun pastDay(signals: Signals = Signals()): TwinStateReadout =
            compose(phrase("Past day"), listOf(restingHr(signals.restingHrBpm), sleep(signals.sleepMinutes)))

        /**
         * The head, then each fact that still fits in [MAX_LENGTH]; the first fact that does not fit ends the line,
         * and the spoken form says exactly what the line shows.
         */
        internal fun compose(head: Pair<String, String>, facts: List<Pair<String, String>?>): TwinStateReadout {
            var text = head.first
            val spoken = StringBuilder(head.second).append('.')
            for (fact in facts) {
                if (fact == null) continue
                val next = text + SEPARATOR + fact.first
                if (next.length > MAX_LENGTH) break
                text = next
                spoken.append(' ').append(fact.second).append('.')
            }
            return TwinStateReadout(text, spoken.toString())
        }

        /** A phrase as its compact text and its spoken form, which default to the same words. */
        internal fun phrase(text: String, spoken: String = text): Pair<String, String> = text to spoken

        /**
         * Every rule a readout string breaks, in [Violation] order. `maxLength = null` checks a spoken label, which
         * has no length limit.
         */
        fun violations(text: String, maxLength: Int? = MAX_LENGTH): List<Violation> {
            val lower = buildString(text.length) { text.forEach { append(asciiLower(it)) } }
            val found = mutableSetOf<Violation>()
            if (text.none { it != ' ' }) found += Violation.EMPTY
            if (maxLength != null && text.length > maxLength) found += Violation.TOO_LONG
            if (text.any { !isAllowed(it) && it != '_' && it != '!' }) found += Violation.ILLEGAL_CHARACTER
            if ('_' in text) found += Violation.SNAKE_CASE
            if (ENUM_NAMES.any { contains(lower, it, wholeWord = false) } || SPRITE_WORDS.any { contains(lower, it, wholeWord = true) }) {
                found += Violation.ENUM_TOKEN
            }
            if (contains(text, STRAP_CODENAME, wholeWord = true) || BANNED_TERMS.any { contains(lower, it, wholeWord = true) }) {
                found += Violation.BANNED_TERM
            }
            if ('!' in text || CHEER_WORDS.any { contains(lower, it, wholeWord = true) }) found += Violation.CHEERLEADING
            return Violation.entries.filter { it in found }
        }

        private const val SEPARATOR = " · "
        private const val MAX_COUNT = 999
        private const val PUNCTUATION = "&%.,:'/+-"

        /** The strap's codename, banned as an upper-case word; lower-case `mg` is milligrams and is allowed. */
        private const val STRAP_CODENAME = "MG"
        private val BANNED_TERMS = listOf("chrono", "last caf", "due right now", "spacetime seam", "micro oscilloscope")
        private val ENUM_NAMES = TwinStateId.entries.map { state ->
            buildString { state.name.forEach { if (it != '_') append(asciiLower(it)) } }
        }
        private val SPRITE_WORDS = listOf(
            "bateman", "wired eye", "loaf", "peck", "gulp", "perch", "regatta", "float", "honk", "waddle", "signpost", "z4", "z5",
        )
        private val CHEER_WORDS = listOf(
            "great", "awesome", "amazing", "nice", "well done", "good job", "keep it up", "keep going", "you got this", "crushing",
            "crushed", "nailed", "congrats", "congratulations", "proud", "yay", "woohoo", "tip",
        )

        private fun heartRate(bpm: Int?): Pair<String, String>? =
            if (bpm != null && bpm in 20..300) phrase("HR $bpm", "Heart rate $bpm beats per minute") else null

        private fun restingHr(bpm: Int?): Pair<String, String>? =
            if (bpm != null && bpm in 20..300) phrase("Resting HR $bpm", "Resting heart rate $bpm beats per minute") else null

        private fun sleep(minutes: Double?): Pair<String, String>? {
            if (minutes == null || !minutes.isFinite() || minutes < 0.5 || minutes > 2880.0) return null
            val total = minutes.roundToInt()
            val h = total / 60
            val m = total % 60
            return phrase("Sleep ${h}h ${m}m", "Sleep $h ${if (h == 1) "hour" else "hours"} $m ${if (m == 1) "minute" else "minutes"}")
        }

        private fun zone(zone: Int?): Pair<String, String>? = if (zone != null && zone in 1..5) phrase("Zone $zone") else null

        private fun tacks(count: Int?): Pair<String, String>? =
            if (count != null && count in 1..9999) phrase("$count ${if (count == 1) "tack" else "tacks"}") else null

        private fun kcal(kcal: Int?): Pair<String, String>? =
            if (kcal != null && kcal in 1..99_999) phrase("$kcal kcal", "$kcal kilocalories") else null

        private fun caffeine(mg: Double?, suffix: String, spokenSuffix: String): Pair<String, String>? {
            if (mg == null || !mg.isFinite() || mg < 0.5 || mg > 9999.0) return null
            val rounded = mg.roundToInt()
            return phrase("$rounded mg $suffix", "$rounded ${if (rounded == 1) "milligram" else "milligrams"} $spokenSuffix")
        }

        // Scanning uses UTF-16 units and ASCII-only case folding, as the Swift twin does, so no locale can change a verdict.

        private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') c + 32 else c

        private fun isAlphanumeric(c: Char): Boolean = c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z'

        private fun isAllowed(c: Char): Boolean = isAlphanumeric(c) || c == ' ' || c == '·' || c in PUNCTUATION

        private fun contains(haystack: String, needle: String, wholeWord: Boolean): Boolean {
            if (needle.isEmpty()) return false
            var start = haystack.indexOf(needle)
            while (start >= 0) {
                if (!wholeWord) return true
                val end = start + needle.length
                val openBefore = start == 0 || !isAlphanumeric(haystack[start - 1])
                val openAfter = end == haystack.length || !isAlphanumeric(haystack[end])
                if (openBefore && openAfter) return true
                start = haystack.indexOf(needle, start + 1)
            }
            return false
        }
    }
}
