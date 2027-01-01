package com.noop.biohack

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.journalNotRead
import com.noop.biohack.format.journalNotWritten
import com.noop.core.CoreBiohackException
import com.noop.data.ToolsAndMoreStore

/** What Goose itself says no to. [message] is whole sentences for the wearer, and nothing else is ever in it. */
open class SaidRefusal(words: String, cause: Throwable? = null) : IllegalStateException(words, cause)

/** `check`, for a reason that the wearer reads. */
internal inline fun sayUnless(isFine: Boolean, words: () -> String) {
    if (!isFine) throw SaidRefusal(words())
}

/** `checkNotNull`, for a reason that the wearer reads. */
internal inline fun <T : Any> T?.orSay(words: () -> String): T = this ?: throw SaidRefusal(words())

private fun causes(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(8)

/**
 * The words that this error carries for the wearer, or null: why the journal does not open, or what the core or Goose says no to.
 *
 * No page prints the `message` of an error. It can be the core's or SQLite's, and is for the log. These two functions and
 * [journalNotReadWords] are the way from an error of the journal to a page. A dose that the core refused has words of its own first
 * (`doseNotSaved`), from the caller that knows its vials.
 */
internal fun saidWhy(error: Throwable): String? = causes(error).firstNotNullOfOrNull {
    when (it) {
        is JournalShutException -> it.hold.message
        is CoreBiohackException -> it.hold?.message ?: it.said
        is SaidRefusal -> it.message
        else -> null
    }
}

/** Why the journal did not take a write. By then the file has been asked again ([BiohackStoreProvider.askTheFileAgain]). */
internal fun journalNotWrittenWords(
    error: Throwable,
    otherwise: String = GooseFormatter.journalNotWritten,
    busy: String = "The journal is busy. Try again.",
): String = saidWhy(error) ?: if (ToolsAndMoreStore.isSqliteBusyThrowable(error)) busy else otherwise

/** Why something could not be read from the journal, or null when it was not the journal that failed. */
internal fun journalNotReadWords(error: Throwable): String? =
    saidWhy(error) ?: GooseFormatter.journalNotRead.takeIf { causes(error).any { it is CoreBiohackException } }
