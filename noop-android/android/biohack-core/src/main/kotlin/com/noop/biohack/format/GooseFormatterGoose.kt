package com.noop.biohack.format

// What the goose says in the line under the dial: `copy-and-formats.md`, "What the goose says". The Swift twin is
// `GooseFormatterGoose.swift`, and the `gooseSays` rows of `Tools/parity_cases/format/goose_formatter.json` hold the two together.
//
// Nothing here decides how the goose is or which number goes with it. The twin does, and every number is one the page shows.

/** How the goose takes the day, with the number it names. Null is a number that nobody has. */
sealed interface GooseSays {
    /** One tap. */
    data object Honk : GooseSays
    data object NotWorn : GooseSays

    /** The heart rate while it is live, else the day's strain. */
    data class RunningHard(val bpm: Double?, val strain: Double?) : GooseSays

    /** [caffeine] is the text of `level`. */
    data class FullOfCaffeine(val caffeine: GooseReadout?) : GooseSays
    data class Asleep(val minutes: Double?, val restingBpm: Double?) : GooseSays
    data class Fed(val kcal: Double?) : GooseSays
    data class BreathingSlowly(val hrvMs: Double?) : GooseSays
    data class Other(val recovery: Double?, val hrvMs: Double?) : GooseSays
}

/** `Honk`, `142 bpm. Holding pace`, `Recovery 82%, HRV 91 ms`. */
fun GooseFormatter.gooseSays(what: GooseSays): String = when (what) {
    GooseSays.Honk -> "Honk"
    GooseSays.NotWorn -> "Not worn"
    is GooseSays.RunningHard ->
        if (what.bpm != null) "${heartRate(what.bpm).text}. Holding pace"
        else what.strain?.let { "Strain ${strain(it).text}. " }.orEmpty() + "Running hot"
    is GooseSays.FullOfCaffeine -> what.caffeine?.let { "Caffeine ${it.text} " }.orEmpty() + "Wide awake"
    is GooseSays.Asleep ->
        if (what.minutes != null) "${duration(what.minutes).text} asleep. Low gear"
        else what.restingBpm?.let { "${heartRate(it).text} at rest. " }.orEmpty() + "Low gear"
    is GooseSays.Fed -> what.kcal?.let { "${energy(it).text}. " }.orEmpty() + "Digesting"
    is GooseSays.BreathingSlowly -> what.hrvMs?.let { "HRV ${hrv(it).text}. " }.orEmpty() + "Floating"
    is GooseSays.Other -> listOfNotNull(
        what.recovery?.let { "Recovery ${percent(it).text}" },
        what.hrvMs?.let { "HRV ${hrv(it).text}" },
    ).ifEmpty { listOf("Honk. No score yet") }.joinToString(", ")
}
