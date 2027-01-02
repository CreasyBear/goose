package com.noop.ui.twin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Kotlin half of the piezo PCM contract. `testdata/parity_cases/audio/piezo_pcm_160.json` holds 8 patches x 20 param sets
 * from the live [GoosePiezoSynth.synthesizePcm16]: every case's sample count and SHA-256 over little-endian Int16
 * bytes, plus full samples for param sets [WITH_PCM]. This test recomputes all 160 against the committed file; the
 * Swift half (`PiezoSynthParityTests.swift`) requires the same 160/160 from `GooseAppState.GoosePiezoSynth`.
 * Regenerate with `GOOSE_WRITE_AUDIO_PARITY=1` after a deliberate synth change.
 */
class PiezoSynthParityGenTest {

    private val inf = Float.POSITIVE_INFINITY // no NaN: Kotlin's roundToInt throws on it outside CLASSIC_HONK
    private val paramSets: List<PiezoSynthParams?> = listOf(
        null,
        PiezoSynthParams(),
        PiezoSynthParams(durationMs = 5),
        PiezoSynthParams(durationMs = 10),
        PiezoSynthParams(durationMs = 350),
        PiezoSynthParams(durationMs = 900),
        PiezoSynthParams(durationMs = -40),
        PiezoSynthParams(fStartHz = 165f, fPeakHz = 260f, fEndHz = 140f),
        PiezoSynthParams(fStartHz = 660f, fPeakHz = 1040f, fEndHz = 560f),
        PiezoSynthParams(fStartHz = 2000f, fPeakHz = 4000f, fEndHz = 3000f),
        PiezoSynthParams(dutyCycle = 0.05f),
        PiezoSynthParams(dutyCycle = 0.95f, durationMs = 75),
        PiezoSynthParams(formantMix = 0f),
        PiezoSynthParams(formantMix = 0.9f, fPeakHz = 523.25f),
        PiezoSynthParams(peakGain = 0.001f),
        PiezoSynthParams(peakGain = 0.9f, durationMs = 200),
        PiezoSynthParams(peakFrac = 0.01f, fEndHz = 15f),
        PiezoSynthParams(peakFrac = 0.95f, durationMs = 60),
        PiezoSynthParams(fStartHz = inf, fPeakHz = -inf, fEndHz = 10f, peakGain = inf, durationMs = 140),
        PiezoSynthParams(230, 247f, 880f, 196f, 0.5f, 0.6f, 0.33f, 0.3f),
    )

    private fun root(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val dir = listOf(File(cwd, "../.."), File(cwd, ".."), cwd).firstOrNull { File(it, "testdata/parity_cases").isDirectory }
        assertNotNull("testdata/parity_cases not found from $cwd; parity must fail closed", dir)
        return dir!!
    }

    private fun sha256(pcm: ShortArray): String {
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { bytes.putShort(it) }
        return MessageDigest.getInstance("SHA-256").digest(bytes.array()).joinToString("") { "%02x".format(it) }
    }

    private fun num(x: Float) = if (x.isFinite()) x.toString() else "\"$x\""

    private fun paramsJson(p: PiezoSynthParams?) = if (p == null) "null" else
        "{\"durationMs\": ${p.durationMs}, \"fStartHz\": ${num(p.fStartHz)}, \"fPeakHz\": ${num(p.fPeakHz)}, " +
            "\"fEndHz\": ${num(p.fEndHz)}, \"peakFrac\": ${num(p.peakFrac)}, \"dutyCycle\": ${num(p.dutyCycle)}, " +
            "\"formantMix\": ${num(p.formantMix)}, \"peakGain\": ${num(p.peakGain)}}"

    private fun generate(): String = buildString {
        append("{\n  \"format\": 1,\n")
        append("  \"source\": \"android/app/src/main/java/com/noop/ui/twin/GoosePiezoSynth.kt\",\n")
        append("  \"sampleRateHz\": ${GoosePiezoSynth.SAMPLE_RATE_HZ},\n")
        append("  \"sha256Of\": \"raw little-endian Int16 samples\",\n")
        append("  \"patches\": [\n")
        append(GoosePiezoPatch.entries.joinToString(",\n") { "    {\"name\": \"${it.name}\", \"minIntervalMs\": ${it.minIntervalMs}}" })
        append("\n  ],\n  \"paramSets\": [\n")
        append(paramSets.joinToString(",\n") { "    ${paramsJson(it)}" })
        append("\n  ],\n  \"cases\": [\n")
        val cases = GoosePiezoPatch.entries.flatMap { patch ->
            paramSets.indices.map { i ->
                val pcm = GoosePiezoSynth.synthesizePcm16(patch, paramSets[i])
                val samples = if (i in WITH_PCM) ", \"pcm\": [${pcm.joinToString(",")}]" else ""
                "    {\"patch\": \"${patch.name}\", \"paramSet\": $i, \"sampleCount\": ${pcm.size}, " +
                    "\"sha256\": \"${sha256(pcm)}\"$samples}"
            }
        }
        append(cases.joinToString(",\n"))
        append("\n  ]\n}\n")
    }

    private fun JSONObject.float(key: String): Float = when (val v = get(key)) {
        is String -> v.toFloat()
        else -> getDouble(key).toFloat()
    }

    @Test
    fun committedFixtureMatchesLiveKotlinSynth() {
        val file = File(root(), "testdata/parity_cases/audio/piezo_pcm_160.json")
        val generated = generate()
        if (System.getenv("GOOSE_WRITE_AUDIO_PARITY") == "1") file.writeText(generated)
        assertTrue("$file missing; run with GOOSE_WRITE_AUDIO_PARITY=1", file.isFile)
        val text = file.readText()
        val json = JSONObject(text)

        assertEquals(1, json.getInt("format"))
        assertEquals(22_050, json.getInt("sampleRateHz"))
        val patches = json.getJSONArray("patches")
        assertEquals(GoosePiezoPatch.entries.size, patches.length())
        GoosePiezoPatch.entries.forEachIndexed { i, patch ->
            assertEquals(patch.name, patches.getJSONObject(i).getString("name"))
            assertEquals(patch.minIntervalMs, patches.getJSONObject(i).getLong("minIntervalMs"))
        }

        val sets = json.getJSONArray("paramSets")
        assertEquals(paramSets.size, sets.length())
        val parsed = List(sets.length()) { i ->
            if (sets.isNull(i)) null else sets.getJSONObject(i).let {
                PiezoSynthParams(
                    it.getInt("durationMs"), it.float("fStartHz"), it.float("fPeakHz"), it.float("fEndHz"),
                    it.float("peakFrac"), it.float("dutyCycle"), it.float("formantMix"), it.float("peakGain"),
                )
            }
        }
        assertEquals(paramSets, parsed)

        val cases: JSONArray = json.getJSONArray("cases")
        assertEquals(160, cases.length())
        var exact = 0
        var withPcm = 0
        for (c in 0 until cases.length()) {
            val case = cases.getJSONObject(c)
            val patch = GoosePiezoPatch.valueOf(case.getString("patch"))
            val set = case.getInt("paramSet")
            assertEquals(GoosePiezoPatch.entries[c / paramSets.size], patch)
            assertEquals(c % paramSets.size, set)
            val pcm = GoosePiezoSynth.synthesizePcm16(patch, parsed[set])
            val label = "${patch.name} paramSet $set"
            assertEquals(label, case.getInt("sampleCount"), pcm.size)
            assertEquals(label, case.getString("sha256"), sha256(pcm))
            if (case.has("pcm")) {
                val golden = case.getJSONArray("pcm")
                assertEquals(label, pcm.size, golden.length())
                pcm.forEachIndexed { i, s -> assertEquals("$label sample $i", golden.getInt(i), s.toInt()) }
                withPcm++
            }
            exact++
        }
        assertEquals(160, exact)
        assertEquals(GoosePiezoPatch.entries.size * WITH_PCM.size, withPcm)
        assertEquals("fixture is not byte-identical to the generator; run with GOOSE_WRITE_AUDIO_PARITY=1", generated, text)
    }

    private companion object {
        /** Param sets whose full samples are stored (patch default and the all-fields mix), for every patch. */
        val WITH_PCM = setOf(0, 19)
    }
}
