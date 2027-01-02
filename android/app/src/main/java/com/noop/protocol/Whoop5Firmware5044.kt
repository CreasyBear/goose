package com.noop.protocol

/** A 36-byte WHOOP 5/MG Live Steps packet from the opt-in 0xA0 stream. */
data class Whoop5LiveSteps(
    val packetCounter: Long,
    val unixTime: Long,
    val headerWord: Int,
    val stepCount: Int,
    val status: Int,
) {
    companion object {
        fun decode(frame: ByteArray): Whoop5LiveSteps? {
            if (frame.size != 36 || frame.u8(8, 32) != PacketType.LIVE_STEPS.rawValue ||
                !Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok
            ) return null
            return decodeVerified(frame)
        }

        internal fun decodeVerified(frame: ByteArray): Whoop5LiveSteps = Whoop5LiveSteps(
            packetCounter = checkNotNull(frame.u32(10, 32)),
            unixTime = checkNotNull(frame.u32(14, 32)),
            headerWord = checkNotNull(frame.u16(18, 32)),
            stepCount = checkNotNull(frame.u16(20, 32)),
            status = checkNotNull(frame.u8(22, 32)),
        )
    }
}

/** The mapped header of the 188-byte v22 historical record. Its sensor bytes still go to the raw archive. */
data class Whoop5R22Header(
    val recordIndex: Long,
    val unix: Long,
    val headWordC: Int,
    val rawSensorBlob: List<Int>,
) {
    companion object {
        const val HISTORICAL_VERSION = 22

        fun decode(frame: ByteArray): Whoop5R22Header? {
            val limit = 184
            if (frame.size != 188 || frame.u8(8, limit) != PacketType.HISTORICAL_DATA.rawValue ||
                frame.u8(9, limit) != HISTORICAL_VERSION || !Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok
            ) return null
            return Whoop5R22Header(
                recordIndex = checkNotNull(frame.u32(11, limit)),
                unix = checkNotNull(frame.u32(15, limit)),
                headWordC = checkNotNull(frame.u16(19, limit)),
                rawSensorBlob = (21 until limit).map { frame[it].toInt() and 0xFF },
            )
        }
    }
}

/** Optional fw 50.44 event header words. The declared body length is reported as observed on wire. */
data class Whoop5EventHeader(val eventCounter: Int?, val eventBodyLen: Int?) {
    companion object {
        fun decode(frame: ByteArray): Whoop5EventHeader? {
            if (!Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok ||
                frame.u8(8, frame.size - 4) != PacketType.EVENT.rawValue
            ) return null
            val limit = frame.size - 4
            return Whoop5EventHeader(frame.u16(16, limit), frame.u16(18, limit))
        }
    }
}
