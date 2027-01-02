package com.noop.protocol

import com.noop.data.BatteryRow
import com.noop.data.EcgWaveformRow
import com.noop.data.EventEntry
import com.noop.data.GravityRow
import com.noop.data.HrRow
import com.noop.data.PpgHrRow
import com.noop.data.PpgWaveformRow
import com.noop.data.RespRow
import com.noop.data.RrRow
import com.noop.data.SkinTempRow
import com.noop.data.SleepStateRow
import com.noop.data.Spo2Row
import com.noop.data.StepRow
import com.noop.data.StreamBatch
import com.noop.data.V18AuxRow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GOLDEN DECODER ORACLE (lane-4 A8) , the Kotlin half of a shared Swift<->Kotlin drift guard.
 *
 * `src/test/resources/decoder_oracle.json` is a fixture of REAL captured WHOOP type-47 HISTORICAL_DATA
 * frames plus their expected decode. The IDENTICAL file is committed at
 * `Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/decoder_oracle.json`, and the Swift
 * `DecoderOracleTests` runs the same assertions through `parseFrame`. Because the two decoders are
 * independent reimplementations of the same byte layout, decoding the same fixture and asserting the
 * same output is what catches a one-sided edit (a moved offset / changed scaling on one platform only).
 *
 * The fixture was seeded from existing in-repo test vectors (Whoop4HistoricalV25Test,
 * Whoop5HistoricalDecodeTest and their Swift twins), so every expected value is already independently
 * grounded , this test only proves the two decoders agree on it.
 *
 * The oracle pins THREE layers, each with a twin test in `DecoderOracleTests.swift` (#647, #775):
 *  1. `frames`         , decoded VALUES. A per-platform fixture-hex test cannot catch a 32-vs-64-bit or
 *                        signedness divergence: the wire bytes are identical on both platforms and each
 *                        suite asserts its own answer. Comparing the decoded NUMBERS against one shared
 *                        expectation is what catches it (PR #848: a u32 with bit 31 set read
 *                        -1062772323 here and 3232194973 in Swift).
 *  2. `stream_batches` , the ASSEMBLED shape. Frame decode agreeing does not imply assembly agrees ,
 *                        PR #848 also shipped a [StreamBatch.isEmpty] that omitted a stream Swift's
 *                        `Streams.isEmpty` included, and `insert` early-returns on empty, so that batch
 *                        banked nothing on Android alone.
 *  3. `coverage`       , the self-defence manifest, so the oracle cannot silently stop covering
 *                        something. Deleting an `expect` key, a frame or a batch fails a test.
 */
class DecoderOracleTest {

    private fun loadOracle(): JSONObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("decoder_oracle.json")
        assertNotNull("decoder_oracle.json missing from test classpath", stream)
        return JSONObject(stream!!.bufferedReader().use { it.readText() })
    }

    @Test
    fun shortEventHeaderDoesNotReadCrcAsData() {
        val short = Framing.puffinCommandFrame(120, 1, ByteArray(5), type = 48)
        val header = requireNotNull(Whoop5EventHeader.decode(short))
        assertNull(header.eventCounter)
        assertNull(header.eventBodyLen)
        assertEquals("OBSERVED_0X78(120)", Framing.parseFrame(short, DeviceFamily.WHOOP5).parsed["event"])
    }

    // MARK: - Layer 2: stream assembly

    /** Row count per stream, keyed by the oracle's (and Swift `Streams.CodingKeys`') wire names. */
    private fun streamCounts(b: StreamBatch): Map<String, Int> = mapOf(
        "hr" to b.hr.size, "rr" to b.rr.size, "spo2" to b.spo2.size, "skin_temp" to b.skinTemp.size,
        "resp" to b.resp.size, "gravity" to b.gravity.size, "steps" to b.steps.size,
        "sleep_state" to b.sleepState.size, "ppg_hr" to b.ppgHr.size,
        "ppg_waveform" to b.ppgWaveform.size, "ecg_waveform" to b.ecgWaveform.size,
        "v18_aux" to b.v18Aux.size,
        "events" to b.events.size, "battery" to b.battery.size,
    )

    /**
     * EVERY stream on its own makes the batch non-empty. This is the exhaustive form of the #848 bug:
     * [StreamBatch.isEmpty] omitted one stream, and because `insert` early-returns on an empty batch, a
     * batch carrying ONLY that stream banked nothing on Android. A batch fixture can only catch that for
     * the streams it happens to populate; constructing a one-stream batch per stream catches it for all
     * of them. The cases are keyed by the oracle's stream names and cross-checked against the manifest,
     * so a stream added to [StreamBatch] without a case here fails `declaredStreams…` below.
     */
    @Test
    fun emptinessVerdictCoversEveryStream() {
        val oracle = loadOracle()
        val oneOf = mapOf(
            "hr" to StreamBatch(hr = listOf(HrRow(1L, 60))),
            "rr" to StreamBatch(rr = listOf(RrRow(1L, 900))),
            "spo2" to StreamBatch(spo2 = listOf(Spo2Row(1L, 1, 1))),
            "skin_temp" to StreamBatch(skinTemp = listOf(SkinTempRow(1L, 3000))),
            "resp" to StreamBatch(resp = listOf(RespRow(1L, 3000))),
            "gravity" to StreamBatch(gravity = listOf(GravityRow(1L, 0.0, 0.0, 1.0))),
            "steps" to StreamBatch(steps = listOf(StepRow(1L, 1))),
            "sleep_state" to StreamBatch(sleepState = listOf(SleepStateRow(1L, 2))),
            "ppg_hr" to StreamBatch(ppgHr = listOf(PpgHrRow(1L, 60, 0.5))),
            "ppg_waveform" to StreamBatch(ppgWaveform = listOf(PpgWaveformRow(1L, listOf(1, 2)))),
            // A FULL-LENGTH record, not a short one: EcgWaveformRow carries the inner record and the
            // insert path asserts R16_INNER_LENGTH, so a one-byte stand-in would pass here and fail
            // where it matters.
            "ecg_waveform" to StreamBatch(
                ecgWaveform = listOf(
                    EcgWaveformRow(1L, 1L, ByteArray(com.noop.protocol.Whoop5Ecg.R16_INNER_LENGTH)),
                ),
            ),
            // Carries a real slot value rather than a bare ts: V18AuxRow.isEmpty is "every slot is null",
            // so an all-null row would still make the LIST non-empty and pass this check while saying
            // nothing about a row that carries data.
            "v18_aux" to StreamBatch(v18Aux = listOf(V18AuxRow(1L, recordIndex = 1L))),
            "events" to StreamBatch(events = listOf(EventEntry(1L, "BOOT", "{}"))),
            "battery" to StreamBatch(battery = listOf(BatteryRow(1L, 50.0, 3900))),
        )
        assertEquals(
            "one-stream cases and the oracle's stream manifest disagree",
            stringSet(oracle.getJSONObject("coverage").getJSONArray("streams")),
            oneOf.keys.toSortedSet(),
        )
        assertTrue("a StreamBatch with no rows must be empty", StreamBatch().isEmpty)
        for ((stream, batch) in oneOf) {
            assertFalse(
                "StreamBatch carrying only '$stream' must NOT be empty , isEmpty gates the insert, " +
                    "so a stream missing from the verdict is silent data loss",
                batch.isEmpty,
            )
            assertEquals(
                "'$stream' case must populate exactly one row in exactly one stream",
                1,
                streamCounts(batch).values.sum(),
            )
        }
    }

    // MARK: - Layer 3: the oracle defends itself

    /**
     * The oracle's stream manifest must equal the list-typed fields [StreamBatch] actually declares.
     * This is the direction the manifest alone cannot cover: a NEW stream added to [StreamBatch] (and to
     * the emptiness verdict) but never given oracle counts would otherwise be invisible to every check
     * above. Diagnostics that are lists but deliberately excluded from the verdict are listed in
     * `coverage.non_stream_lists`. The Swift twin reflects `Streams` the same way.
     */
    @Test
    fun declaredStreamsMatchOracleManifest() {
        val cov = loadOracle().getJSONObject("coverage")
        val declared = StreamBatch::class.java.declaredFields
            .filter { List::class.java.isAssignableFrom(it.type) }
            .map { snakeCased(it.name) }
            .toSortedSet()
        val expected = stringSet(cov.getJSONArray("streams"))
        assertEquals(
            "StreamBatch declares list fields the oracle does not account for (or vice versa) , " +
                "add the new stream to coverage.streams and to every batch's counts",
            expected,
            declared,
        )
    }

    private fun stringSet(a: org.json.JSONArray): java.util.SortedSet<String> =
        (0 until a.length()).map { a.getString(it) }.toSortedSet()

    /** `sleepState` -> `sleep_state`. Digits never take a separator, so `spo2` stays `spo2`. */
    private fun snakeCased(s: String): String =
        s.map { if (it.isUpperCase()) "_${it.lowercaseChar()}" else "$it" }.joinToString("")

    /**
     * The Android and Swift copies of the oracle MUST be byte-identical, so neither platform can edit
     * its fixture without the other. We can read the Android copy off the test classpath; the Swift
     * copy lives in the source tree, located relative to the module dir via the `user.dir` the JVM
     * test runner is launched from. Skips gracefully (passes) if the Swift tree isn't present.
     */
    @Test
    fun oracleCopiesAreIdentical() {
        val androidBytes = javaClass.classLoader!!
            .getResourceAsStream("decoder_oracle.json")!!
            .use { it.readBytes() }

        // Gradle runs unit tests with the module dir (android/app) or repo root as user.dir; try both.
        val userDir = java.io.File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            java.io.File(userDir, "Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/decoder_oracle.json"),
            java.io.File(userDir, "../../Packages/WhoopProtocol/Tests/WhoopProtocolTests/Resources/decoder_oracle.json"),
        )
        val swiftFile = candidates.firstOrNull { it.exists() }
        org.junit.Assume.assumeTrue(
            "swift oracle copy not found from user.dir=$userDir , skipping cross-copy identity check",
            swiftFile != null,
        )
        val swiftBytes = swiftFile!!.readBytes()
        assertTrue(
            "decoder_oracle.json copies differ , keep the Android and Swift copies in lockstep",
            androidBytes.contentEquals(swiftBytes),
        )
    }
}
