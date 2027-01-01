package com.noop.concierge

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.log10

/**
 * Pure JVM-testable perceptual dBFS amplitude normalizer for live waveform rendering.
 *
 * Clean-room pattern adoption from `google-ai-edge/gallery` (Apache-2.0,
 * commit `e4624ebf590d9b20da531f4f60b0a03f03609321`): maps both Android `MediaRecorder.maxAmplitude`
 * (`0..32767`) and `SpeechRecognizer.onRmsChanged(rmsdB)` onto a unified `[0f, 1f]` loudness scale.
 */
object ConciergeAmplitudeNormalizer {
    private const val MAX_RECORDER_AMPLITUDE = 32_767f
    private const val MIN_DBFS = -55f
    private const val MAX_DBFS = -25f
    private const val MIN_RMS_DB = -2f
    private const val MAX_RMS_DB = 10f

    /** Map `MediaRecorder.getMaxAmplitude()` (`0..32767`) into `[0f, 1f]` via perceptual dBFS. */
    fun normalizeMediaRecorderAmplitude(maxAmp: Int): Float {
        if (maxAmp <= 0) return 0f
        val linear = (maxAmp.toFloat() / MAX_RECORDER_AMPLITUDE).coerceIn(1e-4f, 1f)
        val dbfs = (20.0 * log10(linear.toDouble())).toFloat()
        return ((dbfs - MIN_DBFS) / (MAX_DBFS - MIN_DBFS)).coerceIn(0f, 1f)
    }

    /** Map `SpeechRecognizer.onRmsChanged(rmsdB)` (`[-2, 10]`) into `[0f, 1f]`. */
    fun normalizeSpeechRmsDb(rmsDb: Float): Float {
        if (!rmsDb.isFinite()) return 0f
        return ((rmsDb - MIN_RMS_DB) / (MAX_RMS_DB - MIN_RMS_DB)).coerceIn(0f, 1f)
    }

    /** Validate whether a captured audio clip passes the sub-second and byte-size guard. */
    fun isValidClip(durationMs: Long, fileBytes: Long): Boolean =
        durationMs >= ConciergeAudioRecorder.MIN_VALID_DURATION_MS &&
            fileBytes >= ConciergeAudioRecorder.MIN_VALID_FILE_BYTES
}

/**
 * Recorded 16 kHz mono AAC audio clip saved temporarily inside the app cache directory.
 * Never written to external storage or `.noopbak` backups; deleted on discard, cancel, or send.
 */
data class RecordedAudioClip(
    val file: File,
    val durationMs: Long,
    val mimeType: String = "audio/mp4",
    val sampleRateHz: Int = ConciergeAudioRecorder.SAMPLE_RATE_HZ,
)

/**
 * Hold-to-talk audio recorder capturing 16 kHz mono AAC `.m4a` @ 64 kbps into app cache.
 *
 * Design invariants:
 * - Zero new dependencies, zero new manifest permissions (`RECORD_AUDIO` already declared).
 * - All `MediaRecorder` HAL lifecycle calls (`prepare`, `start`, `stop`, `reset`, `release`) and
 *   file I/O execute strictly off-Main on [Dispatchers.IO] serialized by [ioMutex].
 * - `pollJob` is created and stored under [ioMutex] before starting, eliminating any start/stop
 *   cancellation race on rapid press/release.
 * - `onMaxDurationReached` is dispatched back on [Dispatchers.Main.immediate] so UI/Compose callers
 *   never mutate state from a background IO thread.
 * - Enforces a sub-second short-recording guard (deletes invalid/tiny files cleanly).
 */
/** Thin internal seam over Android [MediaRecorder] so timeout/lifecycle logic is unit-testable offline. */
internal interface ConciergeMediaRecorderBackend {
    fun prepareAndStart(outputFile: File, maxDurationMs: Long)
    fun maxAmplitude(): Int
    fun stop()
    fun resetAndRelease()
}

private class AndroidMediaRecorderBackend(
    private val mr: MediaRecorder,
) : ConciergeMediaRecorderBackend {
    override fun prepareAndStart(outputFile: File, maxDurationMs: Long) {
        mr.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mr.setAudioSamplingRate(ConciergeAudioRecorder.SAMPLE_RATE_HZ)
        mr.setAudioChannels(ConciergeAudioRecorder.CHANNELS_MONO)
        mr.setAudioEncodingBitRate(ConciergeAudioRecorder.BIT_RATE_BPS)
        mr.setMaxDuration(maxDurationMs.toInt())
        mr.setOutputFile(outputFile.absolutePath)
        mr.prepare()
        mr.start()
    }

    override fun maxAmplitude(): Int = mr.maxAmplitude

    override fun stop() {
        mr.stop()
    }

    override fun resetAndRelease() {
        try {
            mr.reset()
        } catch (_: Exception) {
            // Ignore reset errors on failed start
        }
        try {
            mr.release()
        } catch (_: Exception) {
            // Ignore release errors
        }
    }
}

class ConciergeAudioRecorder internal constructor(
    private val context: Context,
    private val clock: () -> Long,
    private val pollIntervalMs: Long,
    private val maxDurationMs: Long,
    private val callbackDispatcher: CoroutineDispatcher,
    private val backendFactory: (Context) -> ConciergeMediaRecorderBackend,
) {
    constructor(
        context: Context,
        clock: () -> Long = { System.currentTimeMillis() },
    ) : this(
        context = context,
        clock = clock,
        pollIntervalMs = AMPLITUDE_POLL_MS,
        maxDurationMs = MAX_DURATION_MS,
        callbackDispatcher = Dispatchers.Main.immediate,
        backendFactory = { AndroidMediaRecorderBackend(createMediaRecorder(it)) },
    )

    private val ioMutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var recorder: ConciergeMediaRecorderBackend? = null
    private var activeFile: File? = null
    private var startedAtMs: Long = 0L
    private var pollJob: Job? = null

    private val _amplitudeNormalized = MutableStateFlow(0f)
    val amplitudeNormalized: StateFlow<Float> = _amplitudeNormalized.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    /**
     * Begin recording into `cacheDir/concierge_audio/clip_<ts>.m4a` at 16 kHz mono AAC @ 64 kbps
     * strictly on [Dispatchers.IO]. Returns `true` if started cleanly.
     */
    suspend fun startAsync(
        scope: CoroutineScope,
        onMaxDurationReached: (RecordedAudioClip) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            if (recorder != null) return@withLock false
            val dir = cacheDir(context)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return@withLock false
            val outputFile = File(dir, "clip_${clock()}.m4a")
            val backend = backendFactory(context)
            val prepared = try {
                backend.prepareAndStart(outputFile, maxDurationMs)
                true
            } catch (_: Exception) {
                backend.resetAndRelease()
                outputFile.delete()
                false
            }
            if (!prepared) return@withLock false

            recorder = backend
            activeFile = outputFile
            startedAtMs = clock()
            _elapsedMs.value = 0L
            _amplitudeNormalized.value = 0f
            _isRecording.value = true

            // Create and store pollJob BEFORE releasing ioMutex so an immediate stop/cancel always cancels it.
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    while (isActive) {
                        delay(pollIntervalMs)
                        var timedOut = false
                        var stillActive = false
                        ioMutex.withLock pollLock@{
                            val current = recorder ?: return@pollLock
                            stillActive = true
                            val nowElapsed = (clock() - startedAtMs).coerceAtLeast(0L)
                            val amp = try {
                                current.maxAmplitude()
                            } catch (_: Exception) {
                                0
                            }
                            _elapsedMs.value = nowElapsed
                            _amplitudeNormalized.value =
                                ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(amp)
                            timedOut = nowElapsed >= maxDurationMs
                        }
                        if (!stillActive) break
                        if (timedOut) {
                            // Do NOT cancel pollJob itself before dispatching onMaxDurationReached,
                            // otherwise withContext(callbackDispatcher) throws JobCancellationException
                            // and silently drops/leaks the recorded clip.
                            val clip = ioMutex.withLock {
                                stopLocked(cancelPollJob = false)
                            }
                            if (clip != null) {
                                withContext(callbackDispatcher) {
                                    onMaxDurationReached(clip)
                                }
                            }
                            break
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Keep UI calm if polling encounters transient recorder teardown
                }
            }
            pollJob = job
            job.start()
            true
        }
    }

    /**
     * Stop the active recording on [Dispatchers.IO] and return a valid [RecordedAudioClip], or
     * `null` if the press was too short (`< MIN_VALID_DURATION_MS`) or corrupt/tiny.
     */
    suspend fun stopAsync(): RecordedAudioClip? = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            stopLocked(cancelPollJob = true)
        }
    }

    /** Abort the active recording on [Dispatchers.IO], release hardware, and delete any partial `.m4a`. */
    suspend fun cancelAsync() = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            cancelLocked()
        }
    }

    /**
     * Non-blocking fire-and-forget cancellation for synchronous lifecycle hooks (`DisposableEffect`,
     * `Lifecycle.Event.ON_STOP`). Runs teardown strictly off-Main on [Dispatchers.IO].
     */
    fun cancel() {
        cleanupScope.launch {
            ioMutex.withLock {
                cancelLocked()
            }
        }
    }

    /** Idempotent non-blocking teardown for Compose `DisposableEffect` and `ON_STOP`. */
    fun release() {
        cancel()
    }

    /** Purges any abandoned or sub-second partial `.m4a` clips when the local capture host closes (`DC-P3FBW-075`). */
    fun dropAbandoned() {
        cleanupScope.launch {
            ioMutex.withLock {
                cancelLocked()
                sweepCacheDir(context, maxAgeMs = 0L)
            }
        }
    }

    private fun stopLocked(cancelPollJob: Boolean = true): RecordedAudioClip? {
        val currentRecorder = recorder
        val file = activeFile
        val durationMs = if (startedAtMs > 0L) (clock() - startedAtMs).coerceAtLeast(0L) else 0L
        val jobToCancel = pollJob

        recorder = null
        activeFile = null
        startedAtMs = 0L
        pollJob = null
        _isRecording.value = false
        _amplitudeNormalized.value = 0f
        _elapsedMs.value = 0L

        if (cancelPollJob) {
            jobToCancel?.cancel()
        }
        if (currentRecorder == null) {
            file?.delete()
            return null
        }

        val stoppedCleanly = try {
            currentRecorder.stop()
            true
        } catch (_: RuntimeException) {
            // Android throws RuntimeException on MediaRecorder.stop() for sub-second clips with no valid frames.
            false
        } catch (_: Exception) {
            false
        } finally {
            currentRecorder.resetAndRelease()
        }

        val outFile = file ?: return null
        val bytes = if (outFile.isFile) outFile.length() else 0L
        if (!stoppedCleanly || !ConciergeAmplitudeNormalizer.isValidClip(durationMs, bytes)) {
            outFile.delete()
            return null
        }
        return RecordedAudioClip(
            file = outFile,
            durationMs = durationMs,
            mimeType = AUDIO_MIME_TYPE,
            sampleRateHz = SAMPLE_RATE_HZ,
        )
    }

    private fun cancelLocked() {
        val currentRecorder = recorder
        val file = activeFile
        val jobToCancel = pollJob

        recorder = null
        activeFile = null
        startedAtMs = 0L
        pollJob = null
        _isRecording.value = false
        _amplitudeNormalized.value = 0f
        _elapsedMs.value = 0L

        jobToCancel?.cancel()
        if (currentRecorder != null) {
            try {
                currentRecorder.stop()
            } catch (_: Exception) {
                // Expected if cancelled immediately after start
            } finally {
                currentRecorder.resetAndRelease()
            }
        }
        file?.delete()
    }

    companion object {
        const val AUDIO_DIR_NAME = "concierge_audio"
        const val AUDIO_MIME_TYPE = "audio/mp4"
        const val SAMPLE_RATE_HZ = 16_000
        const val CHANNELS_MONO = 1
        const val BIT_RATE_BPS = 64_000
        const val AMPLITUDE_POLL_MS = 100L
        const val MAX_DURATION_MS = 60_000L
        const val MIN_VALID_DURATION_MS = 450L
        const val MIN_VALID_FILE_BYTES = 512L

        fun cacheDir(context: Context): File = File(context.applicationContext.cacheDir, AUDIO_DIR_NAME)

        /** Sweep stale temporary `.m4a` files from the app cache directory. */
        fun sweepCacheDir(
            context: Context,
            maxAgeMs: Long = 24L * 60L * 60L * 1_000L,
            nowEpochMs: Long = System.currentTimeMillis(),
        ) {
            val dir = cacheDir(context)
            if (!dir.isDirectory) return
            try {
                dir.listFiles().orEmpty().forEach { f ->
                    if (f.isFile && f.name.endsWith(".m4a") && (nowEpochMs - f.lastModified()) > maxAgeMs) {
                        f.delete()
                    }
                }
            } catch (_: IOException) {
                // Best-effort cache sweep
            }
        }

        private fun createMediaRecorder(context: Context): MediaRecorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context.applicationContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
    }
}
