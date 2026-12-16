package com.freellmrouter.app.data.provider

import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ProviderCallContext(
    val platform: Platform,
    val apiKey: String,
    val upstreamModelId: String,
    val canonicalModelId: String,
    val baseUrlOverride: String? = null,
    val validateUrlOverride: String? = null,
    val keyId: Long = 0L,
    val timeoutMs: Long = 30_000L
)

sealed interface KeyValidationStatus {
    data class Valid(val resolvedBaseUrl: String? = null) : KeyValidationStatus
    data class Invalid(val statusCode: Int, val reason: String) : KeyValidationStatus
    data class RateLimited(val reason: String) : KeyValidationStatus
    data class Inconclusive(val reason: String) : KeyValidationStatus
}

class ProviderHttpException(
    val statusCode: Int,
    val body: String,
    val retryAfterSec: Long? = null,
    val dailyQuotaExhausted: Boolean = false,
    val responseHeaders: Map<String, String> = emptyMap(),
    message: String = "HTTP $statusCode: ${body.take(200)}"
) : RuntimeException(message)

interface ProviderAdapter {
    suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse
    fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent>
    suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus
    suspend fun fetchModels(ctx: ProviderCallContext): List<String>
}

class ProviderRegistry(
    private val client: OkHttpClient,
    cloudflareDailyCap: Int = 10_000
) {
    private val openRouterConfig = OpenAICompatConfig(
        platform = Platform.OPENROUTER,
        baseUrl = Platform.OPENROUTER.defaultBaseUrl,
        validateUrl = "https://openrouter.ai/api/v1/key",
        extraHeaders = mapOf("HTTP-Referer" to "http://localhost:3001", "X-Title" to "FreeLLMRouter")
    )

    private val xkiroConfig = OpenAICompatConfig(
        platform = Platform.XKIRO,
        baseUrl = Platform.XKIRO.defaultBaseUrl,
        validateUrl = "https://api.xkiro.com/v1/usage"
    )

    private val adapters: Map<Platform, ProviderAdapter> = mapOf(
        Platform.KILO to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.KILO,
                baseUrl = Platform.KILO.defaultBaseUrl,
                validateUrl = "https://api.kilo.ai/api/gateway/models",
                keyless = true
            )
        ),
        Platform.AIHORDE to AIHordeAdapter(client),
        Platform.GOOGLE to GoogleGeminiAdapter(client),
        Platform.OPENROUTER to OpenAICompatAdapter(client, openRouterConfig),
        Platform.NVIDIA to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.NVIDIA,
                baseUrl = Platform.NVIDIA.defaultBaseUrl,
                forceSingleToolCall = true,
                defaultTimeoutMs = 180_000L
            )
        ),
        Platform.CLOUDFLARE to CloudflareAdapter(client, dailyNeuronCap = cloudflareDailyCap),
        Platform.OLLAMA to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.OLLAMA,
                baseUrl = Platform.OLLAMA.defaultBaseUrl,
                defaultTimeoutMs = 120_000L
            )
        ),
        Platform.POLLINATIONS to PollinationsAdapter(client),
        Platform.ZHIPU to ZhipuAdapter(client),
        Platform.ROUTEWAY to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.ROUTEWAY,
                baseUrl = Platform.ROUTEWAY.defaultBaseUrl,
                extraHeaders = mapOf("User-Agent" to "Mozilla/5.0 FreeLLMRouter/1.0")
            )
        ),
        Platform.NAVY to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(
                platform = Platform.NAVY,
                baseUrl = Platform.NAVY.defaultBaseUrl,
                extraHeaders = mapOf("User-Agent" to "FreeLLMRouter/1.0")
            )
        ),
        Platform.XKIRO to OpenAICompatAdapter(client, xkiroConfig),
        Platform.CHEAPLLM to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(platform = Platform.CHEAPLLM, baseUrl = Platform.CHEAPLLM.defaultBaseUrl, defaultTimeoutMs = 180_000L)
        ),
        Platform.CUSTOM to OpenAICompatAdapter(
            client,
            OpenAICompatConfig(platform = Platform.CUSTOM, baseUrl = "", keyless = true, defaultTimeoutMs = 120_000L)
        )
    )

    private val defaultCompatAdapters = java.util.concurrent.ConcurrentHashMap<Platform, ProviderAdapter>()

    fun adapterFor(platform: Platform): ProviderAdapter =
        adapters[platform] ?: defaultCompatAdapters.computeIfAbsent(platform) { p ->
            OpenAICompatAdapter(
                client,
                OpenAICompatConfig(
                    platform = p,
                    baseUrl = p.defaultBaseUrl,
                    keyless = p.keylessSupported,
                    defaultTimeoutMs = 60_000L
                )
            )
        }

    fun validateUrlFor(platform: Platform): String? = when (platform) {
        Platform.OPENROUTER -> openRouterConfig.validateUrl
        Platform.XKIRO -> xkiroConfig.validateUrl
        else -> null
    }
}

internal fun kotlinx.serialization.json.JsonElement?.asNullableString(): String? {
    val prim = this?.takeUnless { it is kotlinx.serialization.json.JsonNull } as? kotlinx.serialization.json.JsonPrimitive
        ?: return null
    return prim.content
}

internal object HttpSupport {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun clientWithTimeout(base: OkHttpClient, timeoutMs: Long): OkHttpClient {
        val ms = timeoutMs.coerceAtLeast(1_000L)
        return if (base.readTimeoutMillis.toLong() == ms && base.callTimeoutMillis.toLong() == ms) base
        else base.newBuilder()
            .callTimeout(ms, TimeUnit.MILLISECONDS)
            .readTimeout(ms, TimeUnit.MILLISECONDS)
            .build()
    }

    // Active SSE streams should only fail on idle gaps (readTimeout), not a short total callTimeout
    fun clientForStream(base: OkHttpClient, idleTimeoutMs: Long): OkHttpClient {
        val ms = idleTimeoutMs.coerceAtLeast(60_000L)
        return base.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(ms, TimeUnit.MILLISECONDS)
            .build()
    }

    fun isDailyQuotaExhausted(statusCode: Int, body: String): Boolean {
        if (statusCode == 402) return true
        val lower = body.lowercase()
        return lower.contains("insufficient_quota") ||
            lower.contains("requestsperday") ||
            lower.contains("tokensperday") ||
            lower.contains("daily quota") ||
            lower.contains("daily limit") ||
            lower.contains("exceeded your current quota")
    }

    suspend fun execute(client: OkHttpClient, request: Request): Pair<Int, Pair<Map<String, String>, String>> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val body = res.body.string()
                        val hdrs = res.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }
                        if (!res.isSuccessful) {
                            val retryAfter = res.header("Retry-After")?.trim()?.toLongOrNull()
                            cont.resumeWithException(
                                ProviderHttpException(
                                    statusCode = res.code,
                                    body = body,
                                    retryAfterSec = retryAfter,
                                    dailyQuotaExhausted = isDailyQuotaExhausted(res.code, body),
                                    responseHeaders = hdrs
                                )
                            )
                        } else {
                            cont.resume(res.code to (hdrs to body))
                        }
                    }
                }
            })
        }

    suspend fun executeBytes(client: OkHttpClient, request: Request): Pair<String?, ByteArray> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            val err = res.body.string()
                            cont.resumeWithException(
                                ProviderHttpException(
                                    statusCode = res.code,
                                    body = err,
                                    retryAfterSec = res.header("Retry-After")?.trim()?.toLongOrNull()
                                )
                            )
                        } else {
                            cont.resume(res.header("Content-Type") to res.body.bytes())
                        }
                    }
                }
            })
        }

    fun streamSseData(client: OkHttpClient, request: Request): Flow<String> = callbackFlow {
        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (isActive) close(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    if (!res.isSuccessful) {
                        val err = res.body.string()
                        val hdrs = res.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }
                        close(
                            ProviderHttpException(
                                statusCode = res.code,
                                body = err,
                                retryAfterSec = res.header("Retry-After")?.trim()?.toLongOrNull(),
                                dailyQuotaExhausted = isDailyQuotaExhausted(res.code, err),
                                responseHeaders = hdrs
                            )
                        )
                        return
                    }
                    val source: BufferedSource = res.body.source()
                    try {
                        val dataLines = mutableListOf<String>()
                        while (!source.exhausted() && isActive) {
                            val line = source.readUtf8Line() ?: break
                            when {
                                line.isEmpty() -> {
                                    if (dataLines.isNotEmpty()) {
                                        trySend(dataLines.joinToString("\n"))
                                        dataLines.clear()
                                    }
                                }
                                line.startsWith("data:") -> {
                                    dataLines += line.removePrefix("data:").trimStart()
                                }
                            }
                        }
                        if (dataLines.isNotEmpty() && isActive) {
                            trySend(dataLines.joinToString("\n"))
                        }
                        close()
                    } catch (e: CancellationException) {
                        close(e)
                    } catch (e: Exception) {
                        if (isActive) close(e)
                    }
                }
            }
        })
        awaitClose { call.cancel() }
    }
}
