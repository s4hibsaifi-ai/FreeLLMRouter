package com.freellmrouter.app

import com.freellmrouter.app.data.db.AnalyticsSummary
import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.data.provider.MediaAdapters
import com.freellmrouter.app.data.provider.ProviderRegistry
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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
        judgeBudgetMs: Long = 5_000L
    ): Triple<GatewayServer, RouterEngine, CooldownManager> {
        val ds = FakeRouterDataSource(snapshot)
        val ledger = RateLedger(store = InMemoryLedgerStore())
        val cooldowns = CooldownManager()
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore())
        val registry = ProviderRegistry(okHttp)
        val media = MediaAdapters(okHttp)
        val cache = ResponseCache()
        val fusion = FusionOrchestrator(selector, ledger, cooldowns, registry, ds, judgeBudgetMs = judgeBudgetMs)
        val engine = RouterEngine(ds, selector, ledger, cooldowns, registry, media, cache, fusion)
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
}
