package com.noop.ble

/** Foreground ground-truth diagnostics. Kept separate from [LiveState] so production UI/state stays clean. */
data class GroundTruthImuStatus(
    val sessionId: String? = null,
    val requested: Boolean = false,
    val packets: Long = 0,
    val bytes: Long = 0,
    val lastPacketAtMs: Long? = null,
    val note: String = "Not started",
)
