package com.noop.ble.ledger

import com.noop.protocol.PacketStreamKey
import com.noop.protocol.PacketType
import com.noop.protocol.PuffinPacketType
import com.noop.protocol.Whoop5Ecg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The packet sensor map (#100): the seven inventory types, the named rest, and honest evidence tiers. */
class PacketSensorMapTest {

    @Test
    fun theInventoryIsExactlyTheSevenListedTypesInOrder() {
        assertEquals(listOf(40, 43, 48, 49, 50, 51, 52), PacketSensorMap.INVENTORY_TYPES)
        for (type in PacketSensorMap.INVENTORY_TYPES) assertEquals(PacketClass.INVENTORY, PacketSensorMap.classOf(type))
        assertEquals(
            PacketSensorMap.INVENTORY_TYPES.toSet(),
            (0..255).filter { PacketSensorMap.classOf(it) == PacketClass.INVENTORY }.toSet(),
        )
    }

    @Test
    fun everyProtocolTypeIsNamedInLockstepWithTheWireEnum() {
        for (type in PacketType.entries) {
            val d = PacketSensorMap.describe(type.rawValue)
            assertTrue("${type.name} must not be unknown", d.packetClass != PacketClass.UNKNOWN)
            assertEquals(type.name, d.name)
            assertEquals(type.rawValue, d.type)
        }
        for (puffin in intArrayOf(PuffinPacketType.PUFFIN_COMMAND_RESPONSE, PuffinPacketType.PUFFIN_METADATA)) {
            assertEquals(PacketClass.NAMED, PacketSensorMap.classOf(puffin))
        }
        assertEquals(
            setOf(35, 36, 37, 38, 47, 53, 54, 55, 56),
            (0..255).filter { PacketSensorMap.classOf(it) == PacketClass.NAMED }.toSet(),
        )
        assertEquals(PacketType.entries.map { it.rawValue }.toSet(), PacketSensorMap.KNOWN_TYPES)
        // The aliases the decoder applies are not applied here.
        assertEquals("PUFFIN_COMMAND_RESPONSE", PacketSensorMap.describe(38).name)
        assertEquals("PUFFIN_METADATA", PacketSensorMap.describe(56).name)
    }

    @Test
    fun anyOtherByteIsUnknownIncludingNinetyNine() {
        val d = PacketSensorMap.describe(99)
        assertEquals(PacketDescriptor(99, "UNKNOWN", PacketClass.UNKNOWN, SensorDomain.UNKNOWN, PacketEvidence.UNKNOWN), d)
        assertEquals(256 - 16, (0..255).count { PacketSensorMap.classOf(it) == PacketClass.UNKNOWN })
        for (type in intArrayOf(0, 34, 39, 57, 128, 255)) assertEquals(PacketClass.UNKNOWN, PacketSensorMap.classOf(type))
    }

    @Test
    fun evidenceTiersMatchWhatTheDecodersActuallyRead() {
        // Framing.parseWhoop4 / parseWhoop5 decode exactly these names; 38 and 56 reach them by alias.
        val decoded = setOf(36, 38, 40, 47, 48, 49, 50, 56)
        for (type in PacketSensorMap.KNOWN_TYPES) {
            val want = if (type in decoded) PacketEvidence.DECODED else PacketEvidence.NAMED
            assertEquals("type $type", want, PacketSensorMap.describe(type).evidence)
        }
        assertEquals(PacketEvidence.NAMED, PacketSensorMap.describe(51).evidence)
        assertEquals(PacketEvidence.NAMED, PacketSensorMap.describe(52).evidence)
        assertEquals(PacketEvidence.NAMED, PacketSensorMap.describe(43).evidence)
    }

    @Test
    fun ecgStreamsAreShapeOnlyAndHistoryRevisionsFollowTheMappedSet() {
        for (key in listOf(PacketStreamKey(43, Whoop5Ecg.R17_REVISION), PacketStreamKey(47, Whoop5Ecg.R17_REVISION), PacketStreamKey(47, Whoop5Ecg.R16_REVISION))) {
            val d = PacketSensorMap.describeStream(key)
            assertEquals(SensorDomain.ECG, d.domain)
            assertEquals(PacketEvidence.SHAPE, d.evidence)
            assertEquals("R${key.rev}", d.name)
        }
        for (rev in listOf(18, 20, 21, 26)) {
            val d = PacketSensorMap.describeStream(PacketStreamKey(47, rev))
            assertEquals("revision $rev is a named header tag, not a decoded payload", PacketEvidence.NAMED, d.evidence)
            assertEquals("R$rev", d.name)
        }
        assertEquals(SensorDomain.VITALS, PacketSensorMap.describeStream(PacketStreamKey(47, 18)).domain)
        assertEquals(PacketEvidence.SHAPE, PacketSensorMap.describeStream(PacketStreamKey(47, 99)).evidence)
        assertEquals(SensorDomain.RAW, PacketSensorMap.describeStream(PacketStreamKey(43, 5)).domain)
    }

    /** #73 firewall: the inventory sources reach no command, no ECG decoder or store, and make no claim. */
    @Test
    fun inventorySourcesHoldNoCommandNoEcgDecoderAndNoClinicalOrUnitClaim() {
        val dir = listOf("src/main/java", "app/src/main/java", "android/app/src/main/java", "noop-android/android/app/src/main/java")
            .map { File(it, "com/noop/ble/ledger") }.firstOrNull { it.isDirectory }
        assertNotNull("ledger source directory", dir)
        val forbidden = listOf(
            "CommandNumber", "Whoop5Ecg", "EcgReadingStore", "noteEcgProbeCandidate", "send(",
            "AFib", "afib", "fibrillation", "arrhythmia", "sinus", "µV", "microvolt", "Hz", "bpm", "mmHg",
        )
        for (name in listOf("PacketInventory.kt", "PacketSensorMap.kt")) {
            val text = File(dir, name).readText()
            for (word in forbidden) assertFalse("$name must not contain '$word'", text.contains(word))
        }
        val names = (0..255).map { PacketSensorMap.describe(it).name } +
            (0..255).flatMap { rev -> listOf(43, 47).map { PacketSensorMap.describeStream(PacketStreamKey(it, rev)).name } }
        assertTrue(names.all { it.matches(Regex("[A-Z0-9_]+")) })
    }
}
