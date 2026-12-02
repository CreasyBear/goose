package com.noop.core

/**
 * Canonical RFC-4180 CSV cell escaping helpers shared across `:app` exporters and research logs.
 */
object CsvFormat {

    /**
     * Escape a single CSV cell according to RFC-4180: values containing `,`, `"`, `\n`, or `\r`
     * are wrapped in double quotes with any embedded `"` doubled.
     */
    fun escapeCell(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    /**
     * Spreadsheet-safe CSV cell escaping for free-text fields: prefixes values starting with
     * spreadsheet formula trigger characters (`=`, `+`, `-`, `@`, `\t`, `\r`) with `'` before
     * applying RFC-4180 [escapeCell]. Null or empty inputs return `""`.
     */
    fun escapeSpreadsheetCell(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val safe = if (raw.first() in "=+-@\t\r") "'$raw" else raw
        return escapeCell(safe)
    }
}
