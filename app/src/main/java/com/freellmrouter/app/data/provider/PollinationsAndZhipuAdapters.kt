package com.freellmrouter.app.data.provider

import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import okhttp3.OkHttpClient
import okhttp3.Request

class PollinationsAdapter(
    client: OkHttpClient,
    private val accountKeyUrlOverride: String? = null
) : OpenAICompatAdapter(
    client,
    OpenAICompatConfig(platform = Platform.POLLINATIONS, baseUrl = Platform.POLLINATIONS.defaultBaseUrl)
) {
    override suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus {
        val url = accountKeyUrlOverride ?: ACCOUNT_KEY_URL
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${ctx.apiKey.trim()}")
            .get()
            .build()
        return try {
            HttpSupport.execute(HttpSupport.clientWithTimeout(client, 20_000L), req)
            KeyValidationStatus.Valid(effectiveBaseUrl(ctx))
        } catch (e: ProviderHttpException) {
            when (e.statusCode) {
                401 -> KeyValidationStatus.Invalid(401, e.body.take(180))
                402 -> KeyValidationStatus.Valid(effectiveBaseUrl(ctx)) // out of pollen is quota, not revoked key
                403 -> KeyValidationStatus.Inconclusive("HTTP 403 on /account/key (restricted key)")
                429 -> KeyValidationStatus.RateLimited(e.body.take(180))
                else -> KeyValidationStatus.Inconclusive("HTTP ${e.statusCode}")
            }
        } catch (e: Exception) {
            KeyValidationStatus.Inconclusive(e.message ?: "Network error")
        }
    }

    companion object {
        const val ACCOUNT_KEY_URL = "https://gen.pollinations.ai/account/key"
    }
}

class ZhipuAdapter(
    client: OkHttpClient,
    primaryBaseUrlOverride: String? = null,
    private val fallbackBaseUrlOverride: String? = null
) : OpenAICompatAdapter(
    client,
    OpenAICompatConfig(
        platform = Platform.ZHIPU,
        baseUrl = primaryBaseUrlOverride ?: Platform.ZHIPU.defaultBaseUrl,
        defaultTimeoutMs = 60_000L
    )
) {
    override suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse {
        return try {
            super.chat(ctx, req)
        } catch (e: ProviderHttpException) {
            if (e.statusCode == 401 && ctx.baseUrlOverride == null) {
                val globalHost = fallbackBaseUrlOverride ?: GLOBAL_ZAI_BASE_URL
                super.chat(ctx.copy(baseUrlOverride = globalHost), req)
            } else {
                throw e
            }
        }
    }

    override fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent> = flow {
        var emittedAny = false
        try {
            super.chatStream(ctx, req).collect { ev ->
                emittedAny = true
                emit(ev)
            }
        } catch (e: ProviderHttpException) {
            if (!emittedAny && e.statusCode == 401 && ctx.baseUrlOverride == null) {
                val globalHost = fallbackBaseUrlOverride ?: GLOBAL_ZAI_BASE_URL
                emitAll(super.chatStream(ctx.copy(baseUrlOverride = globalHost), req))
            } else {
                throw e
            }
        }
    }

    override suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus {
        val primary = super.validateKey(ctx)
        if (primary is KeyValidationStatus.Valid) return primary
        if (primary is KeyValidationStatus.Invalid) {
            val globalHost = fallbackBaseUrlOverride ?: GLOBAL_ZAI_BASE_URL
            val fallbackCtx = ctx.copy(baseUrlOverride = globalHost, validateUrlOverride = "$globalHost/models")
            val secondary = super.validateKey(fallbackCtx)
            if (secondary is KeyValidationStatus.Valid) {
                return KeyValidationStatus.Valid(globalHost)
            }
        }
        return primary
    }

    companion object {
        const val GLOBAL_ZAI_BASE_URL = "https://api.z.ai/api/paas/v4"
    }
}
