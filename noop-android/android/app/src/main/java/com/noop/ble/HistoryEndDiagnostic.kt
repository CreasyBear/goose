package com.noop.ble

import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoryMetadata
import com.noop.protocol.MetadataType

/** Ordinary logs contain structural fields only. Raw frames belong in the opt-in capture. */
internal class HistoryEndDiagnostic {
    private var previous: String? = null
    fun reset() { previous = null }

    fun inspect(frame: ByteArray, family: DeviceFamily): String? {
        if (!HistoryMetadata.isMetadata(frame, family)) return null
        val type = HistoryMetadata.rawType(frame, family)
        val subtype = HistoryMetadata.subtype(frame, family)
        if (subtype == MetadataType.HISTORY_START.rawValue || subtype == MetadataType.HISTORY_COMPLETE.rawValue) return null
        val check = Framing.verifyFrame(frame, family)
        val limit = Framing.payloadLimit(frame, family)
        val available = (limit - HistoryMetadata.tokenStart(family)).coerceAtLeast(0)
        val reason = when {
            !check.ok -> check.reason.name
            subtype != MetadataType.HISTORY_END.rawValue -> "unknown-subtype"
            available < if (family == DeviceFamily.WHOOP5) 4 else 8 -> "invalid-end-token"
            available < 8 -> "trim-only"
            available != 8 && !(family == DeviceFamily.WHOOP5 && available == 11) -> "unexpected-length"
            available > 8 -> "padded-token"
            else -> return null
        }
        val declared = check.length?.plus(if (family == DeviceFamily.WHOOP5) 8 else 4)
        val line = "Backfill: metadata rawType=$type subtype=$subtype declaredLen=$declared actualLen=${frame.size} " +
            "limit=$limit tokenBytes=$available integrity=${if (check.ok) "ok" else "rejected"} reason=$reason"
        if (previous == line) return null
        previous = line
        return line
    }
}
