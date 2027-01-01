package com.noop.biohack.format

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToLong

// The one owner of what a number on the Profile page may be, how it is read, and how it is kept. The Swift twin is
// `GooseBodyNumber.swift`, and the table of `GooseFormatter` holds the two together. Titles, field names and button words never
// change, so the page has them.

/** A number of the body that the user types. */
enum class GooseBodyNumber {
    Weight, Height, HeartRate;

    /** In kg, cm or bpm. */
    val limits: ClosedFloatingPointRange<Double>
        get() = when (this) {
            Weight -> 30.0..250.0
            Height -> 120.0..230.0
            HeartRate -> 100.0..230.0
        }

    /** The unit of each field: `kg`, or `ft` and `in`. */
    fun fields(units: GooseBodyUnits): List<String> = when (this) {
        Weight -> if (units == GooseBodyUnits.Metric) listOf("kg") else listOf("lb")
        Height -> if (units == GooseBodyUnits.Metric) listOf("cm") else listOf("ft", "in")
        HeartRate -> listOf("bpm")
    }

    // ---- What the user types ----

    /**
     * What was typed in the fields, or the sentence that says how to put it right. It asks for a number at all, then for less than
     * 12 inches, then for the limits, and last for the digits.
     */
    fun read(typed: List<String>, units: GooseBodyUnits): GooseBodyEntry = check(typed, units).first

    /** The field that the sentence of [read] stands under: 1 for the inches, else 0. Out of the limits it is the first field. */
    fun wrongField(typed: List<String>, units: GooseBodyUnits): Int = check(typed, units).second

    private fun check(typed: List<String>, units: GooseBodyUnits): Pair<GooseBodyEntry, Int> {
        val digits = mutableListOf<String>()
        for (index in fields(units).indices) {
            val text = typed.getOrElse(index) { "" }
            // Feet alone are whole feet.
            digits += digitsOf(if (index > 0 && text.trim().isEmpty()) "0" else text)
                ?: return GooseBodyEntry.Refused(GooseFormatter.enter(this, units)) to index
        }
        if (digits.size > 1 && digits[1].toDouble() >= 12) return GooseBodyEntry.Refused("Enter less than 12 inches") to 1
        val body = GooseBodyValue(this, digits, units)
        if (body.value !in limits) return GooseBodyEntry.Refused(GooseFormatter.enter(this, units)) to 0
        for ((index, most) in decimals(units).withIndex()) {
            if (decimalCount(digits[index]) <= most) continue
            val sentence = if (most == 0) "Enter a whole number" else if (most == 1) "Enter one decimal at most" else "Enter two decimals at most"
            return GooseBodyEntry.Refused(sentence) to index
        }
        return GooseBodyEntry.Typed(body) to 0
    }

    /**
     * The digits of a typed number, `60.25` for ` 060,250 `: a comma is a decimal point, and no zero is kept that says nothing. Null
     * when it is not a number.
     */
    private fun digitsOf(text: String): String? {
        val pieces = text.trim().replace(',', '.').split('.')
        if (pieces.size > 2 || pieces.all { it.isEmpty() } || !pieces.all { piece -> piece.all { it in '0'..'9' } }) return null
        val whole = pieces[0].trimStart('0')
        val fraction = if (pieces.size == 2) pieces[1].trimEnd('0') else ""
        return whole.ifEmpty { "0" } + if (fraction.isEmpty()) "" else ".$fraction"
    }

    private fun decimalCount(digits: String): Int = if ('.' in digits) digits.length - digits.indexOf('.') - 1 else 0

    /** The decimals each field may have. */
    private fun decimals(units: GooseBodyUnits): List<Int> =
        if (this == Height && units == GooseBodyUnits.Imperial) listOf(0, typedDecimals) else listOf(typedDecimals)

    /** The decimals a typed number may have, of inches and not of feet. */
    internal val typedDecimals: Int
        get() = when (this) {
            Weight -> 2
            Height -> 1
            HeartRate -> 0
        }

    // ---- What a phone keeps ----

    /**
     * What a phone kept: [value], the one number the core takes, and [typed], the `typedText` that stood beside it when it was typed.
     * The text counts only while it gives exactly that number. Whatever wrote another number since, such as a restore or Health
     * Connect, needs to know of no text: that number then stands alone. Null with no number.
     */
    fun kept(typed: String?, value: Double?): GooseBodyValue? {
        if (value == null) return null
        return typed?.let { parsed(it) }?.takeIf { it.value == value } ?: GooseBodyValue(this, value)
    }

    /** `127.89 lb`, `5 ft 10.5 in`. Null for a text that is not a number a field takes. */
    private fun parsed(text: String): GooseBodyValue? {
        val words = text.split(' ').filter { it.isNotEmpty() }
        for (units in GooseBodyUnits.entries) {
            val names = fields(units)
            if (words.size != names.size * 2 || !names.indices.all { words[it * 2 + 1] == names[it] }) continue
            val entry = read(names.indices.map { words[it * 2] }, units)
            if (entry is GooseBodyEntry.Typed) return entry.body
        }
        return null
    }

    // ---- From one unit to the other ----

    /** A stored number in [units]. A height in feet is in inches. */
    internal fun size(value: Double, units: GooseBodyUnits): Double {
        if (units == GooseBodyUnits.Metric) return value
        return when (this) {
            Weight -> value * POUNDS_PER_KILOGRAM
            Height -> value / CENTIMETRES_PER_INCH
            HeartRate -> value
        }
    }

    /** The other way round. */
    internal fun value(size: Double, units: GooseBodyUnits): Double {
        if (units == GooseBodyUnits.Metric) return size
        return when (this) {
            Weight -> size / POUNDS_PER_KILOGRAM
            Height -> size * CENTIMETRES_PER_INCH
            HeartRate -> size
        }
    }

    internal companion object {
        const val POUNDS_PER_KILOGRAM = 2.20462
        const val CENTIMETRES_PER_INCH = 2.54
    }
}

/**
 * A number of the body: what the user typed, its digits and its unit, or a number alone that another build or another source stored.
 * Nothing here guesses the unit.
 *
 * [value] is what the core takes: kg, cm or bpm. Of a typed number it is worked out from its digits, so it is the same on both phones.
 */
class GooseBodyValue private constructor(val number: GooseBodyNumber, val value: Double, private val typed: Typed?) {

    /** The digits of each field and their unit. */
    private data class Typed(val digits: List<String>, val units: GooseBodyUnits)

    /** A number alone. */
    constructor(number: GooseBodyNumber, value: Double) : this(number, value, null)

    internal constructor(number: GooseBodyNumber, digits: List<String>, units: GooseBodyUnits) : this(
        number,
        digits.map { it.toDouble() }.let { number.value(if (it.size > 1) it[0] * 12 + it[1] else it[0], units) },
        Typed(digits, units),
    )

    /** What a phone keeps beside the number: `127.89 lb`, `175.5 cm`, `5 ft 10.5 in`. Null for a number alone. */
    val typedText: String?
        get() = typed?.let { (digits, units) -> digits.zip(number.fields(units)) { digit, unit -> "$digit $unit" }.joinToString(" ") }

    /**
     * The digits of each field in [units], with no comma: what the fields open with, and what `GooseFormatter.body` shows. In the
     * unit it was typed in they are the digits that were typed. In the other they are rounded: a weight to one decimal, a height to a
     * whole centimetre or inch. A number alone keeps two decimals of a weight and one of a height when it stands on them, to within
     * 0.0001, and is rounded the same way when it does not. Empty when it is no size at all.
     */
    fun digits(units: GooseBodyUnits): List<String> {
        if (typed != null && typed.units == units) return typed.digits
        val size = number.size(value, units)
        if (!(value >= 0) || !size.isFinite()) return number.fields(units).map { "" }
        val most = number.typedDecimals
        val nearest = GooseFormatter.fixed(size, most).toDouble()
        val isExact = typed == null && abs(size - nearest) <= 0.0001
        val shown = GooseFormatter.trimmed(GooseFormatter.fixed(size, if (isExact) most else maxOf(0, most - 1)))
        if (number.fields(units).size == 1) return listOf(shown)
        // The inches are rounded before they are split, so 71.96 in is 6 ft.
        val tenths = (shown.toDouble() * 10).roundToLong()
        val rest = tenths % 120
        return listOf("${tenths / 120}", if (rest % 10 == 0L) "${rest / 10}" else "${rest / 10}.${rest % 10}")
    }

    override fun equals(other: Any?): Boolean =
        other is GooseBodyValue && number == other.number && value == other.value && typed == other.typed

    override fun hashCode(): Int = 31 * (31 * number.hashCode() + value.hashCode()) + typed.hashCode()
}

/** What the fields came to: the number, or the line under the field. */
sealed interface GooseBodyEntry {
    data class Typed(val body: GooseBodyValue) : GooseBodyEntry
    data class Refused(val sentence: String) : GooseBodyEntry
}

object GooseAge {
    /** The ages the scores can be worked out for. */
    val allowed: IntRange = 13..100

    /** Whole years between two days. A birthday still to come this year does not count. */
    fun years(from: LocalDate, to: LocalDate): Int {
        val isToCome = to.monthValue < from.monthValue || (to.monthValue == from.monthValue && to.dayOfMonth < from.dayOfMonth)
        return to.year - from.year - if (isToCome) 1 else 0
    }
}
