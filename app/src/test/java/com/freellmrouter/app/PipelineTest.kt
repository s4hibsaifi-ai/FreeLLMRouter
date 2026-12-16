package com.freellmrouter.app

import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import com.freellmrouter.app.domain.pipeline.CompressionMode
import com.freellmrouter.app.domain.pipeline.PromptCompressor
import com.freellmrouter.app.domain.pipeline.ResponseCache
import com.freellmrouter.app.domain.pipeline.ToolCallRescue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineTest {
    @Test
    fun compression_headerCannotElevateAboveConfiguredMode() {
        val msgs = listOf(ChatMessage(role = "user", content = "hello    world\n\n\n\nhi"))
        val elevated = PromptCompressor.compress(msgs, CompressionMode.STANDARD, "aggressive")
        assertEquals(CompressionMode.STANDARD, elevated.effectiveMode)

        val lowered = PromptCompressor.compress(msgs, CompressionMode.STANDARD, "lossless")
        assertEquals(CompressionMode.LOSSLESS, lowered.effectiveMode)

        val masterOff = PromptCompressor.compress(msgs, CompressionMode.OFF, "standard")
        assertEquals(CompressionMode.OFF, masterOff.effectiveMode)
        assertEquals(msgs, masterOff.messages)
    }

    @Test
    fun compression_fidelityGateRejectsDropOfProtectedSpans() {
        val original = """
            Check https://api.example.com/v1 with code 404.
            ```kotlin
            val x = mapOf("alpha" to 1, "beta" to 2)
            ```
            ERROR: connection refused
            {"host":"a","port":8080,"tls":true,"retries":3,"mode":"strict","region":"us","tag":"v1","ok":false,"id":9,"v":2}
        """.trimIndent()

        assertTrue(PromptCompressor.passesFidelityGate(original, original))
        assertFalse(PromptCompressor.passesFidelityGate(original, original.replace("https://api.example.com/v1", "")))
        assertFalse(PromptCompressor.passesFidelityGate(original, original.replace("404", "")))
        assertFalse(PromptCompressor.passesFidelityGate(original, original.replace("ERROR: connection refused", "")))
        assertFalse(PromptCompressor.passesFidelityGate(original, original.replace("```kotlin", "kotlin")))
        assertFalse(PromptCompressor.passesFidelityGate(original, "{\"host\":\"a\"}"))
    }

    @Test
    fun compression_standardCollapsesAnsiAndRepetitiveToolLogsKeepingErrors() {
        val noisy = buildString {
            repeat(60) { i ->
                appendLine("\u001B[32mINFO\u001B[0m Compiling module chunk_$i successfully...")
            }
            appendLine("ERROR: compilation aborted at line 99")
        }
        val msgs = listOf(ChatMessage(role = "tool", toolCallId = "call_1", content = noisy))
        val res = PromptCompressor.compress(msgs, CompressionMode.STANDARD, headerOverride = null)

        assertEquals(CompressionMode.STANDARD, res.effectiveMode)
        val out = res.messages.single().content.orEmpty()
        assertTrue(out.length < noisy.length)
        assertFalse(out.contains("\u001B[32m"))
        assertTrue(out.contains("ERROR: compilation aborted at line 99"))
        assertTrue(res.savedTokensEstimate > 0)
        assertTrue(res.headerValue?.startsWith("standard; saved~=") == true)
    }

    @Test
    fun responseCache_distinguishesCompressionModeAndReplaysSse() {
        var now = 1_000_000L
        val cache = ResponseCache(maxEntries = 10, ttlMs = 60_000L, clock = { now })
        val req = UnifiedChatRequest(
            model = "auto",
            messages = listOf(ChatMessage(role = "user", content = "hi")),
            stream = true
        )
        val keyStd = cache.cacheKey(req, CompressionMode.STANDARD)
        val keyOff = cache.cacheKey(req, CompressionMode.OFF)
        assertFalse(keyStd == keyOff)

        val events = listOf(
            UnifiedStreamEvent.Delta(contentDelta = "Hello"),
            UnifiedStreamEvent.Usage(TokenUsage(5, 1)),
            UnifiedStreamEvent.Done
        )
        cache.putStream(keyStd, "kilo/kilo-auto/free", events)

        assertNull(cache.getStream(keyOff))
        val hit = cache.getStream(keyStd)
        assertNotNull(hit)
        assertEquals(3, hit!!.events.size)
        assertEquals("Hello", (hit.events[0] as UnifiedStreamEvent.Delta).contentDelta)

        // Non-stream entry + TTL expiry
        val syncReq = req.copy(stream = false)
        val syncKey = cache.cacheKey(syncReq, CompressionMode.OFF)
        val resp = UnifiedChatResponse(
            id = "chatcmpl-1",
            model = "kilo-auto/free",
            routedPlatform = Platform.KILO,
            routedUpstreamModel = "kilo-auto/free",
            content = "Hi"
        )
        cache.putResponse(syncKey, resp)
        assertTrue(cache.getResponse(syncKey)?.cacheHit == true)

        now += 61_000L
        assertNull(cache.getResponse(syncKey))
    }

    @Test
    fun toolCallRescue_extractsJsonAndXmlToolCallsWhenToolsPresent() {
        val plainJson = """{"name":"get_weather","arguments":{"city":"Lahore"}}"""
        val rescued1 = ToolCallRescue.rescueIfNeeded(plainJson, toolsPresent = true)
        assertNotNull(rescued1)
        assertEquals("get_weather", rescued1!![0].function.name)
        assertTrue(rescued1[0].function.arguments.contains("Lahore"))

        val xmlWrapped = """
            Let me check that file.
            <tool_call>
            {"name":"read_file","arguments":{"path":"Main.kt"}}
            </tool_call>
        """.trimIndent()
        val rescued2 = ToolCallRescue.rescueIfNeeded(xmlWrapped, toolsPresent = true)
        assertNotNull(rescued2)
        assertEquals("read_file", rescued2!![0].function.name)

        assertNull(ToolCallRescue.rescueIfNeeded(plainJson, toolsPresent = false))
        assertNull(ToolCallRescue.rescueIfNeeded("Just a normal answer.", toolsPresent = true))
    }
}
