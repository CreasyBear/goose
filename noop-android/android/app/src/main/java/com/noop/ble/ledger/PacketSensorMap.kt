package com.noop.ble.ledger

import com.noop.protocol.PacketStreamKey
import com.noop.protocol.PacketType
import com.noop.protocol.PuffinPacketType
import java.util.Locale

/** Where an outer packet type stands against issue #100's inventory. */
enum class PacketClass {
    /** One of #100's seven listed types. */
    INVENTORY,
    /** A type this protocol names that #100 does not list (command responses, history, puffin types). */
    NAMED,
    /** A verified frame whose type byte nothing in this build names. */
    UNKNOWN;

    val tag: String get() = name.lowercase(Locale.US)
}

/** What kind of traffic a type or stream carries. A label for grouping, not a measurement claim. */
enum class SensorDomain {
    HEART, RAW, MOTION, EVENT, HISTORY, CONTROL, DIAGNOSTIC, ECG, VITALS, OPTICAL, UNKNOWN;

    val tag: String get() = name.lowercase(Locale.US)
}

/** How much this repository can say about a payload. Never a claim about the firmware. */
enum class PacketEvidence {
    /** The map points to field decoding, not just an observed wire name. */
    DECODED,
    /** Named by the protocol or by a revision byte alone, without checking the payload's shape. */
    NAMED,
    /** A structural match, or an unclassified revision under a known carrier. */
    SHAPE,
    /** Nothing is known beyond the byte. */
    UNKNOWN;

    val tag: String get() = name.lowercase(Locale.US)
}

data class PacketDescriptor(
    val type: Int,
    val name: String,
    val packetClass: PacketClass,
    val domain: SensorDomain,
    val evidence: PacketEvidence,
)

data class StreamDescriptor(
    val key: PacketStreamKey,
    val name: String,
    val domain: SensorDomain,
    val evidence: PacketEvidence,
)

/**
 * The fixed table behind the packet inventory (#100): raw outer type byte to name, class, domain and
 * evidence tier, plus the 5/MG record revisions seen under types 43 and 47.
 *
 * Names are the wire enum's own ([PacketType]); 38 and 56 keep their own rows instead of the aliases the
 * decoder uses. No unit, rate, scale, lead or clinical term appears here.
 */
object PacketSensorMap {
    const val UNKNOWN_NAME = "UNKNOWN"

    /** Issue #100's seven types, in display order. */
    val INVENTORY_TYPES: List<Int> = listOf(40, 43, 48, 49, 50, 51, 52)

    private fun row(type: PacketType, cls: PacketClass, domain: SensorDomain, evidence: PacketEvidence) =
        type.rawValue to PacketDescriptor(type.rawValue, type.name, cls, domain, evidence)

    private val TYPES: Map<Int, PacketDescriptor> = mapOf(
        // Evidence follows Framing's field decoders and the core's separate type-47 decoder.
        row(PacketType.REALTIME_DATA, PacketClass.INVENTORY, SensorDomain.HEART, PacketEvidence.DECODED),
        row(PacketType.LIVE_STEPS, PacketClass.NAMED, SensorDomain.MOTION, PacketEvidence.DECODED),
        row(PacketType.REALTIME_RAW_DATA, PacketClass.INVENTORY, SensorDomain.RAW, PacketEvidence.NAMED),
        row(PacketType.EVENT, PacketClass.INVENTORY, SensorDomain.EVENT, PacketEvidence.DECODED),
        row(PacketType.METADATA, PacketClass.INVENTORY, SensorDomain.HISTORY, PacketEvidence.DECODED),
        row(PacketType.CONSOLE_LOGS, PacketClass.INVENTORY, SensorDomain.DIAGNOSTIC, PacketEvidence.DECODED),
        row(PacketType.REALTIME_IMU_DATA_STREAM, PacketClass.INVENTORY, SensorDomain.MOTION, PacketEvidence.NAMED),
        row(PacketType.HISTORICAL_IMU_DATA_STREAM, PacketClass.INVENTORY, SensorDomain.MOTION, PacketEvidence.NAMED),
        row(PacketType.COMMAND, PacketClass.NAMED, SensorDomain.CONTROL, PacketEvidence.NAMED),
        row(PacketType.COMMAND_RESPONSE, PacketClass.NAMED, SensorDomain.CONTROL, PacketEvidence.DECODED),
        row(PacketType.PUFFIN_COMMAND, PacketClass.NAMED, SensorDomain.CONTROL, PacketEvidence.NAMED),
        row(PacketType.PUFFIN_COMMAND_RESPONSE, PacketClass.NAMED, SensorDomain.CONTROL, PacketEvidence.DECODED),
        row(PacketType.HISTORICAL_DATA, PacketClass.NAMED, SensorDomain.HISTORY, PacketEvidence.DECODED),
        row(PacketType.RELATIVE_PUFFIN_EVENTS, PacketClass.NAMED, SensorDomain.EVENT, PacketEvidence.NAMED),
        row(PacketType.PUFFIN_EVENTS_FROM_STRAP, PacketClass.NAMED, SensorDomain.EVENT, PacketEvidence.NAMED),
        row(PacketType.RELATIVE_BATTERY_PACK_CONSOLE_LOGS, PacketClass.NAMED, SensorDomain.DIAGNOSTIC, PacketEvidence.NAMED),
        row(PacketType.PUFFIN_METADATA, PacketClass.NAMED, SensorDomain.HISTORY, PacketEvidence.DECODED),
    )

    init {
        check(PuffinPacketType.PUFFIN_COMMAND_RESPONSE in TYPES && PuffinPacketType.PUFFIN_METADATA in TYPES)
    }

    /** Every type this build names: the seven inventory types and the nine other protocol types. */
    val KNOWN_TYPES: Set<Int> get() = TYPES.keys

    fun describe(type: Int): PacketDescriptor = TYPES[type]
        ?: PacketDescriptor(type, UNKNOWN_NAME, PacketClass.UNKNOWN, SensorDomain.UNKNOWN, PacketEvidence.UNKNOWN)

    fun classOf(type: Int): PacketClass = TYPES[type]?.packetClass ?: PacketClass.UNKNOWN

    private const val RAW = 43
    private const val STORED = 47

    /**
     * R16/R17 passed structural bounds. R18/R20/R21/R26 match a named historical revision by its
     * discriminator alone: a decoder exists elsewhere, but this observation proves no payload shape.
     */
    fun describeStream(key: PacketStreamKey): StreamDescriptor {
        val name = "R${key.rev}"
        val (domain, evidence) = when {
            key.rev == 17 && (key.type == RAW || key.type == STORED) -> SensorDomain.ECG to PacketEvidence.SHAPE
            key.type == STORED && key.rev == 16 -> SensorDomain.ECG to PacketEvidence.SHAPE
            key.type == STORED && key.rev == 18 -> SensorDomain.VITALS to PacketEvidence.NAMED
            key.type == STORED && key.rev == 20 -> SensorDomain.OPTICAL to PacketEvidence.NAMED
            key.type == STORED && key.rev == 21 -> SensorDomain.MOTION to PacketEvidence.NAMED
            key.type == STORED && key.rev == 26 -> SensorDomain.OPTICAL to PacketEvidence.NAMED
            key.type == STORED -> SensorDomain.HISTORY to PacketEvidence.SHAPE
            key.type == RAW -> SensorDomain.RAW to PacketEvidence.SHAPE
            else -> SensorDomain.UNKNOWN to PacketEvidence.SHAPE
        }
        return StreamDescriptor(key, name, domain, evidence)
    }
}
