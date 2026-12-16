package com.freellmrouter.app.data.provider

import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.ContentPart
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.ToolCall
import com.freellmrouter.app.domain.model.ToolCallDelta
import com.freellmrouter.app.domain.model.ToolCallFunction
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class GoogleGeminiAdapter(
    private val client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis
) : ProviderAdapter {

    private val thoughtSignatures = object {
        private val map = linkedMapOf<String, Pair<String, Long>>()

        @Synchronized
        fun put(toolCallId: String, name: String, canonicalArgs: String, sig: String) {
            val exp = clock() + 3_600_000L
            map["id:$toolCallId"] = sig to exp
            map["fp:$name|$canonicalArgs"] = sig to exp
            if (map.size > 512) {
                val iter = map.entries.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                }
            }
        }

        @Synchronized
        fun get(toolCallId: String, name: String, canonicalArgs: String): String? {
            val now = clock()
            val byId = map["id:$toolCallId"]
            if (byId != null && byId.second > now) return byId.first
            val byFp = map["fp:$name|$canonicalArgs"]
            if (byFp != null && byFp.second > now) return byFp.first
            return null
        }
    }

    private fun baseUrl(ctx: ProviderCallContext): String =
        (ctx.baseUrlOverride?.takeIf { it.isNotBlank() } ?: Platform.GOOGLE.defaultBaseUrl).trimEnd('/')

    private fun buildPayload(req: UnifiedChatRequest): JsonObject = buildJsonObject {
        val systemTexts = req.messages.filter { it.role == "system" }.map { it.textContent() }.filter { it.isNotBlank() }
        if (systemTexts.isNotEmpty()) {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", JsonPrimitive(systemTexts.joinToString("\n\n"))) })
                })
            })
        }

        val toolNameById = mutableMapOf<String, String>()
        req.messages.forEach { msg ->
            msg.toolCalls.forEach { tc -> toolNameById[tc.id] = tc.function.name }
        }

        put("contents", buildJsonArray {
            req.messages.filter { it.role != "system" }.forEach { msg ->
                val geminiRole = when (msg.role) {
                    "assistant" -> "model"
                    else -> "user"
                }
                val parts = buildJsonArray {
                    if (msg.role == "tool") {
                        val fnName = msg.name ?: toolNameById[msg.toolCallId.orEmpty()] ?: "tool"
                        val respObj = runCatching {
                            HttpSupport.json.parseToJsonElement(msg.content.orEmpty()).jsonObject
                        }.getOrNull() ?: buildJsonObject {
                            put("result", JsonPrimitive(msg.content.orEmpty()))
                        }
                        add(buildJsonObject {
                            put("functionResponse", buildJsonObject {
                                put("name", JsonPrimitive(fnName))
                                put("response", respObj)
                            })
                        })
                    } else {
                        if (msg.parts.isNotEmpty()) {
                            msg.parts.forEach { part ->
                                when (part) {
                                    is ContentPart.TextPart -> add(buildJsonObject { put("text", JsonPrimitive(part.text)) })
                                    is ContentPart.ImageUrlPart -> {
                                        val dataMatch = Regex("^data:([^;]+);base64,(.+)$", RegexOption.DOT_MATCHES_ALL)
                                            .matchEntire(part.url)
                                        if (dataMatch != null) {
                                            add(buildJsonObject {
                                                put("inlineData", buildJsonObject {
                                                    put("mimeType", JsonPrimitive(dataMatch.groupValues[1]))
                                                    put("data", JsonPrimitive(dataMatch.groupValues[2]))
                                                })
                                            })
                                        } else {
                                            add(buildJsonObject {
                                                put("fileData", buildJsonObject {
                                                    put("fileUri", JsonPrimitive(part.url))
                                                })
                                            })
                                        }
                                    }
                                }
                            }
                        } else if (!msg.content.isNullOrEmpty()) {
                            add(buildJsonObject { put("text", JsonPrimitive(msg.content)) })
                        }

                        msg.toolCalls.forEach { tc ->
                            val canonicalArgs = normalizeJson(tc.function.arguments)
                            val argsElem = runCatching {
                                HttpSupport.json.parseToJsonElement(tc.function.arguments)
                            }.getOrElse { buildJsonObject {} }
                            val sig = thoughtSignatures.get(tc.id, tc.function.name, canonicalArgs)
                            add(buildJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("name", JsonPrimitive(tc.function.name))
                                    put("args", argsElem)
                                })
                                if (sig != null) put("thoughtSignature", JsonPrimitive(sig))
                            })
                        }
                    }
                }
                add(buildJsonObject {
                    put("role", JsonPrimitive(geminiRole))
                    put("parts", parts)
                })
            }
        })

        if (req.tools.isNotEmpty()) {
            val hasGoogleSearch = req.tools.any { it.function.name == "google_search" }
            val fnTools = req.tools.filter { it.function.name != "google_search" }
            put("tools", buildJsonArray {
                if (hasGoogleSearch) {
                    add(buildJsonObject { put("googleSearch", buildJsonObject {}) })
                }
                if (fnTools.isNotEmpty()) {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            fnTools.forEach { t ->
                                add(buildJsonObject {
                                    put("name", JsonPrimitive(t.function.name))
                                    t.function.description?.let { put("description", JsonPrimitive(it)) }
                                    t.function.parameters?.let { put("parameters", it) }
                                })
                            }
                        })
                    })
                }
            })
        }

        val genCfg = buildJsonObject {
            req.temperature?.let { put("temperature", JsonPrimitive(it)) }
            req.maxTokens?.let { put("maxOutputTokens", JsonPrimitive(it)) }
            req.topP?.let { put("topP", JsonPrimitive(it)) }
            if (req.stop.isNotEmpty()) {
                put("stopSequences", buildJsonArray { req.stop.forEach { add(JsonPrimitive(it)) } })
            }
            if (req.responseFormat?.get("type")?.jsonPrimitive?.content == "json_object") {
                put("responseMimeType", JsonPrimitive("application/json"))
            }
        }
        if (genCfg.isNotEmpty()) put("generationConfig", genCfg)
    }

    private fun canonicalizeElement(elem: JsonElement): JsonElement = when (elem) {
        is JsonObject -> buildJsonObject {
            elem.keys.sorted().forEach { k -> put(k, canonicalizeElement(elem[k]!!)) }
        }
        is JsonArray -> buildJsonArray {
            elem.forEach { add(canonicalizeElement(it)) }
        }
        else -> elem
    }

    private fun normalizeJson(raw: String): String =
        runCatching { canonicalizeElement(HttpSupport.json.parseToJsonElement(raw)).toString() }.getOrDefault(raw.trim())

    override suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse {
        val start = System.currentTimeMillis()
        val url = "${baseUrl(ctx)}/models/${ctx.upstreamModelId}:generateContent"
        val httpReq = Request.Builder()
            .url(url)
            .header("x-goog-api-key", ctx.apiKey.trim())
            .post(buildPayload(req).toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
            .build()
        val rawBody = try {
            HttpSupport.execute(HttpSupport.clientWithTimeout(client, maxOf(ctx.timeoutMs, 60_000L)), httpReq).second.second
        } catch (e: ProviderHttpException) {
            throw classifyGoogleError(e)
        }
        val elapsed = System.currentTimeMillis() - start
        return parseResponse(ctx, rawBody, elapsed)
    }

    override fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent> {
        val url = "${baseUrl(ctx)}/models/${ctx.upstreamModelId}:streamGenerateContent?alt=sse"
        val httpReq = Request.Builder()
            .url(url)
            .header("x-goog-api-key", ctx.apiKey.trim())
            .post(buildPayload(req).toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
            .build()
        return HttpSupport.streamSseData(HttpSupport.clientForStream(client, maxOf(ctx.timeoutMs, 60_000L)), httpReq)
            .transform { data ->
                if (data == "[DONE]") {
                    emit(UnifiedStreamEvent.Done)
                    return@transform
                }
                val obj = runCatching { HttpSupport.json.parseToJsonElement(data).jsonObject }.getOrNull()
                    ?: return@transform
                val errObj = obj["error"] as? JsonObject
                if (errObj != null) {
                    val code = (errObj["code"] as? JsonPrimitive)?.intOrNull ?: 502
                    throw classifyGoogleError(ProviderHttpException(code, data))
                }
                val cand = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                val parts = cand?.get("content")?.jsonObject?.get("parts")?.jsonArray
                val text = parts?.mapNotNull { it.jsonObject["text"].asNullableString() }?.joinToString("")
                val toolCalls = extractToolCalls(parts)
                val toolDeltas = toolCalls.mapIndexed { idx, tc ->
                    ToolCallDelta(idx, tc.id, tc.function.name, tc.function.arguments)
                }
                val finishReason = when {
                    toolDeltas.isNotEmpty() -> "tool_calls"
                    cand?.get("finishReason").asNullableString() == "STOP" -> "stop"
                    else -> cand?.get("finishReason").asNullableString()?.lowercase()
                }
                if (!text.isNullOrEmpty() || toolDeltas.isNotEmpty() || finishReason != null) {
                    emit(
                        UnifiedStreamEvent.Delta(
                            contentDelta = text?.takeIf { it.isNotEmpty() },
                            toolCallDeltas = toolDeltas,
                            finishReason = finishReason
                        )
                    )
                }
                obj["usageMetadata"]?.jsonObject?.let {
                    val p = it["promptTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                    val c = it["candidatesTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                    emit(UnifiedStreamEvent.Usage(TokenUsage(p, c, p + c)))
                }
            }
            .catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is ProviderHttpException) throw classifyGoogleError(e)
                throw ProviderHttpException(502, e.message ?: "Google stream error")
            }
    }

    private fun parseResponse(ctx: ProviderCallContext, rawJson: String, elapsedMs: Long): UnifiedChatResponse {
        val root = HttpSupport.json.parseToJsonElement(rawJson).jsonObject
        val cand = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw ProviderHttpException(502, "Gemini returned no candidates")
        val parts = cand["content"]?.jsonObject?.get("parts")?.jsonArray
        val text = parts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.content }?.joinToString("")
            ?.takeIf { it.isNotEmpty() }
        val toolCalls = extractToolCalls(parts)
        val usageMeta = root["usageMetadata"]?.jsonObject
        val p = usageMeta?.get("promptTokenCount")?.jsonPrimitive?.intOrNull ?: 0
        val c = usageMeta?.get("candidatesTokenCount")?.jsonPrimitive?.intOrNull ?: 0
        return UnifiedChatResponse(
            id = "chatcmpl-${System.currentTimeMillis()}",
            model = ctx.canonicalModelId,
            routedPlatform = Platform.GOOGLE,
            routedUpstreamModel = ctx.upstreamModelId,
            content = text,
            toolCalls = toolCalls,
            finishReason = if (toolCalls.isNotEmpty()) "tool_calls" else "stop",
            usage = TokenUsage(p, c, p + c),
            ttftMs = elapsedMs,
            totalMs = elapsedMs
        )
    }

    private fun extractToolCalls(parts: JsonArray?): List<ToolCall> {
        if (parts == null) return emptyList()
        val out = mutableListOf<ToolCall>()
        parts.forEachIndexed { idx, elem ->
            val obj = elem.jsonObject
            val fc = obj["functionCall"] as? JsonObject ?: return@forEachIndexed
            val name = fc["name"].asNullableString() ?: return@forEachIndexed
            val args = fc["args"]?.toString() ?: "{}"
            val callId = "call_gemini_${idx + 1}_${System.nanoTime() and 0xFFFF}"
            val sig = obj["thoughtSignature"].asNullableString()
            if (!sig.isNullOrBlank()) {
                thoughtSignatures.put(callId, name, normalizeJson(args), sig)
            }
            out += ToolCall(id = callId, function = ToolCallFunction(name, args))
        }
        return out
    }

    private fun classifyGoogleError(e: ProviderHttpException): ProviderHttpException {
        if (e.statusCode != 429) return e
        val isDaily = runCatching {
            val details = HttpSupport.json.parseToJsonElement(e.body).jsonObject["error"]
                ?.jsonObject?.get("details")?.jsonArray ?: return@runCatching false
            details.any { d ->
                d.jsonObject["violations"]?.jsonArray?.any { v ->
                    v.jsonObject["quotaId"]?.jsonPrimitive?.content?.contains("PerDay") == true
                } == true
            }
        }.getOrDefault(false)
        return ProviderHttpException(e.statusCode, e.body, e.retryAfterSec, dailyQuotaExhausted = isDaily)
    }

    override suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus {
        val req = Request.Builder()
            .url("${baseUrl(ctx)}/models")
            .header("x-goog-api-key", ctx.apiKey.trim())
            .get()
            .build()
        return try {
            HttpSupport.execute(HttpSupport.clientWithTimeout(client, 15_000L), req)
            KeyValidationStatus.Valid(baseUrl(ctx))
        } catch (e: ProviderHttpException) {
            when (e.statusCode) {
                400, 401, 403 -> KeyValidationStatus.Invalid(e.statusCode, e.body.take(180))
                429 -> KeyValidationStatus.RateLimited(e.body.take(180))
                else -> KeyValidationStatus.Inconclusive("HTTP ${e.statusCode}")
            }
        } catch (e: Exception) {
            KeyValidationStatus.Inconclusive(e.message ?: "Network error")
        }
    }

    override suspend fun fetchModels(ctx: ProviderCallContext): List<String> {
        val req = Request.Builder()
            .url("${baseUrl(ctx)}/models")
            .header("x-goog-api-key", ctx.apiKey.trim())
            .get()
            .build()
        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, 15_000L), req)
        val arr = HttpSupport.json.parseToJsonElement(pair.second).jsonObject["models"]?.jsonArray ?: return emptyList()
        return arr.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content?.removePrefix("models/") }
    }
}
