package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CsvFormatTest {

    @Test
    fun escapeCellLeavesPlainTextAndEmptyUnchanged() {
        assertEquals("", CsvFormat.escapeCell(""))
        assertEquals("plain", CsvFormat.escapeCell("plain"))
        assertEquals("123.45", CsvFormat.escapeCell("123.45"))
        assertEquals("-42", CsvFormat.escapeCell("-42"))
    }

    @Test
    fun escapeCellQuotesCommasQuotesAndNewlinesPerRfc4180() {
        assertEquals("\"a,b\"", CsvFormat.escapeCell("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", CsvFormat.escapeCell("say \"hi\""))
        assertEquals("\"line1\nline2\"", CsvFormat.escapeCell("line1\nline2"))
        assertEquals("\"line1\r\nline2\"", CsvFormat.escapeCell("line1\r\nline2"))
        assertEquals("\"\"\"a,b\"\"\n\"", CsvFormat.escapeCell("\"a,b\"\n"))
    }

    @Test
    fun escapeSpreadsheetCellHandlesNullEmptyAndFormulaPrefixes() {
        assertEquals("", CsvFormat.escapeSpreadsheetCell(null))
        assertEquals("", CsvFormat.escapeSpreadsheetCell(""))
        assertEquals("normal", CsvFormat.escapeSpreadsheetCell("normal"))
        assertEquals("'=SUM(A1:A2)", CsvFormat.escapeSpreadsheetCell("=SUM(A1:A2)"))
        assertEquals("'+1+2", CsvFormat.escapeSpreadsheetCell("+1+2"))
        assertEquals("'-5", CsvFormat.escapeSpreadsheetCell("-5"))
        assertEquals("'@cmd", CsvFormat.escapeSpreadsheetCell("@cmd"))
        assertEquals("'\tcell", CsvFormat.escapeSpreadsheetCell("\tcell"))
        assertEquals("\"'\rcell\"", CsvFormat.escapeSpreadsheetCell("\rcell"))
        assertEquals("\"'=A1,B1\"", CsvFormat.escapeSpreadsheetCell("=A1,B1"))
        assertEquals("\"'=say \"\"hi\"\"\"", CsvFormat.escapeSpreadsheetCell("=say \"hi\""))
    }
}
