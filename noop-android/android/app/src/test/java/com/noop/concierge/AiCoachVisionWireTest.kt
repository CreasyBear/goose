package com.noop.concierge

import android.app.Application
import android.content.Context
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.ai.InlineImage
import com.noop.data.SecurePrefs
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AiCoachVisionWireTest {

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
        val prefs = c.getSharedPreferences("test_noop_ai_vision_wire", Context.MODE_PRIVATE)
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
            throw UnsupportedOperationException("Vision test must not touch DAO (${method.name})")
        } as WhoopDao
        return AiCoach(WhoopRepository(dao))
    }

    @Test
    fun openAiWirePayloadUsesImageUrlDataUriAndSystemMessage() {
        val image = InlineImage(base64 = "AAECAw==", mimeType = "image/jpeg")
        val payload = AiCoach.buildImagePayloadForProvider(
            provider = AiProvider.OPENAI,
            model = "gpt-5-mini",
            systemPrompt = "Extract foods as JSON.",
            userPrompt = "Itemize this meal.",
            image = image,
            modernParams = false,
        )

        assertEquals("gpt-5-mini", payload.getString("model"))
        assertEquals(0.6, payload.getDouble("temperature"), 1e-6)
        assertEquals(4096, payload.getInt("max_tokens"))
        assertFalse(payload.has("max_completion_tokens"))

        val messages = payload.getJSONArray("messages")
        assertEquals(2, messages.length())

        val sys = messages.getJSONObject(0)
        assertEquals("system", sys.getString("role"))
        assertEquals("Extract foods as JSON.", sys.getString("content"))

        val user = messages.getJSONObject(1)
        assertEquals("user", user.getString("role"))
        val content = user.getJSONArray("content")
        assertEquals(2, content.length())

        val textPart = content.getJSONObject(0)
        assertEquals("text", textPart.getString("type"))
        assertEquals("Itemize this meal.", textPart.getString("text"))

        val imgPart = content.getJSONObject(1)
        assertEquals("image_url", imgPart.getString("type"))
        assertEquals("data:image/jpeg;base64,AAECAw==", imgPart.getJSONObject("image_url").getString("url"))

        // Modern-params retry switches to max_completion_tokens with no temperature
        val modern = AiCoach.buildOpenAiImagePayload(
            model = "gpt-5-mini",
            systemPrompt = "Sys",
            userPrompt = "User",
            image = image,
            modernParams = true,
        )
        assertEquals(4096, modern.getInt("max_completion_tokens"))
        assertFalse(modern.has("max_tokens"))
        assertFalse(modern.has("temperature"))
    }

    @Test
    fun customLanProviderWirePayloadMatchesOpenAiImageUrlContract() {
        val image = InlineImage(base64 = "iVBORw0KGgo=", mimeType = "image/png")
        val payload = AiCoach.buildImagePayloadForProvider(
            provider = AiProvider.CUSTOM,
            model = "qwen2.5vl",
            systemPrompt = "Return strict JSON.",
            userPrompt = "Describe plate.",
            image = image,
        )

        assertEquals("qwen2.5vl", payload.getString("model"))
        val userContent = payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        val imgPart = userContent.getJSONObject(1)
        assertEquals("image_url", imgPart.getString("type"))
        assertEquals("data:image/png;base64,iVBORw0KGgo=", imgPart.getJSONObject("image_url").getString("url"))
    }

    @Test
    fun anthropicWirePayloadUsesBase64ImageSourceBlockAndTopLevelSystem() {
        val image = InlineImage(base64 = "QkFTRTY0", mimeType = "image/jpeg")
        val payload = AiCoach.buildImagePayloadForProvider(
            provider = AiProvider.ANTHROPIC,
            model = "claude-sonnet-4-6",
            systemPrompt = "Extract foods.",
            userPrompt = "What is on this plate?",
            image = image,
        )

        assertEquals("claude-sonnet-4-6", payload.getString("model"))
        assertEquals(4096, payload.getInt("max_tokens"))
        assertEquals("Extract foods.", payload.getString("system"))

        val messages = payload.getJSONArray("messages")
        assertEquals(1, messages.length())
        val user = messages.getJSONObject(0)
        assertEquals("user", user.getString("role"))

        val content = user.getJSONArray("content")
        assertEquals(2, content.length())

        val imgBlock = content.getJSONObject(0)
        assertEquals("image", imgBlock.getString("type"))
        val source = imgBlock.getJSONObject("source")
        assertEquals("base64", source.getString("type"))
        assertEquals("image/jpeg", source.getString("media_type"))
        assertEquals("QkFTRTY0", source.getString("data"))

        val textBlock = content.getJSONObject(1)
        assertEquals("text", textBlock.getString("type"))
        assertEquals("What is on this plate?", textBlock.getString("text"))
    }

    @Test
    fun anthropicReplyExtractionJoinsMultiBlockTextAndSkipsNonTextBlocks() {
        val multiBlock = org.json.JSONObject(
            """
            {
              "content": [
                {"type": "thinking", "thinking": "internal reasoning"},
                {"type": "text", "text": "{\"foods\":["},
                {"type": "text", "text": "{\"name\":\"Salmon\"}]}"}
              ]
            }
            """.trimIndent(),
        )
        assertEquals("""{"foods":[{"name":"Salmon"}]}""", AiCoach.extractAnthropicReplyText(multiBlock))
        assertEquals("", AiCoach.extractAnthropicReplyText(org.json.JSONObject("{}")))
    }

    @Test
    fun geminiWirePayloadUsesInlineDataAndSystemInstruction() {
        val image = InlineImage(base64 = "R0VNSU5J", mimeType = "image/webp")
        val payload = AiCoach.buildImagePayloadForProvider(
            provider = AiProvider.GEMINI,
            model = "gemini-flash-latest",
            systemPrompt = "JSON only.",
            userPrompt = "Estimate portions.",
            image = image,
        )

        val sysParts = payload.getJSONObject("system_instruction").getJSONArray("parts")
        assertEquals("JSON only.", sysParts.getJSONObject(0).getString("text"))

        val contents = payload.getJSONArray("contents")
        assertEquals(1, contents.length())
        val turn = contents.getJSONObject(0)
        assertEquals("user", turn.getString("role"))

        val parts = turn.getJSONArray("parts")
        assertEquals(2, parts.length())
        assertEquals("Estimate portions.", parts.getJSONObject(0).getString("text"))

        val inlineData = parts.getJSONObject(1).getJSONObject("inline_data")
        assertEquals("image/webp", inlineData.getString("mime_type"))
        assertEquals("R0VNSU5J", inlineData.getString("data"))

        val genCfg = payload.getJSONObject("generationConfig")
        assertEquals(0.6, genCfg.getDouble("temperature"), 1e-6)
        assertEquals(4096, genCfg.getInt("maxOutputTokens"))
    }

    @Test
    fun localNonVisionModelHttp400MapsToFriendlyActionableFallback() {
        val coach = stubCoach()
        val samples = listOf(
            """{"error":{"message":"model 'llama3.2' does not support vision"}}""",
            """{"error":{"message":"invalid field image_url"}}""",
            """{"error":"json: cannot unmarshal array into Go struct field Message.content of type string"}""",
            """{"error":{"message":"images are not supported by this model"}}""",
        )
        for (body in samples) {
            assertTrue("Expected non-vision detection for: $body", AiCoach.isLocalModelVisionUnsupported(AiProvider.CUSTOM, 400, body))
            val mapped = coach.mapVisionHttpError(AiProvider.CUSTOM, 400, body)
            assertEquals(AiCoach.LOCAL_MODEL_NO_VISION_MESSAGE, mapped.message)
        }

        // Non-custom or non-400 or modern-param 400 must not be misclassified
        assertFalse(AiCoach.isLocalModelVisionUnsupported(AiProvider.OPENAI, 400, """{"error":{"message":"vision error"}}"""))
        assertFalse(AiCoach.isLocalModelVisionUnsupported(AiProvider.CUSTOM, 500, """{"error":{"message":"vision error"}}"""))
        assertFalse(AiCoach.isLocalModelVisionUnsupported(AiProvider.CUSTOM, 400, """{"error":{"message":"unsupported parameter: max_tokens"}}"""))
    }

    @Test
    fun customUrlGuardRejectsPublicPlainHttpAndAllowsPrivateLanAndHttps() {
        // Allowed local/private LAN & HTTPS endpoints
        assertTrue(AiCoach.isAllowedCustomUrl("https://api.example.com/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://localhost:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://127.0.0.1:1234/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://192.168.1.42:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://10.0.0.5:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://172.16.10.2:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://169.254.1.10:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://mac-studio.local:11434/v1"))
        assertTrue(AiCoach.isAllowedCustomUrl("http://[::1]:11434/v1"))

        // Rejected public plain-HTTP and invalid URLs
        assertFalse(AiCoach.isAllowedCustomUrl("http://public.example.com/v1"))
        assertFalse(AiCoach.isAllowedCustomUrl("http://8.8.8.8:11434/v1"))
        assertFalse(AiCoach.isAllowedCustomUrl("http://172.32.0.1:11434/v1"))
        assertFalse(AiCoach.isAllowedCustomUrl("http://.local:11434/v1"))
        assertFalse(AiCoach.isAllowedCustomUrl("ftp://localhost:11434/v1"))
        assertFalse(AiCoach.isAllowedCustomUrl(""))
        assertFalse(AiCoach.isAllowedCustomUrl("not a url"))
    }

    @Test
    fun completeMinimalWithImageFailsClosedBeforeOpeningAnySocket() = runTest {
        val c = ctx()
        val coach = stubCoach()
        val img = InlineImage(base64 = "AAECAw==", mimeType = "image/jpeg")

        // 1. Fresh install (all gates OFF) -> throws with 0 network calls
        val errFresh = runCatching { coach.completeMinimalWithImage(c, "sys", "user", img) }.exceptionOrNull()
        assertTrue("Expected failure on fresh install", errFresh != null)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())

        // 2. Coach ON + OpenAI key saved, but consent OFF -> throws with 0 network calls
        NoopPrefs.setCoachEnabled(c, true)
        AiKeyStore.saveProvider(c, AiProvider.OPENAI)
        AiKeyStore.save(c, "sk-test-key", AiProvider.OPENAI)
        AiKeyStore.saveConsent(c, false)
        val errNoConsent = runCatching { coach.completeMinimalWithImage(c, "sys", "user", img) }.exceptionOrNull()
        assertTrue("Expected failure without consent", errNoConsent != null)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())

        // 3. Consent ON, switched to ANTHROPIC with OpenAI-owned key -> owner pinning blocks with 0 network calls
        AiKeyStore.saveConsent(c, true)
        AiKeyStore.saveProvider(c, AiProvider.ANTHROPIC)
        val errWrongOwner = runCatching { coach.completeMinimalWithImage(c, "sys", "user", img) }.exceptionOrNull()
        assertTrue("Expected failure when key belongs to a different provider", errWrongOwner != null)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())

        // 4. CUSTOM provider connected to public plain-HTTP URL -> rejected with 0 network calls
        AiKeyStore.saveProvider(c, AiProvider.CUSTOM)
        AiKeyStore.saveCustomBaseUrl(c, "http://public.example.com/v1")
        AiKeyStore.saveModel(c, AiProvider.CUSTOM, "qwen2.5vl")
        AiKeyStore.saveCustomConnected(c, true)
        val errPublicHttp = runCatching { coach.completeMinimalWithImage(c, "sys", "user", img) }.exceptionOrNull()
        assertTrue("Expected failure on public plain-HTTP Custom URL", errPublicHttp != null)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())

        // 5. Empty base64 rejected before network
        val errBlank = runCatching { coach.completeMinimalWithImage(c, "sys", "user", InlineImage("  ")) }.exceptionOrNull()
        assertTrue("Expected failure on blank image payload", errBlank != null)
        assertTrue("Expected zero network calls, got $networkCalls", networkCalls.isEmpty())
    }
}
