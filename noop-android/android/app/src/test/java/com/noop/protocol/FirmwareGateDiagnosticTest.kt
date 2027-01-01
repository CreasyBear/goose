package com.noop.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the 5/MG firmware-gate diagnostic: the line for a hello whose body is not the decodable shape.
 * It is built only from the body length and [HelloDecoder]'s bounded window, so it cannot carry anything
 * from the identity blocks. (The Swift twin still reports a late window and the name end.)
 */
class FirmwareGateDiagnosticTest {

    @Test
    fun `reports the length it saw and the shape it expected`() {
        val line = firmwareGateDiagnostic(109, "01520300000080a44b6b00000000")
        assertTrue(line, line.contains("len=109"))
        assertTrue(line, line.contains("expected 107 or 111 bytes, revision 1 or 3"))
        assertTrue(line, line.endsWith("hex[0..<14]=01520300000080a44b6b00000000"))
    }

    @Test
    fun `a short body reports a short window and an empty body an empty one`() {
        assertTrue(firmwareGateDiagnostic(3, "010203").endsWith("hex[0..<3]=010203"))
        assertTrue(firmwareGateDiagnostic(0, "").endsWith("hex[0..<0]="))
    }

    @Test
    fun `built from the decoder's output it never carries identity bytes`() {
        val body = ByteArray(109).also { b ->
            b[0] = 1
            "5AM1234567".toByteArray().copyInto(b, 14)
            "SESSIONTOKEN".toByteArray().copyInto(b, 49)
            b[91] = 50
        }
        val hello = HelloDecoder.decode(body) as HelloDecoder.Hello.Unknown
        val line = firmwareGateDiagnostic(hello.length, hello.hexWindow)
        assertEquals(28, line.substringAfter("hex[0..<14]=").length)
        for (secret in listOf("5AM1234567", "SESSIONTOKEN")) {
            assertFalse(line.contains(secret))
            assertFalse(line.contains(secret.toByteArray().joinToString("") { "%02x".format(it) }))
        }
    }
}
