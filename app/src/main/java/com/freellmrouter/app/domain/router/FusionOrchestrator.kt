package com.freellmrouter.app.domain.router

import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.data.provider.ProviderCallContext
import com.freellmrouter.app.data.provider.ProviderHttpException
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

class FusionOrchestrator(
    private val selector: CandidateSelector,
    private val ledger: RateLedger,
    private val cooldowns: CooldownManager,
    private val registry: ProviderRegistry,
    private val dataSource: RouterDataSource,
    private val judgeBudgetMs: Long = 90_000L
) {
    suspend fun executeFusion(
        req: UnifiedChatRequest,
        snapshot: RouterSnapshot,
        meta: RequestMeta
    ): ChatOutcome {
        val panelSize = snapshot.settings["fusion_panel_size"]?.toIntOrNull()?.coerceIn(2, 5) ?: 3
        val budget = snapshot.settings["fusion_judge_budget_ms"]?.toLongOrNull() ?: judgeBudgetMs

        val selection = selector.selectCandidates(
            RouteRequest(
                requestedModel = "auto:smart",
                modality = Modality.CHAT,
                requiresVision = req.requiresVision(),
                hasTools = req.hasTools(),
                sessionKey = meta.sessionId
            ),
            snapshot
        )
        val candidates = when (selection) {
            is SelectionResult.Error -> return ChatOutcome.Error(selection.statusCode, selection.code, selection.message)
            is SelectionResult.Success -> selection.candidates.distinctBy { it.model.id }
        }
        val panel = candidates.take(panelSize)
        if (panel.isEmpty()) {
            return ChatOutcome.Error(503, "fusion_no_models", "No ready models available for Fusion panel.")
        }

        val drafts = coroutineScope {
            val estPrompt = (req.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
            panel.map { cand ->
                async {
                    if (!ledger.reserveAndRecord(cand.key.id, cand.model, estPrompt, 0)) return@async null
                    val ctx = ProviderCallContext(
                        platform = cand.model.platform,
                        apiKey = dataSource.decryptKey(cand.key),
                        upstreamModelId = cand.model.upstreamModelId,
                        canonicalModelId = cand.model.id,
                        baseUrlOverride = cand.key.baseUrl,
                        keyId = cand.key.id
                    )
                    try {
                        val r = registry.adapterFor(cand.model.platform).chat(ctx, req.copy(model = cand.model.id, stream = false))
                        cooldowns.recordSuccess(cand.key.id, cand.model.id, r.ttftMs, r.totalMs)
                        ledger.recordTokensOnly(
                            cand.key.id,
                            cand.model,
                            (r.usage.promptTokens - estPrompt).coerceAtLeast(0),
                            r.usage.completionTokens
                        )
                        cand to r
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ProviderHttpException) {
                        cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec, e.dailyQuotaExhausted)
                        null
                    } catch (_: Exception) {
                        cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

        if (drafts.isEmpty()) {
            return ChatOutcome.Error(503, "fusion_panel_failed", "All Fusion panel models failed.")
        }
        val bestDraft = drafts.maxByOrNull { it.first.model.intelligenceTier }!!
        if (drafts.size == 1) {
            return ChatOutcome.Success(bestDraft.second.copy(model = "fusion/${bestDraft.first.model.id}"))
        }

        val prompt = req.messages.lastOrNull()?.textContent().orEmpty()
        val synthPrompt = buildString {
            appendLine("Synthesize the strongest, most accurate single answer to the user's request from these ${drafts.size} candidate drafts. Fix any contradictions and keep it concise.")
            appendLine()
            appendLine("User request:")
            appendLine(prompt.take(3000))
            drafts.forEachIndexed { i, (cand, resp) ->
                appendLine()
                appendLine("--- Draft ${i + 1} (${cand.model.id}) ---")
                appendLine(resp.content.orEmpty().take(4000))
            }
        }

        val judgeCand = bestDraft.first
        val estJudgePrompt = (synthPrompt.length / 4).coerceAtLeast(1)
        val judgeRes = withTimeoutOrNull(budget) {
            if (!ledger.reserveAndRecord(judgeCand.key.id, judgeCand.model, estJudgePrompt, 0)) return@withTimeoutOrNull null
            val ctx = ProviderCallContext(
                platform = judgeCand.model.platform,
                apiKey = dataSource.decryptKey(judgeCand.key),
                upstreamModelId = judgeCand.model.upstreamModelId,
                canonicalModelId = judgeCand.model.id,
                baseUrlOverride = judgeCand.key.baseUrl,
                keyId = judgeCand.key.id,
                timeoutMs = budget
            )
            try {
                val res = registry.adapterFor(judgeCand.model.platform).chat(
                    ctx,
                    UnifiedChatRequest(
                        model = judgeCand.model.id,
                        messages = listOf(ChatMessage("user", synthPrompt)),
                        stream = false
                    )
                )
                ledger.recordTokensOnly(
                    judgeCand.key.id,
                    judgeCand.model,
                    (res.usage.promptTokens - estJudgePrompt).coerceAtLeast(0),
                    res.usage.completionTokens
                )
                res
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

        val winner = judgeRes ?: bestDraft.second
        val totalPrompt = drafts.sumOf { it.second.usage.promptTokens } + (judgeRes?.usage?.promptTokens ?: 0)
        val totalComp = drafts.sumOf { it.second.usage.completionTokens } + (judgeRes?.usage?.completionTokens ?: 0)
        return ChatOutcome.Success(
            winner.copy(
                model = "fusion/${judgeCand.model.id}",
                routedPlatform = judgeCand.model.platform,
                routedUpstreamModel = judgeCand.model.upstreamModelId,
                usage = TokenUsage(totalPrompt, totalComp, totalPrompt + totalComp)
            )
        )
    }
}
