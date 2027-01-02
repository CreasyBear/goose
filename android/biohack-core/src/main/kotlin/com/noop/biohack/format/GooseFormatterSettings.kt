package com.noop.biohack.format

// What the rows of Settings and More say about themselves, where both phones have the row. The Swift twin is `GooseFormatterSettings.swift`, and
// the same table holds the two together. Each one here has to be imported by name.

/** Under Sounds. */
val GooseFormatter.quietOnSilent: String get() = "Quiet when the phone is on silent"

/** Under Vibration. */
val GooseFormatter.whatVibrates: String get() = "Rulers, charts and heartbeats"

/** Under Hide dose names: `On widgets, alerts and the lock screen`. [alerts] is false on a phone where Goose sends none. */
fun GooseFormatter.hidesDoseNames(alerts: Boolean): String =
    "On ${listed(listOfNotNull("widgets", "alerts".takeIf { alerts }, "the lock screen"))}"

/** Under App lock. */
val GooseFormatter.opensWithScreenLock: String get() = "Goose opens with your phone's screen lock"

/** On a phone without one. */
val GooseFormatter.needsScreenLock: String get() = "Needs a screen lock"

/** Under Data sources. */
val GooseFormatter.whereDaysComeFrom: String get() = "Where your days come from"

/** Under Diagnostics. */
val GooseFormatter.strapAndItsLogs: String get() = "The strap and its logs"

/** Under the switch for Apple Health or Health Connect, what goes there: `Recovery, sleep, workouts and logged meals`. */
fun GooseFormatter.savedThere(names: List<String>): String = capitalised(listed(names))

/**
 * And what is held back: `Not saved there: sleep and workouts. Apple Health does not allow it.` Without a name nothing goes:
 * `Nothing is saved there. Apple Health does not allow it.`
 */
fun GooseFormatter.notSavedThere(names: List<String>, store: String): String =
    "${if (names.isEmpty()) "Nothing is saved there" else "Not saved there: ${listed(names)}"}. $store does not allow it."

// The rows of More

/**
 * The strap on More: `Not connected, synced 20:40`. [synced] is the text of [GooseFormatter.synced], and null when there is no strap to
 * sync or nobody has looked up when it did.
 */
fun GooseFormatter.strapRow(state: String, synced: String?): String =
    if (synced == null) state else "$state, ${synced.replaceFirstChar { it.lowercase(java.util.Locale.ROOT) }}"

/** The planned time to wake, on the row Sleep planner: `Wake 07:00` */
fun GooseFormatter.wake(minutesAfterMidnight: Int): String = "Wake ${time(minutesAfterMidnight = minutesAfterMidnight)}"

/** `1 running`, `1 running, 1 starting later`, `None` */
fun GooseFormatter.trials(running: Int, startingLater: Int): String =
    listOf(running to "running", startingLater to "starting later").filter { it.first > 0 }
        .joinToString(", ") { "${count(it.first)} ${it.second}" }.ifEmpty { "None" }

/** `No crash logs`, `1 crash log` */
fun GooseFormatter.crashLogs(logs: Int): String = if (logs > 0) counted(logs, "crash log") else "No crash logs"

/** `Version 0.3.0` */
fun GooseFormatter.version(name: String): String = "Version $name"
