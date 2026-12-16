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
import com.freellmrouter.app.domain.pipeline.ToolCallRescue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class OpenAICompatConfig(
    val platform: Platform,
    val baseUrl: String,
    val validateUrl: String? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
    val keyless: Boolean = false,
    val forceSingleToolCall: Boolean = false,
    val defaultTimeoutMs: Long = 30_000L
)

open class OpenAICompatAdapter(
    protected val client: OkHttpClient,
    protected val config: OpenAICompatConfig
) : ProviderAdapter {

    protected open fun effectiveBaseUrl(ctx: ProviderCallContext): String =
        (ctx.baseUrlOverride?.takeIf { it.isNotBlank() } ?: config.baseUrl).trimEnd('/')

    protected open fun authHeaderValue(ctx: ProviderCallContext): String? {
        val k = ctx.apiKey.trim()
        if (k.isEmpty() && config.keyless) return null
        return if (k.isEmpty()) null else "Bearer $k"
    }

    protected open fun buildChatPayload(ctx: ProviderCallContext, req: UnifiedChatRequest, stream: Boolean): JsonObject =
        buildJsonObject {
            put("model", JsonPrimitive(ctx.upstreamModelId))
            put("stream", JsonPrimitive(stream))
            put("messages", buildJsonArray { req.messages.forEach { add(encodeMessage(it)) } })
            req.temperature?.let { put("temperature", JsonPrimitive(it)) }
            req.maxTokens?.let { put("max_tokens", JsonPrimitive(it)) }
            req.topP?.let { put("top_p", JsonPrimitive(it)) }
            if (req.stop.isNotEmpty()) {
                put("stop", buildJsonArray { req.stop.forEach { add(JsonPrimitive(it)) } })
            }
            if (req.tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    req.tools.forEach { t ->
                        add(buildJsonObject {
                            put("type", JsonPrimitive(t.type))
                            put("function", buildJsonObject {
                                put("name", JsonPrimitive(t.function.name))
                                t.function.description?.let { put("description", JsonPrimitive(it)) }
                                t.function.parameters?.let { put("parameters", it) }
                            })
                        })
                    }
                })
                req.toolChoice?.let { put("tool_choice", it) }
                if (config.forceSingleToolCall) put("parallel_tool_calls", JsonPrimitive(false))
            }
            req.responseFormat?.let { put("response_format", it) }
            req.seed?.let { put("seed", JsonPrimitive(it)) }
            req.presencePenalty?.let { put("presence_penalty", JsonPrimitive(it)) }
            req.frequencyPenalty?.let { put("frequency_penalty", JsonPrimitive(it)) }
        }

    protected open fun encodeMessage(msg: ChatMessage): JsonObject = buildJsonObject {
        put("role", JsonPrimitive(msg.role))
        if (msg.parts.isNotEmpty()) {
            put("content", buildJsonArray {
                msg.parts.forEach { part ->
                    when (part) {
                        is ContentPart.TextPart -> add(buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive(part.text))
                        })
                        is ContentPart.ImageUrlPart -> add(buildJsonObject {
                            put("type", JsonPrimitive("image_url"))
                            put("image_url", buildJsonObject {
                                put("url", JsonPrimitive(part.url))
                                part.detail?.let { put("detail", JsonPrimitive(it)) }
                            })
                        })
                    }
                }
            })
        } else if (msg.content != null) {
            put("content", JsonPrimitive(msg.content))
        } else {
            put("content", JsonNull)
        }
        if (msg.toolCalls.isNotEmpty()) {
            put("tool_calls", buildJsonArray {
                msg.toolCalls.forEach { tc ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(tc.id))
                        put("type", JsonPrimitive(tc.type))
                        put("function", buildJsonObject {
                            put("name", JsonPrimitive(tc.function.name))
                            put("arguments", JsonPrimitive(tc.function.arguments))
                        })
                    })
                }
            })
        }
        msg.toolCallId?.let { put("tool_call_id", JsonPrimitive(it)) }
        msg.name?.let { put("name", JsonPrimitive(it)) }
    }

    private fun buildRequest(ctx: ProviderCallContext, url: String, payload: JsonObject? = null): Request {
        val builder = Request.Builder().url(url)
        authHeaderValue(ctx)?.let { builder.header("Authorization", it) }
        config.extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        if (payload != null) {
            builder.post(payload.toString().toRequestBody(JSON_MEDIA))
        } else {
            builder.get()
        }
        return builder.build()
    }

    override suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse {
        val start = System.currentTimeMillis()
        val timeout = maxOf(ctx.timeoutMs, config.defaultTimeoutMs)
        val payload = buildChatPayload(ctx, req, stream = false)
        val httpReq = buildRequest(ctx, "${effectiveBaseUrl(ctx)}/chat/completions", payload)
        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, timeout), httpReq)
        val elapsed = System.currentTimeMillis() - start
        return parseCompletionResponse(ctx, req, pair.second, elapsed)
    }

    protected open fun parseCompletionResponse(
        ctx: ProviderCallContext,
        req: UnifiedChatRequest,
        rawJson: String,
        elapsedMs: Long
    ): UnifiedChatResponse {
        val root = HttpSupport.json.parseToJsonElement(rawJson).jsonObject
        val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw ProviderHttpException(502, "Provider returned empty choices: $rawJson")
        val msg = choice["message"]?.jsonObject ?: JsonObject(emptyMap())
        val rawContent = msg["content"].asNullableString()
        val reasoning = (msg["reasoning_content"] ?: msg["reasoning"]).asNullableString()
        var toolCalls = parseToolCalls(msg["tool_calls"] as? JsonArray)
        var finalContent = rawContent
        if (toolCalls.isEmpty() && req.hasTools()) {
            val rescued = ToolCallRescue.rescueIfNeeded(rawContent, toolsPresent = true)
            if (!rescued.isNullOrEmpty()) {
                toolCalls = rescued
                finalContent = null
            }
        }
        val finishReason = choice["finish_reason"].asNullableString()
            ?: if (toolCalls.isNotEmpty()) "tool_calls" else "stop"
        val usageObj = root["usage"] as? JsonObject
        val pTok = usageObj?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
        val cTok = usageObj?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0
        return UnifiedChatResponse(
            id = root["id"].asNullableString() ?: "chatcmpl-${System.currentTimeMillis()}",
            model = ctx.canonicalModelId,
            routedPlatform = ctx.platform,
            routedUpstreamModel = ctx.upstreamModelId,
            content = finalContent,
            reasoning = reasoning,
            toolCalls = toolCalls,
            finishReason = finishReason,
            usage = TokenUsage(pTok, cTok, pTok + cTok),
            ttftMs = elapsedMs,
            totalMs = elapsedMs
        )
    }

    override fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent> {
        val timeout = maxOf(ctx.timeoutMs, config.defaultTimeoutMs)
        val payload = buildChatPayload(ctx, req, stream = true)
        val httpReq = buildRequest(ctx, "${effectiveBaseUrl(ctx)}/chat/completions", payload)
        return HttpSupport.streamSseData(HttpSupport.clientForStream(client, timeout), httpReq)
            .mapNotNull { data ->
                if (data == "[DONE]") return@mapNotNull UnifiedStreamEvent.Done
                val obj = runCatching { HttpSupport.json.parseToJsonElement(data).jsonObject }.getOrNull()
                    ?: return@mapNotNull null
                val errObj = obj["error"] as? JsonObject
                if (errObj != null) {
                    val msg = errObj["message"].asNullableString() ?: data
                    val rawCode = (errObj["code"] as? JsonPrimitive)?.intOrNull
                        ?: (errObj["status"] as? JsonPrimitive)?.intOrNull
                    val statusCode = rawCode ?: if (
                        msg.contains("rate", true) ||
                        msg.contains("quota", true) ||
                        msg.contains("limit", true) ||
                        msg.contains("exhaust", true) ||
                        msg.contains("capacity", true)
                    ) 429 else 502
                    throw ProviderHttpException(
                        statusCode = statusCode,
                        body = msg,
                        dailyQuotaExhausted = HttpSupport.isDailyQuotaExhausted(statusCode, msg)
                    )
                }
                val usageObj = obj["usage"] as? JsonObject
                val choices = obj["choices"] as? JsonArray
                if ((choices == null || choices.isEmpty()) && usageObj != null) {
                    val p = usageObj["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                    val c = usageObj["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0
                    return@mapNotNull UnifiedStreamEvent.Usage(TokenUsage(p, c, p + c))
                }
                val first = choices?.firstOrNull()?.jsonObject ?: return@mapNotNull null
                val delta = first["delta"] as? JsonObject ?: JsonObject(emptyMap())
                val contentDelta = delta["content"].asNullableString()
                val reasoningDelta = (delta["reasoning_content"] ?: delta["reasoning"]).asNullableString()
                val toolDeltas = parseToolCallDeltas(delta["tool_calls"] as? JsonArray)
                val finish = first["finish_reason"].asNullableString()
                if (contentDelta == null && reasoningDelta == null && toolDeltas.isEmpty() && finish == null) {
                    null
                } else {
                    UnifiedStreamEvent.Delta(contentDelta, reasoningDelta, toolDeltas, finish)
                }
            }
            .catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is ProviderHttpException) throw e
                throw ProviderHttpException(502, e.message ?: "Upstream stream error")
            }
    }

    override suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus {
        return try {
            val base = effectiveBaseUrl(ctx)
            val url = ctx.validateUrlOverride ?: config.validateUrl ?: "$base/models"
            val req = buildRequest(ctx, url)
            HttpSupport.execute(HttpSupport.clientWithTimeout(client, 15_000L), req)
            KeyValidationStatus.Valid(base)
        } catch (e: ProviderHttpException) {
            when (e.statusCode) {
                401, 403 -> KeyValidationStatus.Invalid(e.statusCode, e.body.take(180))
                402 -> KeyValidationStatus.RateLimited("HTTP 402 Payment / Quota required")
                429 -> KeyValidationStatus.RateLimited(e.body.take(180))
                else -> KeyValidationStatus.Inconclusive("HTTP ${e.statusCode}")
            }
        } catch (e: Exception) {
            KeyValidationStatus.Inconclusive(e.message ?: "Network error")
        }
    }

    override suspend fun fetchModels(ctx: ProviderCallContext): List<String> {
        val url = ctx.validateUrlOverride ?: config.validateUrl ?: "${effectiveBaseUrl(ctx)}/models"
        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, 15_000L), buildRequest(ctx, url))
        val root = HttpSupport.json.parseToJsonElement(pair.second).jsonObject
        val data = root["data"]?.jsonArray ?: return emptyList()
        return data.mapNotNull { it.jsonObject["id"].asNullableString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    private fun parseToolCalls(arr: JsonArray?): List<ToolCall> {
        if (arr == null) return emptyList()
        return arr.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val fn = obj["function"] as? JsonObject ?: return@mapIndexedNotNull null
            val name = fn["name"].asNullableString() ?: return@mapIndexedNotNull null
            val args = fn["arguments"].asNullableString() ?: "{}"
            val id = obj["id"].asNullableString() ?: "call_${idx + 1}"
            ToolCall(id = id, function = ToolCallFunction(name, args))
        }
    }

    private fun parseToolCallDeltas(arr: JsonArray?): List<ToolCallDelta> {
        if (arr == null) return emptyList()
        return arr.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val fn = obj["function"] as? JsonObject
            ToolCallDelta(
                index = obj["index"]?.jsonPrimitive?.intOrNull ?: idx,
                id = obj["id"].asNullableString(),
                name = fn?.get("name").asNullableString(),
                argumentsDelta = fn?.get("arguments").asNullableString()
            )
        }
    }

    companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
