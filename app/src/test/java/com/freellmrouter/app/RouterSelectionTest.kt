package com.freellmrouter.app

import com.freellmrouter.app.data.db.LedgerEntry
import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.QuotaFormatter
import com.freellmrouter.app.domain.model.RoutingStrategy
import com.freellmrouter.app.domain.router.CandidateSelector
import com.freellmrouter.app.domain.router.CooldownManager
import com.freellmrouter.app.domain.router.InMemoryCooldownStore
import com.freellmrouter.app.domain.router.InMemoryLedgerStore
import com.freellmrouter.app.domain.router.RateLedger
import com.freellmrouter.app.domain.router.RouteRequest
import com.freellmrouter.app.domain.router.SelectionResult
import com.freellmrouter.app.domain.router.StickySessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class RouterSelectionTest {
    private fun key(id: Long, p: Platform, keyless: Boolean = p.keylessSupported) = KeyRecord(
        id = id,
        platform = p,
        label = p.displayName,
        encryptedKey = if (keyless) "" else "enc",
        keyHint = "1234",
        enabled = true,
        status = KeyStatus.HEALTHY,
        isKeylessSentinel = keyless
    )

    private fun chatModel(
        id: String,
        p: Platform,
        group: String? = null,
        vision: Boolean = false,
        tools: Boolean = true,
        tier: Int = 7,
        rpm: Int? = 10,
        rpd: Int? = 100
    ) = CatalogModel(
        id = id,
        platform = p,
        upstreamModelId = id,
        displayName = id,
        unifiedGroup = group,
        modality = Modality.CHAT,
        supportsVision = vision,
        supportsTools = tools,
        intelligenceTier = tier,
        rpmLimit = rpm,
        rpdLimit = rpd,
        isKeyless = p.keylessSupported
    )

    @Test
    fun pinnedModel_triesMatchingProvidersFirstThenFailsOverToActiveChain() {
        var now = 1_700_000_000_000L
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val cooldowns = CooldownManager({ now })
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore({ now }))

        val mGroq = chatModel("groq/llama-3.3-70b", Platform.GROQ, group = "llama-3.3-70b")
        val mCerebras = chatModel("cerebras/llama-3.3-70b", Platform.CEREBRAS, group = "llama-3.3-70b")
        val mKilo = chatModel("kilo-auto/free", Platform.KILO, group = null)

        val snap = RouterSnapshot(
            models = listOf(mGroq, mCerebras, mKilo),
            keys = listOf(key(1, Platform.GROQ, false), key(2, Platform.CEREBRAS, false), key(3, Platform.KILO, true)),
            profiles = mapOf("default" to listOf("kilo-auto/free", "groq/llama-3.3-70b", "cerebras/llama-3.3-70b")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = emptyMap()
        )

        // Put groq key on cooldown so cerebras (same unifiedGroup) leads, followed by active chain kilo
        cooldowns.recordFailure(1L, mGroq.id, 429, retryAfterSec = 60)

        val res = selector.selectCandidates(RouteRequest(requestedModel = "groq/llama-3.3-70b"), snap)
        assertTrue(res is SelectionResult.Success)
        val candidates = (res as SelectionResult.Success).candidates
        assertEquals(listOf("cerebras/llama-3.3-70b", "kilo-auto/free"), candidates.map { it.model.id })
    }

    @Test
    fun visionRequest_returns422WhenNoVisionModelEnabled() {
        val now = 1_700_000_000_000L
        val selector = CandidateSelector(
            RateLedger({ now }, InMemoryLedgerStore()),
            CooldownManager({ now }),
            StickySessionStore({ now })
        )
        val snap = RouterSnapshot(
            models = listOf(chatModel("kilo/text", Platform.KILO, vision = false)),
            keys = listOf(key(1, Platform.KILO, true)),
            profiles = mapOf("default" to listOf("kilo/text")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = emptyMap()
        )
        val res = selector.selectCandidates(RouteRequest(requestedModel = "auto", requiresVision = true), snap)
        assertEquals(SelectionResult.Error(422, "no_vision_model", "No vision-capable model is enabled."), res)
    }

    @Test
    fun unknownProfile_returns400() {
        val now = 1_700_000_000_000L
        val selector = CandidateSelector(
            RateLedger({ now }, InMemoryLedgerStore()),
            CooldownManager({ now }),
            StickySessionStore({ now })
        )
        val snap = RouterSnapshot(
            models = listOf(chatModel("kilo/text", Platform.KILO)),
            keys = listOf(key(1, Platform.KILO, true)),
            profiles = mapOf("default" to listOf("kilo/text")),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = emptyMap()
        )
        val res = selector.selectCandidates(RouteRequest(requestedModel = "auto:nonexistent"), snap)
        assertTrue(res is SelectionResult.Error && res.statusCode == 400 && res.code == "unknown_profile")
    }

    @Test
    fun embeddings_autoResolvesDefaultFamilyAndNeverCrossesDimensions() {
        val now = 1_700_000_000_000L
        val selector = CandidateSelector(
            RateLedger({ now }, InMemoryLedgerStore()),
            CooldownManager({ now }),
            StickySessionStore({ now })
        )
        val bgeOvh = CatalogModel(
            id = "ovh/bge-m3", platform = Platform.OVH, upstreamModelId = "bge-m3",
            displayName = "BGE OVH", modality = Modality.EMBEDDING,
            embeddingFamily = "bge-m3", embeddingDimensions = 1024, isKeyless = true
        )
        val bgeCf = CatalogModel(
            id = "cloudflare/bge-m3", platform = Platform.CLOUDFLARE, upstreamModelId = "@cf/baai/bge-m3",
            displayName = "BGE CF", modality = Modality.EMBEDDING,
            embeddingFamily = "bge-m3", embeddingDimensions = 1024, isKeyless = false
        )
        val qwenOvh = CatalogModel(
            id = "ovh/qwen3-embedding-8b", platform = Platform.OVH, upstreamModelId = "Qwen3-Embedding-8B",
            displayName = "Qwen Embed", modality = Modality.EMBEDDING,
            embeddingFamily = "Qwen3-Embedding-8B", embeddingDimensions = 4096, isKeyless = true
        )
        val syncedUnknownDim = CatalogModel(
            id = "custom/embed-x", platform = Platform.CUSTOM, upstreamModelId = "embed-x",
            displayName = "Custom Embed", modality = Modality.EMBEDDING,
            embeddingFamily = "bge-m3", embeddingDimensions = null, isKeyless = false
        )
        val snap = RouterSnapshot(
            models = listOf(bgeOvh, bgeCf, qwenOvh, syncedUnknownDim),
            keys = listOf(key(1, Platform.OVH, true), key(2, Platform.CLOUDFLARE, false), key(3, Platform.CUSTOM, false)),
            profiles = emptyMap(),
            activeProfile = "default",
            aliases = mapOf("embedding_default" to "bge-m3"),
            settings = emptyMap()
        )

        val autoRes = selector.selectCandidates(RouteRequest(requestedModel = "auto", modality = Modality.EMBEDDING), snap)
        assertTrue(autoRes is SelectionResult.Success)
        val ids = (autoRes as SelectionResult.Success).candidates.map { it.model.id }
        assertEquals(listOf("ovh/bge-m3", "cloudflare/bge-m3"), ids)
        assertFalse(ids.contains("ovh/qwen3-embedding-8b"))
        assertFalse(ids.contains("custom/embed-x"))

        // Unknown-dimension custom model stays pinned to itself only
        val customRes = selector.selectCandidates(RouteRequest(requestedModel = "custom/embed-x", modality = Modality.EMBEDDING), snap)
        assertEquals(listOf("custom/embed-x"), (customRes as SelectionResult.Success).candidates.map { it.model.id })
    }

    @Test
    fun rateLedger_concurrentReservationsRespectRpmAtomically() = runTest {
        val now = 1_700_000_000_000L
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val model = chatModel("kilo/a", Platform.KILO, rpm = 2, rpd = 100)

        val admissions = (1..10).map {
            async(Dispatchers.Default) {
                ledger.reserveAndRecord(keyId = 1L, model = model, promptTokens = 10, completionTokens = 0)
            }
        }.awaitAll()

        assertEquals(2, admissions.count { it })
        assertFalse(ledger.canAccept(1L, model))
    }

    @Test
    fun rateLedger_resetsGoogleAtPacificMidnightAndProviderDailyAtUtcMidnight() {
        // 2026-12-16T07:59:00Z is 2026-12-15T23:59:00-08:00 (America/Los_Angeles)
        var now = ZonedDateTime.parse("2026-12-16T07:59:00Z").toInstant().toEpochMilli()
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val googleModel = chatModel("gemini-2.5-flash", Platform.GOOGLE, rpm = 10, rpd = 1)
        val groqModel = chatModel("groq/a", Platform.GROQ, rpm = 10, rpd = 1)

        assertTrue(ledger.reserveAndRecord(1L, googleModel, 10, 5))
        assertFalse(ledger.canAccept(1L, googleModel))

        assertTrue(ledger.reserveAndRecord(2L, groqModel, 10, 5))
        assertFalse(ledger.canAccept(2L, groqModel))

        // Advance to 08:01Z -> LA crossed midnight (2026-12-16), UTC is still 2026-12-16
        now = ZonedDateTime.parse("2026-12-16T08:01:00Z").toInstant().toEpochMilli()
        assertTrue(ledger.canAccept(1L, googleModel))

        // Check UTC provider daily key changes across UTC midnight
        val beforeUtcMidnight = ZonedDateTime.parse("2026-12-16T23:59:00Z").toInstant().toEpochMilli()
        val afterUtcMidnight = ZonedDateTime.parse("2026-12-17T00:01:00Z").toInstant().toEpochMilli()
        assertFalse(ledger.utcDayKey(beforeUtcMidnight) == ledger.utcDayKey(afterUtcMidnight))
    }

    @Test
    fun stickySessionStore_prefersModelWithin30MinAndExpiresAfter() {
        var now = 1_000_000L
        val sticky = StickySessionStore({ now })
        sticky.pin("sess-1", "kilo/glm-5.3-free")
        assertEquals("kilo/glm-5.3-free", sticky.getPinned("sess-1"))

        now += 29 * 60 * 1000L
        assertEquals("kilo/glm-5.3-free", sticky.getPinned("sess-1"))

        now += 2 * 60 * 1000L
        assertNull(sticky.getPinned("sess-1"))
    }

    @Test
    fun candidateSelector_computesPerModelAndTotalQuotaSummary() {
        val now = 1_700_000_000_000L
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val selector = CandidateSelector(ledger, CooldownManager({ now }), StickySessionStore({ now }))

        // Two Groq keys double the pooled quota for groq/llama
        val groqModel = chatModel("groq/llama", Platform.GROQ, rpm = 30, rpd = 1000).copy(tpmLimit = 6000, tpdLimit = 100_000)
        val unconfiguredGoogle = chatModel("gemini-2.5-flash", Platform.GOOGLE, rpm = 10, rpd = 250).copy(tpdLimit = 500_000)
        val kiloKeyless = chatModel("kilo-auto/free", Platform.KILO, rpm = 15, rpd = 2000)

        assertTrue(ledger.reserveAndRecord(1L, groqModel, promptTokens = 400, completionTokens = 100))
        assertTrue(ledger.reserveAndRecord(3L, kiloKeyless, promptTokens = 50, completionTokens = 25))

        val snap = RouterSnapshot(
            models = listOf(groqModel, unconfiguredGoogle, kiloKeyless),
            keys = listOf(
                key(1L, Platform.GROQ, keyless = false),
                key(2L, Platform.GROQ, keyless = false),
                key(3L, Platform.KILO, keyless = true)
            ),
            profiles = emptyMap(),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = emptyMap()
        )

        val board = selector.summarizeQuotas(snap)
        val groqQuota = board.perModel["groq/llama"]!!
        assertEquals(2, groqQuota.activeKeyCount)
        assertEquals(1, groqQuota.rpdUsed)
        assertEquals(2000, groqQuota.rpdLimit)
        assertEquals(1999, groqQuota.rpdRemaining)
        assertEquals(500, groqQuota.tpdUsed)
        assertEquals(200_000, groqQuota.tpdLimit)

        val googleQuota = board.perModel["gemini-2.5-flash"]!!
        assertEquals(0, googleQuota.activeKeyCount)
        assertEquals(0, googleQuota.rpdUsed)
        assertEquals(250, googleQuota.rpdLimit)

        assertEquals(2, board.total.readyModelCount)
        assertEquals(3, board.total.totalModelCount)
        assertEquals(2, board.total.configuredRpdUsed)
        assertEquals(4000, board.total.configuredRpdLimit)
        assertEquals(75, board.total.configuredRpmLimit)
        assertEquals(500, board.total.configuredTpdUsed)
        assertEquals(200_000, board.total.configuredTpdLimit)
        assertEquals(3250L, board.total.catalogRpdTotal)
        assertEquals(600_000L, board.total.catalogTpdTotal)

        assertEquals("950", QuotaFormatter.formatCount(950))
        assertEquals("2K", QuotaFormatter.formatCount(2000))
        assertEquals("14.4K", QuotaFormatter.formatCount(14_400))
        assertEquals("1.5M", QuotaFormatter.formatCount(1_500_000))
    }

    @Test
    fun candidateSelector_diversifiesProvidersAcrossPoolAndApplies402KeyWideCooldown() {
        val now = 1_700_000_000_000L
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val cooldowns = CooldownManager({ now }, InMemoryCooldownStore())
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore({ now }))

        // 25 high-tier Mistral models + 1 tier-6 Kilo model: diversity must keep Kilo in candidate list
        val mistralModels = (1..25).map { i ->
            chatModel("mistral/m$i", Platform.MISTRAL, tier = 9, rpm = 60, rpd = 10_000)
        }
        val kilo = chatModel("kilo-auto/free", Platform.KILO, tier = 6, rpm = 15, rpd = 2000)
        val snap = RouterSnapshot(
            models = mistralModels + kilo,
            keys = listOf(key(1L, Platform.MISTRAL, false), key(2L, Platform.KILO, true)),
            profiles = emptyMap(),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = mapOf("routing_strategy" to "balanced")
        )

        val initial = selector.selectCandidates(RouteRequest("auto"), snap) as SelectionResult.Success
        assertTrue("Provider diversity must keep Kilo within MAX_CANDIDATES", initial.candidates.any { it.model.id == "kilo-auto/free" })

        // HTTP 402 on one Mistral model must cool down the entire Mistral key (not Google per-model 429)
        cooldowns.recordFailure(keyId = 1L, modelId = "mistral/m1", httpStatus = 402)
        assertTrue(cooldowns.isKeyCoolingDown(1L))
        val after402 = selector.selectCandidates(RouteRequest("auto"), snap) as SelectionResult.Success
        assertEquals(listOf("kilo-auto/free"), after402.candidates.map { it.model.id })
    }

    @Test
    fun candidateSelector_prefersFullQuotaHeadroomOverNearlyExhaustedModel() {
        val now = 1_700_000_000_000L
        val ledger = RateLedger({ now }, InMemoryLedgerStore())
        val cooldowns = CooldownManager({ now }, InMemoryCooldownStore())
        val selector = CandidateSelector(ledger, cooldowns, StickySessionStore({ now }))

        val nearlyEmpty = chatModel("groq/a", Platform.GROQ, tier = 8, rpm = 10, rpd = 10)
        val freshPool = chatModel("cerebras/b", Platform.CEREBRAS, tier = 8, rpm = 10, rpd = 1000)
        repeat(9) { ledger.reserveAndRecord(1L, nearlyEmpty) }

        val snap = RouterSnapshot(
            models = listOf(nearlyEmpty, freshPool),
            keys = listOf(key(1L, Platform.GROQ, false), key(2L, Platform.CEREBRAS, false)),
            profiles = emptyMap(),
            activeProfile = "default",
            aliases = emptyMap(),
            settings = mapOf("routing_strategy" to "balanced")
        )
        val selected = (selector.selectCandidates(RouteRequest("auto"), snap) as SelectionResult.Success).candidates
        assertEquals("cerebras/b", selected.first().model.id)
    }
}
