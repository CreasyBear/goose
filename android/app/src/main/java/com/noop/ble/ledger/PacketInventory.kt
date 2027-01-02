package com.noop.ble.ledger

import com.noop.protocol.PacketStreamKey
import java.util.TreeMap

/**
 * One counter: how many verified frames, and the phone receipt time of the first and the last.
 * Times are projected from the link's start by a monotonic clock, so they are neither the strap's clock
 * nor affected by a wall-clock step.
 */
data class PacketSeen(val count: Long, val firstSeenMs: Long, val lastSeenMs: Long) {
    internal val valid: Boolean get() = count >= 1L && firstSeenMs in 0L..lastSeenMs

    internal fun merge(other: PacketSeen): PacketSeen = PacketSeen(
        count = saturatingAdd(count, other.count),
        firstSeenMs = minOf(firstSeenMs, other.firstSeenMs),
        lastSeenMs = maxOf(lastSeenMs, other.lastSeenMs),
    )
}

internal fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

/**
 * What one link carried (#100): verified frames by raw outer packet-type byte and any observed inner
 * stream tag. Holds integers only: no payload byte, no text, no identifier.
 *
 * Only observed entries exist; a type never seen is absent, not zero.
 */
data class PacketInventory(
    val types: Map<Int, PacketSeen> = emptyMap(),
    val streams: Map<PacketStreamKey, PacketSeen> = emptyMap(),
    /** Unknown types that arrived after [MAX_UNKNOWN_TYPES] were held, folded into one counter with no ids. */
    val overflow: PacketSeen? = null,
) {
    /** Every verified frame counted on the link, saturating. */
    val totalFrames: Long
        get() {
            var total = overflow?.count ?: 0L
            for (seen in types.values) total = saturatingAdd(total, seen.count)
            return total
        }

    /** Observed type bytes nothing in this build names, ascending. */
    val unknownTypes: List<Int>
        get() = types.keys.filter { PacketSensorMap.classOf(it) == PacketClass.UNKNOWN }.sorted()

    val hasUnknown: Boolean get() = overflow != null || unknownTypes.isNotEmpty()

    val isEmpty: Boolean get() = types.isEmpty() && streams.isEmpty() && overflow == null

    internal fun lastReceiptAtOrAfter(startedAtMs: Long): Long {
        var last = maxOf(startedAtMs, overflow?.lastSeenMs ?: startedAtMs)
        for (seen in types.values) last = maxOf(last, seen.lastSeenMs)
        for (seen in streams.values) last = maxOf(last, seen.lastSeenMs)
        return last
    }

    /**
     * The stored form: invalid entries dropped, maps sorted, and the caps applied. Unknown types past
     * [MAX_UNKNOWN_TYPES] (lowest ids kept) fold into [overflow]; streams past [MAX_STREAMS] are dropped,
     * their parent type still counted. Idempotent.
     */
    fun canonical(): PacketInventory {
        val keptTypes = TreeMap<Int, PacketSeen>()
        var folded = overflow?.takeIf { it.valid }
        var unknown = 0
        for ((type, seen) in TreeMap(types)) {
            if (type !in 0..255 || !seen.valid) continue
            if (PacketSensorMap.classOf(type) == PacketClass.UNKNOWN) {
                if (unknown >= MAX_UNKNOWN_TYPES) {
                    folded = folded?.merge(seen) ?: seen
                    continue
                }
                unknown += 1
            }
            keptTypes[type] = seen
        }
        val keptStreams = TreeMap<PacketStreamKey, PacketSeen>()
        for ((key, seen) in TreeMap(streams)) {
            if (key.type !in 0..255 || key.rev !in 0..255 || !seen.valid) continue
            if (keptStreams.size >= MAX_STREAMS) break
            keptStreams[key] = seen
        }
        return PacketInventory(keptTypes, keptStreams, folded)
    }

    /**
     * Compact JSON for the `packetInventoryJson` column: `{"o":{..},"s":{"43.17":{..}},"t":{"40":{..}}}`,
     * each counter `{"n":count,"f":first,"l":last}`. Keys in string order, no whitespace, absent parts
     * omitted, `{}` when empty. Same inventory, same bytes.
     */
    fun toCanonicalJson(): String {
        val c = canonical()
        val sb = StringBuilder(64)
        fun seen(s: PacketSeen) {
            sb.append("{\"n\":").append(s.count).append(",\"f\":").append(s.firstSeenMs)
                .append(",\"l\":").append(s.lastSeenMs).append('}')
        }
        fun group(tag: Char, entries: Map<String, PacketSeen>) {
            if (entries.isEmpty()) return
            if (sb.length > 1) sb.append(',')
            sb.append('"').append(tag).append("\":{")
            var first = true
            for ((k, v) in TreeMap(entries)) {
                if (!first) sb.append(',')
                first = false
                sb.append('"').append(k).append("\":")
                seen(v)
            }
            sb.append('}')
        }
        sb.append('{')
        c.overflow?.let { sb.append("\"o\":"); seen(it) }
        group('s', c.streams.entries.associate { "${it.key.type}.${it.key.rev}" to it.value })
        group('t', c.types.entries.associate { it.key.toString() to it.value })
        sb.append('}')
        return sb.toString()
    }

    companion object {
        val EMPTY = PacketInventory()

        /** Distinct unknown outer type bytes kept per link. The 16 named types are always kept. */
        const val MAX_UNKNOWN_TYPES = 32

        /** Distinct inner stream keys kept per link. */
        const val MAX_STREAMS = 16

        /** Default interval between coalesced checkpoints of an open link's row. */
        const val CHECKPOINT_INTERVAL_MS = 60_000L
    }
}

/**
 * Mutable per-link builder. Not thread-safe: [LinkSessionAccumulator] calls it under its own lock.
 * Nothing is allocated for a type already seen.
 */
internal class PacketInventoryCounter(seed: PacketInventory = PacketInventory.EMPTY) {
    private class Cell(var count: Long, var first: Long, var last: Long) {
        fun hit(atMs: Long) {
            if (count < Long.MAX_VALUE) count += 1L
            first = minOf(first, atMs)
            last = maxOf(last, atMs)
        }
        fun seen() = PacketSeen(count, first, last)
    }

    private val types = arrayOfNulls<Cell>(256)
    private val streams = HashMap<PacketStreamKey, Cell>()
    private var overflow: Cell? = null
    private var unknownTypes = 0

    init {
        val start = seed.canonical()
        for ((type, seen) in start.types) types[type] = Cell(seen.count, seen.firstSeenMs, seen.lastSeenMs)
        for ((key, seen) in start.streams) streams[key] = Cell(seen.count, seen.firstSeenMs, seen.lastSeenMs)
        overflow = start.overflow?.let { Cell(it.count, it.firstSeenMs, it.lastSeenMs) }
        unknownTypes = start.unknownTypes.size
    }

    /**
     * Count one verified frame of [type] received at [rxWallMs].
     * @return true when this frame admitted an unknown type for the first time or created the overflow
     * counter: the two events worth an immediate checkpoint.
     */
    fun record(type: Int, stream: PacketStreamKey?, rxWallMs: Long): Boolean {
        if (type !in 0..255) return false
        var notable = false
        val cell = types[type]
        if (cell != null) {
            cell.hit(rxWallMs)
        } else if (PacketSensorMap.classOf(type) != PacketClass.UNKNOWN) {
            types[type] = Cell(1L, rxWallMs, rxWallMs)
        } else if (unknownTypes < PacketInventory.MAX_UNKNOWN_TYPES) {
            types[type] = Cell(1L, rxWallMs, rxWallMs)
            unknownTypes += 1
            notable = true
        } else {
            val o = overflow
            if (o != null) o.hit(rxWallMs) else {
                overflow = Cell(1L, rxWallMs, rxWallMs)
                notable = true
            }
        }
        if (stream != null && stream.type == type && stream.rev in 0..255) {
            val s = streams[stream]
            if (s != null) s.hit(rxWallMs)
            else if (streams.size < PacketInventory.MAX_STREAMS) streams[stream] = Cell(1L, rxWallMs, rxWallMs)
        }
        return notable
    }

    fun snapshot(): PacketInventory {
        val t = TreeMap<Int, PacketSeen>()
        for (i in types.indices) types[i]?.let { t[i] = it.seen() }
        val s = TreeMap<PacketStreamKey, PacketSeen>()
        for ((k, v) in streams) s[k] = v.seen()
        return PacketInventory(t, s, overflow?.seen())
    }
}
