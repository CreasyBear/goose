package com.noop.protocol

/** Receive-side envelope only. Recognition never grants permission to acknowledge an END. */
internal object HistoryMetadata {
    private fun typeIndex(family: DeviceFamily) = if (family == DeviceFamily.WHOOP5) 8 else 4

    fun rawType(frame: ByteArray, family: DeviceFamily) =
        frame.getOrNull(typeIndex(family))?.toInt()?.and(255)

    fun isMetadata(frame: ByteArray, family: DeviceFamily): Boolean {
        val type = rawType(frame, family)
        return type == PacketType.METADATA.rawValue ||
            (family == DeviceFamily.WHOOP5 && type == PuffinPacketType.PUFFIN_METADATA)
    }

    fun subtype(frame: ByteArray, family: DeviceFamily, limit: Int = Framing.payloadLimit(frame, family)): Int? {
        if (!isMetadata(frame, family)) return null
        val index = typeIndex(family) + 2
        return if (index < limit) frame[index].toInt() and 255 else null
    }

    fun isEnd(frame: ByteArray, family: DeviceFamily) =
        subtype(frame, family) == MetadataType.HISTORY_END.rawValue

    fun isComplete(frame: ByteArray, family: DeviceFamily) =
        subtype(frame, family) == MetadataType.HISTORY_COMPLETE.rawValue && Framing.verifyFrame(frame, family).ok

    /** Called only for a verified END. Type aliases, transport sequence and checksums are immaterial. */
    fun endBody(frame: ByteArray, family: DeviceFamily): String =
        frame.copyOfRange(typeIndex(family) + 2, Framing.payloadLimit(frame, family)).toHexLower()

    fun tokenStart(family: DeviceFamily) = if (family == DeviceFamily.WHOOP5) 21 else 17
}
