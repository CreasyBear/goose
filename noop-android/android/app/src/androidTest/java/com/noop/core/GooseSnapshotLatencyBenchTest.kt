package com.noop.core

import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil

/**
 * R6-02a honest-floor latency bench (R6 §2.4), end to end on the device: Kotlin builds the arguments, calls the real
 * `CoreRuntime.call("goose.benchSnapshot", …)` → `SwiftCore.call` → JNI → `Bridge.call` (semaphore + `Task.detached`) →
 * Swift snapshot build + encode → `JNIText` UTF-16 → Kotlin `JSONObject` parse and decode of every sample array (JSON
 * numbers, or base64 little-endian `Float32` through a `ByteBuffer`). Per screen × encoding: one discarded first call,
 * then [ITERATIONS] warm and [ITERATIONS] cold ("data bump") calls. Logs one `GooseBench` line per series, with the
 * Swift compute+encode vs JNI bridge vs Kotlin decode split, and one `HONEST-FLOOR:` verdict per screen. Off-main
 * (`Dispatchers.IO`), as every `goose.*` op must be (tools/perf/p07_main_thread.py). The op exists only in a bench build
 * of the core: run with `NOOP_BENCH=1` in the environment so `buildSwiftCore` compiles it in (production libgoose_core.so
 * carries no bench code).
 */
@RunWith(AndroidJUnit4::class)
class GooseSnapshotLatencyBenchTest {
    private data class Sample(val totalMs: Double, val swiftMs: Double, val bridgeMs: Double, val decodeMs: Double)

    @Test
    fun snapshotLatencyAcrossFiveScreensAndBothEncodings() = runBlocking {
        assertTrue("libgoose_core.so must load", CoreRuntime.available)
        val worst = linkedMapOf<String, Double>()
        for (screen in SCREENS) {
            val decoded = mutableMapOf<String, List<FloatArray>>()
            for (encoding in ENCODINGS) {
                val series = mutableMapOf("warm" to mutableListOf<Sample>(), "cold" to mutableListOf<Sample>())
                var bytes = 0
                var firstMs = 0.0
                for (k in 0..2 * ITERATIONS) {
                    val mode = if (k == 0 || k % 2 == 1) "warm" else "cold"
                    val args = JSONObject().put("screen", screen).put("encoding", encoding)
                        .put("cold", mode == "cold").put("bump", k).toString()
                    val t0 = System.nanoTime()
                    val answer = withContext(Dispatchers.IO) { CoreRuntime.call("goose.benchSnapshot", args) }
                    val t1 = System.nanoTime()
                    val o = JSONObject(answer ?: "null")
                    val arrays = mutableListOf<FloatArray>()
                    collectFloatArrays(o.getJSONObject("snapshot"), encoding, arrays)
                    val t2 = System.nanoTime()
                    assertFalse("$screen/$encoding: ${o.optString("error")}", o.has("error"))
                    val callMs = (t1 - t0) / 1e6
                    val swiftMs = (o.getLong("computeNs") + o.getLong("encodeNs")) / 1e6
                    val sample = Sample(callMs + (t2 - t1) / 1e6, swiftMs, callMs - swiftMs, (t2 - t1) / 1e6)
                    if (k == 0) {
                        bytes = o.getInt("bytes")
                        firstMs = sample.totalMs
                        decoded[encoding] = arrays
                    } else {
                        series.getValue(mode).add(sample)
                    }
                }
                for ((mode, list) in series) {
                    Log.i(TAG, "screen=$screen encoding=$encoding mode=$mode n=${list.size} bytes=$bytes first=${fmt(firstMs)} " +
                        "total{${stats(list.map { it.totalMs })}} swift{${stats(list.map { it.swiftMs })}} " +
                        "bridge{${stats(list.map { it.bridgeMs })}} decode{${stats(list.map { it.decodeMs })}}")
                    worst["$screen/$encoding"] = maxOf(worst["$screen/$encoding"] ?: 0.0, pct(list.map { it.totalMs }, 0.95))
                }
                if (screen == "today" && encoding == "json") {
                    Log.i(TAG, "today json bytes=$bytes ceiling=$TODAY_MAX_BYTES ${if (bytes <= TODAY_MAX_BYTES) "within" else "OVER"}")
                }
            }
            // Both encodings carry the same Float32 values: JSON prints each Float in its shortest round-trip form.
            val json = decoded.getValue("json")
            val b64 = decoded.getValue("base64_f32")
            assertEquals("$screen array count", json.size, b64.size)
            json.indices.forEach { assertTrue("$screen array $it differs between encodings", json[it].contentEquals(b64[it])) }
            if (screen == "today") assertTrue("today carries 12 channels × 2 arrays of 512", json.count { it.size == 512 } >= 24)
            val p95 = minOf(worst.getValue("$screen/json"), worst.getValue("$screen/base64_f32"))
            Log.i(TAG, "HONEST-FLOOR: $screen p95=${fmt(p95)} ms (json ${fmt(worst.getValue("$screen/json"))}, " +
                "base64_f32 ${fmt(worst.getValue("$screen/base64_f32"))}; gate $GATE_MS ms: " +
                "${if (p95 <= GATE_MS) "full GooseAppState snapshot" else "Core* numeric records + base64 Float32"})")
        }
    }

    /** Every sample array in the snapshot (the `F32` fields), depth first: JSON numbers, or base64 little-endian Float32. */
    private fun collectFloatArrays(node: Any?, encoding: String, out: MutableList<FloatArray>) {
        when (node) {
            is JSONObject -> node.keys().asSequence().sorted().forEach { key ->
                val value = node.get(key)
                when {
                    key !in F32_KEYS -> collectFloatArrays(value, encoding, out)
                    encoding == "json" -> (value as JSONArray).let { a -> out += FloatArray(a.length()) { a.getDouble(it).toFloat() } }
                    else -> {
                        val buf = ByteBuffer.wrap(Base64.decode(value as String, Base64.NO_WRAP)).order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer()
                        out += FloatArray(buf.remaining()).also { buf.get(it) }
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collectFloatArrays(node.get(i), encoding, out)
        }
    }

    private fun pct(xs: List<Double>, p: Double): Double = xs.sorted()[maxOf(0, ceil(p * xs.size).toInt() - 1)]
    private fun stats(xs: List<Double>) = "p50=${fmt(pct(xs, 0.50))} p95=${fmt(pct(xs, 0.95))} p99=${fmt(pct(xs, 0.99))}"
    private fun fmt(x: Double) = String.format(java.util.Locale.US, "%.3f", x)

    private companion object {
        const val TAG = "GooseBench"
        const val ITERATIONS = 50
        const val GATE_MS = 2.0 // tools/perf/budgets.json goose_snapshot_p95_ms
        const val TODAY_MAX_BYTES = 98_304 // tools/perf/budgets.json today_snapshot_max_bytes
        val SCREENS = listOf("today", "substances", "doseDetail", "foodDay", "trends")
        val ENCODINGS = listOf("json", "base64_f32")
        /** The snapshot fields `CoreGooseBench.F32` encodes. */
        val F32_KEYS = setOf("samples", "rawCanonicalSamples", "twin", "forecast", "kdeGrid", "kdeWith", "kdeWithout", "energyFlux",
            "canonicalSamples", "values", "rolling7", "pkMean")
    }
}
