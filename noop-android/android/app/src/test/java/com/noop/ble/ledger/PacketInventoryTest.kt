package com.noop.ble.ledger

import com.noop.protocol.PacketStreamKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The per-link packet inventory (#100): counting, caps, the stored JSON, and the closed-link guard. */
class PacketInventoryTest {

    private val start = 1_800_000_000_000L

    private fun accumulator(startedElapsedMs: Long = 1_000L) = LinkSessionAccumulator(
        linkId = "link-1", startedAtMs = start, deviceId = "AA:BB:CC:DD:EE:FF", hardwareFamily = "whoop5",
        startedElapsedMs = startedElapsedMs,
    )

    private fun LinkSessionAccumulator.frame(type: Int, elapsedMs: Long, stream: PacketStreamKey? = null, interval: Long = 60_000L) =
        recordFramedPacket(type, stream, receiptWallMs(elapsedMs), elapsedMs, interval)

    @Test
    fun countsOnePerFrameWithTheFirstAndLastReceiptTime() {
        val counter = PacketInventoryCounter()
        counter.record(40, null, 500L)
        counter.record(40, null, 300L)   // an out-of-order stamp still gives first <= last
        counter.record(40, null, 900L)
        counter.record(48, null, 700L)
        val inv = counter.snapshot()
        assertEquals(PacketSeen(3L, 300L, 900L), inv.types[40])
        assertEquals(PacketSeen(1L, 700L, 700L), inv.types[48])
        assertEquals(setOf(40, 48), inv.types.keys)   // nothing unobserved is written as zero
        assertEquals(4L, inv.totalFrames)
        assertFalse(inv.hasUnknown)
    }

    @Test
    fun receiptTimeIsTheStartAnchorPlusMonotonicTimeAndNeverBeforeTheStart() {
        val acc = accumulator(startedElapsedMs = 1_000L)
        assertEquals(start, acc.receiptWallMs(1_000L))
        assertEquals(start + 20L, acc.receiptWallMs(1_020L))
        assertEquals("a monotonic reading before the anchor clamps to the start", start, acc.receiptWallMs(900L))
        // A caller-supplied time before the start is clamped too.
        acc.recordFramedPacket(40, null, start - 60_000L, 1_010L)
        assertEquals(PacketSeen(1L, start, start), acc.snapshot().packetInventory.types[40])
    }

    @Test
    fun rawTypeBytesAreNeverMergedAndRangeIsEnforced() {
        val counter = PacketInventoryCounter()
        for (type in intArrayOf(36, 38, 49, 56)) counter.record(type, null, 1L)
        assertFalse(counter.record(-1, null, 1L))
        assertFalse(counter.record(256, null, 1L))
        val inv = counter.snapshot()
        assertEquals(setOf(36, 38, 49, 56), inv.types.keys)
        assertTrue(inv.types.values.all { it.count == 1L })
        assertTrue(inv.unknownTypes.isEmpty())
    }

    @Test
    fun allU8IdsKeepEveryNamedTypeHoldThirtyTwoUnknownAndFoldTheRest() {
        val counter = PacketInventoryCounter()
        var notable = 0
        // Twice over, descending first, so the named types arrive after the unknown cap is already full.
        for (round in 0..1) for (type in 255 downTo 0) if (counter.record(type, null, 10L + type)) notable += 1
        val inv = counter.snapshot()
        assertTrue(inv.types.keys.containsAll(PacketSensorMap.KNOWN_TYPES))
        assertEquals(16, PacketSensorMap.KNOWN_TYPES.size)
        assertEquals(PacketInventory.MAX_UNKNOWN_TYPES, inv.unknownTypes.size)
        assertEquals(16 + 32, inv.types.size)
        assertTrue("no signed or out-of-range key", inv.types.keys.all { it in 0..255 })
        val folded = 256 - 16 - 32
        assertEquals(PacketSeen(2L * folded, inv.overflow!!.firstSeenMs, inv.overflow!!.lastSeenMs), inv.overflow)
        assertEquals(512L, inv.totalFrames)
        assertEquals("32 first sightings and one overflow creation", 33, notable)
        assertEquals(inv, inv.canonical())
        assertEquals(inv, LinkLedgerExport.decodePacketInventoryJson(inv.toCanonicalJson()))
    }

    @Test
    fun streamsAreBoundedAndTheParentStillCounts() {
        val counter = PacketInventoryCounter()
        for (rev in 0 until 40) counter.record(47, PacketStreamKey(47, rev), 5L)
        counter.record(43, PacketStreamKey(47, 1), 5L)   // a key that is not this frame's type is ignored
        val inv = counter.snapshot()
        assertEquals(PacketInventory.MAX_STREAMS, inv.streams.size)
        assertEquals(40L, inv.types[47]!!.count)
        assertEquals(1L, inv.types[43]!!.count)
        assertEquals(1L, inv.streams[PacketStreamKey(47, 1)]!!.count)
    }

    @Test
    fun countsSaturateAtLongMaxInsteadOfWrapping() {
        val seed = PacketInventory(
            types = mapOf(40 to PacketSeen(Long.MAX_VALUE - 1L, 1L, 2L), 99 to PacketSeen(Long.MAX_VALUE, 1L, 2L)),
            streams = mapOf(PacketStreamKey(43, 17) to PacketSeen(Long.MAX_VALUE, 1L, 2L)),
            overflow = PacketSeen(Long.MAX_VALUE, 1L, 2L),
        )
        val counter = PacketInventoryCounter(seed)
        repeat(3) { counter.record(40, null, 3L) }
        counter.record(99, null, 3L)
        val inv = counter.snapshot()
        assertEquals(PacketSeen(Long.MAX_VALUE, 1L, 3L), inv.types[40])
        assertEquals(PacketSeen(Long.MAX_VALUE, 1L, 3L), inv.types[99])
        assertEquals(Long.MAX_VALUE, inv.totalFrames)
        assertEquals(inv, LinkLedgerExport.decodePacketInventoryJson(inv.toCanonicalJson()))
        assertEquals(Long.MAX_VALUE, PacketSeen(Long.MAX_VALUE, 1L, 1L).merge(PacketSeen(5L, 1L, 1L)).count)
    }

    @Test
    fun checkpointIsDueOnTheIntervalAndOnTheFirstUnknownTypeOnly() {
        val acc = accumulator(startedElapsedMs = 1_000L)
        assertFalse(acc.frame(40, 1_001L))
        assertFalse("one millisecond short of the interval", acc.frame(40, 60_999L))
        assertTrue("the interval has passed", acc.frame(40, 61_000L))
        assertFalse("the interval restarts at the checkpoint", acc.frame(40, 61_001L))
        assertTrue("first sighting of an unknown type", acc.frame(99, 61_002L))
        assertFalse("its second sighting is ordinary", acc.frame(99, 61_003L))
        assertFalse("a named type outside the inventory is not unknown", acc.frame(47, 61_004L))
        assertTrue("a shorter injected interval", acc.frame(40, 61_504L, interval = 500L))
    }

    @Test
    fun aFinishedLinkRecordsNothingAndOffersNoOpenSnapshot() {
        val acc = accumulator()
        acc.frame(40, 1_100L)
        val open = acc.snapshotIfOpen()
        assertEquals(1L, open!!.packetInventory.types[40]!!.count)
        val closed = acc.finish(acc.receiptWallMs(1_200L), "intentional")
        assertFalse(acc.frame(40, 1_300L))
        assertFalse("not even a first unknown type", acc.frame(99, 1_400L))
        assertTrue(acc.isFinished())
        assertNull(acc.snapshotIfOpen())
        assertEquals(closed, acc.snapshot())
        assertEquals(setOf(40), acc.snapshot().packetInventory.types.keys)
        val seen = closed.packetInventory.types[40]!!
        assertTrue(closed.startedAtMs <= seen.firstSeenMs && seen.lastSeenMs <= closed.endedAtMs!!)
    }

    @Test
    fun storedJsonIsCanonicalDeterministicAndRoundTrips() {
        val inv = PacketInventory(
            types = mapOf(
                99 to PacketSeen(2L, 1_800_000_120_000L, 1_800_000_121_000L),
                40 to PacketSeen(1201L, 1_800_000_100_500L, 1_800_000_160_000L),
            ),
            streams = mapOf(PacketStreamKey(43, 17) to PacketSeen(60L, 1_800_000_110_000L, 1_800_000_140_000L)),
            overflow = PacketSeen(3L, 1_800_000_125_000L, 1_800_000_126_000L),
        )
        val json = inv.toCanonicalJson()
        assertEquals(
            "{\"o\":{\"n\":3,\"f\":1800000125000,\"l\":1800000126000}," +
                "\"s\":{\"43.17\":{\"n\":60,\"f\":1800000110000,\"l\":1800000140000}}," +
                "\"t\":{\"40\":{\"n\":1201,\"f\":1800000100500,\"l\":1800000160000}," +
                "\"99\":{\"n\":2,\"f\":1800000120000,\"l\":1800000121000}}}",
            json,
        )
        // Insertion order does not reach the bytes.
        val shuffled = PacketInventory(inv.types.entries.reversed().associate { it.key to it.value }, inv.streams, inv.overflow)
        assertEquals(json, shuffled.toCanonicalJson())
        assertEquals(inv, LinkLedgerExport.decodePacketInventoryJson(json))
        assertEquals("{}", PacketInventory.EMPTY.toCanonicalJson())
        assertEquals(PacketInventory.EMPTY, LinkLedgerExport.decodePacketInventoryJson("{}"))
        assertEquals(PacketInventory.EMPTY, LinkLedgerExport.decodePacketInventoryJson(null))
        assertTrue("only structure, digits and the six key letters", json.matches(Regex("""[{}":,.0-9nflost]*""")))
    }

    @Test
    fun aMalformedCellReadsAsEmptyAndNeverThrows() {
        val bad = listOf(
            "not json", "[]", "42", "{\"t\":[]}", "{\"t\":{\"40\":5}}", "{\"t\":{\"40\":{\"n\":1}}}",
            "{\"t\":{\"40\":{\"n\":0,\"f\":1,\"l\":2}}}", "{\"t\":{\"40\":{\"n\":-3,\"f\":1,\"l\":2}}}",
            "{\"t\":{\"40\":{\"n\":1,\"f\":9,\"l\":2}}}", "{\"t\":{\"40\":{\"n\":1,\"f\":-1,\"l\":2}}}",
            "{\"t\":{\"256\":{\"n\":1,\"f\":1,\"l\":2}}}", "{\"t\":{\"-1\":{\"n\":1,\"f\":1,\"l\":2}}}",
            "{\"t\":{\"REALTIME_DATA\":{\"n\":1,\"f\":1,\"l\":2}}}", "{\"t\":{\"40\":{\"n\":\"1\",\"f\":1,\"l\":2}}}",
            "{\"t\":{\"40\":{\"n\":1.5,\"f\":1,\"l\":2}}}", "{\"s\":{\"43\":{\"n\":1,\"f\":1,\"l\":2}}}",
            "{\"s\":{\"43.17.1\":{\"n\":1,\"f\":1,\"l\":2}}}", "{\"o\":7}", "{\"o\":{\"n\":1}}",
        )
        for (cell in bad) assertEquals(cell, PacketInventory.EMPTY, LinkLedgerExport.decodePacketInventoryJson(cell))
    }

    @Test
    fun decodeAppliesTheSameCapsAsTheCounter() {
        val types = (0..255).joinToString(",") { "\"$it\":{\"n\":1,\"f\":1,\"l\":2}" }
        val streams = (0..99).joinToString(",") { "\"47.$it\":{\"n\":1,\"f\":1,\"l\":2}" }
        val inv = LinkLedgerExport.decodePacketInventoryJson("{\"s\":{$streams},\"t\":{$types}}")
        assertEquals(16 + PacketInventory.MAX_UNKNOWN_TYPES, inv.types.size)
        assertEquals(PacketInventory.MAX_UNKNOWN_TYPES, inv.unknownTypes.size)
        assertEquals(PacketInventory.MAX_STREAMS, inv.streams.size)
        assertEquals(PacketSeen(256L - 48L, 1L, 2L), inv.overflow)
        assertEquals(256L, inv.totalFrames)
        // A hand-built record is capped on the way in as well.
        val wide = PacketInventory(types = (0..255).associateWith { PacketSeen(1L, 1L, 2L) })
        val saved = InMemoryLinkLedger().upsert(
            LinkLedgerRecord(linkId = "wide", startedAtMs = 1L, redactedDeviceId = "AA:XX:XX:XX:XX:FF", packetInventory = wide),
        )
        assertEquals(inv.types, saved.packetInventory.types)
        assertEquals(inv.overflow, saved.packetInventory.overflow)
    }
}
