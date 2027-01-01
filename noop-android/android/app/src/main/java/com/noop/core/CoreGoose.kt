package com.noop.core

import android.util.Log
import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendsDto
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Android's door into the shared Swift `GooseAppState` snapshots (R6 §2.2-2.4): the five `goose.*` ops behind the one
 * `CoreCall` JNI entry point. Every entry point is `suspend` and crosses into [Dispatchers.IO] itself, so no caller on
 * the main thread or in composition can block on JNI (`tools/perf/p07_main_thread.py`, `GOOSE_OP_ON_MAIN`). The JSON
 * argument and answer shapes live in [CoreGooseWire]; sample arrays arrive as [Float32Base64].
 *
 * HONEST-FLOOR (R6-02a): Today, Substances and Dose detail answer `Core*` numerical records (Kotlin keeps its own
 * presentation); Food day and Trends answer their full snapshots.
 */
object CoreGoose {
    const val TODAY_CORE = "goose.todayCore"
    const val SUBSTANCES_CORE = "goose.substancesCore"
    const val FOOD_DAY = "goose.foodDay"
    const val TRENDS = "goose.trends"
    const val DOSE_COMMIT_PREVIEW = "goose.doseCommitPreview"
    const val VITAL_BANDS = "goose.vitalBands"
    const val FOOD_TARGETS = "goose.foodTargets"
    const val CHECKIN_SUMMARY = "goose.checkinSummary"
    const val NEW_COMPOUND_ASSUMES = "goose.newCompoundAssumes"

    private const val TAG = "CoreGoose"

    /** Whether the native core is loaded (or a test seam stands in for it). Without it every op throws [CoreGooseException]. */
    val available: Boolean
        get() = callSeam != null || CoreRuntime.available

    /**
     * Test-only stand-in for JNI: when set, it answers in place of the entry point's own `CoreRuntime.call`, on the same
     * thread, so a JVM test can record which thread the call really ran on. Null in production.
     */
    @Volatile
    internal var callSeam: ((op: String, args: String) -> String?)? = null

    // Each entry point names its own op at the `CoreRuntime.call` site inside its own `withContext(Dispatchers.IO)`, so
    // `tools/perf/p07_main_thread.py` sees the op and the boundary together: drop the `withContext` and every caller on
    // main or in composition is flagged (review R6-02c-1 F-1).

    suspend fun todayCore(input: CoreGooseWire.TodayInputs): CoreGooseWire.CoreTodaySnapshot = withContext(Dispatchers.IO) {
        timed(TODAY_CORE, { CoreGooseWire.encode(input) }, { CoreRuntime.call(TODAY_CORE, it) }) { CoreGooseWire.decodeCoreToday(it) }
    }

    suspend fun substancesCore(input: CoreGooseWire.SubstancesInputs): CoreGooseWire.CoreSubstancesSnapshot =
        withContext(Dispatchers.IO) {
            timed(SUBSTANCES_CORE, { CoreGooseWire.encode(input) }, { CoreRuntime.call(SUBSTANCES_CORE, it) }) {
                CoreGooseWire.decodeCoreSubstances(it)
            }
        }

    suspend fun foodDay(input: CoreGooseWire.FoodDayArgs): CoreGooseWire.FoodDaySnapshot = withContext(Dispatchers.IO) {
        timed(FOOD_DAY, { CoreGooseWire.encode(input) }, { CoreRuntime.call(FOOD_DAY, it) }) { CoreGooseWire.decodeFoodDay(it) }
    }

    suspend fun trends(input: CoreGooseWire.TrendsInputs): TrendsDto = withContext(Dispatchers.IO) {
        timed(TRENDS, { CoreGooseWire.encode(input) }, { CoreRuntime.call(TRENDS, it) }) {
            GoldenSnapshotContract.json.decodeFromString(TrendsDto.serializer(), it.toString())
        }
    }

    /** A strength with its unit, sent for a vial that has no mg/mL (one in IU). */
    @kotlinx.serialization.Serializable
    data class DrawStrengthDto(val perMl: Double, val unit: com.noop.data.DoseUnitCode)

    /** A draw in mg has [concentrationMgPerMl]; a draw from a vial in IU has [strength] in its place. */
    @kotlinx.serialization.Serializable
    data class SyringeDrawDto(
        val units: Double,
        val milliliters: Double,
        val concentrationMgPerMl: Double? = null,
        val strength: DrawStrengthDto? = null,
        val lotId: String,
        val lotLabel: String,
    )

    @kotlinx.serialization.Serializable
    data class DoseCommitPreviewResponse(
        val draftHash: String,
        val sentence: String,
        val spoken: String,
        val draw: SyringeDrawDto? = null,
        val blockers: List<String> = emptyList(),
        /** True when [blockers] are only "Was it taken from this vial?". The reader is strict, so the answer needs the field. */
        val asksIfTaken: Boolean? = null,
        /** True for a compound that the core does not know: nobody could check that its unit measures it. Only told when it was asked. */
        val unitNotChecked: Boolean? = null,
    )

    @kotlinx.serialization.Serializable
    data class VitalBandDto(
        val metricKey: String,
        val value: Double? = null,
        val unit: String,
        val low: Double? = null,
        val high: Double? = null,
        val axisMin: Double? = null,
        val axisMax: Double? = null,
        val historyState: kotlinx.serialization.json.JsonElement,
        val inUsualRange: Boolean? = null,
    ) {
        val isNone: Boolean
            get() = (historyState as? kotlinx.serialization.json.JsonObject)?.containsKey("none") == true
        val isWarmingUp: Boolean
            get() = (historyState as? kotlinx.serialization.json.JsonObject)?.containsKey("warmingUp") == true
        val isCalibrated: Boolean
            get() = (historyState as? kotlinx.serialization.json.JsonObject)?.containsKey("calibrated") == true
        val measuredNights: Int
            get() {
                val obj = historyState as? kotlinx.serialization.json.JsonObject ?: return 0
                val inner = (obj["warmingUp"] ?: obj["calibrated"]) as? kotlinx.serialization.json.JsonObject ?: return 0
                return (inner["measuredNights"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
            }
        val requiredNights: Int
            get() {
                val obj = historyState as? kotlinx.serialization.json.JsonObject ?: return 14
                val inner = obj["warmingUp"] as? kotlinx.serialization.json.JsonObject ?: return 14
                return (inner["requiredNights"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 14
            }
    }

    @kotlinx.serialization.Serializable
    data class VitalBandsResponse(val bands: List<VitalBandDto>)

    @kotlinx.serialization.Serializable
    data class FoodTargetsDto(
        val fiberTargetGrams: Double,
        val fiberFloorGrams: Double,
        val fiberPer1000Kcal: Double,
        val citation: String,
    )

    @kotlinx.serialization.Serializable
    data class CheckinSummaryDto(
        val answered: Int,
        val total: Int,
    )

    data class VitalBandMetricInput(
        val metricKey: String,
        val value: Double?,
        val unit: String,
        val history: List<Double?>,
        val populationLow: Double,
        val populationHigh: Double,
    )

    /**
     * Pure preview op (`goose.doseCommitPreview`): never takes the journal gate or DB lock. [customCompounds] are the user's own, each as
     * `BiohackJsonCodec.encodeCustomCompound` writes it. The units are checked against them here as they are at the save, and one that
     * nobody could check comes back as [DoseCommitPreviewResponse.unitNotChecked]. Without them the answer says nothing of it.
     */
    suspend fun doseCommitPreview(
        draft: CoreBiohack.DoseDraftWire,
        lotsJson: org.json.JSONArray = org.json.JSONArray(),
        nowMs: Long = System.currentTimeMillis(),
        zone: CoreGooseWire.ZoneRecord? = null,
        zoneId: String? = null,
        customCompounds: org.json.JSONArray? = null,
    ): DoseCommitPreviewResponse = withContext(Dispatchers.IO) {
        timed(
            DOSE_COMMIT_PREVIEW,
            {
                JSONObject()
                    .put("draft", draft.toJson())
                    .put("lots", lotsJson)
                    .put("nowMs", nowMs)
                    .apply {
                        zone?.let { put("zone", CoreGooseWire.encode(it)) }
                        zoneId?.let { put("zoneId", it) }
                        customCompounds?.let { put("customCompounds", it) }
                    }
            },
            { CoreRuntime.call(DOSE_COMMIT_PREVIEW, it) },
        ) {
            GoldenSnapshotContract.json.decodeFromString(DoseCommitPreviewResponse.serializer(), it.toString())
        }
    }

    /** Pure min-n guarded vital band calculation (`goose.vitalBands`). */
    suspend fun vitalBands(metrics: List<VitalBandMetricInput>): List<VitalBandDto> = withContext(Dispatchers.IO) {
        timed(
            VITAL_BANDS,
            {
                val arr = org.json.JSONArray()
                metrics.forEach { m ->
                    val hist = org.json.JSONArray().apply {
                        m.history.forEach { v -> put(v ?: JSONObject.NULL) }
                    }
                    arr.put(
                        JSONObject()
                            .put("metricKey", m.metricKey)
                            .put("value", m.value ?: JSONObject.NULL)
                            .put("unit", m.unit)
                            .put("history", hist)
                            .put("populationLow", m.populationLow)
                            .put("populationHigh", m.populationHigh),
                    )
                }
                JSONObject().put("metrics", arr)
            },
            { CoreRuntime.call(VITAL_BANDS, it) },
        ) {
            GoldenSnapshotContract.json.decodeFromString(VitalBandsResponse.serializer(), it.toString()).bands
        }
    }

    /** Canonical cited fiber & nutrition targets (`goose.foodTargets`). */
    suspend fun foodTargets(kcal: Double?): FoodTargetsDto = withContext(Dispatchers.IO) {
        timed(
            FOOD_TARGETS,
            { JSONObject().put("kcal", kcal ?: JSONObject.NULL) },
            { CoreRuntime.call(FOOD_TARGETS, it) },
        ) {
            GoldenSnapshotContract.json.decodeFromString(FoodTargetsDto.serializer(), it.toString())
        }
    }

    /**
     * What Goose takes for the figures of a new compound that nobody gave, in the core's words, for the form to print before it is saved
     * (`goose.newCompoundAssumes`). Null when nothing is taken. The name can be blank, and no store is opened.
     */
    suspend fun newCompoundAssumes(compound: CoreBiohack.NewCompoundArgs): String? = withContext(Dispatchers.IO) {
        timed(
            NEW_COMPOUND_ASSUMES,
            { compound.putInto(JSONObject()) },
            { CoreRuntime.call(NEW_COMPOUND_ASSUMES, it) },
        ) { answer -> answer.optString("assumes").takeIf { answer.has("assumes") } }
    }

    /** Canonical check-in answered/total summary (`goose.checkinSummary`). */
    suspend fun checkinSummary(answeredCount: Int, totalCount: Int): CheckinSummaryDto = withContext(Dispatchers.IO) {
        timed(
            CHECKIN_SUMMARY,
            { JSONObject().put("answeredCount", answeredCount).put("totalCount", totalCount) },
            { CoreRuntime.call(CHECKIN_SUMMARY, it) },
        ) {
            GoldenSnapshotContract.json.decodeFromString(CheckinSummaryDto.serializer(), it.toString())
        }
    }

    /**
     * Encodes, calls ([call], the entry point's own `CoreRuntime.call`) and decodes, logging each stage's cost: the
     * argument encoding is Kotlin work the R6-02a bench did not measure (review R6-02b, D42-3). Runs only inside the
     * callers' `withContext(Dispatchers.IO)`.
     */
    private inline fun <T> timed(
        op: String,
        encode: () -> JSONObject,
        call: (args: String) -> String?,
        decode: (JSONObject) -> T,
    ): T {
        if (!available) throw CoreGooseException("$op: native core unavailable")
        val t0 = System.nanoTime()
        val args = encode().toString()
        val t1 = System.nanoTime()
        val seam = callSeam
        val raw = (if (seam != null) seam(op, args) else call(args)) ?: throw CoreGooseException("$op: no answer")
        val t2 = System.nanoTime()
        val root = runCatching { JSONObject(raw) }.getOrElse { throw CoreGooseException("$op: answer is not JSON") }
        root.optString("error").takeIf { root.has("error") }?.let { throw CoreGooseException("$op: $it") }
        val out = runCatching { decode(root) }.getOrElse { throw CoreGooseException("$op: undecodable answer (${it.message})") }
        val t3 = System.nanoTime()
        Log.i(
            TAG,
            "$op args=${args.length}B encode=${ms(t1 - t0)}ms call=${ms(t2 - t1)}ms answer=${raw.length}B " +
                "decode=${ms(t3 - t2)}ms",
        )
        return out
    }

    private fun ms(nanos: Long): String = String.format(java.util.Locale.US, "%.3f", nanos / 1e6)
}

class CoreGooseException(message: String) : RuntimeException(message)

/**
 * IEEE-754 `Float32` arrays as base64 of their little-endian bytes: the one sample-array encoding R6 §2.4 allows, the
 * mirror of Swift `GooseAppState.Float32Base64`. Bit-exact (`-0.0`, subnormals, NaN payloads). [decode] takes the
 * standard alphabet, padded to a multiple of 4 characters, no whitespace, and a byte count that is a multiple of 4;
 * anything else is an [IllegalArgumentException], never a crash. Parity with Swift is exact at the `Float32` decode
 * boundary, not at the base64 layer: `"===="` is rejected here at base64 validation, while Swift's
 * `Data(base64Encoded:)` reads it as 1 byte and `Float32Base64.decode` then rejects it (`byteCountNotMultipleOfFour`).
 */
object Float32Base64 {
    fun encode(values: FloatArray): String {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) buffer.putInt(java.lang.Float.floatToRawIntBits(v))
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decode(base64: String): FloatArray {
        require(isPaddedBase64(base64)) { "not base64" }
        val bytes = Base64.getDecoder().decode(base64)
        require(bytes.size % 4 == 0) { "byte count ${bytes.size} is not a multiple of 4" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { java.lang.Float.intBitsToFloat(buffer.getInt(it * 4)) }
    }

    /** Standard alphabet, length a multiple of 4, `=` only as the last one or two characters. */
    private fun isPaddedBase64(s: String): Boolean {
        if (s.length % 4 != 0) return false
        val pad = when {
            s.endsWith("==") -> 2
            s.endsWith("=") -> 1
            else -> 0
        }
        for (i in 0 until s.length - pad) {
            val c = s[i]
            val ok = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/'
            if (!ok) return false
        }
        return true
    }
}

/** A sample array that crosses JNI as one [Float32Base64] string. Equality is bitwise, so NaN gaps compare equal. */
class Float32Samples(val values: FloatArray) {
    val size: Int get() = values.size

    operator fun get(index: Int): Float = values[index]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Float32Samples || other.values.size != values.size) return false
        for (i in values.indices) {
            if (java.lang.Float.floatToRawIntBits(values[i]) != java.lang.Float.floatToRawIntBits(other.values[i])) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var h = 1
        for (v in values) h = 31 * h + java.lang.Float.floatToRawIntBits(v)
        return h
    }

    override fun toString(): String = "Float32Samples(${values.size})"
}
