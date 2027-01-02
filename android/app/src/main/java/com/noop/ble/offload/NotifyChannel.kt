package com.noop.ble.offload

import com.noop.core.StrapFrameOrigin
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoryMetadata
import com.noop.protocol.PacketType
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

/**
 * BLE notification characteristic provenance for inbound WHOOP frames.
 * Only enum names are ever exported in telemetry — never raw UUID strings, MACs, or payloads.
 */
internal enum class NotifyChannel {
    W4_CMD_03,
    W4_EVENT_04,
    W4_DATA_05,
    W5_CMD_03,
    W5_EVENT_04,
    W5_DATA_05,
    W5_AUX_07,
    OTHER,
    UNKNOWN,
    ;

    /** Exact wire integer code for `StrapFrameOrigin` / Swift `FrameOrigin`. */
    val originCode: Int
        get() = when (this) {
            W4_DATA_05, W5_DATA_05 -> StrapFrameOrigin.DATA_CHANNEL
            W4_EVENT_04, W5_EVENT_04 -> StrapFrameOrigin.EVENT_CHANNEL
            W4_CMD_03, W5_CMD_03 -> StrapFrameOrigin.COMMAND_CHANNEL
            W5_AUX_07 -> StrapFrameOrigin.AUX_CHANNEL
            OTHER, UNKNOWN -> StrapFrameOrigin.UNKNOWN
        }

    companion object {
        private val W4_CMD_UUID: UUID = UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6")
        private val W4_EVENT_UUID: UUID = UUID.fromString("61080004-8d6d-82b8-614a-1c8cb0f8dcc6")
        private val W4_DATA_UUID: UUID = UUID.fromString("61080005-8d6d-82b8-614a-1c8cb0f8dcc6")
        private val W5_CMD_UUID: UUID = UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a")
        private val W5_EVENT_UUID: UUID = UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a")
        private val W5_DATA_UUID: UUID = UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a")
        private val W5_AUX_UUID: UUID = UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a")

        fun fromUuid(uuid: UUID?): NotifyChannel = when (uuid) {
            null -> UNKNOWN
            W4_CMD_UUID -> W4_CMD_03
            W4_EVENT_UUID -> W4_EVENT_04
            W4_DATA_UUID -> W4_DATA_05
            W5_CMD_UUID -> W5_CMD_03
            W5_EVENT_UUID -> W5_EVENT_04
            W5_DATA_UUID -> W5_DATA_05
            W5_AUX_UUID -> W5_AUX_07
            else -> OTHER
        }
    }
}

/** Sync lifecycle phase in which a type-48 EVENT frame was observed. */
internal enum class EventObservePhase {
    OUTSIDE_SYNC,
    PRE_START,
    IN_BLOCK,
    POST_END,
}

/**
 * Strictly redacted structural channel telemetry for history blocks and type-48 events.
 *
 * Privacy contract: NEVER emits raw packet bytes/hex, END trim tokens, SHA-256 digests, serials,
 * MACs, device IDs, personal names, biometric values, or absolute unix timestamps.
 * Exports ONLY structural counts, [NotifyChannel] enum names, numeric raw packet types and event
 * kind IDs, relative age buckets, and in-memory cross-attempt boolean equality flags.
 */
internal object HistoryChannelTelemetry {
    private const val OVER_HOUR_SECONDS = 3_600L
    private val FIRMWARE_VERSION_REGEX = Regex("^[0-9]{1,3}(\\.[0-9]{1,4}){1,4}(-[A-Za-z0-9.]{1,16})?$")

    data class ParsedEventMeta(
        val intact: Boolean,
        val kind: Int?,
        val eventUnix: Long?,
    )

    data class ObservedBlockEvent(
        val position: Int,
        val channel: NotifyChannel,
        val kind: Int,
        val eventUnix: Long?,
        val frameSha256: String,
    )

    data class EventFingerprint(
        val position: Int,
        val channel: NotifyChannel,
        val kind: Int,
        val frameSha256: String,
    )

    /** In-memory-only structural fingerprint of a device's first block in an attempt; never persisted or logged. */
    class FirstBlockFingerprint(
        val endIdentitySha256: ByteArray?,
        val tokenSha256: ByteArray?,
        val recordAnchorSha256Set: Set<String>,
        val orderedEvents: List<EventFingerprint>,
    )

    data class CrossAttemptComparison(
        val comparedToPrevAttempt: Boolean,
        val sameEndIdentity: Boolean,
        val sameToken: Boolean,
        val sameRecordAnchors: Boolean,
        val sameEventBytesAndPositions: Boolean,
        val newEventsComparedToPrev: List<Pair<Int, NotifyChannel>>,
    )

    fun sanitizeFirmware(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (FIRMWARE_VERSION_REGEX.matches(trimmed)) trimmed else "unknown"
    }

    fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Key(bytes: ByteArray): String =
        java.util.Base64.getEncoder().encodeToString(sha256Bytes(bytes))

    fun parseEventMeta(frame: ByteArray, family: DeviceFamily): ParsedEventMeta {
        val verified = Framing.verifyFrame(frame, family).ok
        if (!verified) return ParsedEventMeta(intact = false, kind = null, eventUnix = null)
        val limit = Framing.payloadLimit(frame, family)
        val kindOffset = if (family == DeviceFamily.WHOOP5) 10 else 6
        val unixOffset = if (family == DeviceFamily.WHOOP5) 12 else 8
        val kind = if (kindOffset < limit) frame[kindOffset].toInt() and 0xFF else null
        val eventUnix = if (unixOffset + 4 <= limit) {
            readU32Le(frame, unixOffset).takeIf { it in 1L..0xFFFF_FFFEL }
        } else null
        return ParsedEventMeta(intact = true, kind = kind, eventUnix = eventUnix)
    }

    fun parseRecord47Unix(frame: ByteArray, family: DeviceFamily): Long? {
        if (HistoryMetadata.rawType(frame, family) != PacketType.HISTORICAL_DATA.rawValue) return null
        if (!Framing.verifyFrame(frame, family).ok) return null
        val limit = Framing.payloadLimit(frame, family)
        val unixOffset = if (family == DeviceFamily.WHOOP5) 15 else 11
        if (unixOffset + 4 > limit) return null
        return readU32Le(frame, unixOffset).takeIf { it in 1L..0xFFFF_FFFEL }
    }

    fun ageBucketVsStrapObservation(eventUnix: Long?, strapNowSec: Long?): String {
        if (eventUnix == null || strapNowSec == null) return "noClock"
        return bucketAbsoluteDelta(abs(strapNowSec - eventUnix))
    }

    fun ageBucketVsStrapBlock(eventUnix: Long?, strapNowSec: Long?): String {
        if (eventUnix == null) return "noEventClock"
        if (strapNowSec == null) return "noStrapClock"
        return bucketAbsoluteDelta(abs(strapNowSec - eventUnix))
    }

    fun ageBucketVsRecord47(eventUnix: Long?, newestRecord47Unix: Long?): String {
        if (eventUnix == null) return "noEventClock"
        if (newestRecord47Unix == null) return "noRecordClock"
        val delta = eventUnix - newestRecord47Unix
        return when {
            delta <= 0L -> "<=0s"
            delta <= 60L -> "1s..60s"
            delta <= OVER_HOUR_SECONDS -> "61s..3600s"
            else -> ">3600s"
        }
    }

    fun isOverHourExcluded(eventUnix: Long?, newestRecord47Unix: Long?): Boolean =
        eventUnix != null && newestRecord47Unix != null && eventUnix > newestRecord47Unix + OVER_HOUR_SECONDS

    fun formatEventObservation(
        phase: EventObservePhase,
        channel: NotifyChannel,
        frame: ByteArray,
        family: DeviceFamily,
        strapNowSec: Long?,
    ): String {
        val meta = parseEventMeta(frame, family)
        val age = ageBucketVsStrapObservation(meta.eventUnix, strapNowSec)
        return "Backfill: channel-event phase=${phase.name} channel=${channel.name} " +
            "kind=${meta.kind ?: -1} intact=${meta.intact} ageVsStrap=$age"
    }

    fun compareFirstBlocks(
        previous: FirstBlockFingerprint?,
        current: FirstBlockFingerprint,
    ): CrossAttemptComparison {
        if (previous == null) {
            return CrossAttemptComparison(
                comparedToPrevAttempt = false,
                sameEndIdentity = false,
                sameToken = false,
                sameRecordAnchors = false,
                sameEventBytesAndPositions = false,
                newEventsComparedToPrev = emptyList(),
            )
        }
        val sameEndIdentity = previous.endIdentitySha256 != null &&
            current.endIdentitySha256 != null &&
            previous.endIdentitySha256.contentEquals(current.endIdentitySha256)
        val sameToken = previous.tokenSha256 != null &&
            current.tokenSha256 != null &&
            previous.tokenSha256.contentEquals(current.tokenSha256)
        val sameRecordAnchors = previous.recordAnchorSha256Set.isNotEmpty() &&
            previous.recordAnchorSha256Set == current.recordAnchorSha256Set
        val sameEventBytesAndPositions = previous.orderedEvents.size == current.orderedEvents.size &&
            previous.orderedEvents.zip(current.orderedEvents).all { (a, b) ->
                a.position == b.position && a.frameSha256 == b.frameSha256
            }
        val prevHashes = previous.orderedEvents.mapTo(HashSet()) { it.frameSha256 }
        val newEvents = current.orderedEvents
            .filter { it.frameSha256 !in prevHashes }
            .map { it.kind to it.channel }
        return CrossAttemptComparison(
            comparedToPrevAttempt = true,
            sameEndIdentity = sameEndIdentity,
            sameToken = sameToken,
            sameRecordAnchors = sameRecordAnchors,
            sameEventBytesAndPositions = sameEventBytesAndPositions,
            newEventsComparedToPrev = newEvents,
        )
    }

    fun formatBlockSummary(
        family: DeviceFamily,
        firmware: String?,
        blockIndex: Int,
        endSeq: Int,
        isFirstEnd: Boolean,
        repeatedEnd: Boolean,
        channelTypeCounts: Map<NotifyChannel, Map<Int, Int>>,
        declared: Long?,
        distinctTotal: Int,
        intactNonEvent: Long,
        intactEvents: Int,
        overHourExcludedEvents: Int,
        crossChannelDuplicateEvents: Int,
        broken: Int,
        hasLost: Boolean,
        ackSent: Boolean,
        distinctEvents: List<ObservedBlockEvent>,
        newestRecord47Unix: Long?,
        strapNowSec: Long?,
        comparison: CrossAttemptComparison,
    ): String {
        val familyTag = if (family == DeviceFamily.WHOOP5) "whoop5" else "whoop4"
        val fw = sanitizeFirmware(firmware)
        val channelsText = channelTypeCounts.entries
            .sortedBy { it.key.name }
            .joinToString(separator = ",", prefix = "{", postfix = "}") { (ch, counts) ->
                val byType = counts.entries
                    .sortedBy { it.key }
                    .joinToString(separator = ",", prefix = "{", postfix = "}") { (rawType, count) ->
                        "$rawType=$count"
                    }
                "${ch.name}:$byType"
            }
        val eventsText = distinctEvents.joinToString(separator = ",", prefix = "[", postfix = "]") { ev ->
            val vsRec = ageBucketVsRecord47(ev.eventUnix, newestRecord47Unix)
            val vsStrap = ageBucketVsStrapBlock(ev.eventUnix, strapNowSec)
            "kind=${ev.kind}@${ev.channel.name}#pos=${ev.position}/vsRec47=$vsRec/vsStrap=$vsStrap"
        }
        val newEventsText = comparison.newEventsComparedToPrev
            .joinToString(separator = ",", prefix = "[", postfix = "]") { (kind, ch) ->
                "$kind@${ch.name}"
            }
        return "Backfill: channel-block family=$familyTag firmware=$fw blockIndex=$blockIndex " +
            "endSeq=$endSeq isFirstEnd=$isFirstEnd repeatedEnd=$repeatedEnd " +
            "channels=$channelsText declared=${declared ?: "none"} " +
            "distinctTotal=$distinctTotal intactNonEvent=$intactNonEvent intactEvents=$intactEvents " +
            "overHourExcludedEvents=$overHourExcludedEvents " +
            "crossChannelDuplicateEvents=$crossChannelDuplicateEvents " +
            "broken=$broken hasLost=$hasLost ackSent=$ackSent " +
            "events=$eventsText " +
            "comparedToPrevAttempt=${comparison.comparedToPrevAttempt} " +
            "sameEndIdentity=${comparison.sameEndIdentity} " +
            "sameToken=${comparison.sameToken} " +
            "sameRecordAnchors=${comparison.sameRecordAnchors} " +
            "sameEventBytesAndPositions=${comparison.sameEventBytesAndPositions} " +
            "newEventsComparedToPrev=${comparison.newEventsComparedToPrev.size} " +
            "newEvents=$newEventsText"
    }

    private fun bucketAbsoluteDelta(deltaSec: Long): String = when {
        deltaSec <= 10L -> "<=10s"
        deltaSec <= 60L -> "11s..60s"
        deltaSec <= OVER_HOUR_SECONDS -> "61s..3600s"
        else -> ">3600s"
    }

    private fun readU32Le(frame: ByteArray, offset: Int): Long =
        (0..3).sumOf { (frame[offset + it].toLong() and 0xFFL) shl (it * 8) }
}
