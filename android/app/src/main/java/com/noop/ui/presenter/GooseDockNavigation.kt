package com.noop.ui.presenter

/** The root pages under the dock's four doors, one each (`KS-04`). Sleep is a pushed page from Today's Sleep row. */
typealias GooseTab = GooseDoor

/** The Journal tab's three pages. The segment is sticky: it stays put across tab switches, pushes and rotation. */
enum class JournalSegment(val label: String) {
    Doses("Doses"),
    Food("Food"),
    Behaviours("Behaviours"),
}

/**
 * Where the dock is: the root tab together with the Journal segment, as one value. A link, a door or a restore sets
 * both at once, so Food can never arrive as Doses (`M1` #22). [journalSegment] is the sticky segment on every tab.
 */
data class GooseDockDestination(
    val tab: GooseTab = GooseTab.Today,
    val journalSegment: JournalSegment = JournalSegment.Doses,
) {
    /** The same Journal segment under another [tab]. */
    fun onTab(tab: GooseTab): GooseDockDestination = copy(tab = tab)

    /** The saved form: `Journal/Food`. */
    fun encode(): String = "${tab.name}/${journalSegment.name}"

    companion object {
        fun journal(segment: JournalSegment) = GooseDockDestination(GooseTab.Journal, segment)

        /** Null unless both halves name a real tab and segment: a half-known value is never guessed. */
        fun decode(raw: String?): GooseDockDestination? {
            val parts = raw?.split('/') ?: return null
            if (parts.size != 2) return null
            val tab = GooseTab.entries.firstOrNull { it.name == parts[0] } ?: return null
            val segment = JournalSegment.entries.firstOrNull { it.name == parts[1] } ?: return null
            return GooseDockDestination(tab, segment)
        }
    }
}

/** What the dock's `+` opens, named for the page in view. */
enum class GooseDockCapture(val label: String) {
    Today("Log dose, meal or activity"),
    JournalDoses("Log dose"),
    JournalFood("Log meal"),
}

/**
 * The dock's contextual capture trigger (`KS-04`, Doop `goose-v03-playable` parity): emitted on all four root tabs
 * (Today, Journal, Trends, More). Strictly null under any pushed page, where no trigger is composed at all.
 * On `JournalSegment.Behaviours`, capture explicitly targets dose logging and never silently routes to meal logging.
 */
fun gooseDockCapture(destination: GooseDockDestination, hasPushedRoute: Boolean): GooseDockCapture? = when {
    hasPushedRoute -> null
    destination.tab == GooseTab.Journal -> when (destination.journalSegment) {
        JournalSegment.Doses -> GooseDockCapture.JournalDoses
        JournalSegment.Food -> GooseDockCapture.JournalFood
        JournalSegment.Behaviours -> GooseDockCapture.JournalDoses
    }
    else -> GooseDockCapture.Today
}

/**
 * The day each Journal page is on, as an epoch day the page itself reported. A page reports whenever it is in view,
 * so the entry for the segment in view is the day on that page's header; it is null until the page has first shown.
 */
data class JournalActiveDays(
    val doses: Long? = null,
    val food: Long? = null,
    val behaviours: Long? = null,
) {
    operator fun get(segment: JournalSegment): Long? = when (segment) {
        JournalSegment.Doses -> doses
        JournalSegment.Food -> food
        JournalSegment.Behaviours -> behaviours
    }

    fun with(segment: JournalSegment, epochDay: Long): JournalActiveDays = when (segment) {
        JournalSegment.Doses -> copy(doses = epochDay)
        JournalSegment.Food -> copy(food = epochDay)
        JournalSegment.Behaviours -> copy(behaviours = epochDay)
    }
}
