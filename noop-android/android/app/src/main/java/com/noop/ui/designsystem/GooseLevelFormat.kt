package com.noop.ui.designsystem

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.floor
import kotlin.math.log10

/**
 * The one PK level formatter, in the design system so a plot's own reading (the callout and TalkBack) can print a
 * level by it without calling a feature package. Every feature prints a level through it too: `JournalFormat.level`
 * is this function, unchanged in behaviour. Its iPhone twin is `GooseFormat.level`; one shared table pins both
 * (`JournalContractTest.theLevelFormatterPrintsTheSameStringsAsTheiPhone`,
 * `JournalContractTests.theLevelFormatterPrintsTheSameStringsAsAndroid`).
 */
object GooseLevelFormat {
    /** What [level] prints for a level too small to show at four decimals: never `0`, because it is not zero. */
    const val BELOW_PRINTABLE_LEVEL = "<0.0001"

    /**
     * One PK level in its compound's own unit, as **both phones** print it.
     *
     * The owner's rule is that a measurement is never hidden, and the deck's old "one decimal under 10" rule hid
     * every one it could not fit: an alcohol level of 0.016 g/dL printed `0.0` and lost its meter, on both phones
     * and for every body. So:
     *  - **10 and above**: no decimals (`41`), because a tenth of 41 mg is noise.
     *  - **1 to under 10**: one decimal (`9.4`), the deck's long-standing look for a milligram.
     *  - **above 0 and under 1**: enough decimals for **two significant figures**, at most four, trailing zeros
     *    dropped (`0.5`, `0.96`, `0.016`) — so a BAC reads as a BAC instead of as nothing.
     *  - **exactly 0** (or not finite, or negative): `0`.
     *  - **positive but under 0.00005**, which four decimals would round to zero: [BELOW_PRINTABLE_LEVEL], the one
     *    string that says "smaller than this surface can print" without claiming the level is gone.
     *
     * Both phones round the **exact binary value** half to even ([exact]), which is what the iPhone's `%.*f` does, so
     * a near-tie prints one string on both (`9.95` is `9.9`, `0.995` is `0.99`, `12.5` is `12`). Java's `Formatter`
     * rounds the digits of `Double.toString` half up instead, and would have printed `10.0`, `1` and `13`. The digits
     * are always ASCII with a `.` point, whatever the device's language (`toPlainString`).
     */
    fun level(value: Double): String {
        if (!value.isFinite() || value <= 0.0) return "0"
        if (value >= 10.0) return exact(value, 0)
        if (value >= 1.0) return exact(value, 1)
        // `floor(log10(v))` is the exponent of the first significant digit: 0.016 -> -2, so two figures need 3 places.
        val decimals = (1 - floor(log10(value)).toInt()).coerceIn(2, 4)
        val text = trimmed(exact(value, decimals))
        return if (text.all { it == '0' || it == '.' }) BELOW_PRINTABLE_LEVEL else text
    }

    /**
     * [level] as a lane's reading formatter ([CompositeLaneSpec.valueFormat]). One instance for the life of the
     * process, so a lane that carries it still equals the same lane built again (the plot keys its geometry on the
     * spec's equality).
     */
    val reading: (Double) -> String = ::level

    /**
     * A plotted number that is not a level (a share of a peak), as the iPhone's plot prints a lane with no formatter
     * of its own (`CorePlotTrace.defaultValueFormat`: none to two fraction digits, half to even, POSIX digits): `56.34`,
     * `9.4`, `100`. A plot whose lane the iPhone prints that way passes [plotReading], so the two phones print one
     * number.
     */
    fun plotNumber(value: Double): String {
        if (!value.isFinite()) return "0"
        val text = trimmed(exact(value, 2))
        return if (text == "-0") "0" else text
    }

    /** [plotNumber] as a lane's reading formatter, one instance for the process (see [reading]). */
    val plotReading: (Double) -> String = ::plotNumber

    /** [value] to [digits] decimals, rounded from its exact binary value half to even, as C's `%.*f` rounds it. */
    internal fun exact(value: Double, digits: Int): String =
        BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()

    private fun trimmed(text: String): String = if ('.' in text) text.trimEnd('0').trimEnd('.') else text
}
