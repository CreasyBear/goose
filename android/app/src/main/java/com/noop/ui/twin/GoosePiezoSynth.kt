package com.noop.ui.twin

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import com.noop.biohack.twin.PiezoCueId
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Eight zero-asset procedural piezo patches (`22,050 Hz` mono PCM16, `< 8 KB` transient buffer each).
 */
enum class GoosePiezoPatch(val minIntervalMs: Long) {
    CLASSIC_HONK(160L),
    ESPRESSO_DOUBLE_HONK(180L),
    SLEEPY_MURMUR(220L),
    UNLOCK_CHIRP(250L),
    CRANK_CLICK(24L),
    OFF_WRIST_HONK(200L),
    WATER_PLOP(70L),
    HAPPY_COO(190L),
}

data class PiezoSynthParams(
    val durationMs: Int = 110,
    val fStartHz: Float = 330f,
    val fPeakHz: Float = 520f,
    val fEndHz: Float = 280f,
    val peakFrac: Float = 0.32f,
    val dutyCycle: Float = 0.42f,
    val formantMix: Float = 0.18f,
    val peakGain: Float = 0.22f,
)

internal interface PiezoVoice {
    fun start(): Long
    fun release()
}

internal class PiezoPlayback(private val scope: CoroutineScope) {
    private val trackPermits = Semaphore(permits = 2)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun play(buildTrack: () -> PiezoVoice?) {
        if (!trackPermits.tryAcquire()) return
        scope.launch(start = CoroutineStart.ATOMIC) {
            var track: PiezoVoice? = null
            try {
                ensureActive()
                track = buildTrack()
                ensureActive()
                val durationMs = track?.start() ?: 0L
                if (durationMs > 0) delay(durationMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Audio HAL may be unavailable.
            } finally {
                try {
                    track?.release()
                } finally {
                    trackPermits.release()
                }
            }
        }
    }

    fun stopAll() = scope.coroutineContext.cancelChildren()
}

/**
 * Zero-asset procedural Android `AudioTrack` Piezo `HONK!` synthesizer (`RC-H12`).
 *
 * Audio citizenship guarantees:
 * 1. Uses [AudioAttributes.USAGE_ASSISTANCE_SONIFICATION] + [AudioAttributes.CONTENT_TYPE_SONIFICATION]
 *    and NEVER calls `AudioManager.requestAudioFocus` (music/podcasts/TTS keep playing undisturbed).
 * 2. Gated strictly on [NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED] AND [AudioManager.RINGER_MODE_NORMAL].
 * 3. Synthesizes and writes on [Dispatchers.Default] (`0` work on Main).
 * 4. Bounds native `AudioFlinger` concurrency with `Semaphore(2)` + refractory interval.
 * 5. Deterministically stops and releases `MODE_STATIC` buffers after playback completes.
 */
object GoosePiezoSynth {
    const val SAMPLE_RATE_HZ: Int = 22_050

    private val playback = PiezoPlayback(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    private val lastFiredUptimeMs = createRefractoryTimers()

    internal fun createRefractoryTimers(): AtomicLongArray =
        AtomicLongArray(GoosePiezoPatch.entries.size).apply {
            for (i in 0 until length()) set(i, -1L)
        }

    /** Pure per-patch refractory timer predicate (`true` when unfired or elapsed >= [minIntervalMs]). */
    internal fun isRefractoryReady(
        lastFiredMs: Long,
        nowMs: Long,
        minIntervalMs: Long,
    ): Boolean {
        if (lastFiredMs < 0L) return true
        val elapsed = nowMs - lastFiredMs
        return elapsed < 0L || elapsed >= minIntervalMs
    }

    /** Atomically claims a single patch's refractory slot without blocking sibling patches. */
    internal fun tryClaimRefractory(
        timers: AtomicLongArray,
        patch: GoosePiezoPatch,
        nowMs: Long,
    ): Boolean {
        val idx = patch.ordinal
        val prev = timers.get(idx)
        if (!isRefractoryReady(prev, nowMs, patch.minIntervalMs)) return false
        return timers.compareAndSet(idx, prev, nowMs)
    }

    fun fromCueId(cueId: PiezoCueId): GoosePiezoPatch = when (cueId) {
        PiezoCueId.CLASSIC_HONK -> GoosePiezoPatch.CLASSIC_HONK
        PiezoCueId.ESPRESSO_DOUBLE_HONK -> GoosePiezoPatch.ESPRESSO_DOUBLE_HONK
        PiezoCueId.SLEEPY_LOAF_MURMUR -> GoosePiezoPatch.SLEEPY_MURMUR
        PiezoCueId.LEVEL_UP_UNLOCK_CHIRP -> GoosePiezoPatch.UNLOCK_CHIRP
        PiezoCueId.GACHAPON_CRANK_CLICK -> GoosePiezoPatch.CRANK_CLICK
        PiezoCueId.OFF_WRIST_SAD_HONK -> GoosePiezoPatch.OFF_WRIST_HONK
    }

    /** Pure audio citizenship gate: audible only when user pref is ON and ringer is NORMAL. */
    internal fun shouldPlayAudio(soundPrefEnabled: Boolean, ringerMode: Int): Boolean =
        soundPrefEnabled && ringerMode == AudioManager.RINGER_MODE_NORMAL

    fun playCue(
        context: Context,
        cueId: PiezoCueId,
        view: View? = null,
    ) {
        play(context = context, patch = fromCueId(cueId), view = view)
    }

    /**
     * Triggers paired tactile escapement haptics (when [view] is provided) and fires the
     * procedural piezo synth off-Main when opt-in audio is enabled and ringer mode is normal.
     */
    fun play(
        context: Context,
        patch: GoosePiezoPatch,
        view: View? = null,
        overrideParams: PiezoSynthParams? = null,
    ) {
        if (view != null) {
            GooseTactileEngine.perform(view, patch)
        }
        val app = context.applicationContext
        val am = app.getSystemService(AudioManager::class.java) ?: return
        if (!shouldPlayAudio(NoopPrefs.gooseTwinSoundEnabled(app), am.ringerMode)) return

        val now = SystemClock.uptimeMillis()
        if (!tryClaimRefractory(lastFiredUptimeMs, patch, now)) return
        playback.play buildTrack@{
            val pcm = synthesizePcm16(patch, overrideParams)
            val track = buildStaticTrack(pcm.size * 2) ?: return@buildTrack null
            object : PiezoVoice {
                override fun start(): Long {
                    if (track.write(pcm, 0, pcm.size) <= 0) return 0L
                    track.play()
                    return (pcm.size * 1000L) / SAMPLE_RATE_HZ + 45L
                }

                override fun release() = releaseTrackSafely(track)
            }
        }
    }

    /**
     * Phase Engine R-R flam pulse for the 1-hour Micro Oscilloscope:
     * - [isPrimary] == `true` (Tonight): soft rounded `18 ms @ 175` haptic pulse (or `PRIMITIVE_LOW_TICK` on API 31+).
     * - [isPrimary] == `false` (Carbon Paper compare): crisp `10 ms @ 120` haptic pulse + short [GoosePiezoPatch.CRANK_CLICK] tick when [soundEnabled].
     */
    fun playPhaseBeat(
        context: Context,
        isPrimary: Boolean,
        soundEnabled: Boolean,
        hapticsEnabled: Boolean,
    ) {
        val app = context.applicationContext
        if (hapticsEnabled) {
            try {
                val vibrator = app.getSystemService(Vibrator::class.java)
                if (vibrator != null && vibrator.hasVibrator()) {
                    val effect: VibrationEffect = if (isPrimary) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
                        ) {
                            VibrationEffect.startComposition()
                                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.55f, 0)
                                .compose()
                        } else {
                            VibrationEffect.createOneShot(18L, 175)
                        }
                    } else {
                        VibrationEffect.createOneShot(10L, 120)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                        vibrator.vibrate(effect, attrs)
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(effect)
                    }
                }
            } catch (_: Throwable) {
                // Vibrator service may be unavailable in headless / test environments.
            }
        }

        if (soundEnabled) {
            val am = app.getSystemService(AudioManager::class.java) ?: return
            if (!shouldPlayAudio(soundPrefEnabled = true, ringerMode = am.ringerMode)) return
            val now = SystemClock.uptimeMillis()
            val refractoryPatch = if (isPrimary) GoosePiezoPatch.CRANK_CLICK else GoosePiezoPatch.WATER_PLOP
            if (!tryClaimRefractory(lastFiredUptimeMs, refractoryPatch, now)) return
            val beatParams = if (isPrimary) {
                PiezoSynthParams(
                    durationMs = 15,
                    fStartHz = 920f,
                    fPeakHz = 1240f,
                    fEndHz = 680f,
                    peakFrac = 0.20f,
                    dutyCycle = 0.42f,
                    formantMix = 0.14f,
                    peakGain = 0.22f,
                )
            } else {
                PiezoSynthParams(
                    durationMs = 12,
                    fStartHz = 1480f,
                    fPeakHz = 1960f,
                    fEndHz = 1120f,
                    peakFrac = 0.18f,
                    dutyCycle = 0.34f,
                    formantMix = 0.12f,
                    peakGain = 0.17f,
                )
            }
            playback.play buildTrack@{
                val pcm = synthesizePcm16(GoosePiezoPatch.CRANK_CLICK, beatParams)
                val track = buildStaticTrack(pcm.size * 2) ?: return@buildTrack null
                object : PiezoVoice {
                    override fun start(): Long {
                        if (track.write(pcm, 0, pcm.size) <= 0) return 0L
                        track.play()
                        return (pcm.size * 1000L) / SAMPLE_RATE_HZ + 30L
                    }

                    override fun release() = releaseTrackSafely(track)
                }
            }
        }
    }

    fun stopAll() = playback.stopAll()

    private fun buildStaticTrack(byteSize: Int): AudioTrack? {
        if (byteSize <= 0) return null
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(byteSize)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        return if (track.state == AudioTrack.STATE_INITIALIZED) {
            track
        } else {
            releaseTrackSafely(track)
            null
        }
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        if (track == null) return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
        } catch (_: Throwable) {
            // Ignore stop races on teardown
        }
        try {
            track.release()
        } catch (_: Throwable) {
            // Ignore double-release on teardown
        }
    }

    /**
     * Pure deterministic 16-bit mono PCM synthesizer (`100%` JVM unit-testable, zero Android deps,
     * zero file/asset reads). `CLASSIC_HONK` (`110 ms`) allocates `ShortArray(2426)` = `4,852 B`.
     */
    internal fun synthesizePcm16(
        patch: GoosePiezoPatch,
        custom: PiezoSynthParams? = null,
    ): ShortArray {
        val pcm = when (patch) {
            GoosePiezoPatch.CLASSIC_HONK -> synthClassicHonk(custom ?: PiezoSynthParams())
            GoosePiezoPatch.ESPRESSO_DOUBLE_HONK -> synthEspressoDoubleHonk(custom)
            GoosePiezoPatch.SLEEPY_MURMUR -> synthSleepyMurmur(custom)
            GoosePiezoPatch.UNLOCK_CHIRP -> synthUnlockChirp(custom)
            GoosePiezoPatch.CRANK_CLICK -> synthCrankClick(custom)
            GoosePiezoPatch.OFF_WRIST_HONK -> synthOffWristHonk(custom)
            GoosePiezoPatch.WATER_PLOP -> synthWaterPlop(custom)
            GoosePiezoPatch.HAPPY_COO -> synthHappyCoo(custom)
        }
        applyEdgeDeClick(pcm)
        return pcm
    }

    private fun sampleCountForMs(durationMs: Int): Int =
        ((durationMs.coerceIn(10, 350) * SAMPLE_RATE_HZ + 500) / 1000).coerceAtLeast(64)

    /** Smooth raised-cosine edge taper prevents speaker clicks at sample 0 and sample N-1. */
    private fun applyEdgeDeClick(pcm: ShortArray) {
        val fadeSamples = minOf(32, pcm.size / 6)
        if (fadeSamples <= 1) return
        for (i in 0 until fadeSamples) {
            val w = 0.5f * (1f - cos(PI * i / fadeSamples).toFloat())
            pcm[i] = (pcm[i] * w).roundToInt().coerceIn(-32767, 32767).toShort()
            val tailIdx = pcm.size - 1 - i
            pcm[tailIdx] = (pcm[tailIdx] * w).roundToInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun synthClassicHonk(p: PiezoSynthParams): ShortArray {
        val n = sampleCountForMs(p.durationMs)
        val out = ShortArray(n)
        val attackSamples = ((2.5f * SAMPLE_RATE_HZ) / 1000f).roundToInt().coerceAtLeast(8)
        val tauSec = (p.durationMs.coerceAtLeast(10) / 1000f) * 0.44f
        val safeGain = p.peakGain.takeIf { it.isFinite() }?.coerceIn(0.01f, 0.45f) ?: 0.22f
        val safeDuty = p.dutyCycle.takeIf { it.isFinite() }?.coerceIn(0.15f, 0.85f) ?: 0.42f
        val safeFormant = p.formantMix.takeIf { it.isFinite() }?.coerceIn(0f, 0.5f) ?: 0.18f
        val safePeakFrac = p.peakFrac.takeIf { it.isFinite() }?.coerceIn(0.08f, 0.85f) ?: 0.32f
        val fStart = p.fStartHz.takeIf { it.isFinite() && it > 20f } ?: 330f
        val fPeak = p.fPeakHz.takeIf { it.isFinite() && it > 20f } ?: 520f
        val fEnd = p.fEndHz.takeIf { it.isFinite() && it > 20f } ?: 280f
        var phase = 0.0
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            val tSec = i.toFloat() / SAMPLE_RATE_HZ
            val freq = if (u < safePeakFrac) {
                val k = (u / safePeakFrac).coerceIn(0f, 1f)
                fStart * (fPeak / fStart).pow(k)
            } else {
                val k = ((u - safePeakFrac) / (1f - safePeakFrac)).coerceIn(0f, 1f)
                fPeak * (fEnd / fPeak).pow(k)
            }
            phase = (phase + freq.toDouble() / SAMPLE_RATE_HZ) % 1.0
            val pulse = if (phase < safeDuty) 1f else -1f
            val formant = sin(2.0 * PI * 3.0 * phase).toFloat() * (if (phase < safeDuty) 1f else 0.25f)
            val raw = (1f - safeFormant) * pulse + safeFormant * formant
            val attack = if (i < attackSamples) 0.5f * (1f - cos(PI * i / attackSamples).toFloat()) else 1f
            val env = attack * exp(-tSec / tauSec)
            out[i] = (raw * env * safeGain * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthEspressoDoubleHonk(custom: PiezoSynthParams?): ShortArray {
        val durMs = custom?.durationMs ?: 120
        val pitchScale = ((custom?.fPeakHz ?: 680f) / 680f).coerceIn(0.5f, 2.0f)
        val duty = (custom?.dutyCycle ?: 0.32f).coerceIn(0.15f, 0.85f)
        val formant = (custom?.formantMix ?: 0.22f).coerceIn(0f, 0.5f)
        val gain = (custom?.peakGain ?: 0.21f).coerceIn(0.01f, 0.45f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var phase = 0.0
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            val tSec = i.toFloat() / SAMPLE_RATE_HZ
            if (u in 0.38f..0.53f) {
                out[i] = 0
                continue
            }
            val isSecond = u > 0.53f
            val localU = if (!isSecond) u / 0.38f else (u - 0.53f) / 0.47f
            val f0 = (if (!isSecond) 410f else 460f) * pitchScale
            val fPk = (if (!isSecond) 640f else 720f) * pitchScale
            val f1 = (if (!isSecond) 390f else 360f) * pitchScale
            val baseF = if (localU < 0.35f) {
                f0 * (fPk / f0).pow(localU / 0.35f)
            } else {
                fPk * (f1 / fPk).pow((localU - 0.35f) / 0.65f)
            }
            val fmTremor = 1f + 0.05f * sin(2.0 * PI * 28.0 * tSec).toFloat()
            phase = (phase + (baseF * fmTremor) / SAMPLE_RATE_HZ) % 1.0
            val pulse = if (phase < duty) 1f else -1f
            val reed = sin(2.0 * PI * 3.0 * phase).toFloat()
            val env = sin(PI * localU.coerceIn(0f, 1f)).toFloat().coerceAtLeast(0f).pow(0.45f)
            out[i] = (((1f - formant) * pulse + formant * reed) * env * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthSleepyMurmur(custom: PiezoSynthParams?): ShortArray {
        val durMs = custom?.durationMs ?: 135
        val fScale = ((custom?.fStartHz ?: 195f) / 195f).coerceIn(0.5f, 2.0f)
        val duty = (custom?.dutyCycle ?: 0.50f).coerceIn(0.2f, 0.8f)
        val gain = (custom?.peakGain ?: 0.11f).coerceIn(0.01f, 0.16f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var phase = 0.0
        var lpState = 0f
        val rcAlpha = 0.23f
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            val tSec = i.toFloat() / SAMPLE_RATE_HZ
            val freq = (if (u < 0.40f) {
                195f * (235f / 195f).pow(u / 0.40f)
            } else {
                235f * (165f / 235f).pow((u - 0.40f) / 0.60f)
            }) * fScale
            phase = (phase + freq / SAMPLE_RATE_HZ) % 1.0
            val sq = if (phase < duty) 1f else -1f
            lpState += rcAlpha * (sq - lpState)
            val purr = 0.78f + 0.22f * sin(2.0 * PI * 7.5 * tSec).toFloat()
            val env = sin(PI * u).toFloat().coerceAtLeast(0f) * exp(-u * 1.1f)
            out[i] = (lpState * purr * env * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthUnlockChirp(custom: PiezoSynthParams?): ShortArray {
        val durMs = custom?.durationMs ?: 180
        val pitchScale = ((custom?.fStartHz ?: 523.25f) / 523.25f).coerceIn(0.5f, 2.0f)
        val duty = (custom?.dutyCycle ?: 0.25f).coerceIn(0.15f, 0.85f)
        val gain = (custom?.peakGain ?: 0.19f).coerceIn(0.01f, 0.45f)
        val notes = floatArrayOf(523.25f, 659.25f, 783.99f, 1046.50f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var phase = 0.0
        var phase2 = 0.0
        for (i in 0 until n) {
            val u = i.toFloat() / n
            val stepIdx = when {
                u < 0.20f -> 0
                u < 0.40f -> 1
                u < 0.60f -> 2
                else -> 3
            }
            val stepLocalU = if (stepIdx < 3) (u - stepIdx * 0.20f) / 0.20f else (u - 0.60f) / 0.40f
            val f = notes[stepIdx] * pitchScale
            phase = (phase + f / SAMPLE_RATE_HZ) % 1.0
            val p1 = if (phase < duty) 1f else -1f
            val sig = if (stepIdx == 3) {
                phase2 = (phase2 + (f * 1.0023f) / SAMPLE_RATE_HZ) % 1.0
                0.65f * p1 + 0.35f * (if (phase2 < duty) 1f else -1f)
            } else {
                p1
            }
            val env = (1f - 0.55f * stepLocalU) * (if (stepLocalU < 0.06f) stepLocalU / 0.06f else 1f)
            out[i] = (sig * env * gain * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthCrankClick(custom: PiezoSynthParams?): ShortArray {
        val durMs = (custom?.durationMs ?: 18).coerceIn(10, 60)
        val fRes = (custom?.fPeakHz ?: 780f).coerceIn(180f, 3000f)
        val gain = (custom?.peakGain ?: 0.24f).coerceIn(0.01f, 0.45f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var lfsr = 0x7FF1
        var phase = 0.0
        for (i in 0 until n) {
            val tSec = i.toFloat() / SAMPLE_RATE_HZ
            val lsb = lfsr and 1
            lfsr = lfsr ushr 1
            if (lsb != 0) lfsr = lfsr xor 0x6000
            val noise = if (tSec < 0.004f) (if (lsb != 0) 0.55f else -0.55f) * exp(-tSec / 0.0014f) else 0f
            val chirpF = if (tSec < 0.0025f) 1850f - (930f * (tSec / 0.0025f)) else fRes
            phase = (phase + chirpF / SAMPLE_RATE_HZ) % 1.0
            val body = sin(2.0 * PI * phase).toFloat() * exp(-tSec / 0.0038f)
            out[i] = ((noise + 0.75f * body) * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthOffWristHonk(custom: PiezoSynthParams?): ShortArray {
        val durMs = custom?.durationMs ?: 170
        val pitchScale = ((custom?.fStartHz ?: 310f) / 310f).coerceIn(0.5f, 2.0f)
        val formant = (custom?.formantMix ?: 0.24f).coerceIn(0f, 0.5f)
        val gain = (custom?.peakGain ?: 0.20f).coerceIn(0.01f, 0.45f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var phase = 0.0
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            if (u in 0.365f..0.447f) {
                out[i] = 0
                continue
            }
            val note2 = u > 0.447f
            val lu = if (!note2) u / 0.365f else (u - 0.447f) / 0.553f
            val f = (if (!note2) {
                310f * (275f / 310f).pow(lu)
            } else {
                247f * (168f / 247f).pow(lu)
            }) * pitchScale
            val sagDuty = (0.46f - 0.24f * u).coerceIn(0.15f, 0.85f)
            phase = (phase + f / SAMPLE_RATE_HZ) % 1.0
            val pulse = if (phase < sagDuty) 1f else -1f
            val hollow = sin(2.0 * PI * 2.0 * phase).toFloat()
            val env = sin(PI * lu.coerceIn(0f, 1f)).toFloat().coerceAtLeast(0f).pow(0.4f) *
                (if (note2) 1f - 0.45f * lu else 0.9f)
            out[i] = (((1f - formant) * pulse + formant * hollow) * env * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthWaterPlop(custom: PiezoSynthParams?): ShortArray {
        val durMs = (custom?.durationMs ?: 65).coerceIn(20, 120)
        val pitchScale = ((custom?.fStartHz ?: 420f) / 420f).coerceIn(0.5f, 2.0f)
        val gain = (custom?.peakGain ?: 0.18f).coerceIn(0.01f, 0.45f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var dropPhase = 0.0
        var bubblePhase = 0.0
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            val dropSample = if (u < 0.44f) {
                val du = (u / 0.44f).coerceIn(0f, 1f)
                val fDrop = 420f * (210f / 420f).pow(du) * pitchScale
                dropPhase = (dropPhase + fDrop / SAMPLE_RATE_HZ) % 1.0
                val wave = 0.85f * sin(2.0 * PI * dropPhase).toFloat() +
                    0.15f * sin(4.0 * PI * dropPhase).toFloat()
                val env = sin(PI * du).toFloat().coerceAtLeast(0f).pow(0.55f) * exp(-du * 1.4f)
                wave * env * 0.72f
            } else {
                0f
            }
            val bubbleSample = if (u >= 0.28f) {
                val bu = ((u - 0.28f) / 0.72f).coerceIn(0f, 1f)
                val fBubble = 260f * (680f / 260f).pow(bu) * pitchScale
                bubblePhase = (bubblePhase + fBubble / SAMPLE_RATE_HZ) % 1.0
                val wave = 0.88f * sin(2.0 * PI * bubblePhase).toFloat() +
                    0.12f * sin(4.0 * PI * bubblePhase).toFloat()
                val attack = if (bu < 0.14f) bu / 0.14f else 1f
                val env = attack * exp(-bu * 3.1f)
                wave * env
            } else {
                0f
            }
            out[i] = ((dropSample + bubbleSample) * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun synthHappyCoo(custom: PiezoSynthParams?): ShortArray {
        val durMs = (custom?.durationMs ?: 140).coerceIn(40, 220)
        val pitchScale = ((custom?.fStartHz ?: 290f) / 290f).coerceIn(0.5f, 2.0f)
        val gain = (custom?.peakGain ?: 0.14f).coerceIn(0.01f, 0.28f)
        val n = sampleCountForMs(durMs)
        val out = ShortArray(n)
        var phase = 0.0
        var lpState = 0f
        val rcAlpha = 0.20f
        for (i in 0 until n) {
            val u = i.toFloat() / (n - 1).coerceAtLeast(1)
            val tSec = i.toFloat() / SAMPLE_RATE_HZ
            val isSecond = u >= 0.43f
            val lu = if (!isSecond) (u / 0.43f).coerceIn(0f, 1f) else ((u - 0.43f) / 0.57f).coerceIn(0f, 1f)
            val baseFreq = if (!isSecond) {
                290f * (340f / 290f).pow(lu)
            } else if (lu < 0.45f) {
                335f * (370f / 335f).pow(lu / 0.45f)
            } else {
                370f * (340f / 370f).pow((lu - 0.45f) / 0.55f)
            }
            val flutter = 0.86f + 0.14f * sin(2.0 * PI * 14.0 * tSec).toFloat()
            val fm = 1f + 0.014f * sin(2.0 * PI * 14.0 * tSec).toFloat()
            phase = (phase + (baseFreq * pitchScale * fm) / SAMPLE_RATE_HZ) % 1.0
            val warmWave = 0.74f * sin(2.0 * PI * phase).toFloat() +
                0.26f * sin(4.0 * PI * phase).toFloat()
            lpState += rcAlpha * (warmWave - lpState)
            val env = sin(PI * lu).toFloat().coerceAtLeast(0f).pow(0.55f)
            out[i] = (lpState * flutter * env * gain * 32767f)
                .roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }
}

/**
 * Paired mechanical escapement haptic profiles (`VibrationEffect.Composition` on API 31+ with
 * universal `HapticFeedbackConstants` fallback on API 26..30). Runs even when audio is muted.
 */
object GooseTactileEngine {

    fun perform(view: View, patch: GoosePiezoPatch) {
        if (!view.isHapticFeedbackEnabled) return
        val context = view.context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && tryRichComposition(context, patch)) {
            return
        }
        val constant = when (patch) {
            GoosePiezoPatch.CRANK_CLICK,
            GoosePiezoPatch.SLEEPY_MURMUR,
            GoosePiezoPatch.WATER_PLOP,
            GoosePiezoPatch.HAPPY_COO,
            -> HapticFeedbackConstants.CLOCK_TICK
            else -> HapticFeedbackConstants.KEYBOARD_TAP
        }
        view.performHapticFeedback(constant)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun tryRichComposition(context: Context, patch: GoosePiezoPatch): Boolean {
        val vibrator = context.getSystemService(Vibrator::class.java) ?: return false
        if (!vibrator.hasVibrator()) return false
        val supported = vibrator.areAllPrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK,
        )
        if (!supported) return false

        val comp = VibrationEffect.startComposition()
        when (patch) {
            GoosePiezoPatch.CLASSIC_HONK -> {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.72f, 0)
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.45f, 35)
            }
            GoosePiezoPatch.ESPRESSO_DOUBLE_HONK -> {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f, 0)
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.80f, 64)
            }
            GoosePiezoPatch.SLEEPY_MURMUR -> {
                val prim = if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                } else {
                    VibrationEffect.Composition.PRIMITIVE_TICK
                }
                comp.addPrimitive(prim, 0.25f, 0)
            }
            GoosePiezoPatch.UNLOCK_CHIRP -> {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.40f, 0)
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f, 36)
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, 72)
            }
            GoosePiezoPatch.CRANK_CLICK -> {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.78f, 0)
            }
            GoosePiezoPatch.OFF_WRIST_HONK -> {
                val prim = if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)) {
                    VibrationEffect.Composition.PRIMITIVE_THUD
                } else {
                    VibrationEffect.Composition.PRIMITIVE_TICK
                }
                comp.addPrimitive(prim, 0.42f, 0)
            }
            GoosePiezoPatch.WATER_PLOP -> {
                val prim = if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                } else {
                    VibrationEffect.Composition.PRIMITIVE_TICK
                }
                comp.addPrimitive(prim, 0.34f, 0)
            }
            GoosePiezoPatch.HAPPY_COO -> {
                val prim = if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                } else {
                    VibrationEffect.Composition.PRIMITIVE_TICK
                }
                comp.addPrimitive(prim, 0.28f, 0)
                comp.addPrimitive(prim, 0.36f, 68)
            }
        }
        return try {
            val effect = comp.compose()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
