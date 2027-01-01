package com.noop.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.noop.R
import com.noop.sample.inSample

/**
 * On-device speech-to-text wrapper for voice capture (Android).
 *
 * Design contract:
 * - **No raw audio egress.** Uses [SpeechRecognizer.createOnDeviceSpeechRecognizer] (API 31+)
 *   behind a [SpeechRecognizer.isOnDeviceRecognitionAvailable] gate, so audio stays strictly
 *   on-device. On API < 31, voice dictation is disabled cleanly.
 * - Single source of truth for start/stop/permission state for on-device dictation across
 *   Concierge, Food capture, Journal check-in, and Experiments.
 */
class OnDeviceVoiceInput(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onRmsChanged: ((Float) -> Unit)? = null,
) {

    private var recognizer: SpeechRecognizer? = null
    private var isRecording: Boolean = false

    /**
     * Whether on-device speech recognition is available on this device + locale.
     * Requires API 31+ (`createOnDeviceSpeechRecognizer` / `isOnDeviceRecognitionAvailable`).
     * Never in the sample, which does not listen.
     */
    fun isAvailable(): Boolean =
        !inSample() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** Whether RECORD_AUDIO is already granted. */
    fun isPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    /** The runtime permission to request for voice input. */
    val requiredPermission: String = Manifest.permission.RECORD_AUDIO

    /** Whether a recognition session is currently active. */
    fun recording(): Boolean = isRecording

    /**
     * Begin a recognition session. The on-device SpeechRecognizer is created on the main thread.
     */
    fun start() {
        if (isRecording) return
        if (!isAvailable()) {
            onError(context.getString(R.string.coach_voice_error_unavailable))
            return
        }
        if (!isPermissionGranted()) {
            onError(context.getString(R.string.coach_voice_error_permission))
            return
        }
        recognizer?.destroy()
        recognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
        }

        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                onRmsChanged?.invoke(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                isRecording = false
                onError(mapError(error))
            }

            override fun onResults(results: Bundle?) {
                isRecording = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                onFinal(text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (text.isNotEmpty()) onPartial(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        recognizer?.startListening(intent)
        isRecording = true
    }

    /** Stop the active session. The final result (if any) arrives via [onFinal]. */
    fun stop() {
        if (!isRecording) return
        isRecording = false
        recognizer?.stopListening()
    }

    /** Release the recognizer. Safe to call multiple times. */
    fun destroy() {
        isRecording = false
        recognizer?.destroy()
        recognizer = null
    }

    private fun mapError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> context.getString(R.string.coach_voice_error_no_speech)
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> context.getString(R.string.coach_voice_error_no_speech)
        SpeechRecognizer.ERROR_AUDIO -> context.getString(R.string.coach_voice_error_audio)
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> context.getString(R.string.coach_voice_error_busy)
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> context.getString(R.string.coach_voice_error_permission)
        SpeechRecognizer.ERROR_CLIENT -> context.getString(R.string.coach_voice_error_generic)
        SpeechRecognizer.ERROR_SERVER -> context.getString(R.string.coach_voice_error_server)
        else -> context.getString(R.string.coach_voice_error_generic)
    }
}
