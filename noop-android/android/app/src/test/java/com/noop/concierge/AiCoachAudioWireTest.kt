package com.noop.concierge

import android.app.Application
import android.content.Context
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.ai.InlineAudio
import com.noop.ai.InlineImage
import com.noop.data.SecurePrefs
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AiCoachAudioWireTest {

    private val networkCalls = mutableListOf<URI>()
    private lateinit var savedProxySelector: ProxySelector

    @Before
    fun setUp() {
        savedProxySelector = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<java.net.Proxy> {
                networkCalls += uri
                return listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))
            }

            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        val c = ctx()
        NoopPrefs.of(c).edit().clear().commit()
        @Suppress("UNCHECKED_CAST")
        val cache = SecurePrefs::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .get(SecurePrefs) as ConcurrentHashMap<String, android.content.SharedPreferences>
        val prefs = c.getSharedPreferences("test_noop_ai_audio_wire", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        cache["noop_ai_secure_prefs"] = prefs
        networkCalls.clear()
    }

    @After
    fun tearDown() {
        ProxySelector.setDefault(savedProxySelector)
    }

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    private fun stubCoach(): AiCoach {
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, _ ->
            throw UnsupportedOperationException("Audio wire test must not touch DAO (${method.name})")
        } as WhoopDao
        return AiCoach(WhoopRepository(dao))
    }

    @Test
    fun geminiSingleShotMultimodalPayloadIncludesTextImageAndAudioInlineData() {
        val image = InlineImage(base64 = "SU1BR0VfQjY0", mimeType = "image/jpeg")
        val audio = InlineAudio(base64 = "QVVESU9fQjY0", mimeType = "audio/mp4")

        val payload = AiCoach.buildGeminiMultimodalPayload(
            systemPrompt = "Return strict plate JSON.",
            userPrompt = "Half the rice, olive oil on salad.",
            image = image,
            audio = audio,
        )

        val sysParts = payload.getJSONObject("system_instruction").getJSONArray("parts")
        assertEquals("Return strict plate JSON.", sysParts.getJSONObject(0).getString("text"))

        val contents = payload.getJSONArray("contents")
        assertEquals(1, contents.length())
        val turn = contents.getJSONObject(0)
        assertEquals("user", turn.getString("role"))

        val parts = turn.getJSONArray("parts")
        assertEquals(3, parts.length())
        assertEquals("Half the rice, olive oil on salad.", parts.getJSONObject(0).getString("text"))

        val imgInline = parts.getJSONObject(1).getJSONObject("inline_data")
        assertEquals("image/jpeg", imgInline.getString("mime_type"))
        assertEquals("SU1BR0VfQjY0", imgInline.getString("data"))

        val audioInline = parts.getJSONObject(2).getJSONObject("inline_data")
        assertEquals("audio/mp4", audioInline.getString("mime_type"))
        assertEquals("QVVESU9fQjY0", audioInline.getString("data"))

        val genCfg = payload.getJSONObject("generationConfig")
        assertEquals(0.6, genCfg.getDouble("temperature"), 1e-6)
        assertEquals(4096, genCfg.getInt("maxOutputTokens"))
    }

    @Test
    fun geminiAudioOnlySingleShotPayloadOmitsBlankTextAndImage() {
        val audio = InlineAudio(base64 = "TTRBX0JZVEU=", mimeType = "audio/mp4")
        val payload = AiCoach.buildGeminiMultimodalPayload(
            systemPrompt = "Extract structured log JSON.",
            userPrompt = "   ",
            image = null,
            audio = audio,
        )
        val parts = payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(1, parts.length())
        val inlineData = parts.getJSONObject(0).getJSONObject("inline_data")
        assertEquals("audio/mp4", inlineData.getString("mime_type"))
        assertEquals("TTRBX0JZVEU=", inlineData.getString("data"))
    }

    @Test
    fun openAiAndLanTranscriptionMultipartBuilderIncludesFileModelFormatAndLanguage() {
        val rawBytes = "FAKE_M4A_AUDIO_BYTES".toByteArray(Charsets.UTF_8)
        val body = AiCoach.buildAudioTranscriptionMultipart(
            audioBytes = rawBytes,
            fileName = "dinner_note.m4a",
            mimeType = "audio/mp4",
            model = "whisper-1",
            language = "en",
        )

        assertEquals(4, body.parts.size)
        val buffer = Buffer()
        body.writeTo(buffer)
        val wire = buffer.readUtf8()

        assertTrue("Expected multipart file disposition", wire.contains("name=\"file\"; filename=\"dinner_note.m4a\""))
        assertTrue("Expected audio/mp4 content type", wire.contains("Content-Type: audio/mp4"))
        assertTrue("Expected raw audio bytes", wire.contains("FAKE_M4A_AUDIO_BYTES"))
        assertTrue("Expected whisper-1 model part", wire.contains("name=\"model\"") && wire.contains("whisper-1"))
        assertTrue("Expected response_format json part", wire.contains("name=\"response_format\"") && wire.contains("json"))
        assertTrue("Expected language en part", wire.contains("name=\"language\"") && wire.contains("en"))
    }

    @Test
    fun transcriptionUrlResolutionEnforcesCustomLanBoundary() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            AiCoach.resolveTranscriptionUrl(AiProvider.OPENAI),
        )
        assertEquals(
            "http://192.168.1.42:11434/v1/audio/transcriptions",
            AiCoach.resolveTranscriptionUrl(AiProvider.CUSTOM, "http://192.168.1.42:11434/v1/"),
        )
        assertEquals(
            "http://mac-studio.local:8000/v1/audio/transcriptions",
            AiCoach.resolveTranscriptionUrl(AiProvider.CUSTOM, "http://mac-studio.local:8000/v1/chat/completions"),
        )
        assertEquals(
            "https://whisper.example.com/v1/audio/transcriptions",
            AiCoach.resolveTranscriptionUrl(AiProvider.CUSTOM, "https://whisper.example.com/v1"),
        )
        // Public plain-HTTP rejected; non-OpenAI-transcriptions providers return null
        assertNull(AiCoach.resolveTranscriptionUrl(AiProvider.CUSTOM, "http://public.example.com/v1"))
        assertNull(AiCoach.resolveTranscriptionUrl(AiProvider.ANTHROPIC))
        assertNull(AiCoach.resolveTranscriptionUrl(AiProvider.GEMINI))
    }

    @Test
    fun parseTranscriptionTextAndPromptMergeHandleEdgeCases() {
        assertEquals(
            "Half the rice and extra olive oil",
            AiCoach.parseTranscriptionText("""{"text":"  Half the rice and extra olive oil  "}"""),
        )
        assertEquals("", AiCoach.parseTranscriptionText(""))
        assertEquals("", AiCoach.parseTranscriptionText("not-json"))
        assertEquals("Voice transcript", AiCoach.mergePromptAndTranscript("  ", "Voice transcript"))
        assertEquals("Typed note", AiCoach.mergePromptAndTranscript("Typed note", ""))
        assertEquals(
            "Typed note\n\nVoice note: Voice transcript",
            AiCoach.mergePromptAndTranscript("Typed note", "Voice transcript"),
        )
    }

    @Test
    fun completeMinimalMultimodalAndTranscribeAudioFailClosedBeforeAnySocket() = runTest {
        val c = ctx()
        val coach = stubCoach()
        val img = InlineImage("SU1B", "image/jpeg")
        val audio = InlineAudio("QVVESU8=", "audio/mp4")
        val tempAudio = File(c.cacheDir, "test_clip.m4a").apply {
            writeBytes(ByteArray(1024) { 0x42 })
        }

        try {
            // 1. Fresh install (all gates OFF) -> 0 network calls
            assertTrue(runCatching { coach.completeMinimalMultimodal(c, "sys", "hi", img, audio) }.isFailure)
            assertTrue(runCatching { coach.transcribeAudioFile(c, tempAudio) }.isFailure)
            assertTrue("Expected 0 network calls on fresh install, got $networkCalls", networkCalls.isEmpty())

            // 2. Coach ON + key saved, consent OFF -> 0 network calls
            NoopPrefs.setCoachEnabled(c, true)
            AiKeyStore.saveProvider(c, AiProvider.GEMINI)
            AiKeyStore.save(c, "gm-test-key", AiProvider.GEMINI)
            AiKeyStore.saveConsent(c, false)
            assertTrue(runCatching { coach.completeMinimalMultimodal(c, "sys", "hi", img, audio) }.isFailure)
            assertTrue(runCatching { coach.transcribeAudioFile(c, tempAudio) }.isFailure)
            assertTrue("Expected 0 network calls without consent, got $networkCalls", networkCalls.isEmpty())

            // 3. Consent ON, switch provider to OPENAI with Gemini-owned key -> owner pinning blocks with 0 calls
            AiKeyStore.saveConsent(c, true)
            AiKeyStore.saveProvider(c, AiProvider.OPENAI)
            assertTrue(runCatching { coach.completeMinimalMultimodal(c, "sys", "hi", img, audio) }.isFailure)
            assertTrue(runCatching { coach.transcribeAudioFile(c, tempAudio) }.isFailure)
            assertTrue("Expected 0 network calls on provider key mismatch, got $networkCalls", networkCalls.isEmpty())

            // 4. CUSTOM LAN connected to disallowed public plain-HTTP URL -> blocked with 0 calls
            AiKeyStore.saveProvider(c, AiProvider.CUSTOM)
            AiKeyStore.saveCustomBaseUrl(c, "http://public.example.com/v1")
            AiKeyStore.saveModel(c, AiProvider.CUSTOM, "qwen2.5vl")
            AiKeyStore.saveCustomConnected(c, true)
            assertTrue(runCatching { coach.completeMinimalMultimodal(c, "sys", "hi", img, audio) }.isFailure)
            assertTrue(runCatching { coach.transcribeAudioFile(c, tempAudio) }.isFailure)
            assertTrue("Expected 0 network calls for public plain-HTTP custom URL, got $networkCalls", networkCalls.isEmpty())

            // 5. Missing/empty audio file rejected before any socket
            val missing = File(c.cacheDir, "does_not_exist.m4a")
            assertTrue(runCatching { coach.transcribeAudioFile(c, missing) }.isFailure)
            assertTrue(runCatching { coach.completeMinimalMultimodal(c, "sys", " ", null, null) }.isFailure)
            assertTrue("Expected 0 network calls on invalid args, got $networkCalls", networkCalls.isEmpty())
        } finally {
            tempAudio.delete()
        }
    }

    @Test
    fun amplitudeNormalizerAndShortRecordingGuardEnforceBounds() {
        assertEquals(0f, ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(0), 1e-6f)
        assertEquals(0f, ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(-10), 1e-6f)
        val quiet = ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(150)
        val medium = ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(900)
        val loud = ConciergeAmplitudeNormalizer.normalizeMediaRecorderAmplitude(32_767)
        assertTrue("Expected quiet <= medium <= loud: $quiet, $medium, $loud", quiet <= medium && medium <= loud)
        assertEquals(1f, loud, 1e-6f)

        assertEquals(0f, ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(-2f), 1e-6f)
        assertEquals(0.5f, ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(4f), 1e-6f)
        assertEquals(1f, ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(10f), 1e-6f)
        assertEquals(0f, ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(Float.NaN), 1e-6f)

        // Sub-second / tiny-file guard
        assertFalse(ConciergeAmplitudeNormalizer.isValidClip(durationMs = 200L, fileBytes = 4_096L))
        assertFalse(ConciergeAmplitudeNormalizer.isValidClip(durationMs = 1_500L, fileBytes = 128L))
        assertTrue(ConciergeAmplitudeNormalizer.isValidClip(durationMs = 600L, fileBytes = 2_048L))
    }

    @Test
    fun m3_anthropicRejectsRawAudioEvenWithNonBlankUserPromptAndImageBeforeAnySocket() = runTest {
        val c = ctx()
        val coach = stubCoach()
        NoopPrefs.setCoachEnabled(c, true)
        AiKeyStore.saveProvider(c, AiProvider.ANTHROPIC)
        AiKeyStore.save(c, "sk-ant-test-key", AiProvider.ANTHROPIC)
        AiKeyStore.saveModel(c, AiProvider.ANTHROPIC, "claude-sonnet-4-6")
        AiKeyStore.saveConsent(c, true)

        assertFalse("Anthropic must report supportsAudioUpload=false", AiCoach.supportsAudioUpload(AiProvider.ANTHROPIC))
        assertTrue("Gemini must report supportsAudioUpload=true", AiCoach.supportsAudioUpload(AiProvider.GEMINI))
        assertTrue("OpenAI must report supportsAudioUpload=true", AiCoach.supportsAudioUpload(AiProvider.OPENAI))
        assertTrue("Custom LAN must report supportsAudioUpload=true", AiCoach.supportsAudioUpload(AiProvider.CUSTOM))

        val img = InlineImage("SU1B", "image/jpeg")
        val audio = InlineAudio("QVVESU8=", "audio/mp4")

        // Even with non-blank prompt + image, raw audio on Anthropic MUST fail closed with 0 sockets opened!
        val errAudioAndPrompt = runCatching {
            coach.completeMinimalMultimodal(c, "sys", "Non-blank prompt text", img, audio)
        }.exceptionOrNull()
        assertTrue("Expected Anthropic audio rejection", errAudioAndPrompt != null)
        assertEquals(AiCoach.ANTHROPIC_AUDIO_UNSUPPORTED_MESSAGE, errAudioAndPrompt?.message)
        assertTrue("Expected 0 network calls when Anthropic rejects raw audio, got $networkCalls", networkCalls.isEmpty())

        // Verify actionable LAN transcription failure message helper
        val lanMsg = AiCoach.buildAudioTranscriptionFailureMessage(AiProvider.CUSTOM, "HTTP 404")
        assertTrue("Expected LAN /v1/audio/transcriptions guidance", lanMsg.contains("/v1/audio/transcriptions"))
        assertTrue("Expected on-device dictation hint", lanMsg.contains("on-device"))
    }

    @Test
    fun m1R2_maxDurationTimeoutDeliversClipViaCallbackWithoutSelfCancellation() = runBlocking {
        val c = ctx()
        var nowMs = 1_000L
        var released = false
        var stopped = false
        var recordedFile: File? = null

        val fakeBackend = object : ConciergeMediaRecorderBackend {
            override fun prepareAndStart(outputFile: File, maxDurationMs: Long) {
                recordedFile = outputFile
                outputFile.writeBytes(ByteArray(2_048) { 0x33 })
            }

            override fun maxAmplitude(): Int {
                // Advance clock past maxDurationMs on first poll tick
                nowMs = 62_000L
                return 8_000
            }

            override fun stop() {
                stopped = true
            }

            override fun resetAndRelease() {
                released = true
            }
        }

        val recorder = ConciergeAudioRecorder(
            context = c,
            clock = { nowMs },
            pollIntervalMs = 5L,
            maxDurationMs = ConciergeAudioRecorder.MAX_DURATION_MS,
            callbackDispatcher = Dispatchers.Default,
            backendFactory = { fakeBackend },
        )

        val delivered = CompletableDeferred<RecordedAudioClip>()
        try {
            val started = recorder.startAsync(this) { clip ->
                delivered.complete(clip)
            }
            assertTrue("Expected recorder to start cleanly", started)

            val clip = withTimeout(5_000L) { delivered.await() }
            assertEquals("audio/mp4", clip.mimeType)
            assertTrue("Expected duration >= 60s, got ${clip.durationMs}", clip.durationMs >= ConciergeAudioRecorder.MAX_DURATION_MS)
            assertTrue("Recorded file must exist on disk", clip.file.isFile && clip.file.length() == 2_048L)
            assertTrue("Backend stop() must be invoked", stopped)
            assertTrue("Backend resetAndRelease() must be invoked", released)
            assertFalse("Recorder must leave recording state after timeout", recorder.isRecording.value)
        } finally {
            recorder.cancelAsync()
            recordedFile?.delete()
        }
    }
}
