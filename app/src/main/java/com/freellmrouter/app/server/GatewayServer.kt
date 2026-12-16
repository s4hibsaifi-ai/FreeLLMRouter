package com.freellmrouter.app.server

import com.freellmrouter.app.data.provider.AudioResult
import com.freellmrouter.app.data.provider.EmbeddingResult
import com.freellmrouter.app.data.provider.ImageResult
import com.freellmrouter.app.data.provider.TranscriptionResult
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import com.freellmrouter.app.domain.router.CandidateSelector
import com.freellmrouter.app.domain.router.ChatOutcome
import com.freellmrouter.app.domain.router.MediaOutcome
import com.freellmrouter.app.domain.router.RequestMeta
import com.freellmrouter.app.domain.router.RouterDataSource
import com.freellmrouter.app.domain.router.RouterEngine
import com.freellmrouter.app.domain.router.StreamOpenOutcome
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.io.Writer
import java.net.URLEncoder

class GatewayServer(
    private val routerEngine: RouterEngine,
    private val dataSource: RouterDataSource,
    private val candidateSelector: CandidateSelector? = null
) {
    fun startEmbedded(
        host: String,
        port: Int
    ): Result<EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>> {
        return runCatching {
            val server = embeddedServer(CIO, port = port, host = host) {
                configureGateway()
            }
            server.start(wait = false)
            server
        }
    }

    fun Application.configureGateway() {
        routing {
            get("/health") {
                call.respondText("""{"status":"ok"}""", ContentType.Application.Json)
            }
            get("/v1/openapi.json") {
                call.respondText(WireTranslators.openApiSpecJson(), ContentType.Application.Json)
            }
            get("/v1/docs") {
                call.respondText(WireTranslators.docsHtml(), ContentType.Text.Html)
            }

            get("/v1/models") {
                if (!authenticate(call, allowQueryKey = false)) return@get
                val snap = dataSource.snapshot()
                val readyDefault = snap.settings["ready_models_only"] == "true"
                val availFilter = call.request.queryParameters["available"]
                    ?: call.request.queryParameters["connected"]
                    ?: call.request.queryParameters["ready"]
                val execStatus = call.request.queryParameters["execution_status"]
                    ?: if (availFilter.equals("true", true)) "ready" else null

                val withStatus = snap.models.map { m ->
                    val st = candidateSelector?.executionStatus(m, snap) ?: run {
                        val hasKey = snap.keys.any { k ->
                            k.enabled && k.platform == m.platform && (!k.isKeylessSentinel || m.isKeyless)
                        }
                        if (m.enabled && hasKey) com.freellmrouter.app.domain.model.ExecutionStatus.READY
                        else com.freellmrouter.app.domain.model.ExecutionStatus.NEEDS_KEY
                    }
                    m to st
                }
                val body = WireTranslators.formatOpenAiModelsList(withStatus, snap, readyDefault, execStatus)
                call.respondText(body, ContentType.Application.Json)
            }

            get("/v1/models/{id...}") {
                if (!authenticate(call, allowQueryKey = false)) return@get
                val targetId = call.parameters.getAll("id")?.joinToString("/").orEmpty()
                val model = dataSource.snapshot().models.firstOrNull { it.id.equals(targetId, true) }
                if (model == null) {
                    call.respondText(
                        WireTranslators.openAiErrorJson("Model not found: $targetId", code = "model_not_found"),
                        ContentType.Application.Json,
                        HttpStatusCode.NotFound
                    )
                    return@get
                }
                val jsonObj = buildJsonObject {
                    put("id", JsonPrimitive(model.id))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive(model.platform.id))
                }.toString()
                call.respondText(jsonObj, ContentType.Application.Json)
            }

            get("/v1/usage") {
                if (!authenticate(call, allowQueryKey = false)) return@get
                val summary = dataSource.analyticsSummary(24 * 60 * 60 * 1000L)
                call.respondText(WireTranslators.formatUsageJson(summary), ContentType.Application.Json)
            }

            post("/v1/chat/completions") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val req = runCatching { WireTranslators.parseOpenAiChatRequest(call.receiveText()) }
                    .getOrElse { e ->
                        call.respondText(
                            WireTranslators.openAiErrorJson("Invalid JSON: ${e.message}", "invalid_request_error", "bad_request"),
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest
                        )
                        return@post
                    }
                val meta = extractMeta(call, "/v1/chat/completions")
                if (req.stream) {
                    handleOpenAiStream(call, req, meta)
                } else {
                    when (val out = routerEngine.executeChat(req, meta)) {
                        is ChatOutcome.Error -> call.respondText(
                            WireTranslators.openAiErrorJson(out.message, code = out.code),
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(out.statusCode)
                        )
                        is ChatOutcome.Success -> {
                            applyResponseHeaders(call, out.response)
                            call.respondText(WireTranslators.formatOpenAiChatResponse(out.response), ContentType.Application.Json)
                        }
                    }
                }
            }

            post("/v1/embeddings") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val obj = WireTranslators.json.parseToJsonElement(call.receiveText()).jsonObject
                val model = obj["model"]?.jsonPrimitive?.content ?: "auto"
                val inputs = when (val inp = obj["input"]) {
                    is JsonPrimitive -> listOf(inp.content)
                    is JsonArray -> inp.mapNotNull { (it as? JsonPrimitive)?.content }
                    else -> emptyList()
                }
                val inputType = obj["input_type"]?.jsonPrimitive?.content
                when (val out = routerEngine.executeEmbedding(model, inputs, inputType)) {
                    is MediaOutcome.Error -> call.respondText(
                        WireTranslators.openAiErrorJson(out.message, code = out.code),
                        ContentType.Application.Json,
                        HttpStatusCode.fromValue(out.statusCode)
                    )
                    is MediaOutcome.Success<EmbeddingResult> -> {
                        call.response.header("X-Routed-Via", encodeHeader(out.routedVia))
                        call.respondText(WireTranslators.formatEmbeddingsResponse(out.data), ContentType.Application.Json)
                    }
                }
            }

            post("/v1/images/generations") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val obj = WireTranslators.json.parseToJsonElement(call.receiveText()).jsonObject
                val model = obj["model"]?.jsonPrimitive?.content ?: "auto"
                val prompt = obj["prompt"]?.jsonPrimitive?.content.orEmpty()
                val fmt = obj["response_format"]?.jsonPrimitive?.content ?: "url"
                val size = obj["size"]?.jsonPrimitive?.content
                when (val out = routerEngine.executeImage(model, prompt, fmt, size)) {
                    is MediaOutcome.Error -> call.respondText(
                        WireTranslators.openAiErrorJson(out.message, code = out.code),
                        ContentType.Application.Json,
                        HttpStatusCode.fromValue(out.statusCode)
                    )
                    is MediaOutcome.Success<ImageResult> -> {
                        call.response.header("X-Routed-Via", encodeHeader(out.routedVia))
                        call.respondText(WireTranslators.formatImagesResponse(out.data), ContentType.Application.Json)
                    }
                }
            }

            post("/v1/audio/speech") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val obj = WireTranslators.json.parseToJsonElement(call.receiveText()).jsonObject
                val model = obj["model"]?.jsonPrimitive?.content ?: "auto"
                val input = obj["input"]?.jsonPrimitive?.content.orEmpty()
                val voice = obj["voice"]?.jsonPrimitive?.content
                val format = obj["response_format"]?.jsonPrimitive?.content ?: "mp3"
                when (val out = routerEngine.executeSpeech(model, input, voice, format)) {
                    is MediaOutcome.Error -> call.respondText(
                        WireTranslators.openAiErrorJson(out.message, code = out.code),
                        ContentType.Application.Json,
                        HttpStatusCode.fromValue(out.statusCode)
                    )
                    is MediaOutcome.Success<AudioResult> -> {
                        call.response.header("X-Routed-Via", encodeHeader(out.routedVia))
                        call.respondBytes(out.data.audioBytes, ContentType.parse(out.data.contentType))
                    }
                }
            }

            post("/v1/audio/transcriptions") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                var model = "auto"
                var fileBytes = ByteArray(0)
                var fileName = "audio.wav"
                var mimeType = "audio/wav"
                call.receiveMultipart().forEachPart { part ->
                    when (part) {
                        is PartData.FormItem -> if (part.name == "model") model = part.value
                        is PartData.FileItem -> {
                            fileName = part.originalFileName ?: "audio.wav"
                            mimeType = part.contentType?.toString() ?: "audio/wav"
                            fileBytes = part.provider().toByteArray()
                        }
                        else -> {}
                    }
                    part.dispose.invoke()
                }
                when (val out = routerEngine.executeTranscription(model, fileBytes, fileName, mimeType)) {
                    is MediaOutcome.Error -> call.respondText(
                        WireTranslators.openAiErrorJson(out.message, code = out.code),
                        ContentType.Application.Json,
                        HttpStatusCode.fromValue(out.statusCode)
                    )
                    is MediaOutcome.Success<TranscriptionResult> -> {
                        call.response.header("X-Routed-Via", encodeHeader(out.routedVia))
                        val resp = buildJsonObject { put("text", JsonPrimitive(out.data.text)) }.toString()
                        call.respondText(resp, ContentType.Application.Json)
                    }
                }
            }

            // ---- Anthropic Messages API ----
            post("/v1/messages") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val req = runCatching { WireTranslators.parseAnthropicRequest(call.receiveText()) }
                    .getOrElse { e ->
                        call.respondText(
                            WireTranslators.openAiErrorJson("Invalid Anthropic JSON: ${e.message}", "invalid_request_error"),
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest
                        )
                        return@post
                    }
                val meta = extractMeta(call, "/v1/messages")
                if (req.stream) {
                    when (val open = routerEngine.openChatStream(req, meta)) {
                        is StreamOpenOutcome.Error -> call.respondText(
                            WireTranslators.openAiErrorJson(open.message, code = open.code),
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(open.statusCode)
                        )
                        is StreamOpenOutcome.Ready -> {
                            val s = open.session
                            call.response.header("X-Routed-Via", encodeHeader(s.routedVia))
                            s.compressionHeader?.let { call.response.header("X-FreeLLM-Compress", it) }
                            call.respondTextWriter(ContentType.Text.EventStream) {
                                writeAnthropicSse(s.routedVia.substringAfter('/'), s.events)
                            }
                        }
                    }
                } else {
                    when (val out = routerEngine.executeChat(req, meta)) {
                        is ChatOutcome.Error -> call.respondText(
                            WireTranslators.openAiErrorJson(out.message, code = out.code),
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(out.statusCode)
                        )
                        is ChatOutcome.Success -> {
                            applyResponseHeaders(call, out.response)
                            call.respondText(WireTranslators.formatAnthropicResponse(out.response), ContentType.Application.Json)
                        }
                    }
                }
            }

            post("/v1/messages/count_tokens") {
                if (!authenticate(call, allowQueryKey = false)) return@post
                val raw = call.receiveText()
                val est = (raw.length / 4).coerceAtLeast(1)
                call.respondText(buildJsonObject { put("input_tokens", JsonPrimitive(est)) }.toString(), ContentType.Application.Json)
            }

            // ---- Gemini /v1beta Surface ----
            get("/v1beta/models") {
                if (!authenticate(call, allowQueryKey = true)) return@get
                val snap = dataSource.snapshot()
                val jsonStr = buildJsonObject {
                    put("models", buildJsonArray {
                        snap.models.filter { it.enabled }.forEach { m ->
                            add(buildJsonObject {
                                put("name", JsonPrimitive("models/${m.id}"))
                                put("displayName", JsonPrimitive(m.displayName))
                                put("inputTokenLimit", JsonPrimitive(m.contextLength))
                            })
                        }
                    })
                }.toString()
                call.respondText(jsonStr, ContentType.Application.Json)
            }

            post("/v1beta/models/{modelAction}") {
                if (!authenticate(call, allowQueryKey = true)) return@post
                val rawAction = call.parameters["modelAction"].orEmpty()
                val model = rawAction.substringBefore(':')
                val action = rawAction.substringAfter(':', "")
                val body = call.receiveText()
                val meta = extractMeta(call, "/v1beta/models/$rawAction")
                when (action) {
                    "countTokens" -> {
                        val est = (body.length / 4).coerceAtLeast(1)
                        call.respondText(buildJsonObject { put("totalTokens", JsonPrimitive(est)) }.toString(), ContentType.Application.Json)
                    }
                    "streamGenerateContent" -> {
                        val req = WireTranslators.parseGeminiRequest(model, body, stream = true)
                        when (val open = routerEngine.openChatStream(req, meta)) {
                            is StreamOpenOutcome.Error -> call.respondText(
                                WireTranslators.openAiErrorJson(open.message, code = open.code),
                                ContentType.Application.Json,
                                HttpStatusCode.fromValue(open.statusCode)
                            )
                            is StreamOpenOutcome.Ready -> {
                                call.response.header("X-Routed-Via", encodeHeader(open.session.routedVia))
                                call.respondTextWriter(ContentType.Text.EventStream) {
                                    writeGeminiSse(open.session.events)
                                }
                            }
                        }
                    }
                    else -> {
                        val req = WireTranslators.parseGeminiRequest(model, body, stream = false)
                        when (val out = routerEngine.executeChat(req, meta)) {
                            is ChatOutcome.Error -> call.respondText(
                                WireTranslators.openAiErrorJson(out.message, code = out.code),
                                ContentType.Application.Json,
                                HttpStatusCode.fromValue(out.statusCode)
                            )
                            is ChatOutcome.Success -> {
                                applyResponseHeaders(call, out.response)
                                call.respondText(WireTranslators.formatGeminiResponse(out.response), ContentType.Application.Json)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleOpenAiStream(
        call: ApplicationCall,
        req: com.freellmrouter.app.domain.model.UnifiedChatRequest,
        meta: RequestMeta
    ) {
        when (val open = routerEngine.openChatStream(req, meta)) {
            is StreamOpenOutcome.Error -> call.respondText(
                WireTranslators.openAiErrorJson(open.message, code = open.code),
                ContentType.Application.Json,
                HttpStatusCode.fromValue(open.statusCode)
            )
            is StreamOpenOutcome.Ready -> {
                val s = open.session
                call.response.header("X-Routed-Via", encodeHeader(s.routedVia))
                s.compressionHeader?.let { call.response.header("X-FreeLLM-Compress", it) }
                if (s.cacheHit) call.response.header("X-FreeLLM-Cache", "HIT")
                val id = "chatcmpl-${System.currentTimeMillis()}"
                val servedModel = s.routedVia.substringAfter('/')
                call.respondTextWriter(ContentType.Text.EventStream) {
                    s.events.collect { ev ->
                        WireTranslators.formatOpenAiSseEvent(id, servedModel, ev)?.let { line ->
                            safeWriteFlush(line)
                        }
                    }
                }
            }
        }
    }

    private fun Writer.safeWriteFlush(text: String) {
        try {
            write(text)
            flush()
        } catch (e: IOException) {
            throw CancellationException("Client disconnected", e)
        }
    }

    private suspend fun Writer.writeGeminiSse(
        events: kotlinx.coroutines.flow.Flow<UnifiedStreamEvent>
    ) {
        class PendingGemTool(var name: String = "", val args: StringBuilder = StringBuilder())
        val pendingTools = sortedMapOf<Int, PendingGemTool>()
        fun flushToolsAsChunk() {
            if (pendingTools.isEmpty()) return
            val chunk = buildJsonObject {
                put("candidates", buildJsonArray {
                    add(buildJsonObject {
                        put("content", buildJsonObject {
                            put("role", JsonPrimitive("model"))
                            put("parts", buildJsonArray {
                                pendingTools.values.forEach { pt ->
                                    val argsObj = runCatching {
                                        WireTranslators.json.parseToJsonElement(pt.args.toString().ifBlank { "{}" })
                                    }.getOrElse { buildJsonObject {} }
                                    add(buildJsonObject {
                                        put("functionCall", buildJsonObject {
                                            put("name", JsonPrimitive(pt.name.ifBlank { "tool" }))
                                            put("args", argsObj)
                                        })
                                    })
                                }
                            })
                        })
                        put("finishReason", JsonPrimitive("STOP"))
                    })
                })
            }
            safeWriteFlush("data: $chunk\n\n")
            pendingTools.clear()
        }

        events.collect { ev ->
            when (ev) {
                is UnifiedStreamEvent.Delta -> {
                    ev.toolCallDeltas.forEach { d ->
                        val slot = pendingTools.getOrPut(d.index) { PendingGemTool() }
                        if (!d.name.isNullOrBlank()) slot.name = d.name
                        if (!d.argumentsDelta.isNullOrEmpty()) slot.args.append(d.argumentsDelta)
                    }
                    if (!ev.contentDelta.isNullOrEmpty() || (ev.finishReason != null && pendingTools.isEmpty())) {
                        WireTranslators.formatGeminiSseEvent(ev.copy(toolCallDeltas = emptyList()))?.let { safeWriteFlush(it) }
                    }
                    if (ev.finishReason != null) {
                        flushToolsAsChunk()
                    }
                }
                is UnifiedStreamEvent.Usage -> {
                    flushToolsAsChunk()
                    WireTranslators.formatGeminiSseEvent(ev)?.let { safeWriteFlush(it) }
                }
                is UnifiedStreamEvent.Done -> flushToolsAsChunk()
                is UnifiedStreamEvent.Error -> {}
            }
        }
    }

    private suspend fun Writer.writeAnthropicSse(
        servedModel: String,
        events: kotlinx.coroutines.flow.Flow<UnifiedStreamEvent>
    ) {
        val msgStart = buildJsonObject {
            put("type", JsonPrimitive("message_start"))
            put("message", buildJsonObject {
                put("id", JsonPrimitive("msg_${System.currentTimeMillis()}"))
                put("type", JsonPrimitive("message"))
                put("role", JsonPrimitive("assistant"))
                put("model", JsonPrimitive(servedModel))
                put("content", buildJsonArray {})
            })
        }
        safeWriteFlush("event: message_start\ndata: $msgStart\n\n")

        var nextBlockIndex = 0
        var openTextBlockIndex: Int? = null
        val openToolBlocks = mutableMapOf<Int, Int>()
        var sawToolCalls = false
        var outTokens = 0

        fun closeOpenTextBlock() {
            val idx = openTextBlockIndex ?: return
            safeWriteFlush("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":$idx}\n\n")
            openTextBlockIndex = null
        }

        events.collect { ev ->
            when (ev) {
                is UnifiedStreamEvent.Delta -> {
                    ev.contentDelta?.let { text ->
                        if (openTextBlockIndex == null) {
                            val idx = nextBlockIndex++
                            openTextBlockIndex = idx
                            safeWriteFlush("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":$idx,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
                        }
                        val payload = buildJsonObject {
                            put("type", JsonPrimitive("content_block_delta"))
                            put("index", JsonPrimitive(openTextBlockIndex!!))
                            put("delta", buildJsonObject {
                                put("type", JsonPrimitive("text_delta"))
                                put("text", JsonPrimitive(text))
                            })
                        }
                        safeWriteFlush("event: content_block_delta\ndata: $payload\n\n")
                    }
                    ev.toolCallDeltas.forEach { d ->
                        sawToolCalls = true
                        closeOpenTextBlock()
                        val blockIdx = openToolBlocks.getOrPut(d.index) {
                            val idx = nextBlockIndex++
                            val startObj = buildJsonObject {
                                put("type", JsonPrimitive("content_block_start"))
                                put("index", JsonPrimitive(idx))
                                put("content_block", buildJsonObject {
                                    put("type", JsonPrimitive("tool_use"))
                                    put("id", JsonPrimitive(d.id ?: "toolu_$idx"))
                                    put("name", JsonPrimitive(d.name ?: "tool"))
                                    put("input", buildJsonObject {})
                                })
                            }
                            safeWriteFlush("event: content_block_start\ndata: $startObj\n\n")
                            idx
                        }
                        d.argumentsDelta?.takeIf { it.isNotEmpty() }?.let { partial ->
                            val deltaObj = buildJsonObject {
                                put("type", JsonPrimitive("content_block_delta"))
                                put("index", JsonPrimitive(blockIdx))
                                put("delta", buildJsonObject {
                                    put("type", JsonPrimitive("input_json_delta"))
                                    put("partial_json", JsonPrimitive(partial))
                                })
                            }
                            safeWriteFlush("event: content_block_delta\ndata: $deltaObj\n\n")
                        }
                    }
                }
                is UnifiedStreamEvent.Usage -> outTokens = ev.usage.completionTokens
                is UnifiedStreamEvent.Done -> {
                    closeOpenTextBlock()
                    openToolBlocks.values.sorted().forEach { idx ->
                        safeWriteFlush("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":$idx}\n\n")
                    }
                    openToolBlocks.clear()
                    val stopReason = if (sawToolCalls) "tool_use" else "end_turn"
                    safeWriteFlush("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"$stopReason\"},\"usage\":{\"output_tokens\":$outTokens}}\n\n")
                    safeWriteFlush("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
                }
                is UnifiedStreamEvent.Error -> {
                    safeWriteFlush("event: error\ndata: ${WireTranslators.openAiErrorJson(ev.message)}\n\n")
                }
            }
        }
    }

    private suspend fun authenticate(call: ApplicationCall, allowQueryKey: Boolean): Boolean {
        val bearer = call.request.header("Authorization")?.removePrefix("Bearer ")?.trim()
        val xApiKey = call.request.header("x-api-key")?.trim()
        val xGoog = call.request.header("x-goog-api-key")?.trim()
        val queryKey = if (allowQueryKey) call.request.queryParameters["key"]?.trim() else null
        val token = listOf(bearer, xApiKey, xGoog, queryKey).firstOrNull { !it.isNullOrBlank() }
        if (!dataSource.isValidServerToken(token)) {
            call.respondText(
                WireTranslators.openAiErrorJson("Invalid or missing unified API key.", "authentication_error", "invalid_api_key"),
                ContentType.Application.Json,
                HttpStatusCode.Unauthorized
            )
            return false
        }
        return true
    }

    private fun extractMeta(call: ApplicationCall, endpoint: String) = RequestMeta(
        endpoint = endpoint,
        cacheHeader = call.request.header("X-FreeLLM-Cache"),
        compressHeader = call.request.header("X-FreeLLM-Compress"),
        taskTypeHeader = call.request.header("X-FreeLLM-Task-Type"),
        sessionId = call.request.header("X-Session-Id")
    )

    private fun applyResponseHeaders(call: ApplicationCall, resp: UnifiedChatResponse) {
        val via = if (resp.model.startsWith("fusion/")) "fusion/${resp.routedPlatform.id}/${resp.routedUpstreamModel}"
        else "${resp.routedPlatform.id}/${resp.routedUpstreamModel}"
        call.response.header("X-Routed-Via", encodeHeader(via))
        resp.compressionHeader?.let { call.response.header("X-FreeLLM-Compress", it) }
        if (resp.cacheHit) call.response.header("X-FreeLLM-Cache", "HIT")
    }

    private fun encodeHeader(value: String): String =
        if (value.all { it.code in 0x20..0x7E }) value else URLEncoder.encode(value, "UTF-8")
}
