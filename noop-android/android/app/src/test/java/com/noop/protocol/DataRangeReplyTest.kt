package com.noop.protocol

import com.noop.ble.SyntheticStrap
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Pure JVM tests for [DataRangeReply] (W3.2, issue #64) covering falsifiers R01–R05, R07–R09,
 * golden vectors, generator determinism, straddle regression, and totality fuzzing.
 * End-to-end GATT/client wiring (R06, R07, R08, R09, R10) lives in `SyntheticStrapClientTest`.
 */
class DataRangeReplyTest {

    private val wall = 1_800_000_000L
    private val skew = 172_800L // 48 h

    private val baseClocks = listOf(
        0x6B49_C100L to 1L,
        0x6B49_C200L to 8_192L,
        0x6B49_C300L to 16_384L,
        0x6B49_C400L to 32_767L,
    )

    private fun baseBody(): ByteArray = SyntheticStrap.dataRangeBody(
        boundaryPage = 18L,
        readPage = 352L,
        writePage = 500L,
        trimPage = 200L,
        wrapState = 17L,
        capacityPages = 1024L,
        recordEstimate = 4660L,
        derivedWord = 0x6B49_D100L,
        clocks = baseClocks,
    )

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) {
        ((Character.digit(s[it * 2], 16) shl 4) + Character.digit(s[it * 2 + 1], 16)).toByte()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun parseVerified(
        frame: ByteArray,
        family: DeviceFamily = DeviceFamily.WHOOP5,
        wallNow: Long = wall,
        futureSkew: Long = skew,
    ): DataRangeReply.Result {
        val check = Framing.verifyFrame(frame, family)
        return DataRangeReply.parse(frame, family, check.ok, wallNow, futureSkew)
    }

    // ── Golden vectors fixture & generator determinism ──────────────────────────────────────────────

    @Test
    fun `golden_vectors json parses every committed capture and synthetic vector to exact expectations`() {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("datarange/golden_vectors.json")) {
            "missing test resource datarange/golden_vectors.json"
        }
        val root = JSONObject(stream.bufferedReader().use { it.readText() })
        val arr = root.getJSONArray("vectors")
        assertTrue("expected >= 20 golden vectors", arr.length() >= 20)

        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val name = v.getString("name")
            val family = DeviceFamily.valueOf(v.getString("family"))
            val wallNow = v.getLong("wallNowUnix")
            val futureSkew = v.getLong("futureSkewSeconds")
            val frame = hex(v.getString("hex"))
            val expect = v.getJSONObject("expect")

            val check = Framing.verifyFrame(frame, family)
            assertTrue("vector $name must have valid envelope/CRCs (${check.reason})", check.ok)

            val res = DataRangeReply.parse(frame, family, check.ok, wallNow, futureSkew)
            when (val kind = expect.getString("kind")) {
                "Structured" -> {
                    assertTrue("$name expected Structured, got $res", res is DataRangeReply.Result.Structured)
                    val s = res as DataRangeReply.Result.Structured
                    assertEquals("$name mode", DataRangeReply.MODE_STRUCTURED, s.parseMode)
                    assertEquals("$name originSeq", expect.getInt("originSeq"), s.originSeq)
                    assertEquals("$name revision", expect.getInt("revision"), s.revision)
                    assertEquals("$name padBytes", expect.getInt("padBytes"), s.padBytes)
                    if (expect.has("boundaryPage")) assertEquals("$name boundaryPage", expect.getLong("boundaryPage"), s.boundaryPage)
                    if (expect.has("readPage")) assertEquals("$name readPage", expect.getLong("readPage"), s.readPage)
                    if (expect.has("writePage")) assertEquals("$name writePage", expect.getLong("writePage"), s.writePage)
                    if (expect.has("trimPage")) assertEquals("$name trimPage", expect.getLong("trimPage"), s.trimPage)
                    if (expect.has("wrapState")) assertEquals("$name wrapState", expect.getLong("wrapState"), s.wrapState)
                    if (expect.has("capacityPages")) assertEquals("$name capacityPages", expect.getLong("capacityPages"), s.capacityPages)
                    if (expect.has("recordEstimate")) assertEquals("$name recordEstimate", expect.getLong("recordEstimate"), s.recordEstimate)
                    if (expect.has("derivedWord")) assertEquals("$name derivedWord", expect.getLong("derivedWord"), s.derivedWord)
                    if (expect.isNull("backlogPages")) assertNull("$name backlogPages", s.backlogPages)
                    else assertEquals("$name backlogPages", expect.getLong("backlogPages"), s.backlogPages)
                    if (expect.isNull("estimatedBacklogMinutes")) assertNull("$name estimatedBacklogMinutes", s.estimatedBacklogMinutes)
                    else assertEquals("$name estimatedBacklogMinutes", expect.getLong("estimatedBacklogMinutes"), s.estimatedBacklogMinutes)
                    if (expect.isNull("ringFault")) assertNull("$name ringFault", s.ringFault)
                    else assertEquals("$name ringFault", DataRangeReply.RingFault.valueOf(expect.getString("ringFault")), s.ringFault)
                    assertEquals("$name newestUnix", expect.getLong("newestUnix"), s.newestPageClock.seconds)
                    assertEquals("$name newestValidity", DataRangeReply.ClockValidity.valueOf(expect.getString("newestValidity")), s.newestPageClock.validity)
                    if (v.getString("origin") == "committed-capture") {
                        val words = expect.getJSONArray("clockWordsHex")
                        val actual = s.clocks.flatMap { listOf(it.seconds, it.rawFraction) }
                        val expected = (0 until words.length()).map { words.getString(it).toLong(16) }
                        assertEquals("$name clock words", expected, actual)
                        assertEquals(
                            "$name boundary-clock validity",
                            DataRangeReply.ClockValidity.valueOf(expect.getString("clock0Validity")),
                            s.clocks[0].validity,
                        )
                    }
                    assertTrue("$name logLine", DataRangeReply.logLine(s).contains("STRUCTURED"))
                }
                "Pending" -> {
                    assertTrue("$name expected Pending, got $res", res is DataRangeReply.Result.Pending)
                    val p = res as DataRangeReply.Result.Pending
                    assertEquals("$name originSeq", expect.getInt("originSeq"), p.originSeq)
                    assertEquals("$name length", expect.getInt("length"), p.length)
                    assertNull("$name readout must be null", p.readout())
                    assertTrue("$name logLine", DataRangeReply.logLine(p).contains("PENDING"))
                }
                "Failed" -> {
                    assertTrue("$name expected Failed, got $res", res is DataRangeReply.Result.Failed)
                    val f = res as DataRangeReply.Result.Failed
                    assertEquals("$name reason", DataRangeReply.FailureReason.valueOf(expect.getString("reason")), f.reason)
                    assertEquals("$name resultCode", expect.getInt("resultCode"), f.resultCode)
                    assertEquals("$name originSeq", expect.getInt("originSeq"), f.originSeq)
                    assertNull("$name readout must be null", f.readout())
                    assertTrue("$name logLine", DataRangeReply.logLine(f).contains("FAILED"))
                }
                "Malformed" -> {
                    assertTrue("$name expected Malformed, got $res", res is DataRangeReply.Result.Malformed)
                    val m = res as DataRangeReply.Result.Malformed
                    assertEquals("$name reason", DataRangeReply.MalformedReason.valueOf(expect.getString("reason")), m.reason)
                    assertNull("$name readout must be null", m.readout())
                    assertTrue("$name logLine", DataRangeReply.logLine(m).contains("MALFORMED"))
                }
                "HeuristicFallback" -> {
                    assertTrue("$name expected HeuristicFallback, got $res", res is DataRangeReply.Result.HeuristicFallback)
                    val h = res as DataRangeReply.Result.HeuristicFallback
                    assertEquals("$name mode", DataRangeReply.MODE_HEURISTIC, h.parseMode)
                    assertEquals("$name reason", DataRangeReply.FallbackReason.valueOf(expect.getString("reason")), h.reason)
                    assertEquals("$name revision", expect.getInt("revision"), h.revision)
                    assertEquals("$name originSeq", expect.getInt("originSeq"), h.originSeq)
                    assertEquals("$name bodyLength", expect.getInt("bodyLength"), h.bodyLength)
                    assertEquals("$name newestUnix", expect.getLong("newestUnix"), h.newestUnix)
                    assertEquals("$name oldestUnix", expect.getLong("oldestUnix"), h.oldestUnix)
                    assertNull("$name backlogPages must be null", h.backlogPages)
                    assertNull("$name estimatedMinutes must be null", h.estimatedMinutes)
                    val r = h.readout()!!
                    assertTrue("$name readout.heuristic", r.heuristic)
                    assertNull("$name readout.backlogPages", r.backlogPages)
                    assertNull("$name readout.estimatedMinutes", r.estimatedMinutes)
                    assertTrue("$name logLine", DataRangeReply.logLine(h).contains("HEURISTIC"))
                }
                else -> error("unknown expected kind: $kind")
            }
        }
    }

    @Test
    fun `SyntheticStrap generator reproduces golden synthetic and real PENDING bytes deterministically`() {
        val bare = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = false)
        val padded = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = true)
        assertEquals(82, bare.size)
        assertEquals(84, padded.size)
        assertArrayEquals(
            hex("aa010c000100271124e8220402000000c391bc3d"),
            SyntheticStrap.sealWhoop5Response(0xE8, 34, 0x04, 2, ByteArray(0), pad4 = true),
        )
        // Confirm deterministic byte equality with golden_vectors.json entries
        val stream = javaClass.classLoader!!.getResourceAsStream("datarange/golden_vectors.json")!!
        val arr = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("vectors")
        val byName = (0 until arr.length()).associate { i ->
            val obj = arr.getJSONObject(i)
            obj.getString("name") to obj.getString("hex")
        }
        assertEquals(byName["synth_r01_normal_bare"], bare.toHex())
        assertEquals(byName["synth_r01_normal_padded"], padded.toHex())
    }

    // ── R01: Normal bare/padded, alias type 38, all 4 real captures, straddle regression ────────────

    @Test
    fun `R01 decodes bare 65B, padded 67B, and puffin alias type 38 identically without picking derived word as newest`() {
        val bareFrame = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = false)
        val paddedFrame = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = true)
        val aliasFrame = SyntheticStrap.sealWhoop5Response(
            0x31, 34, 0x07, 1, baseBody(), pad4 = true, type = SyntheticStrap.TYPE_PUFFIN_COMMAND_RESPONSE,
        )

        for ((label, frame, expectedPad) in listOf(
            Triple("bare", bareFrame, 0),
            Triple("padded", paddedFrame, 2),
            Triple("alias38", aliasFrame, 2),
        )) {
            val s = parseVerified(frame) as DataRangeReply.Result.Structured
            assertEquals("$label rev", 1, s.revision)
            assertEquals("$label pad", expectedPad, s.padBytes)
            assertEquals("$label boundary", 18L, s.boundaryPage)
            assertEquals("$label read", 352L, s.readPage)
            assertEquals("$label write", 500L, s.writePage)
            assertEquals("$label trim", 200L, s.trimPage)
            assertEquals("$label wrap", 17L, s.wrapState)
            assertEquals("$label cap", 1024L, s.capacityPages)
            assertEquals("$label recEst", 4660L, s.recordEstimate)
            assertEquals("$label derived", 0x6B49_D100L, s.derivedWord)
            assertEquals("$label clocks", 4, s.clocks.size)
            assertEquals("$label clock0", 0x6B49_C100L, s.clocks[0].seconds)
            assertEquals("$label clock0 frac", 1L, s.clocks[0].rawFraction)
            assertEquals("$label clock1", 0x6B49_C200L, s.clocks[1].seconds)
            assertEquals("$label clock1 frac", 8192L, s.clocks[1].rawFraction)
            assertEquals("$label clock2", 0x6B49_C300L, s.clocks[2].seconds)
            assertEquals("$label clock2 frac", 16384L, s.clocks[2].rawFraction)
            assertEquals("$label clock3", 0x6B49_C400L, s.newestPageClock.seconds)
            assertEquals("$label clock3 frac", 32767L, s.newestPageClock.rawFraction)
            assertEquals("$label backlogPages", 300L, s.backlogPages)
            assertEquals("$label minutes", 78L, s.estimatedBacklogMinutes)
            assertEquals("$label basis", DataRangeReply.EstimateBasis.RECORD_ESTIMATE, s.estimateBasis)
            assertNull("$label ringFault", s.ringFault)
            // Must pick clock[3] (0x6B49C400), NOT the newer plausible derivedWord (0x6B49D100)
            assertEquals("$label readout newest", 0x6B49_C400L, s.readout()!!.newestUnix)
        }
    }

    @Test
    fun `R01 real captures match DataRange pagesBehind and newestUnix, and MG 815_1 straddle regression`() {
        val captures = listOf(
            Quad(
                "w4_791", DeviceFamily.WHOOP4, 1_784_932_000L,
                hex(
                    "aa4c00a7247e220a01010000000050070100a307010050070100000000000000020035030000" +
                        "c2fc13008046394b00000000bbe1636aa02d0000bbe1636aa02d0000c6e4636ac07c000000000447ea04",
                ),
            ),
            Quad(
                "mg_815_1", DeviceFamily.WHOOP5, 1_784_868_000L,
                hex(
                    "aa014c00010032d124cc22040101c0890100b4890100b6890100b4890100110000000000020012000000" +
                        "e2ff1d00785ac169707d0000edeb626a5c0f0000edeb626a5c0f0000feeb626a5c0f00000000a7c3ec16",
                ),
            ),
            Quad(
                "mg_815_2", DeviceFamily.WHOOP5, 1_784_869_000L,
                hex(
                    "aa014c00010032d1241e22050101008a0100dd890100e5890100dd890100110000000000020" +
                        "05d00000088ff1d00da5dc169b87e000002ee626a0000000002ee626a000000005dee626a140e000000009f8dfab4",
                ),
            ),
            Quad(
                "mg_815_3", DeviceFamily.WHOOP5, 1_780_927_000L,
                hex(
                    "aa014c00010032d124982207010180b901005ab7010048b901005ab7010010000000000002" +
                        "00da1b00000ee31d00b0e1ff69d7430000a3ab266a3d4a0000a3ab266a3d4a00007cc7266a5c4f00000000623977f5",
                ),
            ),
        )
        val expectedPages = listOf(83L, 2L, 8L, 494L)
        captures.forEachIndexed { idx, (name, family, wallNow, frame) ->
            val cmdOff = DataRangeReply.commandOffset(family)
            val s = parseVerified(frame, family, wallNow) as DataRangeReply.Result.Structured
            assertEquals("$name pages", expectedPages[idx], s.backlogPages)
            assertEquals("$name padBytes", 2, s.padBytes)
            assertEquals("$name parity with DataRange.pagesBehind", DataRange.pagesBehind(frame, cmdOff), s.backlogPages)
            assertEquals(
                "$name newest parity with DataRange.newestUnix",
                DataRange.newestUnix(frame, wallNow, skew),
                s.readout()!!.newestUnix,
            )
        }

        // Straddle regression on #815_1: legacy oldestUnix reads bogus 2029 word 1_885_978_970;
        // structured parser holds no such clock and readout.oldestUnix is null.
        val mg1 = captures[1].frame
        assertEquals(1_885_978_970L, DataRange.oldestUnix(mg1))
        val parsedMg1 = parseVerified(mg1, DeviceFamily.WHOOP5, 1_784_868_000L) as DataRangeReply.Result.Structured
        assertFalse(parsedMg1.clocks.any { it.seconds == 1_885_978_970L })
        assertNull(parsedMg1.readout()!!.oldestUnix)
    }

    // ── R02: Wrapped ring & wide unsigned u32 arithmetic ───────────────────────────────────────────

    @Test
    fun `R02 wrapped ring, boundary wrap, and wide unsigned u32 arithmetic without signed wrap`() {
        // Wrapped ring (write < trim): read=22 must NOT substitute for trim=800
        val wrappedBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 22L, writePage = 100L, trimPage = 800L,
            wrapState = 17L, capacityPages = 1000L, recordEstimate = 3600L,
            derivedWord = 0L, clocks = baseClocks,
        )
        for (pad4 in listOf(false, true)) {
            val s = parseVerified(SyntheticStrap.sealWhoop5Response(1, 34, 1, 1, wrappedBody, pad4 = pad4))
                as DataRangeReply.Result.Structured
            assertEquals("wrapped pad4=$pad4", 300L, s.backlogPages)
            assertEquals(22L, s.readPage)
            assertEquals(800L, s.trimPage)
        }

        // Boundary wrap: (0, 131071, 131072) -> 1
        assertEquals(1L to null, DataRangeReply.computeBacklogPages(0L, 131_071L, 131_072L))

        // Wide unsigned u32 arithmetic (no signed wrap / narrowing):
        // C=0xFFFFFFFE, trim=0xFFFFFFF0: write=1 -> 15; write=0x80000010 -> 0x8000001E
        assertEquals(
            15L to null,
            DataRangeReply.computeBacklogPages(
                writePage = 1L, trimPage = 0xFFFF_FFF0L, capacityPages = 0xFFFF_FFFEL,
                maxCapacity = 0xFFFF_FFFFL,
            ),
        )
        val wideResult = DataRangeReply.computeBacklogPages(
            writePage = 0x8000_0010L, trimPage = 0xFFFF_FFF0L, capacityPages = 0xFFFF_FFFEL,
            maxCapacity = 0xFFFF_FFFFL,
        )
        assertEquals(0x8000_001EL to null, wideResult)
        assertTrue("wide count must stay positive", wideResult.first!! > 0L)

        // Wire-level decode preserves full unsigned u32 words as positive Longs even when over ring ceiling
        val wideBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 0xFFFF_FFFDL, readPage = 0x8000_0020L, writePage = 0x8000_0010L,
            trimPage = 0xFFFF_FFF0L, wrapState = 0x8000_0001L, capacityPages = 0xFFFF_FFFEL,
            recordEstimate = 0xFFFF_FFFFL, derivedWord = 0x8000_0002L, clocks = baseClocks,
        )
        val wideParsed = parseVerified(SyntheticStrap.sealWhoop5Response(2, 34, 2, 1, wideBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(0xFFFF_FFFDL, wideParsed.boundaryPage)
        assertEquals(0x8000_0020L, wideParsed.readPage)
        assertEquals(0x8000_0010L, wideParsed.writePage)
        assertEquals(0xFFFF_FFF0L, wideParsed.trimPage)
        assertEquals(0x8000_0001L, wideParsed.wrapState)
        assertEquals(0xFFFF_FFFEL, wideParsed.capacityPages)
        assertEquals(0xFFFF_FFFFL, wideParsed.recordEstimate)
        assertEquals(DataRangeReply.RingFault.CAPACITY_OVER_CEILING, wideParsed.ringFault)
        assertNull(wideParsed.backlogPages)
    }

    // ── R03 & R04: Empty backlog & full-ring ambiguity control ─────────────────────────────────────

    @Test
    fun `R03 empty backlog yields 0 pages and 0 minutes distinct from null`() {
        val emptyBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 200L, writePage = 200L, trimPage = 200L,
            wrapState = 17L, capacityPages = 1024L, recordEstimate = 0L, derivedWord = 0L,
            clocks = listOf(baseClocks[0], baseClocks[3], baseClocks[3], baseClocks[3]),
        )
        val s = parseVerified(SyntheticStrap.sealWhoop5Response(3, 34, 3, 1, emptyBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(0L, s.backlogPages)
        assertEquals(0L, s.estimatedBacklogMinutes)
        assertNull(s.ringFault)
        assertEquals(0L, s.readout()!!.backlogPages)
        assertEquals(0L, s.readout()!!.estimatedMinutes)
        assertEquals(0x6B49_C400L, s.readout()!!.newestUnix)
    }

    @Test
    fun `R04 equal pointers with nonzero wrap and recordEstimate still yield 0 pages, and near-full yields cap-1`() {
        val ambiguousBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 200L, writePage = 200L, trimPage = 200L,
            wrapState = 17L, capacityPages = 1024L, recordEstimate = 15_360L, derivedWord = 15_360L,
            clocks = baseClocks,
        )
        val ambiguous = parseVerified(SyntheticStrap.sealWhoop5Response(4, 34, 4, 1, ambiguousBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(0L, ambiguous.backlogPages)
        assertEquals(0L, ambiguous.estimatedBacklogMinutes)
        assertNull("equal pointers did not use the record estimate", ambiguous.estimateBasis)
        assertEquals(17L, ambiguous.wrapState)
        assertEquals(15_360L, ambiguous.recordEstimate)

        val nearFullBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 200L, writePage = 199L, trimPage = 200L,
            wrapState = 17L, capacityPages = 1024L, recordEstimate = 15_000L, derivedWord = 15_000L,
            clocks = baseClocks,
        )
        val nearFull = parseVerified(SyntheticStrap.sealWhoop5Response(5, 34, 5, 1, nearFullBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(1023L, nearFull.backlogPages)
        assertEquals(250L, nearFull.estimatedBacklogMinutes)
    }

    // ── R05: All 6 ClockValidity cases, high-bit unsigned 2038+, Q15 fraction bounds ───────────────

    @Test
    fun `R05 classifies all 6 ClockValidity states, handles unsigned 0x80000001 without hard ceiling, and guards Q15 fractions`() {
        assertEquals(DataRangeReply.ClockValidity.SENTINEL_ZERO, DataRangeReply.classifyClock(0L, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.SENTINEL_ALL_ONES, DataRangeReply.classifyClock(0xFFFF_FFFFL, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.LOST_RTC_1970_1971, DataRangeReply.classifyClock(31_536_000L, wall, skew)) // 1971
        assertEquals(DataRangeReply.ClockValidity.LOST_RTC_1970_1971, DataRangeReply.classifyClock(63_071_999L, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.PRE_FLOOR, DataRangeReply.classifyClock(63_072_000L, wall, skew))          // 1972-01-01
        assertEquals(DataRangeReply.ClockValidity.PRE_FLOOR, DataRangeReply.classifyClock(1_262_044_800L, wall, skew))       // W4 2009
        assertEquals(DataRangeReply.ClockValidity.PRE_FLOOR, DataRangeReply.classifyClock(1_577_836_799L, wall, skew))       // 2019-12-31
        assertEquals(DataRangeReply.ClockValidity.FUTURE, DataRangeReply.classifyClock(wall + 49L * 3600L, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.FUTURE, DataRangeReply.classifyClock(wall + skew + 1L, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.VALID, DataRangeReply.classifyClock(wall + skew, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.VALID, DataRangeReply.classifyClock(wall + 40L * 3600L, wall, skew))

        // High-bit unsigned seconds 0x80000001 (2_147_483_649, year 2038):
        // FUTURE at wall=1.8B, VALID when wall=2_147_483_650 (proving no hard 2027/2030 ceiling!)
        assertEquals(DataRangeReply.ClockValidity.FUTURE, DataRangeReply.classifyClock(0x8000_0001L, wall, skew))
        assertEquals(DataRangeReply.ClockValidity.VALID, DataRangeReply.classifyClock(0x8000_0001L, 2_147_483_650L, skew))

        // Wire test with sentinel/future clocks + plausible derivedWord: backlog stays 300, no scan rescue
        val sentinelBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 352L, writePage = 500L, trimPage = 200L,
            wrapState = 17L, capacityPages = 1024L, recordEstimate = 4660L, derivedWord = 0x6B49_D100L,
            clocks = listOf(
                0L to 0L,
                0xFFFF_FFFFL to 16_384L,
                1_577_836_799L to 32_767L,
                (wall + skew + 1L) to 32_768L,
            ),
        )
        val s = parseVerified(SyntheticStrap.sealWhoop5Response(6, 34, 6, 1, sentinelBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(300L, s.backlogPages)
        assertEquals(DataRangeReply.ClockValidity.SENTINEL_ZERO, s.clocks[0].validity)
        assertEquals(DataRangeReply.ClockValidity.SENTINEL_ALL_ONES, s.clocks[1].validity)
        assertEquals(DataRangeReply.ClockValidity.PRE_FLOOR, s.clocks[2].validity)
        assertEquals(DataRangeReply.ClockValidity.FUTURE, s.newestPageClock.validity)
        // FUTURE newest is published so #928 future-clock guard fires
        assertEquals(wall + skew + 1L, s.readout()!!.newestUnix)

        // Sentinel newest is NOT published (never rescued by derivedWord!)
        val zeroNewestBody = SyntheticStrap.dataRangeBody(
            boundaryPage = 18L, readPage = 352L, writePage = 500L, trimPage = 200L,
            wrapState = 17L, capacityPages = 1024L, recordEstimate = 4660L, derivedWord = 0x6B49_D100L,
            clocks = listOf(0L to 0L, 0L to 0L, 0L to 0L, 0L to 0L),
        )
        val zeroNewest = parseVerified(SyntheticStrap.sealWhoop5Response(7, 34, 7, 1, zeroNewestBody, pad4 = true))
            as DataRangeReply.Result.Structured
        assertEquals(300L, zeroNewest.backlogPages)
        assertNull(zeroNewest.readout()!!.newestUnix)

        // Q15 fraction bounds: 0, 16384, 32767 valid; 32768, 65535, 65537, 0xFFFFFFFF -> null, raw preserved, no carry
        val q0 = DataRangeReply.RangeClock(wall, 0L, DataRangeReply.ClockValidity.VALID)
        val qHalf = DataRangeReply.RangeClock(wall, 16_384L, DataRangeReply.ClockValidity.VALID)
        val qMax = DataRangeReply.RangeClock(wall, 32_767L, DataRangeReply.ClockValidity.VALID)
        assertEquals(0.0, q0.fractionSeconds!!, 1e-12)
        assertEquals(0.5, qHalf.fractionSeconds!!, 1e-12)
        assertEquals(32_767.0 / 32_768.0, qMax.fractionSeconds!!, 1e-12)
        for (badFrac in listOf(32_768L, 65_535L, 65_537L, 0xFFFF_FFFFL)) {
            val c = DataRangeReply.RangeClock(wall, badFrac, DataRangeReply.ClockValidity.VALID)
            assertEquals("raw preserved for $badFrac", badFrac, c.rawFraction)
            assertEquals("no carry into seconds for $badFrac", wall, c.seconds)
            assertNull("out-of-range Q15 fraction $badFrac must be null", c.fractionSeconds)
        }
    }

    // ── Minutes estimate edge cases ────────────────────────────────────────────────────────────────

    @Test
    fun `minutes estimate rounds up ceil(recordEstimate div 60), returns 0 for empty, null for zero records or fault`() {
        assertEquals(0L, DataRangeReply.estimateBacklogMinutes(0L, 0L))
        assertEquals(0L, DataRangeReply.estimateBacklogMinutes(0L, 15_360L))
        assertNull(DataRangeReply.estimateBacklogMinutes(10L, 0L))
        assertEquals(1L, DataRangeReply.estimateBacklogMinutes(10L, 1L))
        assertEquals(1L, DataRangeReply.estimateBacklogMinutes(10L, 60L))
        assertEquals(2L, DataRangeReply.estimateBacklogMinutes(10L, 61L))
        assertEquals(119L, DataRangeReply.estimateBacklogMinutes(494L, 7_130L))
        assertNull(DataRangeReply.estimateBacklogMinutes(null, 7_130L))
    }

    // ── R06 (pure parser half) & R07: PENDING and failure shapes ───────────────────────────────────

    @Test
    fun `R06 adversarial full-B payload with status PENDING(2) stays Pending and never decodes body`() {
        val craftedPending = SyntheticStrap.sealWhoop5Response(0x20, 34, 0x05, 2, baseBody(), pad4 = true)
        val res = parseVerified(craftedPending)
        assertEquals(DataRangeReply.Result.Pending(craftedPending.size, originSeq = 5), res)
        assertNull(res.readout())
    }

    @Test
    fun `R07 failure statuses, zeroed rev-1 body, and omitted result byte never fall back or fabricate zero backlog`() {
        // result=0 + zero body
        val fail0 = SyntheticStrap.sealWhoop5Response(1, 34, 10, 0, ByteArray(65).also { it[0] = 1 }, pad4 = true)
        assertEquals(
            DataRangeReply.Result.Failed(DataRangeReply.FailureReason.RESULT_FAILURE, 0, 10),
            parseVerified(fail0),
        )
        // result=3 UNSUPPORTED
        val fail3 = SyntheticStrap.sealWhoop5Response(2, 34, 11, 3, ByteArray(0), pad4 = true)
        assertEquals(
            DataRangeReply.Result.Failed(DataRangeReply.FailureReason.RESULT_UNSUPPORTED, 3, 11),
            parseVerified(fail3),
        )
        // result=0xEE + full plausible B
        val failEE = SyntheticStrap.sealWhoop5Response(3, 34, 12, 0xEE, baseBody(), pad4 = true)
        assertEquals(
            DataRangeReply.Result.Failed(DataRangeReply.FailureReason.RESULT_UNKNOWN, 0xEE, 12),
            parseVerified(failEE),
        )
        // result=1 + rev-1 all-zero 64 B body -> Failed(ZERO_BODY), never backlog=0
        val zeroBody = SyntheticStrap.sealWhoop5Response(4, 34, 13, 1, ByteArray(65).also { it[0] = 1 }, pad4 = true)
        val zeroRes = parseVerified(zeroBody)
        assertEquals(DataRangeReply.Result.Failed(DataRangeReply.FailureReason.ZERO_BODY, 1, 13), zeroRes)
        assertNull(zeroRes.readout())

        // Omitted result byte entirely (inner = [0x24, strapSeq, 34, originSeq], declLen = 8, size = 16):
        // must NOT read CRC32 byte at index 12 as result!
        val omittedResult = SyntheticStrap.sealWhoop5Frame(
            type = 0x24, strapSeq = 5, cmd = 34, payload = byteArrayOf(14), pad4 = false,
        )
        assertTrue("frame itself is CRC-valid", Framing.verifyFrame(omittedResult, DeviceFamily.WHOOP5).ok)
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.TRUNCATED, omittedResult.size),
            parseVerified(omittedResult),
        )
    }

    // ── R08: Unknown rev-2 HeuristicFallback vs strict Malformed negative controls ─────────────────

    @Test
    fun `R08 unknown rev-2 69B body uses body-only HeuristicFallback and never reads header or CRC32`() {
        val rev2Body = ByteArray(69).also { b ->
            b[0] = 2
            putU32(b, 5, 352L)
            putU32(b, 9, 500L)
            putU32(b, 13, 200L)
            putU32(b, 21, 1024L)
            putU32(b, 33, 0x6800_0000L)
            putU32(b, 57, 0x6900_0000L)
            b[65] = 5; b[66] = 6; b[67] = 7; b[68] = 8
        }
        val frame = SyntheticStrap.sealWhoop5Response(0x3D, 34, 0x13, 1, rev2Body, pad4 = false)
        val res = parseVerified(frame) as DataRangeReply.Result.HeuristicFallback
        assertEquals(DataRangeReply.MODE_HEURISTIC, res.parseMode)
        assertEquals(DataRangeReply.FallbackReason.UNKNOWN_REVISION, res.reason)
        assertEquals(2, res.revision)
        assertEquals(69, res.bodyLength)
        assertEquals(0x6900_0000L, res.newestUnix)
        assertEquals(0x6800_0000L, res.oldestUnix)
        assertNull(res.backlogPages)
        assertNull(res.estimatedMinutes)

        // Body-only isolation control: rev-2 body with zero timestamps, even if the last 4 bytes (CRC32)
        // are crafted to equal a plausible unix timestamp (using explicit integrityOk=true):
        // scanner MUST NOT see CRC32 bytes!
        val emptyRev2 = SyntheticStrap.sealWhoop5Response(0x3E, 34, 0x14, 1, byteArrayOf(2, 0, 0, 0, 0), pad4 = false)
        putU32(emptyRev2, emptyRev2.size - 4, 0x6A00_0000L) // overwrite CRC32 with plausible 2026 timestamp
        val isolated = DataRangeReply.parse(emptyRev2, DeviceFamily.WHOOP5, integrityOk = true, wallNowUnix = wall, futureSkewSeconds = skew)
            as DataRangeReply.Result.HeuristicFallback
        assertNull("CRC32 trailer must never be scanned", isolated.newestUnix)
        assertNull("CRC32 trailer must never be scanned", isolated.oldestUnix)
    }

    @Test
    fun `R08 a single heuristic timestamp cannot also be the oldest bound`() {
        val body = ByteArray(69).also {
            it[0] = 2
            putU32(it, 33, 0x6800_0000L)
        }
        val frame = SyntheticStrap.sealWhoop5Response(0x31, 34, 7, 1, body)
        val readout = parseVerified(frame).readout()!!
        assertEquals(0x6800_0000L, readout.newestUnix)
        assertNull(readout.oldestUnix)
    }

    @Test
    fun `R08 negative controls return Malformed and never invoke HeuristicFallback`() {
        val good = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = true)

        // 1. Rev-1 64 B truncated (re-sealed with valid CRCs) -> Malformed(TRUNCATED_OR_BAD_REV1_LENGTH)
        val truncRev1 = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody().copyOf(64), pad4 = false)
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.TRUNCATED_OR_BAD_REV1_LENGTH, truncRev1.size),
            parseVerified(truncRev1),
        )

        // 2. Rev-1 67 B with nonzero pad bytes -> Malformed(NONZERO_PAD)
        val nonzeroPad = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody() + byteArrayOf(0, 1), pad4 = false)
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.NONZERO_PAD, nonzeroPad.size),
            parseVerified(nonzeroPad),
        )

        // 3. Flipped CRC32 -> Malformed(INTEGRITY)
        val badCrc32 = good.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.INTEGRITY, badCrc32.size),
            parseVerified(badCrc32),
        )

        // 4. Flipped header CRC16 -> Malformed(INTEGRITY)
        val badCrc16 = good.copyOf().also { it[6] = (it[6].toInt() xor 0x01).toByte() }
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.INTEGRITY, badCrc16.size),
            parseVerified(badCrc16),
        )

        // 5. Truncated full padded frame without resealing -> Malformed(INTEGRITY)
        val rawTrunc = good.copyOf(60)
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.INTEGRITY, rawTrunc.size),
            parseVerified(rawTrunc),
        )

        // 6. EVENT(0x30) BLE_REALTIME_HR_OFF(34) on BOTH WHOOP 5 and WHOOP 4 -> Malformed(NOT_COMMAND_RESPONSE)
        val event5 = SyntheticStrap.sealWhoop5Response(
            0x31, 34, 0x07, 1, baseBody(), pad4 = true, type = SyntheticStrap.TYPE_EVENT,
        )
        assertFalse(DataRangeReply.isDataRangeResponseCandidate(event5, DeviceFamily.WHOOP5))
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.NOT_COMMAND_RESPONSE, event5.size),
            parseVerified(event5, DeviceFamily.WHOOP5),
        )
        // Real WHOOP 4 EVENT(0x30) BLE_REALTIME_HR_OFF(34) capture from DataRangeScanTest
        val realW4Event34 = hex("aa100057305d22009968526a083900001d2e2263")
        assertFalse(DataRangeReply.isDataRangeResponseCandidate(realW4Event34, DeviceFamily.WHOOP4))
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.NOT_COMMAND_RESPONSE, realW4Event34.size),
            parseVerified(realW4Event34, DeviceFamily.WHOOP4),
        )

        // 7. Wrong opcode (e.g. GET_BATTERY_LEVEL = 26) -> Malformed(NOT_DATA_RANGE)
        val wrongOp = SyntheticStrap.sealWhoop5Response(0x31, 26, 0x07, 1, baseBody(), pad4 = true)
        assertFalse(DataRangeReply.isDataRangeResponseCandidate(wrongOp, DeviceFamily.WHOOP5))
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.NOT_DATA_RANGE, wrongOp.size),
            parseVerified(wrongOp),
        )

        // 8. Puffin alias 0x26 is NOT valid on WHOOP 4
        val aliasOnW4 = SyntheticStrap.sealWhoop4Response(
            0x31, 34, 0x07, 1, baseBody(), type = DataRangeReply.PACKET_TYPE_PUFFIN_COMMAND_RESPONSE,
        )
        assertFalse(DataRangeReply.isDataRangeResponseCandidate(aliasOnW4, DeviceFamily.WHOOP4))
        assertEquals(
            DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.NOT_COMMAND_RESPONSE, aliasOnW4.size),
            parseVerified(aliasOnW4, DeviceFamily.WHOOP4),
        )
    }

    // ── R09: Invalid ring geometry stays Structured with ringFault & null backlog ──────────────────

    @Test
    fun `R09 invalid capacity and out-of-range pointers yield Structured with ringFault, null backlog, no fallback`() {
        val cases = listOf(
            Triple(500L to 200L, 0L, DataRangeReply.RingFault.CAPACITY_ZERO),
            Triple(500L to 200L, 0x0100_0000L, DataRangeReply.RingFault.CAPACITY_OVER_CEILING),
            Triple(1024L to 200L, 1024L, DataRangeReply.RingFault.POINTER_BEYOND_CAPACITY),
            Triple(500L to 1024L, 1024L, DataRangeReply.RingFault.POINTER_BEYOND_CAPACITY),
        )
        for ((wt, cap, expectedFault) in cases) {
            val body = SyntheticStrap.dataRangeBody(
                boundaryPage = 18L, readPage = 352L, writePage = wt.first, trimPage = wt.second,
                wrapState = 17L, capacityPages = cap, recordEstimate = 4660L, derivedWord = 0x6B49_D100L,
                clocks = baseClocks,
            )
            val s = parseVerified(SyntheticStrap.sealWhoop5Response(1, 34, 1, 1, body, pad4 = true))
                as DataRangeReply.Result.Structured
            assertEquals("fault for wt=$wt cap=$cap", expectedFault, s.ringFault)
            assertNull("backlogPages must be null for $expectedFault", s.backlogPages)
            assertNull("estimatedBacklogMinutes must be null for $expectedFault", s.estimatedBacklogMinutes)
            assertNull("estimateBasis must be null for $expectedFault", s.estimateBasis)
            assertNull("readout.backlogPages must be null for $expectedFault", s.readout()!!.backlogPages)
            assertEquals("readout.ringFault", expectedFault, s.readout()!!.ringFault)
            assertTrue("logLine must name ringFault", DataRangeReply.logLine(s).contains("ringFault=$expectedFault"))
        }
    }

    // ── R10 (totality fuzz): prefixes 0..90, cmdOff -1..90, 500 seeded random byte arrays ──────────

    @Test
    fun `R10 totality across all prefix lengths 0 to 90, cmdOff -1 to 90, and 500 seeded random byte arrays`() {
        val validFrame = SyntheticStrap.sealWhoop5Response(0x31, 34, 0x07, 1, baseBody(), pad4 = true)
        val extended = validFrame + ByteArray(6)

        for (len in 0..90) {
            val prefix = extended.copyOf(len)
            for (family in DeviceFamily.entries) {
                val res = parseVerified(prefix, family)
                assertNotNull(DataRangeReply.logLine(res))
                res.readout()
            }
        }

        for (cmdOff in -1..90) {
            val res = DataRangeReply.parse(
                frame = validFrame,
                cmdOff = cmdOff,
                allowPuffinTypeAlias = true,
                payloadLimit = validFrame.size - 4,
                integrityOk = true,
                wallNowUnix = wall,
                futureSkewSeconds = skew,
            )
            assertNotNull(DataRangeReply.logLine(res))
        }

        // Edge integer boundaries on explicit overload
        val maxOff = DataRangeReply.parse(
            frame = validFrame,
            cmdOff = Int.MAX_VALUE,
            allowPuffinTypeAlias = true,
            payloadLimit = Int.MAX_VALUE,
            integrityOk = true,
            wallNowUnix = Long.MAX_VALUE,
            futureSkewSeconds = Long.MAX_VALUE,
        )
        assertTrue(maxOff is DataRangeReply.Result.Malformed)

        // A negative payload limit must not wrap when reserving space for the result byte.
        for (cmdOff in listOf(10, Int.MAX_VALUE)) {
            assertEquals(
                DataRangeReply.Result.Malformed(DataRangeReply.MalformedReason.TRUNCATED, validFrame.size),
                DataRangeReply.parse(
                    frame = validFrame,
                    cmdOff = cmdOff,
                    allowPuffinTypeAlias = true,
                    payloadLimit = Int.MIN_VALUE,
                    integrityOk = true,
                    wallNowUnix = wall,
                ),
            )
        }

        val rng = Random(0x5EED_CAFE_2026L)
        repeat(500) {
            val size = rng.nextInt(120)
            val bytes = ByteArray(size).also { rng.nextBytes(it) }
            for (family in DeviceFamily.entries) {
                val resTrue = DataRangeReply.parse(bytes, family, integrityOk = true, wallNowUnix = wall, futureSkewSeconds = skew)
                val resFalse = DataRangeReply.parse(bytes, family, integrityOk = false, wallNowUnix = wall, futureSkewSeconds = skew)
                assertNotNull(DataRangeReply.logLine(resTrue))
                assertNotNull(DataRangeReply.logLine(resFalse))
                assertTrue("integrityOk=false must always yield Malformed", resFalse is DataRangeReply.Result.Malformed)
            }
        }
    }

    private fun putU32(dst: ByteArray, offset: Int, value: Long) {
        for (k in 0..3) dst[offset + k] = ((value shr (8 * k)) and 0xFFL).toByte()
    }

    private data class Quad(val name: String, val family: DeviceFamily, val wallNow: Long, val frame: ByteArray)
}
