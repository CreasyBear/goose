package com.noop.ui.designsystem

/** What is left of the deleted design-system guard: `TrendsContractTest` still blanks its source with it. It goes with that use. */
internal object DesignSystemBoundary {
    /** Blanks `//` and block comments and string literals (templates included), keeping everything else in place. */
    fun blankCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            when {
                src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') i++
                src.startsWith("/*", i) -> { val end = src.indexOf("*/", i + 2); i = if (end < 0) src.length else end + 2 }
                src.startsWith("\"\"\"", i) -> { val end = src.indexOf("\"\"\"", i + 3); i = if (end < 0) src.length else end + 3; out.append("\"\"") }
                src[i] == '"' -> {
                    i++
                    while (i < src.length && src[i] != '"' && src[i] != '\n') { if (src[i] == '\\') i++; i++ }
                    i++
                    out.append("\"\"")
                }
                else -> { out.append(src[i]); i++ }
            }
        }
        return out.toString()
    }
}
