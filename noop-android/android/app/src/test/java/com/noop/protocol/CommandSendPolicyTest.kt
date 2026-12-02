package com.noop.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sendable set ([CommandNumber]) against the never-send list ([CommandSendPolicy.FORBIDDEN]).
 * A later addition of reboot (29), power-cycle (32), a firmware-load, DFU, erase or reset opcode fails here.
 */
class CommandSendPolicyTest {
    private val required = mapOf(
        29 to "REBOOT_STRAP",
        32 to "POWER_CYCLE_STRAP",
        33 to "SET_READ_POINTER",
        25 to "FORCE_TRIM",
        36 to "START_FIRMWARE_LOAD",
        37 to "LOAD_FIRMWARE_DATA",
        38 to "PROCESS_FIRMWARE_IMAGE",
        83 to "VERIFY_FIRMWARE_IMAGE",
        142 to "START_FIRMWARE_LOAD_NEW",
        143 to "LOAD_FIRMWARE_DATA_NEW",
        144 to "PROCESS_FIRMWARE_IMAGE_NEW",
        45 to "ENTER_BLE_DFU",
        99 to "RESET_FUEL_GAUGE",
        155 to "UNDOCUMENTED_155",
        156 to "UNDOCUMENTED_156",
        157 to "UNDOCUMENTED_157",
        158 to "UNDOCUMENTED_158",
        159 to "UNDOCUMENTED_159",
    )

    @Test
    fun forbiddenListCoversEveryRequiredOpcode() {
        assertEquals(required, CommandSendPolicy.FORBIDDEN)
        for ((raw, name) in required) {
            assertTrue(CommandSendPolicy.isForbidden(raw))
            CommandNames.byRaw[raw]?.let { assertEquals("opcode $raw must stay legible in logs", name, it) }
        }
    }

    @Test
    fun noSendableCommandIsForbidden() {
        val clashes = CommandNumber.entries.filter { CommandSendPolicy.isForbidden(it.rawValue) }
        assertTrue("sendable set contains forbidden opcodes: $clashes", clashes.isEmpty())
        for (raw in required.keys) assertFalse("opcode $raw sendable", CommandNumber.fromRaw(raw) != null)
    }

    @Test
    fun noSendableCommandIsNamedLikeAForbiddenFamily() {
        val bad = Regex("REBOOT|POWER_CYCLE|FIRMWARE|DFU|ERASE|WIPE|FORCE_TRIM|RESET_FUEL|UPDATE")
        val hits = CommandNumber.entries.filter { bad.containsMatchIn(it.name) }
        assertTrue("sendable set has forbidden-looking names: $hits", hits.isEmpty())
    }
}
