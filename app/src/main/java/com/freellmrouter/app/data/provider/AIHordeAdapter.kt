package com.freellmrouter.app.data.provider

import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient

class AIHordeAdapter(client: OkHttpClient) : OpenAICompatAdapter(
    client,
    OpenAICompatConfig(
        platform = Platform.AIHORDE,
        baseUrl = Platform.AIHORDE.defaultBaseUrl,
        keyless = true,
        defaultTimeoutMs = 120_000L
    )
) {
    override fun authHeaderValue(ctx: ProviderCallContext): String {
        val key = ctx.apiKey.trim()
        return "Bearer ${if (key.isEmpty() || key == "no-key") ANON_KEY else key}"
    }

    override fun buildChatPayload(ctx: ProviderCallContext, req: UnifiedChatRequest, stream: Boolean): JsonObject {
        // AI Horde diverges: non-streaming queued execution, max_tokens >= 16, stop must be array, no tools
        val coercedMax = (req.maxTokens ?: DEFAULT_MAX_TOKENS).coerceAtLeast(MIN_MAX_TOKENS)
        return buildJsonObject {
            put("model", JsonPrimitive(ctx.upstreamModelId))
            put("stream", JsonPrimitive(false))
            put("max_tokens", JsonPrimitive(coercedMax))
            put("messages", buildJsonArray { req.messages.forEach { add(encodeMessage(it)) } })
            req.temperature?.let { put("temperature", JsonPrimitive(it)) }
            req.topP?.let { put("top_p", JsonPrimitive(it)) }
            if (req.stop.isNotEmpty()) {
                put("stop", buildJsonArray { req.stop.forEach { add(JsonPrimitive(it)) } })
            }
        }
    }

    override fun parseCompletionResponse(
        ctx: ProviderCallContext,
        req: UnifiedChatRequest,
        rawJson: String,
        elapsedMs: Long
    ): UnifiedChatResponse {
        val root = HttpSupport.json.parseToJsonElement(rawJson).jsonObject
        val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw ProviderHttpException(502, "AI Horde returned empty choices")
        val content = choice["message"]?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
        val usageObj = root["usage"] as? JsonObject
        val promptTok = usageObj?.get("prompt_tokens")?.jsonPrimitive?.intOrNull
            ?: (req.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
        val compTok = usageObj?.get("completion_tokens")?.jsonPrimitive?.intOrNull
            ?: (content.length / 4).coerceAtLeast(1)
        return UnifiedChatResponse(
            id = root["id"]?.jsonPrimitive?.content ?: "chatcmpl-horde-${System.currentTimeMillis()}",
            model = ctx.canonicalModelId,
            routedPlatform = Platform.AIHORDE,
            routedUpstreamModel = ctx.upstreamModelId,
            content = content,
            usage = TokenUsage(promptTok, compTok, promptTok + compTok),
            ttftMs = elapsedMs,
            totalMs = elapsedMs
        )
    }

    override fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent> = flow {
        val res = chat(ctx, req)
        if (!res.content.isNullOrEmpty()) {
            emit(UnifiedStreamEvent.Delta(contentDelta = res.content, finishReason = res.finishReason))
        }
        emit(UnifiedStreamEvent.Usage(res.usage))
        emit(UnifiedStreamEvent.Done)
    }

    companion object {
        const val ANON_KEY = "0000000000"
        private const val MIN_MAX_TOKENS = 16
        private const val DEFAULT_MAX_TOKENS = 512
    }
}
