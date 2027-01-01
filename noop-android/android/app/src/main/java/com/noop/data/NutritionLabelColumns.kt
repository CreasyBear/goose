package com.noop.data

import java.util.Locale

/**
 * Australian and New Zealand labels print a "per serve" column before "per 100 g". The core's label reader takes the
 * first number of each row as per 100 g, so on such a label it files a serve's numbers as 100 g of the food. Here the
 * per serve numbers are taken out of the recognised text before the core reads it, and every other label is passed on
 * untouched.
 *
 * A row that does not hold both columns cannot be told apart, so its value is left out and the form stays blank for it:
 * a blank is typed in, a wrong number is saved. Remove this when `NutritionLabelParser` reads the column headings.
 */
internal fun labelPer100Column(lines: List<String>): List<String> {
    val text = lines.joinToString(" ").lowercase(Locale.ROOT)
    val perServe = PER_SERVE.find(text)?.range?.first ?: return lines
    val per100 = PER_100.find(text)?.range?.first ?: return lines
    if (per100 < perServe) return lines

    val rows = lines.map { line ->
        val plain = line.replace(PERCENT, " ")
        val lower = plain.lowercase(Locale.ROOT)
        val heading = PER_SERVE.containsMatchIn(lower) || PER_100.containsMatchIn(lower)
        when {
            heading -> LabelRow.Other(line)
            NUTRIENT.containsMatchIn(lower) -> LabelRow.Named(plain, QUANTITY.findAll(plain).map { it.range.first }.toList())
            NUMBERS_ONLY.matches(lower) && lower.any(Char::isDigit) -> LabelRow.Numbers(plain, QUANTITY.findAll(plain).map { it.range.first }.toList())
            else -> LabelRow.Other(line)
        }
    }
    // Names and numbers read as two separate columns are paired in order, so one unusable row would shift all the rest.
    val numbersUsable = rows.filterIsInstance<LabelRow.Numbers>().all { it.starts.size % 2 == 0 }
    return rows.map { row ->
        when (row) {
            is LabelRow.Other -> row.line
            is LabelRow.Numbers -> if (numbersUsable) row.line.substring(row.starts[row.starts.size / 2]) else ""
            is LabelRow.Named -> when {
                row.starts.isEmpty() -> row.line
                row.starts.size % 2 == 0 -> row.line.substring(0, row.starts.first()) + row.line.substring(row.starts[row.starts.size / 2])
                else -> row.line.substring(0, row.starts.first())
            }
        }
    }
}

private sealed interface LabelRow {
    data class Other(val line: String) : LabelRow
    data class Named(val line: String, val starts: List<Int>) : LabelRow
    data class Numbers(val line: String, val starts: List<Int>) : LabelRow
}

private val PER_SERVE = Regex("""\b(?:per|pro|je)\s+(?:serve|serving|portion)\b""")
private val PER_100 = Regex("""(?:\b(?:per|pro|je)\s+|/\s*)100\s*(?:g|ml)\b""")
private val PERCENT = Regex("""\d+(?:[.,]\d+)?\s*%""")
private val QUANTITY = Regex("""\d+(?:[.,]\d+)?""")
private val NUMBERS_ONLY = Regex("""(?:[\d\s.,<>~()/-]|kj|kcal|cal|mg|µg|ug|g|ml)+""")
private val NUTRIENT = Regex(
    """\b(?:energy|protein|fat|saturated|monounsaturated|polyunsaturated|trans|carbohydrates?|carbs|sugars?|fibre|fiber|sodium|salt|calories|""" +
        """brennwert|energie|eiwei(?:ß|ss)|fett|kohlenhydrate?|zucker|ballaststoffe|salz|natrium)\b""",
)
