package com.freellmrouter.app

import com.freellmrouter.app.data.db.RouterRepository
import com.freellmrouter.app.data.db.StoredChatMessage
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.domain.model.CardFilter
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.ui.AppTab
import com.freellmrouter.app.ui.components.AppGuideData
import com.freellmrouter.app.ui.components.ClientPairingHelper
import com.freellmrouter.app.ui.components.PortValidator
import com.freellmrouter.app.ui.components.QrEncoder
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppViewModelAndQrTest {
    @Test
    fun clientPairingHelper_buildsSnippetsAndQrPayloadWithoutLeakingUpstreamKeys() {
        val url = "http://192.168.1.42:3001/v1"
        val unified = "freellmapi-abc123def"
        val snippets = ClientPairingHelper.buildSnippets(url, unified)

        assertTrue(snippets.claudeCode.contains("ANTHROPIC_BASE_URL=http://192.168.1.42:3001"))
        assertTrue(snippets.claudeCode.contains("ANTHROPIC_AUTH_TOKEN=$unified"))
        assertTrue(snippets.openAiPython.contains("base_url=\"$url\""))
        assertTrue(snippets.openAiPython.contains("api_key=\"$unified\""))
        assertTrue(snippets.curl.contains("$url/chat/completions"))
        assertTrue(snippets.geminiCli.contains("GOOGLE_GEMINI_BASE_URL=http://192.168.1.42:3001"))
        assertTrue(snippets.geminiCli.contains("GEMINI_API_KEY=$unified"))

        val qrPayload = ClientPairingHelper.buildQrPayload(url, unified)
        assertTrue(qrPayload.contains(url))
        assertTrue(qrPayload.contains(unified))
        assertFalse(qrPayload.contains("gsk_"))
        assertFalse(qrPayload.contains("AIza"))
    }

    @Test
    fun qrEncoder_producesSquareBitMatrixWithContent() {
        val matrix = QrEncoder.encodeMatrix("""{"url":"http://127.0.0.1:3001/v1","key":"freellmapi-test"}""", 128)
        assertEquals(128, matrix.width)
        assertEquals(128, matrix.height)
        var dark = 0
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) dark++
            }
        }
        assertTrue(dark in 100 until (128 * 128))
    }

    @Test
    fun chatExporters_formatMarkdownAndJson() {
        val msgs = listOf(
            StoredChatMessage(1, "c1", "user", "Explain Ktor", createdAt = 100L),
            StoredChatMessage(2, "c1", "assistant", "```kotlin\nfun main(){}\n```", routedVia = "kilo/kilo-auto/free", latencyMs = 310L, createdAt = 200L)
        )
        val md = RouterRepository.exportChatMarkdown("Ktor Chat", msgs)
        assertTrue(md.contains("# Ktor Chat"))
        assertTrue(md.contains("kilo/kilo-auto/free"))
        assertTrue(md.contains("310ms"))
        assertTrue(md.contains("fun main(){}"))

        val js = RouterRepository.exportChatJson(msgs)
        assertTrue(js.contains("\"role\": \"assistant\""))
        assertTrue(js.contains("kilo/kilo-auto/free"))
    }

    @Test
    fun portValidator_doesNotClampIntermediateEditsTo1024() {
        assertEquals(null, PortValidator.parseValidPort(""))
        assertEquals(null, PortValidator.parseValidPort("3"))
        assertEquals(null, PortValidator.parseValidPort("300"))
        assertEquals(null, PortValidator.parseValidPort("70000"))
        assertEquals(3001, PortValidator.parseValidPort("3001"))
        assertEquals(8080, PortValidator.parseValidPort("8080"))
    }

    @Test
    fun platformDirectory_exposesValidHttpsKeyPortalLinksForEveryHostedProvider() {
        val hosted = Platform.entries.filter { it != Platform.CUSTOM }
        assertTrue("Expected expanded free provider list (>= 45)", hosted.size >= 45)
        val registry = ProviderRegistry(OkHttpClient())
        Platform.entries.forEach { platform ->
            assertTrue("${platform.id} missing tierNote", platform.tierNote.isNotBlank())
            registry.adapterFor(platform)
            if (platform != Platform.CUSTOM) {
                val base = platform.defaultBaseUrl
                assertTrue("${platform.id} missing https defaultBaseUrl", base.startsWith("https://"))
                val url = platform.keyPortalUrl
                assertTrue("${platform.id} missing https keyPortalUrl", url != null && url.startsWith("https://") && url.length > 10)
            }
        }
        assertEquals(null, Platform.CUSTOM.keyPortalUrl)
    }

    @Test
    fun appGuideData_coversAllTabsAndFiltersByKeyword() {
        val all = AppGuideData.topics
        assertTrue(all.size >= 8)
        assertEquals(AppTab.entries.toSet(), all.map { it.targetTab }.toSet())
        assertTrue(all.all { it.title.isNotBlank() && it.summary.isNotBlank() && it.steps.size >= 3 })

        assertEquals(all, AppGuideData.filterTopics("   "))
        assertTrue(AppGuideData.filterTopics("fusion").any { it.id == "fusion_aliases" })
        assertTrue(AppGuideData.filterTopics("/v1/messages").isNotEmpty())
        assertTrue(AppGuideData.filterTopics("keyless").isNotEmpty())
        assertTrue(AppGuideData.filterTopics("zzzz_nonexistent_topic").isEmpty())
    }

    @Test
    fun platformFilterDirectory_filtersByNameIdPortalAndKeyless() {
        val noCard = Platform.filterDirectory("", CardFilter.NO_CARD)
        val cardRequired = Platform.filterDirectory("", CardFilter.CARD_REQUIRED)
        assertTrue(noCard.isNotEmpty())
        assertTrue(cardRequired.isNotEmpty())
        assertTrue(noCard.all { !it.cardRequired })
        assertTrue(cardRequired.all { it.cardRequired })
        assertEquals(Platform.entries.size, noCard.size + cardRequired.size)

        assertEquals(Platform.entries, Platform.filterDirectory("   ", CardFilter.ALL))
        assertEquals(listOf(Platform.GROQ), Platform.filterDirectory("groq", CardFilter.NO_CARD))
        assertTrue(Platform.filterDirectory("groq", CardFilter.CARD_REQUIRED).isEmpty())
        assertTrue(Platform.filterDirectory("fireworks", CardFilter.CARD_REQUIRED).contains(Platform.FIREWORKS))
        assertTrue(Platform.filterDirectory("fireworks", CardFilter.NO_CARD).isEmpty())
        assertTrue(Platform.filterDirectory("gemini", CardFilter.NO_CARD).contains(Platform.GOOGLE))
        assertEquals(listOf(Platform.LLM7), Platform.filterDirectory("token.llm7"))
        assertTrue(Platform.filterDirectory("keyless", CardFilter.NO_CARD).containsAll(listOf(Platform.KILO, Platform.OVH, Platform.AIHORDE)))
        assertTrue(Platform.filterDirectory("ollama").contains(Platform.OLLAMA))
        assertTrue(Platform.filterDirectory("no_such_provider_xyz").isEmpty())
    }
}
