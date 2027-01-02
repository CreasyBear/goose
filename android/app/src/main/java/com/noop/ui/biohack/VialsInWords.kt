package com.noop.ui.biohack

import com.noop.ui.journal.JournalPage

/** The vials of [vials] with something left to use: in date and not empty. The core does not say here which are closed. */
internal fun drawableVials(vials: List<JournalPage.VialLine>): List<JournalPage.VialLine> =
    vials.filter { "Expired" !in it.flags && "Empty" !in it.flags }

/**
 * The vials with something left, as a title and a line under it. One is named, with what is left in it. With several the
 * title counts them and the line names each, so none stands for the others. Null when there is none.
 */
internal fun vialsInWords(vials: List<JournalPage.VialLine>): Pair<String, String>? {
    val usable = drawableVials(vials)
    fun left(v: JournalPage.VialLine) = v.dosesLeft ?: v.remaining
    return when (usable.size) {
        0 -> null
        1 -> usable[0].title to listOfNotNull(left(usable[0]), usable[0].runsOut).joinToString(" · ")
        else -> "${usable.size} vials" to usable.joinToString(", ") { "${it.title}: ${left(it)}" }
    }
}
