package com.freellmrouter.app.data.provider

import com.freellmrouter.app.data.crypto.KeyValidator
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TokenUsage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64

data class EmbeddingResult(
    val vectors: List<List<Double>>,
    val model: String,
    val usage: TokenUsage
)

data class GeneratedImageItem(
    val url: String? = null,
    val b64Json: String? = null
)

data class ImageResult(
    val items: List<GeneratedImageItem>,
    val routedVia: String
)

data class AudioResult(
    val audioBytes: ByteArray,
    val contentType: String,
    val routedVia: String
)

data class TranscriptionResult(
    val text: String,
    val routedVia: String
)

class MediaAdapters(private val client: OkHttpClient) {
    private fun baseUrl(ctx: ProviderCallContext): String {
        val raw = (ctx.baseUrlOverride?.takeIf { it.isNotBlank() } ?: ctx.platform.defaultBaseUrl).trimEnd('/')
        return if (ctx.platform == Platform.CLOUDFLARE && !raw.contains("/accounts/")) {
            val acc = ctx.apiKey.substringBefore(':').trim()
            "$raw/accounts/$acc/ai/v1"
        } else {
            raw
        }
    }

    private fun authToken(ctx: ProviderCallContext): String? {
        val raw = ctx.apiKey.trim()
        if (raw.isEmpty()) return if (ctx.platform == Platform.AIHORDE) "Bearer ${AIHordeAdapter.ANON_KEY}" else null
        return if (ctx.platform == Platform.CLOUDFLARE) "Bearer ${raw.substringAfter(':').trim()}" else "Bearer $raw"
    }

    suspend fun embed(
        ctx: ProviderCallContext,
        input: List<String>,
        inputType: String? = null
    ): EmbeddingResult {
        if (ctx.platform == Platform.GOOGLE) {
            return embedGoogle(ctx, input)
        }
        val payload = buildJsonObject {
            put("model", JsonPrimitive(ctx.upstreamModelId))
            if (input.size == 1) {
                put("input", JsonPrimitive(input.first()))
            } else {
                put("input", buildJsonArray { input.forEach { add(JsonPrimitive(it)) } })
            }
            if ((ctx.platform == Platform.NVIDIA || ctx.platform == Platform.CUSTOM) && !inputType.isNullOrBlank()) {
                put("input_type", JsonPrimitive(inputType))
            }
        }
        val builder = Request.Builder()
            .url("${baseUrl(ctx)}/embeddings")
            .post(payload.toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
        authToken(ctx)?.let { builder.header("Authorization", it) }

        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, ctx.timeoutMs), builder.build())
        val root = HttpSupport.json.parseToJsonElement(pair.second).jsonObject
        val data = root["data"]?.jsonArray ?: JsonArray(emptyList())
        val vectors = data.sortedBy { it.jsonObject["index"]?.jsonPrimitive?.intOrNull ?: 0 }
            .map { item -> item.jsonObject["embedding"]!!.jsonArray.map { v -> v.jsonPrimitive.double } }
        val usageObj = root["usage"] as? JsonObject
        val p = usageObj?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
        val t = usageObj?.get("total_tokens")?.jsonPrimitive?.intOrNull ?: p
        return EmbeddingResult(vectors, ctx.canonicalModelId, TokenUsage(p, 0, t))
    }

    private suspend fun embedGoogle(ctx: ProviderCallContext, input: List<String>): EmbeddingResult {
        val rootUrl = baseUrl(ctx)
        val vectors = input.map { text ->
            val payload = buildJsonObject {
                put("model", JsonPrimitive("models/${ctx.upstreamModelId}"))
                put("content", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", JsonPrimitive(text)) }) })
                })
            }
            val req = Request.Builder()
                .url("$rootUrl/models/${ctx.upstreamModelId}:embedContent")
                .header("x-goog-api-key", ctx.apiKey.trim())
                .post(payload.toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
                .build()
            val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, ctx.timeoutMs), req)
            val vals = HttpSupport.json.parseToJsonElement(pair.second).jsonObject["embedding"]
                ?.jsonObject?.get("values")?.jsonArray ?: JsonArray(emptyList())
            vals.map { it.jsonPrimitive.double }
        }
        val estTokens = (input.sumOf { it.length } / 4).coerceAtLeast(1)
        return EmbeddingResult(vectors, ctx.canonicalModelId, TokenUsage(estTokens, 0, estTokens))
    }

    suspend fun generateImage(
        ctx: ProviderCallContext,
        prompt: String,
        responseFormat: String = "url",
        size: String? = null
    ): ImageResult {
        val payload = buildJsonObject {
            put("model", JsonPrimitive(ctx.upstreamModelId))
            put("prompt", JsonPrimitive(prompt))
            put("response_format", JsonPrimitive(responseFormat))
            size?.let { put("size", JsonPrimitive(it)) }
        }
        val builder = Request.Builder()
            .url("${baseUrl(ctx)}/images/generations")
            .post(payload.toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
        authToken(ctx)?.let { builder.header("Authorization", it) }

        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, maxOf(ctx.timeoutMs, 60_000L)), builder.build())
        val dataArr = HttpSupport.json.parseToJsonElement(pair.second).jsonObject["data"]?.jsonArray
            ?: throw ProviderHttpException(502, "Image provider returned empty data array")

        val normalized = dataArr.map { elem ->
            val obj = elem.jsonObject
            val rawUrl = obj["url"]?.jsonPrimitive?.content
            val rawB64 = obj["b64_json"]?.jsonPrimitive?.content
            if (responseFormat == "b64_json") {
                val finalB64 = rawB64 ?: rawUrl?.let { fetchImageAsBase64(it) }
                    ?: throw ProviderHttpException(502, "Missing image URL/b64_json")
                GeneratedImageItem(url = rawUrl, b64Json = finalB64)
            } else {
                val finalUrl = rawUrl ?: rawB64?.let { "data:image/png;base64,$it" }
                    ?: throw ProviderHttpException(502, "Missing image URL/b64_json")
                GeneratedImageItem(url = finalUrl, b64Json = rawB64)
            }
        }
        return ImageResult(normalized, "${ctx.platform.id}/${ctx.upstreamModelId}")
    }

    private suspend fun fetchImageAsBase64(url: String): String {
        KeyValidator.validateCustomBaseUrl(url)?.let { throw ProviderHttpException(400, it) }
        val req = Request.Builder().url(url).get().build()
        val (_, bytes) = HttpSupport.executeBytes(HttpSupport.clientWithTimeout(client, 60_000L), req)
        return Base64.getEncoder().encodeToString(bytes)
    }

    suspend fun speech(
        ctx: ProviderCallContext,
        text: String,
        voice: String? = null,
        format: String = "mp3"
    ): AudioResult {
        val payload = buildJsonObject {
            put("model", JsonPrimitive(ctx.upstreamModelId))
            put("input", JsonPrimitive(text))
            put("voice", JsonPrimitive(voice ?: "alloy"))
            put("response_format", JsonPrimitive(format))
        }
        val builder = Request.Builder()
            .url("${baseUrl(ctx)}/audio/speech")
            .post(payload.toString().toRequestBody(OpenAICompatAdapter.JSON_MEDIA))
        authToken(ctx)?.let { builder.header("Authorization", it) }
        val (ct, bytes) = HttpSupport.executeBytes(HttpSupport.clientWithTimeout(client, maxOf(ctx.timeoutMs, 60_000L)), builder.build())
        return AudioResult(bytes, ct ?: "audio/mpeg", "${ctx.platform.id}/${ctx.upstreamModelId}")
    }

    suspend fun transcribe(
        ctx: ProviderCallContext,
        audioBytes: ByteArray,
        fileName: String,
        mimeType: String
    ): TranscriptionResult {
        val mediaType = runCatching { mimeType.toMediaType() }.getOrDefault("application/octet-stream".toMediaType())
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", ctx.upstreamModelId)
            .addFormDataPart("file", fileName, audioBytes.toRequestBody(mediaType))
            .build()
        val builder = Request.Builder()
            .url("${baseUrl(ctx)}/audio/transcriptions")
            .post(multipart)
        authToken(ctx)?.let { builder.header("Authorization", it) }

        val (_, pair) = HttpSupport.execute(HttpSupport.clientWithTimeout(client, maxOf(ctx.timeoutMs, 60_000L)), builder.build())
        val text = runCatching {
            HttpSupport.json.parseToJsonElement(pair.second).jsonObject["text"]?.jsonPrimitive?.content
        }.getOrNull() ?: pair.second
        return TranscriptionResult(text, "${ctx.platform.id}/${ctx.upstreamModelId}")
    }
}
