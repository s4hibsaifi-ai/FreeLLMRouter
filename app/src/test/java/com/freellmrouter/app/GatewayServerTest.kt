package com.freellmrouter.app

import com.freellmrouter.app.data.db.AnalyticsSummary
import com.freellmrouter.app.data.db.CooldownRecord
import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.data.provider.AudioResult
import com.freellmrouter.app.data.provider.CloudflareAdapter
import com.freellmrouter.app.data.provider.MediaAdapters
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.domain.router.ChatOutcome
import com.freellmrouter.app.domain.router.InMemoryCooldownStore
import com.freellmrouter.app.domain.router.LocalTtsSynthesizer
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import com.freellmrouter.app.domain.pipeline.ResponseCache
import com.freellmrouter.app.domain.router.CandidateSelector
import com.freellmrouter.app.domain.router.CooldownManager
import com.freellmrouter.app.domain.router.FusionOrchestrator
import com.freellmrouter.app.domain.router.InMemoryLedgerStore
import com.freellmrouter.app.domain.router.RateLedger
import com.freellmrouter.app.domain.router.RequestLogEntry
import com.freellmrouter.app.domain.router.RequestMeta
import com.freellmrouter.app.domain.router.RouterDataSource
import com.freellmrouter.app.domain.router.RouterEngine
import com.freellmrouter.app.domain.router.StickySessionStore
import com.freellmrouter.app.domain.router.StreamOpenOutcome
import com.freellmrouter.app.server.GatewayServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

private class FakeRouterDataSource(
    var snapshotValue: RouterSnapshot,
    private val validToken: String = "freellmapi-test-token"
) : RouterDataSource {
    val logs = mutableListOf<RequestLogEntry>()
    override fun snapshot(): RouterSnapshot = snapshotValue
    override fun decryptKey(key: KeyRecord): String = if (key.isKeylessSentinel) "" else "test-api-key"
    override fun isValidServerToken(rawToken: String?): Boolean = rawToken == validToken
    override fun logRequest(entry: RequestLogEntry) {
        synchronized(logs) { logs += entry }
    }

    override fun analyticsSummary(windowMs: Long): AnalyticsSummary = AnalyticsSummary(
        totalRequests = logs.size,
        successCount = logs.count { it.statusCode in 200..299 },
        promptTokens = logs.sumOf { it.promptTokens.toLong() },
        completionTokens = logs.sumOf { it.completionTokens.toLong() },
        savedTokens = logs.sumOf { it.savedTokens.toLong() },
        avgTtftMs = 10,
        avgTotalMs = 20,
        byProvider = emptyMap()
    )
}

class GatewayServerTest {
    private lateinit var mockUpstream: MockWebServer
    private lateinit var okHttp: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        mockUpstream = MockWebServer()
        mockUpstream.start()
        okHttp = OkHttpClient()
    }

    @After
    fun tearDown() {
        mockUpstream.shutdown()
    }

    private fun buildGateway(
        snapshot: RouterSnapshot,
        judgeBudgetMs: Long = 5_000L,
        cloudflareCap: Int = 10_000,
        localTts: LocalTtsSynthesizer? = null
    ): Triple<GatewayServer, RouterEngine, CooldownManager> {
        val ds = FakeRouterDataSource(snapshot)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp, cloudflareDailyCap = cloudflareCap)
        val media = MediaAdapters(okHttp)
        val cache = ResponseCache()
        val fusion = FusionOrchestrator(selector, ledger, cooldowns, registry, ds, judgeBudgetMs = judgeBudgetMs)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, media, cache, fusion, localTts = localTts)
        return Triple(GatewayServer(engine, ds, selector), engine, cooldowns)
    }

    private fun baseSnapshot(): RouterSnapshot {
        val baseUrl = mockUpstream.url("/u1/v1").toString()
        val baseUrl2 = mockUpstream.url("/u2/v1").toString()
        val baseUrl3 = mockUpstream.url("/u3/v1").toString()
        val keys = listOf(
            KeyRecord(1L, Platform.NVIDIA, "Nvidia", "enc", "1111", baseUrl = baseUrl, status = KeyStatus.HEALTHY),
            KeyRecord(2L, Platform.KILO, "Kilo", "", "free", baseUrl = baseUrl2, status = KeyStatus.HEALTHY, isKeylessSentinel = true),
            KeyRecord(3L, Platform.CUSTOM, "Custom", "enc", "2222", baseUrl = baseUrl3, status = KeyStatus.HEALTHY)
        )
        val models = listOf(
            CatalogModel("m1", Platform.NVIDIA, "model-1", "Model 1", modality = Modality.CHAT, intelligenceTier = 9, supportsTools = true),
            CatalogModel("m2", Platform.KILO, "kilo-auto/free", "Kilo Free", modality = Modality.CHAT, intelligenceTier = 8, supportsTools = true, isKeyless = true),
            CatalogModel("m3", Platform.CUSTOM, "model-3", "Model 3", modality = Modality.CHAT, intelligenceTier = 7, supportsTools = true),
            CatalogModel("needs-key-m", Platform.GROQ, "llama-3.3-70b", "Groq", modality = Modality.CHAT)
        )
        return RouterSnapshot(
            models = models,
            keys = keys,
            profiles = mapOf("default" to listOf("m1", "m2", "m3")),
            activeProfile = "default",
            aliases = mapOf("claude-*" to "auto", "gemini-*" to "auto"),
            settings = mapOf("ready_models_only" to "false", "routing_strategy" to "active")
        )
    }

    @Test
    fun authAndModelsFiltering_enforcesTokenAndHonorsExecutionStatus() = testApplication {
        val snap = baseSnapshot()
        val (server, _, _) = buildGateway(snap)
        application { with(server) { configureGateway() } }

        val unauth = client.get("/v1/models")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val allRes = client.get("/v1/models") {
            header("Authorization", "Bearer freellmapi-test-token")
        }
        assertEquals(HttpStatusCode.OK, allRes.status)
        val allIds = json.parseToJsonElement(allRes.bodyAsText()).jsonObject["data"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue(allIds.contains("needs-key-m"))
        assertTrue(allIds.contains("auto"))

        val readyRes = client.get("/v1/models?execution_status=ready") {
            header("Authorization", "Bearer freellmapi-test-token")
        }
        val readyIds = json.parseToJsonElement(readyRes.bodyAsText()).jsonObject["data"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertFalse(readyIds.contains("needs-key-m"))
        assertTrue(readyIds.contains("m1"))
    }

    @Test
    fun chatCompletions_failsOverOn429AndStreamsTrailingUsageChunk() = testApplication {
        val snap = baseSnapshot()
        val (server, _, _) = buildGateway(snap)
        application { with(server) { configureGateway() } }

        // First call: 429 from m1, fails over to m2
        mockUpstream.enqueue(MockResponse().setResponseCode(429).setBody("rate limit"))
        mockUpstream.enqueue(
            MockResponse().setBody(
                """{"id":"c1","choices":[{"message":{"role":"assistant","content":"Recovered"},"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}"""
            )
        )

        val res = client.post("/v1/chat/completions") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"auto","messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("kilo/kilo-auto/free", res.headers["X-Routed-Via"])
        assertTrue(res.bodyAsText().contains("Recovered"))

        // Second call: streaming SSE ends with choices: [] usage chunk and [DONE]
        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Streamed\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        val streamRes = client.post("/v1/chat/completions") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"auto","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
        }
        assertEquals(HttpStatusCode.OK, streamRes.status)
        val sseText = streamRes.bodyAsText()
        assertTrue(sseText.contains("Streamed"))
        assertTrue(sseText.contains("\"choices\":[]"))
        assertTrue(sseText.contains("data: [DONE]"))
    }

    @Test
    fun anthropicMessages_translatesAliasesAndStreamsSse() = testApplication {
        val snap = baseSnapshot()
        val (server, _, _) = buildGateway(snap)
        application { with(server) { configureGateway() } }

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Claude alias ok\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )

        val res = client.post("/v1/messages") {
            header("x-api-key", "freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"claude-sonnet-4-5","max_tokens":100,"stream":true,"messages":[{"role":"user","content":"hello"}]}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        assertTrue(res.headers["X-Routed-Via"]?.isNotBlank() == true)
        val sse = res.bodyAsText()
        assertTrue(sse.contains("event: message_start"))
        assertTrue(sse.contains("event: content_block_delta"))
        assertTrue(sse.contains("Claude alias ok"))
        assertTrue(sse.contains("event: message_stop"))
    }

    @Test
    fun geminiNativeSurface_aliasesGeminiCliToActivePoolAndReverseTranslates() = testApplication {
        val snap = baseSnapshot()
        val (server, _, _) = buildGateway(snap)
        application { with(server) { configureGateway() } }

        mockUpstream.enqueue(
            MockResponse().setBody(
                """{"id":"g1","choices":[{"message":{"role":"assistant","content":"Gemini CLI response"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}"""
            )
        )
        val syncRes = client.post("/v1beta/models/gemini-2.5-flash:generateContent") {
            header("x-goog-api-key", "freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }
        assertEquals(HttpStatusCode.OK, syncRes.status)
        val bodyObj = json.parseToJsonElement(syncRes.bodyAsText()).jsonObject
        val text = bodyObj["candidates"]!!.jsonArray[0].jsonObject["content"]!!.jsonObject["parts"]!!
            .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("Gemini CLI response", text)

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Stream chunk\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        val streamRes = client.post("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse") {
            header("x-goog-api-key", "freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
        }
        assertEquals(HttpStatusCode.OK, streamRes.status)
        assertTrue(streamRes.bodyAsText().contains("Stream chunk"))
    }

    @Test
    fun fusion_runsDistinctPanelAndFallsBackToTopDraftWhenJudgeTimesOut() = testApplication {
        // Use 3 distinct Kilo/Custom models with one key per platform so distinct panel has 3 entries
        val u1 = mockUpstream.url("/p1/v1").toString()
        val u2 = mockUpstream.url("/p2/v1").toString()
        val u3 = mockUpstream.url("/p3/v1").toString()
        val snap = RouterSnapshot(
            models = listOf(
                CatalogModel("f1", Platform.GROQ, "mod-1", "M1", intelligenceTier = 9),
                CatalogModel("f2", Platform.CEREBRAS, "mod-2", "M2", intelligenceTier = 8),
                CatalogModel("f3", Platform.KILO, "mod-3", "M3", intelligenceTier = 7, isKeyless = true)
            ),
            keys = listOf(
                KeyRecord(1L, Platform.GROQ, "G", "e", "1", baseUrl = u1, status = KeyStatus.HEALTHY),
                KeyRecord(2L, Platform.CEREBRAS, "C", "e", "2", baseUrl = u2, status = KeyStatus.HEALTHY),
                KeyRecord(3L, Platform.KILO, "K", "", "free", baseUrl = u3, status = KeyStatus.HEALTHY, isKeylessSentinel = true)
            ),
            profiles = mapOf("default" to listOf("f1", "f2", "f3")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = mapOf("routing_strategy" to "smart", "fusion_panel_size" to "3")
        )

        mockUpstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return if (body.contains("Synthesize")) {
                    // Simulate slow judge exceeding judgeBudgetMs=150
                    MockResponse().setBodyDelay(600, TimeUnit.MILLISECONDS)
                        .setBody("""{"id":"j","choices":[{"message":{"role":"assistant","content":"Judge"},"finish_reason":"stop"}]}""")
                } else {
                    MockResponse().setBody("""{"id":"d","choices":[{"message":{"role":"assistant","content":"Panel Draft"},"finish_reason":"stop"}]}""")
                }
            }
        }

        val (server, _, _) = buildGateway(snap, judgeBudgetMs = 150L)
        application { with(server) { configureGateway() } }

        val res = client.post("/v1/chat/completions") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"fusion","messages":[{"role":"user","content":"Compare Kotlin and Rust"}]}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        assertTrue(res.bodyAsText().contains("Panel Draft"))
        assertTrue(res.headers["X-Routed-Via"]?.startsWith("fusion/") == true)
    }

    @Test
    fun clientStreamCancel_doesNotTriggerCooldownOnHealthyProvider() = runTest {
        val snap = baseSnapshot().copy(
            models = listOf(CatalogModel("m2", Platform.KILO, "kilo-auto/free", "Kilo", isKeyless = true)),
            keys = listOf(KeyRecord(10L, Platform.KILO, "Kilo", "", "free", baseUrl = mockUpstream.url("/k/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true))
        )
        val (_, engine, cooldowns) = buildGateway(snap)

        // Slow multi-chunk stream
        mockUpstream.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Part1\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Part2\"}}]}\n\n")
                .throttleBody(16, 400, TimeUnit.MILLISECONDS)
        )

        val job = launch {
            engine.streamChat(
                UnifiedChatRequest(model = "auto", messages = listOf(ChatMessage("user", "hi")), stream = true),
                RequestMeta(endpoint = "/v1/chat/completions")
            ).take(1).toList()
        }
        job.join()
        delay(50)
        assertFalse(cooldowns.isCoolingDown(10L, "m2"))
    }

    @Test
    fun gatewayServer_bindFailureOnBusyPortReturnsCleanFailure() {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try {
            val (server, _, _) = buildGateway(baseSnapshot())
            val res = server.startEmbedded("127.0.0.1", socket.localPort)
            assertTrue(res.isFailure)
        } finally {
            socket.close()
        }
    }

    @Test
    fun realCioSocketAbort_midSseStreamDoesNotTriggerCooldown() {
        val snap = baseSnapshot().copy(
            models = listOf(CatalogModel("m2", Platform.KILO, "kilo-auto/free", "Kilo", isKeyless = true)),
            keys = listOf(KeyRecord(10L, Platform.KILO, "Kilo", "", "free", baseUrl = mockUpstream.url("/k/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true))
        )
        val (server, _, cooldowns) = buildGateway(snap)

        mockUpstream.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Chunk1\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Chunk2\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Chunk3\"}}]}\n\n")
                .throttleBody(16, 250, TimeUnit.MILLISECONDS)
        )

        val freePort = ServerSocket(0).use { it.localPort }
        val embedded = server.startEmbedded("127.0.0.1", freePort).getOrThrow()
        try {
            val payload = """{"model":"auto","stream":true,"messages":[{"role":"user","content":"hi"}]}"""
            Socket("127.0.0.1", freePort).use { sock ->
                val out = sock.getOutputStream()
                val req = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer freellmapi-test-token\r\nContent-Type: application/json\r\nContent-Length: ${payload.toByteArray().size}\r\n\r\n$payload"
                out.write(req.toByteArray())
                out.flush()
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.contains("Chunk1")) break
                }
                // Abruptly close TCP socket mid-stream
            }
            Thread.sleep(500)
            assertFalse("Real TCP abort must not cool down provider", cooldowns.isCoolingDown(10L, "m2"))
        } finally {
            embedded.stop(100, 500)
        }
    }

    @Test
    fun anthropicAndGeminiStreaming_emitToolCallsAndPreserveMultiTurnIds() = testApplication {
        val snap = baseSnapshot()
        val (server, _, _) = buildGateway(snap)
        application { with(server) { configureGateway() } }

        // 1. Anthropic SSE emits tool_use + input_json_delta + stop_reason tool_use
        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\"}}]}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Lahore\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        val antRes = client.post("/v1/messages") {
            header("x-api-key", "freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"claude-sonnet-4-5","max_tokens":100,"stream":true,"messages":[{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"res"},{"type":"text","text":"next"}]}]}""")
        }
        val antSse = antRes.bodyAsText()
        assertTrue(antSse.contains("\"type\":\"tool_use\""))
        assertTrue(antSse.contains("input_json_delta"))
        assertTrue(antSse.contains("\"stop_reason\":\"tool_use\""))
        // Check tool_result ordered before user text in outbound request
        val outboundAnt = mockUpstream.takeRequest().body.readUtf8()
        assertTrue(outboundAnt.indexOf("\"role\":\"tool\"") < outboundAnt.indexOf("\"text\":\"next\"") || outboundAnt.indexOf("\"role\":\"tool\"") < outboundAnt.indexOf("next"))

        // 2. Gemini /v1beta multi-turn distinct functionCall IDs + streaming buffered tool calls
        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"fn1\",\"arguments\":\"{\\\"k\\\":\"}},{\"index\":1,\"id\":\"c2\",\"function\":{\"name\":\"fn2\",\"arguments\":\"{\\\"x\\\":1}\"}}]}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        val gemSse = client.post("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse") {
            header("x-goog-api-key", "freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"contents":[{"role":"user","parts":[{"text":"run"}]},{"role":"model","parts":[{"functionCall":{"name":"a","args":{}}},{"functionCall":{"name":"b","args":{}}}]},{"role":"user","parts":[{"functionResponse":{"name":"a","response":{"ok":1}}},{"functionResponse":{"name":"b","response":{"ok":2}}}]}]}""")
        }.bodyAsText()
        val gemOutbound = json.parseToJsonElement(mockUpstream.takeRequest().body.readUtf8()).jsonObject
        val msgs = gemOutbound["messages"]!!.jsonArray
        val toolCallIds = msgs[1].jsonObject["tool_calls"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(2, toolCallIds.distinct().size)
        val toolRespIds = msgs.filter { it.jsonObject["role"]!!.jsonPrimitive.content == "tool" }.map { it.jsonObject["tool_call_id"]!!.jsonPrimitive.content }
        assertEquals(toolCallIds, toolRespIds)
        assertTrue(gemSse.contains("\"functionCall\""))
        assertTrue(gemSse.contains("\"k\":1"))
    }

    @Test
    fun cloudflareStreamCapAndCustomKeylessEndpoint_failOverAndRouteCleanly() = testApplication {
        val snap = RouterSnapshot(
            models = listOf(
                CatalogModel("cf1", Platform.CLOUDFLARE, "@cf/m", "CF", modality = Modality.CHAT, intelligenceTier = 9),
                CatalogModel("custom/ollama", Platform.CUSTOM, "llama3.2", "Local Ollama", modality = Modality.CHAT, intelligenceTier = 7, isKeyless = false)
            ),
            keys = listOf(
                KeyRecord(1L, Platform.CLOUDFLARE, "CF", "enc", "tok", baseUrl = mockUpstream.url("/client/v4").toString(), status = KeyStatus.HEALTHY),
                KeyRecord(2L, Platform.CUSTOM, "Local", "", "free", baseUrl = mockUpstream.url("/local/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true)
            ),
            profiles = mapOf("default" to listOf("cf1", "custom/ollama")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = mapOf("routing_strategy" to "active")
        )
        val ds = object : RouterDataSource by FakeRouterDataSource(snap) {
            override fun decryptKey(key: KeyRecord): String = if (key.platform == Platform.CLOUDFLARE) "acc:tok" else ""
        }
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp, cloudflareDailyCap = 1)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(), FusionOrchestrator(selector, ledger, cooldowns, registry, ds))
        val server = GatewayServer(engine, ds, selector)
        application { with(server) { configureGateway() } }

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Ollama keyless ok\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        val res = client.post("/v1/chat/completions") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"auto","stream":true,"messages":[{"role":"user","content":"Hello world longer than 4 chars"}]}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("custom/llama3.2", res.headers["X-Routed-Via"])
        assertTrue(res.bodyAsText().contains("Ollama keyless ok"))
    }

    @Test
    fun localTtsFallbackAndMediaLogging_workCleanly() = testApplication {
        val snap = baseSnapshot().copy(
            models = baseSnapshot().models + CatalogModel("ovh/bge-m3", Platform.OVH, "bge-m3", "BGE", modality = Modality.EMBEDDING, embeddingFamily = "bge-m3", embeddingDimensions = 1024, isKeyless = true),
            keys = baseSnapshot().keys + KeyRecord(9L, Platform.OVH, "OVH", "", "free", baseUrl = mockUpstream.url("/ovh/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true),
            aliases = mapOf("embedding_default" to "bge-m3"),
            settings = mapOf("local_tts_fallback" to "true")
        )
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp)
        val ttsFallback = LocalTtsSynthesizer { text -> AudioResult("RIFF$text".toByteArray(), "audio/wav", "local/android-tts") }
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(), FusionOrchestrator(selector, ledger, cooldowns, registry, ds), localTts = ttsFallback)
        val server = GatewayServer(engine, ds, selector)
        application { with(server) { configureGateway() } }

        mockUpstream.enqueue(MockResponse().setBody("""{"data":[{"index":0,"embedding":[0.1,0.2]}],"usage":{"prompt_tokens":3,"total_tokens":3}}"""))
        val embRes = client.post("/v1/embeddings") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"auto","input":"hi"}""")
        }
        assertEquals(HttpStatusCode.OK, embRes.status)
        assertTrue(ds.logs.any { it.endpoint == "/v1/embeddings" && it.statusCode == 200 })

        val ttsRes = client.post("/v1/audio/speech") {
            header("Authorization", "Bearer freellmapi-test-token")
            contentType(ContentType.Application.Json)
            setBody("""{"model":"auto","input":"hello"}""")
        }
        assertEquals(HttpStatusCode.OK, ttsRes.status)
        assertEquals("local/android-tts", ttsRes.headers["X-Routed-Via"])
        assertTrue(ds.logs.any { it.endpoint == "/v1/audio/speech" && it.statusCode == 200 })
    }

    @Test
    fun fusion_cancellationDoesNotCooldownAndSuccessRecordsActualTokensInLedger() = runTest {
        val u1 = mockUpstream.url("/fp1/v1").toString()
        val u2 = mockUpstream.url("/fp2/v1").toString()
        val snap = RouterSnapshot(
            models = listOf(
                CatalogModel("f1", Platform.GROQ, "m1", "M1", intelligenceTier = 9, tpmLimit = 100),
                CatalogModel("f2", Platform.CEREBRAS, "m2", "M2", intelligenceTier = 8, tpmLimit = 100)
            ),
            keys = listOf(
                KeyRecord(1L, Platform.GROQ, "G", "e", "1", baseUrl = u1, status = KeyStatus.HEALTHY),
                KeyRecord(2L, Platform.CEREBRAS, "C", "e", "2", baseUrl = u2, status = KeyStatus.HEALTHY)
            ),
            profiles = mapOf("default" to listOf("f1", "f2")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = mapOf("routing_strategy" to "smart", "fusion_panel_size" to "2")
        )
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp)
        val fusion = FusionOrchestrator(selector, ledger, cooldowns, registry, ds)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(), fusion)

        // 1. Cancelled Fusion call must NOT record failure cooldowns
        mockUpstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBodyDelay(500, TimeUnit.MILLISECONDS)
                    .setBody("""{"id":"d","choices":[{"message":{"role":"assistant","content":"Slow"}}]}""")
        }
        val job = launch {
            engine.executeChat(UnifiedChatRequest("fusion", listOf(ChatMessage("user", "hi"))), RequestMeta("/v1/chat/completions"))
        }
        delay(80)
        job.cancel()
        job.join()
        assertFalse(cooldowns.isCoolingDown(1L, "f1"))
        assertFalse(cooldowns.isCoolingDown(2L, "f2"))

        // 2. Successful Fusion call must charge actual tokens to RateLedger (so 90 prompt + 20 comp exceeds tpmLimit=100)
        mockUpstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"id":"d","choices":[{"message":{"role":"assistant","content":"Fast"}}],"usage":{"prompt_tokens":90,"completion_tokens":20,"total_tokens":110}}""")
        }
        engine.executeChat(UnifiedChatRequest("fusion", listOf(ChatMessage("user", "hi"))), RequestMeta("/v1/chat/completions"))
        assertFalse(ledger.canAccept(1L, snap.models[0]))
    }

    @Test
    fun streamCacheHit_logsRequestAndSavedTokens() = testApplication {
        val snap = baseSnapshot().copy(settings = mapOf("cache_enabled" to "true", "routing_strategy" to "active"))
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(), FusionOrchestrator(selector, ledger, cooldowns, registry, ds))
        val server = GatewayServer(engine, ds, selector)
        application { with(server) { configureGateway() } }

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Cached\"}}]}\n\n" +
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\n" +
                    "data: [DONE]\n\n"
            )
        )
        repeat(2) {
            client.post("/v1/chat/completions") {
                header("Authorization", "Bearer freellmapi-test-token")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"auto","stream":true,"messages":[{"role":"user","content":"cache me"}]}""")
            }.bodyAsText()
        }
        assertEquals(2, ds.logs.size)
        assertTrue(ds.logs[1].cacheHit)
        assertTrue(ds.logs[1].savedTokens >= 15)
    }

    @Test
    fun openChatStream_returnsImmediatelyWithoutDeadlockingWithContextIo() = runBlocking {
        val (_, engine, _) = buildGateway(baseSnapshot())
        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"First\"}}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Second\"}}]}\n\n" +
                    "data: [DONE]\n\n"
            ).throttleBody(8, 120, TimeUnit.MILLISECONDS)
        )
        val outcome = withTimeout(5_000L) {
            withContext(Dispatchers.IO) {
                engine.openChatStream(
                    UnifiedChatRequest(model = "auto", messages = listOf(ChatMessage("user", "hi")), stream = true),
                    RequestMeta(endpoint = "/playground")
                )
            }
        }
        assertTrue(outcome is StreamOpenOutcome.Ready)
        val events = (outcome as StreamOpenOutcome.Ready).session.events.toList()
        val text = events.filterIsInstance<UnifiedStreamEvent.Delta>().mapNotNull { it.contentDelta }.joinToString("")
        assertEquals("FirstSecond", text)
    }

    @Test
    fun routerEngine_waitsUpTo90sOnTemporary429AndReconnects() = runBlocking {
        var now = 1_700_000_000_000L
        val waitCalls = mutableListOf<Long>()
        val snap = baseSnapshot().copy(
            models = listOf(CatalogModel("m2", Platform.KILO, "kilo-auto/free", "Kilo", isKeyless = true)),
            keys = listOf(KeyRecord(10L, Platform.KILO, "Kilo", "", "free", baseUrl = mockUpstream.url("/k/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true)),
            profiles = mapOf("default" to listOf("m2"))
        )
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val cooldowns = CooldownManager({ now }, InMemoryCooldownStore())
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore({ now }))
        val registry = ProviderRegistry(okHttp)
        val engine = RouterEngine(
            ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(),
            FusionOrchestrator(selector, ledger, cooldowns, registry, ds),
            clock = { now },
            delayFn = { ms ->
                waitCalls += ms
                now += ms
            }
        )

        mockUpstream.enqueue(MockResponse().setResponseCode(429).setBody("rate limit"))
        mockUpstream.enqueue(MockResponse().setBody("""{"id":"ok1","choices":[{"message":{"role":"assistant","content":"Recovered"}}]}"""))

        val out = engine.executeChat(UnifiedChatRequest("auto", listOf(ChatMessage("user", "hi"))), RequestMeta("/v1/chat/completions"))
        assertTrue(out is ChatOutcome.Success)
        assertEquals("Recovered", (out as ChatOutcome.Success).response.content)
        assertTrue("Expected ~15s reconnect wait within 90s budget", waitCalls.sum() in 14_000L..90_000L)
    }

    @Test
    fun routerEngine_failsFastWhenDailyQuotaExceeds90sBudget() = runBlocking {
        var now = 1_700_000_000_000L
        val waitCalls = mutableListOf<Long>()
        val snap = baseSnapshot().copy(
            models = listOf(CatalogModel("gemini-2.5-flash", Platform.GOOGLE, "gemini-2.5-flash", "Gemini")),
            keys = listOf(KeyRecord(11L, Platform.GOOGLE, "Google", "enc", "AIza", baseUrl = mockUpstream.url("/v1beta").toString(), status = KeyStatus.HEALTHY)),
            profiles = mapOf("default" to listOf("gemini-2.5-flash"))
        )
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val cooldowns = CooldownManager({ now }, InMemoryCooldownStore())
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore({ now }))
        val registry = ProviderRegistry(okHttp)
        val engine = RouterEngine(
            ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(),
            FusionOrchestrator(selector, ledger, cooldowns, registry, ds),
            clock = { now },
            delayFn = { ms ->
                waitCalls += ms
                now += ms
            }
        )

        mockUpstream.enqueue(
            MockResponse().setResponseCode(429).setBody(
                """{"error":{"code":429,"message":"Quota exceeded","details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}"""
            )
        )
        val out = engine.executeChat(UnifiedChatRequest("auto", listOf(ChatMessage("user", "hi"))), RequestMeta("/v1/chat/completions"))
        assertTrue(out is ChatOutcome.Error)
        assertEquals(429, (out as ChatOutcome.Error).statusCode)
        assertTrue("Daily 6h cooldown must not trigger 90s reconnect sleep", waitCalls.isEmpty())
    }

    @Test
    fun routerEngine_midStreamInlineQuotaError_switchesToBackupAndContinues() = runBlocking {
        val snap = baseSnapshot()
        val (_, engine, _) = buildGateway(snap)

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n" +
                    "data: {\"error\":{\"message\":\"Token quota exhausted\",\"code\":429}}\n\n"
            )
        )
        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"world!\"}}]}\n\n" +
                    "data: [DONE]\n\n"
            )
        )

        val open = engine.openChatStream(
            UnifiedChatRequest("auto", listOf(ChatMessage("user", "greet")), stream = true),
            RequestMeta("/v1/chat/completions")
        )
        assertTrue(open is StreamOpenOutcome.Ready)
        val events = (open as StreamOpenOutcome.Ready).session.events.toList()
        assertTrue(events.none { it is UnifiedStreamEvent.Error })
        val combined = events.filterIsInstance<UnifiedStreamEvent.Delta>().mapNotNull { it.contentDelta }.joinToString("")
        assertEquals("Hello world!", combined)
        mockUpstream.takeRequest()
        val req2 = mockUpstream.takeRequest().body.readUtf8()
        assertTrue("Backup candidate should receive partial context", req2.contains("Hello "))
    }

    @Test
    fun routerEngine_streamWaitWithin90sRecoversFromBriefCooldownWithRealDelay() = runBlocking {
        val snap = baseSnapshot().copy(
            models = listOf(CatalogModel("m2", Platform.KILO, "kilo-auto/free", "Kilo", isKeyless = true)),
            keys = listOf(KeyRecord(10L, Platform.KILO, "Kilo", "", "free", baseUrl = mockUpstream.url("/k/v1").toString(), status = KeyStatus.HEALTHY, isKeylessSentinel = true)),
            profiles = mapOf("default" to listOf("m2"))
        )
        val ds = FakeRouterDataSource(snap)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val store = InMemoryCooldownStore().apply {
            upsert(
                CooldownRecord(
                    keyId = 10L,
                    modelId = "m2",
                    expiresAt = System.currentTimeMillis() + 250L,
                    consecutiveFailures = 1,
                    ewmaTtftMs = 800.0,
                    ewmaTotalMs = 1500.0,
                    successCount = 0,
                    failureCount = 1
                )
            )
        }
        val cooldowns = CooldownManager(store = store)
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, MediaAdapters(okHttp), ResponseCache(), FusionOrchestrator(selector, ledger, cooldowns, registry, ds))

        mockUpstream.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"Live reconnect ok\"}}]}\n\ndata: [DONE]\n\n"
            )
        )

        val open = withTimeout(3_000L) {
            engine.openChatStream(
                UnifiedChatRequest("auto", listOf(ChatMessage("user", "hi")), stream = true),
                RequestMeta("/playground")
            )
        }
        assertTrue(open is StreamOpenOutcome.Ready)
        val text = (open as StreamOpenOutcome.Ready).session.events.toList()
            .filterIsInstance<UnifiedStreamEvent.Delta>().mapNotNull { it.contentDelta }.joinToString("")
        assertEquals("Live reconnect ok", text)
    }

    @Test
    fun routerEngine_switchesImmediatelyToBestAvailableModelWhenProviderReturns402WithManySyncedModels() = runBlocking {
        val mistralUrl = mockUpstream.url("/m/v1").toString()
        val kiloUrl = mockUpstream.url("/k/v1").toString()
        val mistralModels = (1..22).map { i ->
            CatalogModel("mistral/m$i", Platform.MISTRAL, "m$i", "Mistral $i", intelligenceTier = 9)
        }
        val kiloModel = CatalogModel("kilo-auto/free", Platform.KILO, "kilo-auto/free", "Kilo Free", intelligenceTier = 7, isKeyless = true)
        val snap = baseSnapshot().copy(
            models = mistralModels + kiloModel,
            keys = listOf(
                KeyRecord(1L, Platform.MISTRAL, "Mistral", "enc", "1111", baseUrl = mistralUrl, status = KeyStatus.HEALTHY),
                KeyRecord(2L, Platform.KILO, "Kilo", "", "free", baseUrl = kiloUrl, status = KeyStatus.HEALTHY, isKeylessSentinel = true)
            ),
            profiles = mapOf("default" to mistralModels.map { it.id } + "kilo-auto/free"),
            settings = mapOf("routing_strategy" to "balanced", "reconnect_wait_sec" to "0")
        )
        val (_, engine, _) = buildGateway(snap)

        mockUpstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path.orEmpty().startsWith("/m/")) {
                    MockResponse().setResponseCode(402).setBody("""{"message":"Quota exceeded / Payment required"}""")
                } else {
                    MockResponse().setBody("""{"id":"k1","choices":[{"message":{"role":"assistant","content":"Switched cleanly to Kilo"}}]}""")
                }
            }
        }

        val out = engine.executeChat(UnifiedChatRequest("mistral/m1", listOf(ChatMessage("user", "hi"))), RequestMeta("/v1/chat/completions"))
        assertTrue("Expected automatic failover to Kilo, got $out", out is ChatOutcome.Success)
        val resp = (out as ChatOutcome.Success).response
        assertEquals(Platform.KILO, resp.routedPlatform)
        assertEquals("Switched cleanly to Kilo", resp.content)
        // Only ONE Mistral request should have fired before key-wide 402 skip moved straight to Kilo
        assertEquals(2, mockUpstream.requestCount)
    }
}
