package com.noop.domain

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** A date has one kind of digits. A language that writes Latin ones already is not touched. */
class LatinDigitsTest {
    @Test fun onlyALanguageWithDigitsOfItsOwnIsChanged() {
        for (tag in listOf("en-US", "de", "pt-PT", "zh")) Locale.forLanguageTag(tag).let { assertSame(it, AppLanguagePrefs.withLatinDigits(it)) }
        val persian = AppLanguagePrefs.withLatinDigits(Locale.forLanguageTag("fa-IR"))
        assertEquals("fa", persian.language)
        assertEquals("12", String.format(persian, "%d", 12))
    }
}
