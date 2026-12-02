package com.noop.ui.goose.twin

import android.media.AudioManager
import com.noop.biohack.twin.PiezoCueId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Deterministic pure-JVM PCM & audio-citizenship verification for [GoosePiezoSynth] (`RC-H12`).
 */
class GoosePiezoSynthPcmTest {

    private class FakeTrack : PiezoTrack {
        var starts = 0
        var releases = 0

        override fun start(): Long {
            starts++
            return 350
        }

        override fun release() {
            releases++
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stopAllBeforeBodyStartsStillReleasesPermit() = runTest {
        val playback = PiezoPlayback(this)
        var constructions = 0
        repeat(2) { playback.play { constructions++; FakeTrack() } }
        playback.stopAll()
        runCurrent()
        assertEquals(0, constructions)
        val next = FakeTrack()
        playback.play { next }
        runCurrent()
        assertEquals(1, next.starts)
        playback.stopAll()
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun stopAllDuringPlaybackReleasesTrackAndPermit() = runTest {
        val playback = PiezoPlayback(this)
        val tracks = List(2) { FakeTrack() }
        tracks.forEach { track -> playback.play { track } }
        runCurrent()
        assertTrue(tracks.all { it.starts == 1 && it.releases == 0 })
        playback.stopAll()
        runCurrent()
        assertTrue(tracks.all { it.releases == 1 })

        val next = FakeTrack()
        playback.play { next }
        runCurrent()
        assertEquals(1, next.starts)
        playback.stopAll()
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun permitsBalancedAfterRapidOpenClose() = runTest {
        val playback = PiezoPlayback(this)
        repeat(100) { i ->
            val track = FakeTrack()
            playback.play { track }
            if (i % 2 == 0) runCurrent()
            playback.stopAll()
            runCurrent()
            assertEquals(if (i % 2 == 0) 1 else 0, track.releases)
        }
        val tracks = List(2) { FakeTrack() }
        tracks.forEach { track -> playback.play { track } }
        runCurrent()
        assertTrue(tracks.all { it.starts == 1 })
        playback.stopAll()
        runCurrent()
    }

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/java/com/noop/ui/goose/twin").isDirectory }) {
            "Unable to locate android/app directory"
        }
    }

    @Test
    fun allSixPatchesHaveExpectedLengthDeterminismEnergyNoClippingAndClickFreeEdges() {
        val expectedSamples = mapOf(
            GoosePiezoPatch.CLASSIC_HONK to 2426,
            GoosePiezoPatch.ESPRESSO_DOUBLE_HONK to 2646,
            GoosePiezoPatch.SLEEPY_MURMUR to 2977,
            GoosePiezoPatch.UNLOCK_CHIRP to 3969,
            GoosePiezoPatch.CRANK_CLICK to 397,
            GoosePiezoPatch.OFF_WRIST_HONK to 3749,
        )
        assertEquals(GoosePiezoPatch.entries.size, expectedSamples.size)

        for (patch in GoosePiezoPatch.entries) {
            val pcmA = GoosePiezoSynth.synthesizePcm16(patch)
            val pcmB = GoosePiezoSynth.synthesizePcm16(patch)

            assertEquals("Unexpected sample count for $patch", expectedSamples[patch], pcmA.size)
            assertTrue("Transient buffer for $patch must stay <= 8 KB", pcmA.size * 2 <= 8_192)
            assertArrayEquals("Synthesis for $patch must be deterministic", pcmA, pcmB)

            var sumSq = 0.0
            var maxAbs = 0
            for (s in pcmA) {
                val a = abs(s.toInt())
                if (a > maxAbs) maxAbs = a
                sumSq += s.toDouble() * s.toDouble()
            }
            val rms = sqrt(sumSq / pcmA.size)
            assertTrue("RMS for $patch must be finite and positive, got $rms", rms.isFinite() && rms > 50.0)
            assertTrue("Peak for $patch must avoid hard clipping (< 32000), got $maxAbs", maxAbs in 200 until 32_000)
            assertTrue("Start sample for $patch must be click-free (<= 64), got ${pcmA.first()}", abs(pcmA.first().toInt()) <= 64)
            assertTrue("End sample for $patch must be click-free (<= 64), got ${pcmA.last()}", abs(pcmA.last().toInt()) <= 64)
        }
    }

    @Test
    fun sleepyMurmurRespectsBedroomGainCapAndDoubleHonkContainsBreathGap() {
        val honk = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.CLASSIC_HONK)
        val sleepy = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.SLEEPY_MURMUR)
        val honkPeak = honk.maxOf { abs(it.toInt()) }
        val sleepyPeak = sleepy.maxOf { abs(it.toInt()) }
        assertTrue(
            "SLEEPY_MURMUR peak ($sleepyPeak) must be quieter than CLASSIC_HONK ($honkPeak)",
            sleepyPeak < honkPeak,
        )

        val espresso = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.ESPRESSO_DOUBLE_HONK)
        val gapStart = (espresso.size * 0.40).toInt()
        val gapEnd = (espresso.size * 0.50).toInt()
        for (i in gapStart..gapEnd) {
            assertEquals("Expected silent breath gap at sample $i in ESPRESSO_DOUBLE_HONK", 0.toShort(), espresso[i])
        }

        val offWrist = GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.OFF_WRIST_HONK)
        val sighStart = (offWrist.size * 0.38).toInt()
        val sighEnd = (offWrist.size * 0.43).toInt()
        for (i in sighStart..sighEnd) {
            assertEquals("Expected breath-catch gap at sample $i in OFF_WRIST_HONK", 0.toShort(), offWrist[i])
        }
    }

    @Test
    fun exhaustiveCueIdMappingAndStrictAudioCitizenshipGate() {
        val mapped = PiezoCueId.entries.map(GoosePiezoSynth::fromCueId).toSet()
        assertEquals("Every PiezoCueId must map to a distinct GoosePiezoPatch", GoosePiezoPatch.entries.size, mapped.size)

        assertTrue(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_NORMAL))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = false, ringerMode = AudioManager.RINGER_MODE_NORMAL))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_SILENT))
        assertFalse(GoosePiezoSynth.shouldPlayAudio(soundPrefEnabled = true, ringerMode = AudioManager.RINGER_MODE_VIBRATE))
    }

    @Test
    fun zeroBinaryAudioAssetsAndZeroAudioFocusTheftInSource() {
        val appDir = locateAppDir()
        val synthSrc = File(appDir, "src/main/java/com/noop/ui/goose/twin/GoosePiezoSynth.kt").readText(Charsets.UTF_8)
        assertFalse("GoosePiezoSynth must never call requestAudioFocus", synthSrc.contains("requestAudioFocus("))
        assertTrue(
            "GoosePiezoSynth must use USAGE_ASSISTANCE_SONIFICATION",
            synthSrc.contains("USAGE_ASSISTANCE_SONIFICATION"),
        )
        assertTrue(
            "GoosePiezoSynth must check RINGER_MODE_NORMAL",
            synthSrc.contains("RINGER_MODE_NORMAL"),
        )

        val audioExts = setOf("wav", "mp3", "ogg", "flac", "m4a", "aac")
        val assetDirs = listOf(File(appDir, "src/main/res/raw"), File(appDir, "src/main/assets"))
        val bundledAudio = assetDirs.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension.lowercase() in audioExts }.toList() }
        assertTrue("Expected zero bundled audio assets for twin synth, found: $bundledAudio", bundledAudio.isEmpty())
    }
}
