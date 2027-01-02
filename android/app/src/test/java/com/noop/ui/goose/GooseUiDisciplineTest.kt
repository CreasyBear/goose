package com.noop.ui.goose

// What is left of the deleted design-system guard: the recorded counts `GooseTokenBoundaryTest` still reads. It goes with that test.

internal typealias GooseBudgets = Map<String, Map<String, Int>>

private fun readGooseBudget(text: String): GooseBudgets {
    val lines = text.trimEnd().lines()
    val columns = lines.first().split('\t').drop(1)
    return lines.drop(1).associate { line ->
        val values = line.split('\t')
        require(values.size == columns.size + 1) { "Malformed Goose budget: $line" }
        values.first() to columns.zip(values.drop(1).map(String::toInt)).toMap()
    }
}

internal fun currentGooseBudget(): GooseBudgets {
    val resource = requireNotNull(GooseTokenBoundaryTest::class.java.getResource("/goose-ui-discipline.tsv"))
    return readGooseBudget(resource.readText())
}
