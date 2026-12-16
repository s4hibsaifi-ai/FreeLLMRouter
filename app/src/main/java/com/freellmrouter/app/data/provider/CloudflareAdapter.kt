package com.freellmrouter.app.data.provider

import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.OkHttpClient
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class CloudflareAdapter(
    client: OkHttpClient,
    private val dailyNeuronCap: Int = 10_000,
    private val clock: () -> Long = System::currentTimeMillis
) : OpenAICompatAdapter(
    client,
    OpenAICompatConfig(
        platform = Platform.CLOUDFLARE,
        baseUrl = Platform.CLOUDFLARE.defaultBaseUrl,
        defaultTimeoutMs = 60_000L
    )
) {
    private val neuronLock = Any()
    private val neuronsByAccountDay = mutableMapOf<String, Int>()

    private fun parseCredentials(raw: String): Pair<String, String> {
        val idx = raw.indexOf(':')
        if (idx <= 0 || idx >= raw.length - 1) {
            throw ProviderHttpException(401, "Cloudflare key must be formatted as account_id:api_token")
        }
        return raw.substring(0, idx).trim() to raw.substring(idx + 1).trim()
    }

    override fun effectiveBaseUrl(ctx: ProviderCallContext): String {
        val (accountId, _) = parseCredentials(ctx.apiKey)
        val root = (ctx.baseUrlOverride?.takeIf { it.isNotBlank() } ?: Platform.CLOUDFLARE.defaultBaseUrl).trimEnd('/')
        return "$root/accounts/$accountId/ai/v1"
    }

    override fun authHeaderValue(ctx: ProviderCallContext): String {
        val (_, token) = parseCredentials(ctx.apiKey)
        return "Bearer $token"
    }

    override fun encodeMessage(msg: ChatMessage): JsonObject {
        // Cloudflare rejects null content and array content envelopes
        val flattened = msg.copy(
            content = msg.textContent(),
            parts = emptyList()
        )
        return super.encodeMessage(flattened)
    }

    private fun checkAndChargeNeurons(accountId: String, estimatedInputChars: Int) {
        val estNeurons = (estimatedInputChars / 4).coerceAtLeast(1)
        val dayKey = "$accountId|${LocalDate.ofInstant(Instant.ofEpochMilli(clock()), ZoneOffset.UTC)}"
        synchronized(neuronLock) {
            val used = neuronsByAccountDay[dayKey] ?: 0
            if (used + estNeurons > dailyNeuronCap) {
                throw ProviderHttpException(
                    429,
                    "Cloudflare daily free allocation (10K neurons) exhausted",
                    dailyQuotaExhausted = true
                )
            }
            neuronsByAccountDay[dayKey] = used + estNeurons
        }
    }

    override suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse {
        val (accountId, _) = parseCredentials(ctx.apiKey)
        val chars = req.messages.sumOf { it.textContent().length }
        checkAndChargeNeurons(accountId, chars)
        val timeout = if (ctx.upstreamModelId.contains("glm-4.7-flash")) 200_000L else ctx.timeoutMs
        return super.chat(ctx.copy(timeoutMs = timeout), req)
    }

    override fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent> = flow {
        val (accountId, _) = parseCredentials(ctx.apiKey)
        val chars = req.messages.sumOf { it.textContent().length }
        checkAndChargeNeurons(accountId, chars)
        val timeout = if (ctx.upstreamModelId.contains("glm-4.7-flash")) 200_000L else ctx.timeoutMs
        emitAll(super.chatStream(ctx.copy(timeoutMs = timeout), req))
    }
}
