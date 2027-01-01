package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgramZoneTest {
    /** It was read as UTC, and the next save wrote UTC as the program's own zone. */
    @Test fun aProgramWhoseZoneNobodySaidStaysBlank() {
        fun zone(said: String) = BiohackProgramCodec.decodeProgram(
            """{"id":"p","title":"Daily stack","kind":"STACK","startDayIso":"2026-12-01"$said}""",
        ).timezoneId
        assertEquals("", zone(""))
        assertEquals("", zone(""","timezoneId":null"""))
        assertEquals("Australia/Perth", zone(""","timezoneId":"Australia/Perth""""))
        val blank = BiohackProgramCodec.decodeProgram(BiohackProgramCodec.encodeProgram(PkProgram("p", "Daily stack", ProgramKind.STACK, "2026-12-01")))
        assertEquals("", blank.timezoneId)
    }
}
