package com.noop.ui.goose

import com.noop.domain.GooseLogic
import com.noop.domain.PacketTone
import com.noop.domain.StrapPacketReadout
import com.noop.domain.StrapPacketRow


import com.noop.ui.strain.matches
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.PacketSeen
import com.noop.protocol.PacketStreamKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** The Strap Hub PACKETS panel (#100): fixed rows, numbers and times only, never a sentence. */
class GooseStrapPacketReadoutTest {

    private val utc = ZoneId.of("UTC")
    private val nov12 = 1_794_441_600_000L   // 2026-11-12 00:00 UTC
    private val now = nov12 + 15 * 3_600_000L
    private fun at(h: Int, m: Int, s: Int) = nov12 + h * 3_600_000L + m * 60_000L + s * 1_000L

    private fun read(inv: PacketInventory?, hasLink: Boolean = true, nowMs: Long = now, zone: ZoneId = utc) =
        GooseLogic.strapPacketReadout(inv, hasLink, nowMs, zone)

    private val sevenZero = listOf(
        "40" to "REALTIME_DATA", "43" to "REALTIME_RAW_DATA", "48" to "EVENT", "49" to "METADATA", "50" to "CONSOLE_LOGS",
        "51" to "REALTIME_IMU_DATA_STREAM", "52" to "HISTORICAL_IMU_DATA_STREAM",
    ).map { (type, name) -> StrapPacketRow(type, name, "0", "—", PacketTone.ZERO) }

    private val noProse = Regex("^[A-Z0-9 _.,:+·—-]*$")
    private fun StrapPacketReadout.strings() = listOf(trailing) + rows.flatMap { listOf(it.type, it.name, it.count, it.last) }

    @Test
    fun noLinkShowsTheSevenTypesAtZeroAndSaysSo() {
        val r = read(null, hasLink = false)
        assertEquals(StrapPacketReadout("NO LINK", PacketTone.ZERO, sevenZero), r)
        // Numbers that belong to no link are not shown as this strap's.
        val other = PacketInventory(types = mapOf(40 to PacketSeen(9L, at(1, 0, 0), at(2, 0, 0))))
        assertEquals(r, read(other, hasLink = false))
    }

    @Test
    fun aLinkWithNoFramedTrafficReadsZeroFrames() {
        assertEquals(StrapPacketReadout("0 FRAMES", PacketTone.VALUE, sevenZero), read(PacketInventory.EMPTY))
        assertEquals(read(PacketInventory.EMPTY), read(null, hasLink = true))
    }

    @Test
    fun normalTrafficListsSeenTypesAStreamChildAndNamedTypesInOrder() {
        val inv = PacketInventory(
            types = mapOf(
                40 to PacketSeen(1201L, at(13, 0, 0), at(14, 2, 31)),
                43 to PacketSeen(60L, at(13, 57, 0), at(13, 58, 2)),
                48 to PacketSeen(12L, at(13, 0, 1), at(14, 2, 10)),
                47 to PacketSeen(300L, at(13, 5, 0), at(13, 9, 0)),
                36 to PacketSeen(11L, at(13, 0, 0), at(14, 2, 29)),
            ),
            streams = mapOf(
                PacketStreamKey(43, 17) to PacketSeen(60L, at(13, 57, 0), at(13, 58, 2)),
                PacketStreamKey(47, 18) to PacketSeen(290L, at(13, 5, 0), at(13, 9, 0)),
                PacketStreamKey(47, 16) to PacketSeen(10L, at(13, 6, 0), at(13, 6, 30)),
            ),
        )
        val r = read(inv)
        assertEquals("1,584 FRAMES", r.trailing)
        assertEquals(PacketTone.VALUE, r.trailingTone)
        assertEquals(
            listOf(
                StrapPacketRow("40", "REALTIME_DATA", "1,201", "14:02:31", PacketTone.VALUE),
                StrapPacketRow("43", "REALTIME_RAW_DATA", "60", "13:58:02", PacketTone.VALUE),
                StrapPacketRow("·17", "R17", "60", "13:58:02", PacketTone.VALUE, child = true),
                StrapPacketRow("48", "EVENT", "12", "14:02:10", PacketTone.VALUE),
                StrapPacketRow("49", "METADATA", "0", "—", PacketTone.ZERO),
                StrapPacketRow("50", "CONSOLE_LOGS", "0", "—", PacketTone.ZERO),
                StrapPacketRow("51", "REALTIME_IMU_DATA_STREAM", "0", "—", PacketTone.ZERO),
                StrapPacketRow("52", "HISTORICAL_IMU_DATA_STREAM", "0", "—", PacketTone.ZERO),
                StrapPacketRow("36", "COMMAND_RESPONSE", "11", "14:02:29", PacketTone.VALUE),
                StrapPacketRow("47", "HISTORICAL_DATA", "300", "13:09:00", PacketTone.VALUE),
                StrapPacketRow("·16", "R16", "10", "13:06:30", PacketTone.VALUE, child = true),
                StrapPacketRow("·18", "R18", "290", "13:09:00", PacketTone.VALUE, child = true),
            ),
            r.rows,
        )
    }

    @Test
    fun rawPuffinTypesKeepTheirOwnNumbersAndNames() {
        val inv = PacketInventory(types = mapOf(38 to PacketSeen(2L, at(1, 0, 0), at(1, 0, 5)), 56 to PacketSeen(1L, at(1, 0, 1), at(1, 0, 1))))
        val rows = read(inv).rows.drop(7)
        assertEquals(listOf("38" to "PUFFIN_COMMAND_RESPONSE", "56" to "PUFFIN_METADATA"), rows.map { it.type to it.name })
        assertEquals("0", read(inv).rows.first { it.type == "49" }.count)
    }

    @Test
    fun anUnknownTypeIsFlaggedInItsRowAndInTheTrailingReadout() {
        val inv = PacketInventory(types = mapOf(40 to PacketSeen(5L, at(13, 0, 0), at(13, 1, 0)), 99 to PacketSeen(2L, at(13, 59, 0), at(13, 59, 40))))
        val r = read(inv)
        assertEquals("UNKNOWN 1", r.trailing)
        assertEquals(PacketTone.UNKNOWN, r.trailingTone)
        assertEquals(StrapPacketRow("99", "UNKNOWN", "2", "13:59:40", PacketTone.UNKNOWN), r.rows.last())
        assertEquals(1, r.rows.count { it.tone == PacketTone.UNKNOWN })
    }

    @Test
    fun manyUnknownTypesAreCutToFourWithOneSummaryRowAndOverflowReadsAsAFloor() {
        val six = PacketInventory(types = (200..205).associateWith { PacketSeen(10L, at(1, 0, 0), at(1, 0, it - 200)) })
        val r = read(six)
        assertEquals("UNKNOWN 6", r.trailing)
        assertEquals(listOf("200", "201", "202", "203", "+2"), r.rows.drop(7).map { it.type })
        assertEquals(StrapPacketRow("+2", "TYPES", "20", "01:00:05", PacketTone.UNKNOWN), r.rows.last())

        val flooded = PacketInventory(
            types = (200..231).associateWith { PacketSeen(1L, at(2, 0, 0), at(2, 0, 0)) },
            overflow = PacketSeen(1_000_000L, at(2, 0, 0), at(2, 30, 0)),
        )
        val f = read(flooded)
        assertEquals("UNKNOWN 32+", f.trailing)
        assertEquals(StrapPacketRow("+29", "TYPES", "1,000,028", "02:30:00", PacketTone.UNKNOWN), f.rows.last())
        assertEquals(7 + 4 + 1, f.rows.size)
    }

    @Test
    fun streamsUnderOneParentAreCutToFour() {
        val inv = PacketInventory(
            types = mapOf(47 to PacketSeen(9L, at(1, 0, 0), at(1, 0, 9))),
            streams = (1..9).associate { PacketStreamKey(47, it) to PacketSeen(1L, at(1, 0, it), at(1, 0, it)) },
        )
        assertEquals(listOf("47", "·1", "·2", "·3", "·4"), read(inv).rows.drop(7).map { it.type })
    }

    @Test
    fun aTimeOnAnotherLocalDayShowsItsDateAndTheZoneDecidesTheDay() {
        val inv = PacketInventory(types = mapOf(40 to PacketSeen(1L, nov12 - 60_000L, nov12 - 60_000L), 48 to PacketSeen(1L, nov12 + 60_000L, nov12 + 60_000L)))
        val utcRows = read(inv, nowMs = nov12 + 120_000L).rows
        assertEquals("NOV 11", utcRows.first { it.type == "40" }.last)       // 23:59 the day before
        assertEquals("00:01:00", utcRows.first { it.type == "48" }.last)
        // In Sydney (UTC+11) both fall on the same local day as now.
        val sydney = read(inv, nowMs = nov12 + 120_000L, zone = ZoneId.of("Australia/Sydney")).rows
        assertEquals("10:59:00", sydney.first { it.type == "40" }.last)
        assertEquals("11:01:00", sydney.first { it.type == "48" }.last)
    }

    @Test
    fun everyStringIsALabelANumberOrATimeAndNeverProse() {
        val everything = PacketInventory(
            types = (0..255).associateWith { PacketSeen(Long.MAX_VALUE, nov12 - 86_400_000L * 40, at(3, 4, 5)) },
            streams = (0..40).associate { PacketStreamKey(if (it % 2 == 0) 43 else 47, it) to PacketSeen(7L, nov12, at(1, 2, 3)) },
            overflow = PacketSeen(Long.MAX_VALUE, nov12, nov12 - 86_400_000L * 400),
        )
        val readouts = listOf(
            read(null, hasLink = false), read(PacketInventory.EMPTY), read(everything), read(everything.canonical()),
            read(everything, zone = ZoneId.of("Pacific/Kiritimati")), read(everything, nowMs = 0L),
        )
        for (r in readouts) for (text in r.strings()) {
            assertTrue("not a label, number or time: '$text'", noProse.matches(text))
            assertTrue("too long to be a label: '$text'", text.length <= 34)
        }
        assertTrue(noProse.matches(GooseLogic.PACKETS_NO_LINK))
        // The totals saturate instead of wrapping negative.
        assertEquals("9,223,372,036,854,775,807", read(everything.copy(overflow = null).canonical()).rows.first().count)
    }
}
