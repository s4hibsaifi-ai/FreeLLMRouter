package com.freellmrouter.app.domain.router

import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.ExecutionStatus
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.ModelQuotaInfo
import com.freellmrouter.app.domain.model.QuotaBoard
import com.freellmrouter.app.domain.model.RoutingStrategy
import com.freellmrouter.app.domain.model.TotalQuotaSummary

class StickySessionStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 1_800_000L
) {
    private val lock = Any()
    private val entries = mutableMapOf<String, Pair<String, Long>>()

    fun pin(sessionKey: String, modelId: String) = synchronized(lock) {
        entries[sessionKey] = modelId to (clock() + ttlMs)
    }

    fun getPinned(sessionKey: String): String? = synchronized(lock) {
        val hit = entries[sessionKey] ?: return null
        if (hit.second < clock()) {
            entries.remove(sessionKey)
            return null
        }
        hit.first
    }
}

data class RouteRequest(
    val requestedModel: String = "auto",
    val modality: Modality = Modality.CHAT,
    val requiresVision: Boolean = false,
    val hasTools: Boolean = false,
    val sessionKey: String? = null,
    val excludeModelIds: Set<String> = emptySet(),
    val taskTypeHint: String? = null
)

data class RouteCandidate(
    val model: CatalogModel,
    val key: KeyRecord
)

sealed interface SelectionResult {
    data class Success(
        val candidates: List<RouteCandidate>,
        val strategy: RoutingStrategy
    ) : SelectionResult

    data class Error(
        val statusCode: Int,
        val code: String,
        val message: String
    ) : SelectionResult
}

class CandidateSelector(
    private val ledger: RateLedger,
    private val cooldowns: CooldownManager,
    private val sticky: StickySessionStore
) {
    fun executionStatus(model: CatalogModel, snapshot: RouterSnapshot): ExecutionStatus {
        if (!model.enabled) return ExecutionStatus.NEEDS_KEY
        val matchingKeys = eligibleKeysForModel(model, snapshot.keys)
        if (matchingKeys.isEmpty()) return ExecutionStatus.NEEDS_KEY
        val hasReady = matchingKeys.any { key ->
            !cooldowns.isCoolingDown(key.id, model.id) &&
                !cooldowns.isKeyCoolingDown(key.id) &&
                ledger.canAccept(key.id, model)
        }
        return if (hasReady) ExecutionStatus.READY else ExecutionStatus.EXHAUSTED
    }

    fun summarizeQuotas(snapshot: RouterSnapshot): QuotaBoard {
        val perModel = LinkedHashMap<String, ModelQuotaInfo>(snapshot.models.size)
        var readyCount = 0
        var confRpdUsed = 0
        var confRpdLimit = 0
        var confRpmUsed = 0
        var confRpmLimit = 0
        var confTpdUsed = 0
        var confTpdLimit = 0
        var confTpmLimit = 0
        var catalogRpdTotal = 0L
        var catalogTpdTotal = 0L

        for (model in snapshot.models) {
            if (model.enabled) {
                model.rpdLimit?.let { catalogRpdTotal += it }
                model.tpdLimit?.let { catalogTpdTotal += it }
            }
            val matchingKeys = if (model.enabled) eligibleKeysForModel(model, snapshot.keys) else emptyList()
            val mult = matchingKeys.size.coerceAtLeast(1)
            var rpmUsed = 0
            var tpmUsed = 0
            var rpdUsed = 0
            var tpdUsed = 0
            matchingKeys.forEach { key ->
                val u = ledger.usageFor(key.id, model)
                rpmUsed += u.rpmUsed
                tpmUsed += u.tpmUsed
                rpdUsed += u.rpdUsed
                tpdUsed += u.tpdUsed
            }
            val info = ModelQuotaInfo(
                activeKeyCount = matchingKeys.size,
                rpmUsed = rpmUsed,
                rpmLimit = model.rpmLimit?.times(mult),
                rpdUsed = rpdUsed,
                rpdLimit = model.rpdLimit?.times(mult),
                tpmUsed = tpmUsed,
                tpmLimit = model.tpmLimit?.times(mult),
                tpdUsed = tpdUsed,
                tpdLimit = model.tpdLimit?.times(mult)
            )
            perModel[model.id] = info

            if (model.enabled && matchingKeys.isNotEmpty()) {
                val hasReady = matchingKeys.any { key ->
                    !cooldowns.isCoolingDown(key.id, model.id) && ledger.canAccept(key.id, model)
                }
                if (hasReady) {
                    readyCount++
                    if (info.rpdLimit != null) {
                        confRpdLimit += info.rpdLimit
                        confRpdUsed += info.rpdUsed
                    }
                    if (info.rpmLimit != null) {
                        confRpmLimit += info.rpmLimit
                        confRpmUsed += info.rpmUsed
                    }
                    if (info.tpdLimit != null) {
                        confTpdLimit += info.tpdLimit
                        confTpdUsed += info.tpdUsed
                    }
                    if (info.tpmLimit != null) {
                        confTpmLimit += info.tpmLimit
                    }
                }
            }
        }
        return QuotaBoard(
            perModel = perModel,
            total = TotalQuotaSummary(
                readyModelCount = readyCount,
                totalModelCount = snapshot.models.size,
                configuredRpdUsed = confRpdUsed,
                configuredRpdLimit = confRpdLimit,
                configuredRpmUsed = confRpmUsed,
                configuredRpmLimit = confRpmLimit,
                configuredTpdUsed = confTpdUsed,
                configuredTpdLimit = confTpdLimit,
                configuredTpmLimit = confTpmLimit,
                catalogRpdTotal = catalogRpdTotal,
                catalogTpdTotal = catalogTpdTotal
            )
        )
    }

    fun selectCandidates(request: RouteRequest, snapshot: RouterSnapshot): SelectionResult {
        if (request.modality == Modality.EMBEDDING) {
            return selectEmbeddings(request, snapshot)
        }

        val resolvedModelStr = resolveAlias(request.requestedModel, snapshot.aliases)
        val trimmed = resolvedModelStr.trim()

        var profileOverride: String? = null
        val strategy: RoutingStrategy = when {
            trimmed.equals("auto", ignoreCase = true) -> {
                RoutingStrategy.parse("auto:${snapshot.settings["routing_strategy"] ?: "balanced"}")
                    ?: RoutingStrategy.ACTIVE_CHAIN
            }
            trimmed.lowercase().startsWith("auto:") -> {
                val parsed = RoutingStrategy.parse(trimmed)
                if (parsed != null) {
                    parsed
                } else {
                    val profileName = trimmed.substringAfter(':').lowercase()
                    if (!snapshot.profiles.containsKey(profileName)) {
                        return SelectionResult.Error(400, "unknown_profile", "Unknown routing profile: $profileName")
                    }
                    profileOverride = profileName
                    RoutingStrategy.ACTIVE_CHAIN
                }
            }
            else -> RoutingStrategy.parse("auto:${snapshot.settings["routing_strategy"] ?: "balanced"}")
                ?: RoutingStrategy.ACTIVE_CHAIN
        }

        var pool = filteredPool(request, snapshot)
        if (request.requiresVision && request.modality == Modality.CHAT && pool.isEmpty()) {
            return SelectionResult.Error(422, "no_vision_model", "No vision-capable model is enabled.")
        }

        val readyPool = buildReadyPairs(pool, snapshot.keys)
        if (readyPool.isEmpty()) {
            return SelectionResult.Error(
                503,
                "no_available_models",
                "No enabled model has an active, unthrottled key for ${request.modality.id}."
            )
        }

        val activeProfileName = profileOverride ?: snapshot.activeProfile
        val chainOrder = snapshot.profiles[activeProfileName].orEmpty()
            .withIndex()
            .associate { (idx, id) -> id to idx }

        val isAuto = trimmed.equals("auto", ignoreCase = true) || trimmed.lowercase().startsWith("auto:")
        val ordered = if (isAuto) {
            val ranked = rankPool(readyPool, strategy, chainOrder, request, stickySessionModel(request))
            if (strategy == RoutingStrategy.ACTIVE_CHAIN) ensureProviderCoverage(ranked, MAX_CANDIDATES)
            else interleaveByKey(ranked)
        } else {
            val tier1 = readyPool.filter { matchesModelId(it.model, trimmed) }
            val pinnedGroups = tier1.mapNotNull { it.model.unifiedGroup }.toSet()
                .ifEmpty {
                    snapshot.models.filter { matchesModelId(it, trimmed) }
                        .mapNotNull { it.unifiedGroup }
                        .toSet()
                }
            val tier2 = if (pinnedGroups.isEmpty()) emptyList()
            else readyPool.filter { it !in tier1 && it.model.unifiedGroup in pinnedGroups }
            val tier3 = interleaveByKey(
                rankPool(
                    readyPool.filter { it !in tier1 && it !in tier2 },
                    strategy,
                    chainOrder,
                    request,
                    null
                )
            )
            ensureProviderCoverage(tier1 + tier2 + tier3, MAX_CANDIDATES)
        }

        return SelectionResult.Success(ordered.take(MAX_CANDIDATES), strategy)
    }

    /** Round-robins across active keys while keeping score order within each key so one provider never crowds out others. */
    private fun interleaveByKey(ranked: List<RouteCandidate>): List<RouteCandidate> {
        if (ranked.size <= 1) return ranked
        val queues = LinkedHashMap<Long, ArrayDeque<RouteCandidate>>()
        ranked.forEach { cand -> queues.getOrPut(cand.key.id) { ArrayDeque() }.addLast(cand) }
        val out = ArrayList<RouteCandidate>(ranked.size)
        while (queues.isNotEmpty()) {
            val iter = queues.entries.iterator()
            while (iter.hasNext()) {
                val (_, q) = iter.next()
                out += q.removeFirst()
                if (q.isEmpty()) iter.remove()
            }
        }
        return out
    }

    /** Guarantees at least one top candidate per distinct ready key fits inside the attempt cap. */
    private fun ensureProviderCoverage(ordered: List<RouteCandidate>, limit: Int): List<RouteCandidate> {
        if (ordered.size <= limit) return ordered
        val head = ordered.take(limit).toMutableList()
        val coveredKeys = head.mapTo(mutableSetOf()) { it.key.id }
        val missingReps = ordered.drop(limit).filter { cand ->
            coveredKeys.add(cand.key.id)
        }
        if (missingReps.isEmpty()) return head
        val seenKeys = mutableSetOf<Long>()
        var replaceIdx = head.lastIndex
        missingReps.forEach { rep ->
            while (replaceIdx >= 0 && seenKeys.add(head[replaceIdx].key.id)) {
                replaceIdx--
            }
            if (replaceIdx >= 0) {
                head[replaceIdx] = rep
                replaceIdx--
            }
        }
        return head
    }

    private fun selectEmbeddings(request: RouteRequest, snapshot: RouterSnapshot): SelectionResult {
        val embedModels = snapshot.models.filter { it.enabled && it.modality == Modality.EMBEDDING }
        val raw = request.requestedModel.trim()
        val targetQuery = if (raw.equals("auto", ignoreCase = true)) {
            snapshot.aliases["embedding_default"]
                ?: embedModels.firstOrNull { executionStatus(it, snapshot) == ExecutionStatus.READY }?.embeddingFamily
                ?: embedModels.firstOrNull()?.embeddingFamily
                ?: ""
        } else {
            raw
        }

        val directMatches = embedModels.filter {
            matchesModelId(it, targetQuery) ||
                (it.embeddingFamily != null && it.embeddingFamily.equals(targetQuery, ignoreCase = true))
        }
        if (directMatches.isEmpty()) {
            return SelectionResult.Error(404, "embedding_model_not_found", "Unknown embedding model or family: $targetQuery")
        }

        val anchor = directMatches.firstOrNull { it.embeddingDimensions != null } ?: directMatches.first()
        val compatible = if (anchor.embeddingDimensions == null) {
            // Dynamically synced / custom model with unknown vector dims: strictly no cross-provider failover
            listOf(anchor)
        } else {
            embedModels.filter {
                it.embeddingFamily == anchor.embeddingFamily &&
                    it.embeddingDimensions == anchor.embeddingDimensions
            }
        }

        val ready = buildReadyPairs(compatible, snapshot.keys)
        if (ready.isEmpty()) {
            return SelectionResult.Error(503, "no_embedding_capacity", "No healthy key or quota available for embedding family ${anchor.embeddingFamily ?: anchor.id}.")
        }
        return SelectionResult.Success(ready, RoutingStrategy.ACTIVE_CHAIN)
    }

    private fun resolveAlias(requested: String, aliases: Map<String, String>): String {
        val exact = aliases[requested]
        if (!exact.isNullOrBlank()) return exact
        val lower = requested.lowercase()
        if (lower.startsWith("claude-")) {
            aliases["claude-*"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (lower.startsWith("gemini-")) {
            aliases["gemini-*"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return requested
    }

    private fun stickySessionModel(request: RouteRequest): String? =
        request.sessionKey?.let { sticky.getPinned(it) }

    private fun eligibleKeysForModel(model: CatalogModel, keys: List<KeyRecord>): List<KeyRecord> =
        keys.filter { key ->
            key.enabled &&
                key.platform == model.platform &&
                key.status != KeyStatus.INVALID &&
                (!key.isKeylessSentinel || model.isKeyless || model.platform == com.freellmrouter.app.domain.model.Platform.CUSTOM)
        }

    private fun filteredPool(request: RouteRequest, snapshot: RouterSnapshot): List<CatalogModel> {
        var pool = snapshot.models.filter {
            it.enabled && it.modality == request.modality && it.id !in request.excludeModelIds
        }
        if (request.requiresVision && request.modality == Modality.CHAT) {
            pool = pool.filter { it.supportsVision }
        }
        return pool
    }

    /** Returns shortest recovery wait in (1..maxWaitMs) across eligible throttled candidates, or null if none recover in budget. */
    fun nextReconnectDelayMs(
        request: RouteRequest,
        snapshot: RouterSnapshot,
        nowMs: Long = System.currentTimeMillis(),
        maxWaitMs: Long = 90_000L
    ): Long? {
        if (maxWaitMs <= 0L) return null
        val pool = filteredPool(request, snapshot)
        var bestWait: Long? = null
        for (model in pool) {
            for (key in eligibleKeysForModel(model, snapshot.keys)) {
                val ledgerWait = ledger.nextRecoveryMs(key.id, model, nowMs = nowMs) ?: continue
                val coolWait = maxOf(
                    cooldowns.remainingMs(key.id, model.id, nowMs),
                    cooldowns.keyCooldownRemainingMs(key.id, nowMs)
                )
                val wait = maxOf(coolWait, ledgerWait)
                if (wait in 1..maxWaitMs && (bestWait == null || wait < bestWait)) {
                    bestWait = wait
                }
            }
        }
        return bestWait
    }

    private fun buildReadyPairs(models: List<CatalogModel>, keys: List<KeyRecord>): List<RouteCandidate> {
        val out = mutableListOf<RouteCandidate>()
        for (model in models) {
            for (key in eligibleKeysForModel(model, keys)) {
                if (!cooldowns.isCoolingDown(key.id, model.id) &&
                    !cooldowns.isKeyCoolingDown(key.id) &&
                    ledger.canAccept(key.id, model)
                ) {
                    out += RouteCandidate(model, key)
                }
            }
        }
        return out
    }

    private fun matchesModelId(model: CatalogModel, query: String): Boolean {
        val q = query.trim()
        return model.id.equals(q, ignoreCase = true) ||
            "${model.platform.id}/${model.upstreamModelId}".equals(q, ignoreCase = true) ||
            model.upstreamModelId.equals(q, ignoreCase = true)
    }

    private fun rankPool(
        candidates: List<RouteCandidate>,
        strategy: RoutingStrategy,
        chainOrder: Map<String, Int>,
        request: RouteRequest,
        stickyModelId: String?
    ): List<RouteCandidate> {
        return candidates.sortedByDescending { cand ->
            val stickyBonus = if (stickyModelId != null && cand.model.id == stickyModelId) 10_000.0 else 0.0
            val toolBonus = if (request.hasTools && cand.model.supportsTools) 500.0 else 0.0
            val stats = cooldowns.statsFor(cand.key.id, cand.model.id)
            val totalCalls = (stats?.successCount ?: 0) + (stats?.failureCount ?: 0)
            val reliability = if (totalCalls == 0) 0.95 else (stats!!.successCount.toDouble() / totalCalls)
            val ttftMs = stats?.ewmaTtftMs ?: 800.0
            val speedScore = (4000.0 / (ttftMs + 200.0)).coerceIn(0.0, 20.0)
            val intelScore = cand.model.intelligenceTier * 2.0
            val taskBias = when (request.taskTypeHint?.lowercase()) {
                "code" -> 1.3
                "chat" -> 0.85
                else -> 1.0
            }
            val headroomBonus = ledger.headroomRatio(cand.key.id, cand.model) * 20.0

            val base = when (strategy) {
                RoutingStrategy.ACTIVE_CHAIN -> {
                    val idx = chainOrder[cand.model.id] ?: 10_000
                    1000.0 - idx.toDouble()
                }
                RoutingStrategy.SMART -> (intelScore * 3.0 * taskBias) + reliability * 15.0 + speedScore * 0.5 + headroomBonus * 0.4
                RoutingStrategy.FAST -> speedScore * 3.0 + reliability * 15.0 + intelScore * 0.5 + headroomBonus * 0.4
                RoutingStrategy.RELIABLE -> reliability * 50.0 + speedScore + intelScore + headroomBonus * 0.6
                RoutingStrategy.BALANCED, RoutingStrategy.CHEAP -> reliability * 25.0 + (intelScore * taskBias) + speedScore + headroomBonus
            }
            stickyBonus + toolBonus + base
        }
    }

    companion object {
        const val MAX_CANDIDATES = 20
    }
}
