package com.noop.protocol

/**
 * Opcodes that must never be written to a strap, on any device family, whatever opt-in is on.
 *
 * Reboot (29) and power-cycle (32), the firmware-load family, BLE DFU / update mode, and the
 * data-erase or reset opcodes. The names live in [CommandNames]; this is the one list the send gate
 * ([com.noop.ble.WhoopBleClient.send]) and the sendable-set test both read, so adding a member to
 * [CommandNumber] that collides with it fails the build rather than reaching a strap.
 */
object CommandSendPolicy {
    val FORBIDDEN: Map<Int, String> = mapOf(
        25 to "FORCE_TRIM",
        29 to "REBOOT_STRAP",
        32 to "POWER_CYCLE_STRAP",
        33 to "SET_READ_POINTER",
        36 to "START_FIRMWARE_LOAD",
        37 to "LOAD_FIRMWARE_DATA",
        38 to "PROCESS_FIRMWARE_IMAGE",
        45 to "ENTER_BLE_DFU",
        83 to "VERIFY_FIRMWARE_IMAGE",
        99 to "RESET_FUEL_GAUGE",
        142 to "START_FIRMWARE_LOAD_NEW",
        143 to "LOAD_FIRMWARE_DATA_NEW",
        144 to "PROCESS_FIRMWARE_IMAGE_NEW",
        // No schema name is known for 155-159; they are named here only so logs say why they were refused.
        155 to "UNDOCUMENTED_155",
        156 to "UNDOCUMENTED_156",
        157 to "UNDOCUMENTED_157",
        158 to "UNDOCUMENTED_158",
        159 to "UNDOCUMENTED_159",
    )

    /** Writes that change what the strap stores: rename (77 4.0, 140 5/MG), SET_DEVICE_CONFIG (119), SET_CONFIG (120). */
    val PERSISTENT_SETTING_WRITES: Set<Int> = setOf(77, 119, 120, 140)

    fun isPersistentSettingWrite(rawOpcode: Int): Boolean = rawOpcode in PERSISTENT_SETTING_WRITES

    fun isForbidden(rawOpcode: Int): Boolean = rawOpcode in FORBIDDEN
}
