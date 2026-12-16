package com.freellmrouter.app.data.catalog

import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object CatalogLoader {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class RawCatalogDoc(
        val version: String = "1",
        val models: List<RawCatalogRow>
    )

    @Serializable
    private data class RawCatalogRow(
        val id: String,
        val platform: String,
        val upstreamModelId: String,
        val displayName: String,
        val unifiedGroup: String? = null,
        val modality: String = "chat",
        val contextLength: Int = 32768,
        val supportsVision: Boolean = false,
        val supportsTools: Boolean = false,
        val supportsReasoning: Boolean = false,
        val intelligenceTier: Int = 5,
        val rpmLimit: Int? = null,
        val rpdLimit: Int? = null,
        val tpmLimit: Int? = null,
        val tpdLimit: Int? = null,
        val embeddingFamily: String? = null,
        val embeddingDimensions: Int? = null,
        val isKeyless: Boolean = false,
        val enabled: Boolean = true
    )

    fun parseAppCatalog(jsonText: String): List<CatalogModel> {
        val doc = try {
            json.decodeFromString<RawCatalogDoc>(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid catalog JSON: ${e.message}", e)
        }
        return doc.models.map { row ->
            require(row.id.isNotBlank()) { "Catalog model id must not be blank" }
            require(row.upstreamModelId.isNotBlank()) { "Catalog upstreamModelId must not be blank" }
            val platform = Platform.fromId(row.platform)
                ?: throw IllegalArgumentException("Unknown platform '${row.platform}' for model '${row.id}'")
            val modality = Modality.fromId(row.modality)
                ?: throw IllegalArgumentException("Unknown modality '${row.modality}' for model '${row.id}'")
            CatalogModel(
                id = row.id.trim(),
                platform = platform,
                upstreamModelId = row.upstreamModelId.trim(),
                displayName = row.displayName.trim().ifEmpty { row.id.trim() },
                unifiedGroup = row.unifiedGroup?.trim()?.takeIf { it.isNotEmpty() },
                modality = modality,
                contextLength = row.contextLength.coerceAtLeast(512),
                supportsVision = row.supportsVision,
                supportsTools = row.supportsTools,
                supportsReasoning = row.supportsReasoning,
                intelligenceTier = row.intelligenceTier.coerceIn(1, 10),
                rpmLimit = row.rpmLimit,
                rpdLimit = row.rpdLimit,
                tpmLimit = row.tpmLimit,
                tpdLimit = row.tpdLimit,
                embeddingFamily = row.embeddingFamily?.trim()?.takeIf { it.isNotEmpty() },
                embeddingDimensions = row.embeddingDimensions,
                isKeyless = row.isKeyless,
                enabled = row.enabled
            )
        }
    }

    /**
     * Parses an OpenAI `GET /v1/models` payload (`{"data":[{"id":"..."}]}`) into catalog rows.
     * Embedding dimensions stay null because `/v1/models` does not report vector dimensions,
     * preventing unsafe automatic embedding failover.
     */
    fun parseOpenAiModelsList(platform: Platform, jsonText: String): List<CatalogModel> {
        val root = try {
            json.parseToJsonElement(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid models list JSON: ${e.message}", e)
        }
        val dataArray: JsonArray = when (root) {
            is JsonObject -> root["data"]?.jsonArray
                ?: throw IllegalArgumentException("Expected 'data' array in models JSON")
            is JsonArray -> root
            else -> throw IllegalArgumentException("Unexpected JSON root type")
        }
        return dataArray.mapNotNull { elem ->
            val obj = elem.jsonObject
            val rawId = obj["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (rawId.isEmpty()) return@mapNotNull null
            val lower = rawId.lowercase()
            val modality = when {
                "whisper" in lower || "stt" in lower -> Modality.STT
                "tts" in lower -> Modality.TTS
                "embed" in lower || "bge-" in lower -> Modality.EMBEDDING
                "flux" in lower || "stable-diffusion" in lower || "dall-e" in lower -> Modality.IMAGE
                else -> Modality.CHAT
            }
            CatalogModel(
                id = "${platform.id}/$rawId",
                platform = platform,
                upstreamModelId = rawId,
                displayName = rawId,
                unifiedGroup = null,
                modality = modality,
                supportsVision = "vl" in lower || "vision" in lower || "pixtral" in lower || "scout" in lower,
                supportsTools = modality == Modality.CHAT,
                supportsReasoning = "r1" in lower || "thinking" in lower || "reasoning" in lower,
                embeddingFamily = if (modality == Modality.EMBEDDING) rawId.substringAfterLast('/') else null,
                embeddingDimensions = null,
                isKeyless = platform.keylessSupported
            )
        }
    }
}
