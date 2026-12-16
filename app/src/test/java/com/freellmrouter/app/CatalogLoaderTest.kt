package com.freellmrouter.app

import com.freellmrouter.app.data.catalog.CatalogLoader
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogLoaderTest {
    @Test
    fun parseAppCatalog_parsesFieldsCapabilitiesAndEmbeddingMetadata() {
        val json = """
            {
              "version": "2026.12.16",
              "models": [
                {
                  "id": "llama-3.3-70b-instruct",
                  "platform": "ovh",
                  "upstreamModelId": "Meta-Llama-3_3-70B-Instruct",
                  "displayName": "Llama 3.3 70B (OVH)",
                  "unifiedGroup": "llama-3.3-70b",
                  "modality": "chat",
                  "contextLength": 131072,
                  "supportsVision": false,
                  "supportsTools": true,
                  "supportsReasoning": false,
                  "intelligenceTier": 8,
                  "rpmLimit": 2,
                  "rpdLimit": 200,
                  "tpmLimit": null,
                  "tpdLimit": null,
                  "embeddingFamily": null,
                  "embeddingDimensions": null,
                  "isKeyless": true
                },
                {
                  "id": "ovh/bge-m3",
                  "platform": "ovh",
                  "upstreamModelId": "bge-m3",
                  "displayName": "BGE-M3 (OVH)",
                  "unifiedGroup": "bge-m3",
                  "modality": "embedding",
                  "contextLength": 8192,
                  "supportsVision": false,
                  "supportsTools": false,
                  "supportsReasoning": false,
                  "intelligenceTier": 6,
                  "rpmLimit": 2,
                  "rpdLimit": null,
                  "tpmLimit": null,
                  "tpdLimit": null,
                  "embeddingFamily": "bge-m3",
                  "embeddingDimensions": 1024,
                  "isKeyless": true
                }
              ]
            }
        """.trimIndent()

        val models = CatalogLoader.parseAppCatalog(json)
        assertEquals(2, models.size)

        val chat = models[0]
        assertEquals("llama-3.3-70b-instruct", chat.id)
        assertEquals(Platform.OVH, chat.platform)
        assertEquals("Meta-Llama-3_3-70B-Instruct", chat.upstreamModelId)
        assertEquals("llama-3.3-70b", chat.unifiedGroup)
        assertEquals(Modality.CHAT, chat.modality)
        assertTrue(chat.supportsTools)
        assertFalse(chat.supportsVision)
        assertEquals(2, chat.rpmLimit)
        assertTrue(chat.isKeyless)

        val embed = models[1]
        assertEquals(Modality.EMBEDDING, embed.modality)
        assertEquals("bge-m3", embed.embeddingFamily)
        assertEquals(1024, embed.embeddingDimensions)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseAppCatalog_rejectsBlankId() {
        val badJson = """
            {
              "version": "2026.12.16",
              "models": [
                {
                  "id": "   ",
                  "platform": "groq",
                  "upstreamModelId": "llama-3.1-8b-instant",
                  "displayName": "Bad",
                  "modality": "chat"
                }
              ]
            }
        """.trimIndent()
        CatalogLoader.parseAppCatalog(badJson)
    }

    @Test
    fun parseOpenAiModelsList_mapsRowsWithNullEmbeddingDimensions() {
        val raw = """
            {
              "object": "list",
              "data": [
                {"id": "llama-3.1-8b-instant", "object": "model"},
                {"id": "whisper-large-v3", "object": "model"}
              ]
            }
        """.trimIndent()

        val models = CatalogLoader.parseOpenAiModelsList(Platform.GROQ, raw)
        assertEquals(2, models.size)
        assertEquals("groq/llama-3.1-8b-instant", models[0].id)
        assertEquals(Platform.GROQ, models[0].platform)
        assertEquals("llama-3.1-8b-instant", models[0].upstreamModelId)
        assertEquals(Modality.CHAT, models[0].modality)
        assertNull(models[0].embeddingDimensions)
        assertFalse(models[0].isKeyless)
    }

    @Test
    fun bundledCatalogAsset_parsesCleanlyAndIncludesKeylessAndByokProviders() {
        val file = listOf(
            java.io.File("src/main/assets/catalog.json"),
            java.io.File("app/src/main/assets/catalog.json")
        ).first { it.exists() }
        val models = CatalogLoader.parseAppCatalog(file.readText())
        assertTrue(models.size >= 35)
        assertTrue(models.any { it.isKeyless && it.platform == Platform.KILO })
        assertTrue(models.any { it.isKeyless && it.platform == Platform.OVH })
        assertTrue(models.any { it.isKeyless && it.platform == Platform.AIHORDE })
        assertTrue(models.any { it.modality == Modality.EMBEDDING && it.embeddingDimensions == 1024 })
    }
}
