package com.freellmrouter.app

import com.freellmrouter.app.data.provider.AIHordeAdapter
import com.freellmrouter.app.data.provider.CloudflareAdapter
import com.freellmrouter.app.data.provider.GoogleGeminiAdapter
import com.freellmrouter.app.data.provider.KeyValidationStatus
import com.freellmrouter.app.data.provider.MediaAdapters
import com.freellmrouter.app.data.provider.OpenAICompatAdapter
import com.freellmrouter.app.data.provider.OpenAICompatConfig
import com.freellmrouter.app.data.provider.PollinationsAdapter
import com.freellmrouter.app.data.provider.ProviderCallContext
import com.freellmrouter.app.data.provider.ProviderHttpException
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.data.provider.ZhipuAdapter
import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.ToolCall
import com.freellmrouter.app.domain.model.ToolCallFunction
import com.freellmrouter.app.domain.model.ToolDefinition
import com.freellmrouter.app.domain.model.ToolFunctionDef
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class ProviderAdaptersTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun openAiCompat_handlesKiloKeylessOpenRouterHeadersOllamaReasoningAndNvidiaSingleTool() = runTest {
        // 1. Keyless Kilo omits Authorization header & validates via validateUrl
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"kilo-auto/free"}]}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"id":"1","choices":[{"message":{"role":"assistant","content":"hi","reasoning":"step1"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""
            )
        )
        val kilo = OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.KILO,
                baseUrl = server.url("/api/gateway/v1").toString(),
                validateUrl = server.url("/api/gateway/models").toString(),
                keyless = true
            )
        )
        val valStatus = kilo.validateKey(ProviderCallContext(Platform.KILO, "", "kilo-auto/free", "kilo-auto/free"))
        assertTrue(valStatus is KeyValidationStatus.Valid)
        val valReq = server.takeRequest()
        assertEquals("/api/gateway/models", valReq.path)
        assertNull(valReq.getHeader("Authorization"))

        val chatRes = kilo.chat(
            ProviderCallContext(Platform.KILO, "", "kilo-auto/free", "kilo-auto/free"),
            UnifiedChatRequest(messages = listOf(ChatMessage("user", "hello")))
        )
        assertEquals("hi", chatRes.content)
        assertEquals("step1", chatRes.reasoning)
        val chatReq = server.takeRequest()
        assertNull(chatReq.getHeader("Authorization"))

        // 2. OpenRouter adds HTTP-Referer & X-Title, NVIDIA trims parallel_tool_calls=false
        server.enqueue(
            MockResponse().setBody(
                """{"id":"2","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            )
        )
        val openRouter = OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.OPENROUTER,
                baseUrl = server.url("/or/v1").toString(),
                extraHeaders = mapOf("HTTP-Referer" to "http://localhost:3001", "X-Title" to "FreeLLMRouter")
            )
        )
        openRouter.chat(
            ProviderCallContext(Platform.OPENROUTER, "sk-or-123", "llama-3.3:free", "or/llama"),
            UnifiedChatRequest(messages = listOf(ChatMessage("user", "hi")))
        )
        val orReq = server.takeRequest()
        assertEquals("Bearer sk-or-123", orReq.getHeader("Authorization"))
        assertEquals("http://localhost:3001", orReq.getHeader("HTTP-Referer"))
        assertEquals("FreeLLMRouter", orReq.getHeader("X-Title"))

        // 3. NVIDIA forceSingleToolCall + SSE delta parsing
        val sseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sseBody))
        val nvidia = OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.NVIDIA,
                baseUrl = server.url("/nv/v1").toString(),
                forceSingleToolCall = true
            )
        )
        val events = nvidia.chatStream(
            ProviderCallContext(Platform.NVIDIA, "nvapi-1", "meta/llama", "nv/llama"),
            UnifiedChatRequest(
                messages = listOf(ChatMessage("user", "stream")),
                stream = true,
                tools = listOf(ToolDefinition(function = ToolFunctionDef("fn")))
            )
        ).toList()
        val nvReqBody = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("false", nvReqBody["parallel_tool_calls"]?.jsonPrimitive?.content)
        val deltas = events.filterIsInstance<UnifiedStreamEvent.Delta>().mapNotNull { it.contentDelta }.joinToString("")
        assertEquals("Hello", deltas)
    }

    @Test
    fun googleGemini_preservesThoughtSignatureAcrossRewrittenToolIdsAndDetectsDailyQuota() = runTest {
        val gemini = GoogleGeminiAdapter(client)

        // Turn 1: Gemini returns functionCall with thoughtSignature
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "functionCall": {"name": "get_weather", "args": {"city": "Lahore"}},
                        "thoughtSignature": "sig_secret_987"
                      }]
                    },
                    "finishReason": "STOP"
                  }],
                  "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 8, "totalTokenCount": 20}
                }
                """.trimIndent()
            )
        )
        val turn1 = gemini.chat(
            ProviderCallContext(
                Platform.GOOGLE,
                "AIzaTest",
                "gemini-2.5-flash",
                "gemini-2.5-flash",
                baseUrlOverride = server.url("/v1beta").toString()
            ),
            UnifiedChatRequest(
                messages = listOf(ChatMessage("user", "Weather?")),
                tools = listOf(
                    ToolDefinition(function = ToolFunctionDef("google_search")),
                    ToolDefinition(function = ToolFunctionDef("get_weather"))
                )
            )
        )
        assertEquals(1, turn1.toolCalls.size)
        val req1Body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val toolsArr = req1Body["tools"]!!.jsonArray
        assertTrue(toolsArr.any { it.jsonObject.containsKey("googleSearch") })
        assertTrue(toolsArr.any { it.jsonObject.containsKey("functionDeclarations") })

        // Turn 2: Client rewrites tool call ID, adapter must still reattach cached thoughtSignature
        server.enqueue(
            MockResponse().setBody(
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"32C sunny"}]},"finishReason":"STOP"}]}"""
            )
        )
        val turn2 = gemini.chat(
            ProviderCallContext(
                Platform.GOOGLE,
                "AIzaTest",
                "gemini-2.5-flash",
                "gemini-2.5-flash",
                baseUrlOverride = server.url("/v1beta").toString()
            ),
            UnifiedChatRequest(
                messages = listOf(
                    ChatMessage("user", "Weather?"),
                    ChatMessage(
                        role = "assistant",
                        content = null,
                        toolCalls = listOf(
                            ToolCall(
                                id = "client_rewritten_id_99",
                                function = ToolCallFunction("get_weather", """{"city":"Lahore"}""")
                            )
                        )
                    ),
                    ChatMessage(role = "tool", toolCallId = "client_rewritten_id_99", name = "get_weather", content = """{"temp":32}""")
                )
            )
        )
        assertEquals("32C sunny", turn2.content)
        val req2Body = server.takeRequest().body.readUtf8()
        assertTrue(req2Body.contains("sig_secret_987"))

        // 429 PerDay QuotaFailure detection
        server.enqueue(
            MockResponse().setResponseCode(429).setBody(
                """{"error":{"code":429,"message":"Quota exceeded","details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}"""
            )
        )
        var caught: ProviderHttpException? = null
        try {
            gemini.chat(
                ProviderCallContext(Platform.GOOGLE, "AIzaTest", "gemini-2.5-flash", "gemini-2.5-flash", baseUrlOverride = server.url("/v1beta").toString()),
                UnifiedChatRequest(messages = listOf(ChatMessage("user", "hi")))
            )
        } catch (e: ProviderHttpException) {
            caught = e
        }
        assertEquals(429, caught?.statusCode)
        assertTrue(caught?.dailyQuotaExhausted == true)
    }

    @Test
    fun cloudflare_splitsAccountAndTokenFlattensNullContentAndEnforcesDailyNeurons() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"id":"cf1","choices":[{"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}"""
            )
        )
        val cf = CloudflareAdapter(client, dailyNeuronCap = 20)
        val ctx = ProviderCallContext(
            Platform.CLOUDFLARE,
            "acc123:tok456",
            "@cf/zai-org/glm-4.7-flash",
            "cloudflare/glm-4.7-flash",
            baseUrlOverride = server.url("/client/v4").toString()
        )
        val res = cf.chat(
            ctx,
            UnifiedChatRequest(
                messages = listOf(
                    ChatMessage("assistant", content = null, toolCalls = listOf(ToolCall("c1", function = ToolCallFunction("f", "{}")))),
                    ChatMessage("user", "next")
                )
            )
        )
        assertEquals("done", res.content)
        val req = server.takeRequest()
        assertEquals("/client/v4/accounts/acc123/ai/v1/chat/completions", req.path)
        assertEquals("Bearer tok456", req.getHeader("Authorization"))
        assertTrue(!req.body.readUtf8().contains("\"content\":null"))

        // Next call exceeds the tight 20-neuron test cap -> throws 429 locally without hitting server
        var capErr: ProviderHttpException? = null
        try {
            cf.chat(ctx, UnifiedChatRequest(messages = listOf(ChatMessage("user", "a".repeat(200)))))
        } catch (e: ProviderHttpException) {
            capErr = e
        }
        assertEquals(429, capErr?.statusCode)
        assertTrue(capErr?.dailyQuotaExhausted == true)
    }

    @Test
    fun aiHorde_coercesPayloadWrapsStreamAndSynthesizesKudosTokens() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"id":"h1","choices":[{"message":{"role":"assistant","content":"Horde reply"},"finish_reason":"stop"}],"usage":{"kudos":42}}"""
            )
        )
        val horde = AIHordeAdapter(client)
        val ctx = ProviderCallContext(
            Platform.AIHORDE,
            "",
            "koboldcpp/Qwen3-0.6B",
            "aihorde/qwen3-0.6b",
            baseUrlOverride = server.url("/v1").toString()
        )
        val events = horde.chatStream(
            ctx,
            UnifiedChatRequest(
                messages = listOf(ChatMessage("user", "hello horde")),
                stream = true,
                maxTokens = 4,
                stop = listOf("END"),
                tools = listOf(ToolDefinition(function = ToolFunctionDef("ignored")))
            )
        ).toList()

        val req = server.takeRequest()
        assertEquals("Bearer 0000000000", req.getHeader("Authorization"))
        val body = json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertTrue(body["max_tokens"]!!.jsonPrimitive.content.toInt() >= 16)
        assertTrue(body["stop"] is kotlinx.serialization.json.JsonArray)
        assertNull(body["tools"])
        assertEquals("false", body["stream"]?.jsonPrimitive?.content)

        val text = events.filterIsInstance<UnifiedStreamEvent.Delta>().mapNotNull { it.contentDelta }.joinToString("")
        assertEquals("Horde reply", text)
        val usage = events.filterIsInstance<UnifiedStreamEvent.Usage>().single().usage
        assertTrue(usage.completionTokens > 0)
    }

    @Test
    fun pollinationsAndZhipu_handleSpecialValidationAndFallbackHost() = runTest {
        // Pollinations: 401 -> Invalid, 402 -> Valid (out of pollen is quota, not revoked key)
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        server.enqueue(MockResponse().setResponseCode(402).setBody("Out of pollen"))
        val poll = PollinationsAdapter(client, accountKeyUrlOverride = server.url("/account/key").toString())
        val ctxPoll = ProviderCallContext(Platform.POLLINATIONS, "pk_test", "openai", "pollinations/openai")
        assertTrue(poll.validateKey(ctxPoll) is KeyValidationStatus.Invalid)
        assertTrue(poll.validateKey(ctxPoll) is KeyValidationStatus.Valid)

        // Zhipu: primary fails 401, fallback api.z.ai returns 200 -> Valid(resolvedBaseUrl)
        server.enqueue(MockResponse().setResponseCode(401).setBody("invalid"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"glm-4.7-flash"}]}"""))
        val zhipu = ZhipuAdapter(client, fallbackBaseUrlOverride = server.url("/z-ai/v4").toString())
        val ctxZ = ProviderCallContext(
            Platform.ZHIPU,
            "zkey",
            "glm-4.7-flash",
            "zhipu/glm-4.7-flash",
            baseUrlOverride = server.url("/cn/v4").toString()
        )
        val zStatus = zhipu.validateKey(ctxZ)
        assertTrue(zStatus is KeyValidationStatus.Valid)
        assertEquals(server.url("/z-ai/v4").toString(), (zStatus as KeyValidationStatus.Valid).resolvedBaseUrl)
    }

    @Test
    fun mediaAdapters_handleEmbeddingsInputTypeImageFormatConversionTtsAndStt() = runTest {
        val media = MediaAdapters(client)

        // Embeddings: NVIDIA gets input_type, OVH does not
        server.enqueue(MockResponse().setBody("""{"data":[{"index":0,"embedding":[0.1,0.2]}],"usage":{"prompt_tokens":2,"total_tokens":2}}"""))
        val embNv = media.embed(
            ProviderCallContext(Platform.NVIDIA, "nv1", "nvidia/nv-embedqa-e5-v5", "nvidia/nv-embedqa-e5-v5", baseUrlOverride = server.url("/nv/v1").toString()),
            listOf("hello"),
            inputType = "passage"
        )
        assertEquals(2, embNv.vectors.single().size)
        assertTrue(server.takeRequest().body.readUtf8().contains("\"input_type\":\"passage\""))

        server.enqueue(MockResponse().setBody("""{"data":[{"index":0,"embedding":[0.3,0.4]}],"usage":{"prompt_tokens":2,"total_tokens":2}}"""))
        media.embed(
            ProviderCallContext(Platform.OVH, "", "bge-m3", "ovh/bge-m3", baseUrlOverride = server.url("/ovh/v1").toString()),
            listOf("hello"),
            inputType = "passage"
        )
        assertTrue(!server.takeRequest().body.readUtf8().contains("input_type"))

        // Image gen: provider returns URL, caller asked b64_json -> adapter fetches image & returns b64
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        server.enqueue(MockResponse().setBody("""{"data":[{"url":"${server.url("/img.png")}"}]}"""))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(fakePng)))
        val img = media.generateImage(
            ProviderCallContext(Platform.POLLINATIONS, "pk", "flux", "pollinations/flux", baseUrlOverride = server.url("/p/v1").toString()),
            prompt = "sunset",
            responseFormat = "b64_json"
        )
        assertEquals(Base64.getEncoder().encodeToString(fakePng), img.items.single().b64Json)
        server.takeRequest()
        server.takeRequest()

        // JsonNull b64_json must not block URL download
        server.enqueue(MockResponse().setBody("""{"data":[{"url":"${server.url("/img2.png")}","b64_json":null}]}"""))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(fakePng)))
        val imgNull = media.generateImage(
            ProviderCallContext(Platform.POLLINATIONS, "pk", "flux", "pollinations/flux", baseUrlOverride = server.url("/p/v1").toString()),
            prompt = "moon",
            responseFormat = "b64_json"
        )
        assertEquals(Base64.getEncoder().encodeToString(fakePng), imgNull.items.single().b64Json)
        server.takeRequest()
        server.takeRequest()

        // Speech & Transcribe
        server.enqueue(MockResponse().setBody(okio.Buffer().write(byteArrayOf(1, 2, 3))))
        val tts = media.speech(
            ProviderCallContext(Platform.OVH, "", "nvr-tts-en-us", "ovh/nvr-tts-en-us", baseUrlOverride = server.url("/ovh/v1").toString()),
            text = "Hello"
        )
        assertEquals(3, tts.audioBytes.size)
        server.takeRequest()

        server.enqueue(MockResponse().setBody("""{"text":"hello transcript"}"""))
        val stt = media.transcribe(
            ProviderCallContext(Platform.GROQ, "gsk_1", "whisper-large-v3-turbo", "groq/whisper-large-v3-turbo", baseUrlOverride = server.url("/groq/v1").toString()),
            audioBytes = byteArrayOf(9, 8, 7),
            fileName = "clip.wav",
            mimeType = "audio/wav"
        )
        assertEquals("hello transcript", stt.text)
    }

    @Test
    fun googleGemini_canonicalizesReorderedJsonKeysAndEmitsUsageWithFinalTextChunk() = runTest {
        val gemini = GoogleGeminiAdapter(client)
        server.enqueue(
            MockResponse().setBody(
                """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"calc","args":{"a":1,"b":2}},"thoughtSignature":"sig_sorted_1"}]}}]}"""
            )
        )
        val ctx = ProviderCallContext(Platform.GOOGLE, "AIzaTest", "gemini-2.5-flash", "gemini-2.5-flash", baseUrlOverride = server.url("/v1beta").toString())
        gemini.chat(ctx, UnifiedChatRequest(messages = listOf(ChatMessage("user", "calc"))))
        server.takeRequest()

        // Turn 2 sends reordered JSON keys {"b":2,"a":1} and rewritten tool ID
        server.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"role":"model","parts":[{"text":"3"}]}}]}"""))
        gemini.chat(
            ctx,
            UnifiedChatRequest(
                messages = listOf(
                    ChatMessage("user", "calc"),
                    ChatMessage("assistant", null, toolCalls = listOf(ToolCall("new_id", function = ToolCallFunction("calc", """{"b":2,"a":1}""")))),
                    ChatMessage("tool", """{"sum":3}""", toolCallId = "new_id", name = "calc")
                )
            )
        )
        assertTrue(server.takeRequest().body.readUtf8().contains("sig_sorted_1"))

        // Streaming chunk carrying BOTH text, finishReason=STOP, and usageMetadata
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Done\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":4,\"totalTokenCount\":14}}\n\n"
            )
        )
        val events = gemini.chatStream(ctx, UnifiedChatRequest(messages = listOf(ChatMessage("user", "hi")), stream = true)).toList()
        val delta = events.filterIsInstance<UnifiedStreamEvent.Delta>().single()
        assertEquals("Done", delta.contentDelta)
        assertEquals("stop", delta.finishReason)
        val usage = events.filterIsInstance<UnifiedStreamEvent.Usage>().single().usage
        assertEquals(14, usage.totalTokens)
    }

    @Test
    fun openRouterAndZhipu_validateAgainstKeyEndpointAndFallbackChat() = runTest {
        val registry = ProviderRegistry(client)
        // OpenRouter adapter validateUrl must hit /api/v1/key (401 -> Invalid), not public /models
        server.enqueue(MockResponse().setResponseCode(401).setBody("Invalid key"))
        val orAdapter = registry.adapterFor(Platform.OPENROUTER)
        // Default validateUrl in ProviderRegistry for OpenRouter should be /api/v1/key when base matches
        assertTrue(orAdapter is OpenAICompatAdapter)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":{"label":"ok"}}"""))
        val orExplicit = OpenAICompatAdapter(
            client,
            OpenAICompatConfig(Platform.OPENROUTER, server.url("/api/v1").toString(), validateUrl = server.url("/api/v1/key").toString())
        )
        assertTrue(orExplicit.validateKey(ProviderCallContext(Platform.OPENROUTER, "bad", "", "")) is KeyValidationStatus.Invalid)
        assertEquals("/api/v1/key", server.takeRequest().path)
        assertTrue(orExplicit.validateKey(ProviderCallContext(Platform.OPENROUTER, "good", "", "")) is KeyValidationStatus.Valid)
        assertEquals("/api/v1/key", server.takeRequest().path)
        // Ensure registry OPENROUTER config specifies /api/v1/key
        assertTrue(registry.validateUrlFor(Platform.OPENROUTER)?.endsWith("/api/v1/key") == true)

        // Zhipu chat & stream fall back to global host on 401 when no explicit baseUrlOverride was stored
        server.enqueue(MockResponse().setResponseCode(401).setBody("invalid cn key"))
        server.enqueue(MockResponse().setBody("""{"id":null,"choices":[{"message":{"role":"assistant","content":"Global ok"},"finish_reason":"stop"}]}"""))
        val zhipu = ZhipuAdapter(client, primaryBaseUrlOverride = server.url("/cn/v4").toString(), fallbackBaseUrlOverride = server.url("/zai/v4").toString())
        val zRes = zhipu.chat(ProviderCallContext(Platform.ZHIPU, "zai_key", "glm-4.7-flash", "zhipu/glm-4.7-flash"), UnifiedChatRequest(messages = listOf(ChatMessage("user", "hi"))))
        assertEquals("Global ok", zRes.content)
        assertTrue(zRes.id.startsWith("chatcmpl-"))

        server.enqueue(MockResponse().setResponseCode(401).setBody("invalid cn key"))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Stream ok\"}}]}\n\ndata: [DONE]\n\n"))
        val zStream = zhipu.chatStream(ProviderCallContext(Platform.ZHIPU, "zai_key", "glm-4.7-flash", "zhipu/glm-4.7-flash"), UnifiedChatRequest(messages = listOf(ChatMessage("user", "hi")), stream = true)).toList()
        assertEquals("Stream ok", zStream.filterIsInstance<UnifiedStreamEvent.Delta>().first().contentDelta)
    }
}
