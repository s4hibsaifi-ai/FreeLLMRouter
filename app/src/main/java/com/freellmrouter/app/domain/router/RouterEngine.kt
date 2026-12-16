package com.freellmrouter.app.domain.router

import com.freellmrouter.app.data.db.AnalyticsSummary
import com.freellmrouter.app.data.db.RouterRepository
import com.freellmrouter.app.data.db.RouterSnapshot
import com.freellmrouter.app.data.provider.AudioResult
import com.freellmrouter.app.data.provider.EmbeddingResult
import com.freellmrouter.app.data.provider.ImageResult
import com.freellmrouter.app.data.provider.MediaAdapters
import com.freellmrouter.app.data.provider.ProviderCallContext
import com.freellmrouter.app.data.provider.ProviderHttpException
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.data.provider.TranscriptionResult
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TokenUsage
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedChatResponse
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import com.freellmrouter.app.domain.pipeline.CompressionMode
import com.freellmrouter.app.domain.pipeline.PromptCompressor
import com.freellmrouter.app.domain.pipeline.ResponseCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.produceIn
import java.io.IOException

data class RequestLogEntry(
    val endpoint: String,
    val requestedModel: String,
    val routedVia: String?,
    val statusCode: Int,
    val ttftMs: Long,
    val totalMs: Long,
    val promptTokens: Int,
    val completionTokens: Int,
    val savedTokens: Int = 0,
    val cacheHit: Boolean = false,
    val compressed: Boolean = false,
    val errorSummary: String? = null
)

interface RouterDataSource {
    fun snapshot(): RouterSnapshot
    fun decryptKey(key: KeyRecord): String
    fun isValidServerToken(rawToken: String?): Boolean
    fun logRequest(entry: RequestLogEntry)
    fun analyticsSummary(windowMs: Long): AnalyticsSummary
}

class RepositoryDataSource(private val repo: RouterRepository) : RouterDataSource {
    override fun snapshot(): RouterSnapshot = repo.snapshot()
    override fun decryptKey(key: KeyRecord): String = repo.decryptKey(key)
    override fun isValidServerToken(rawToken: String?): Boolean = repo.isValidServerToken(rawToken)
    override fun analyticsSummary(windowMs: Long): AnalyticsSummary = repo.analyticsSummary(windowMs)
    override fun logRequest(entry: RequestLogEntry) {
        repo.insertRequestLog(
            endpoint = entry.endpoint,
            requestedModel = entry.requestedModel,
            routedVia = entry.routedVia,
            statusCode = entry.statusCode,
            ttftMs = entry.ttftMs,
            totalMs = entry.totalMs,
            promptTokens = entry.promptTokens,
            completionTokens = entry.completionTokens,
            savedTokens = entry.savedTokens,
            cacheHit = entry.cacheHit,
            compressed = entry.compressed,
            errorSummary = entry.errorSummary
        )
    }
}

data class RequestMeta(
    val endpoint: String,
    val cacheHeader: String? = null,
    val compressHeader: String? = null,
    val taskTypeHeader: String? = null,
    val sessionId: String? = null
)

sealed interface ChatOutcome {
    data class Success(val response: UnifiedChatResponse) : ChatOutcome
    data class Error(val statusCode: Int, val code: String, val message: String) : ChatOutcome
}

data class StreamSession(
    val routedVia: String,
    val compressionHeader: String?,
    val cacheHit: Boolean,
    val events: Flow<UnifiedStreamEvent>
)

sealed interface StreamOpenOutcome {
    data class Ready(val session: StreamSession) : StreamOpenOutcome
    data class Error(val statusCode: Int, val code: String, val message: String) : StreamOpenOutcome
}

sealed interface MediaOutcome<out T> {
    data class Success<T>(val data: T, val routedVia: String) : MediaOutcome<T>
    data class Error(val statusCode: Int, val code: String, val message: String) : MediaOutcome<Nothing>
}

fun interface LocalTtsSynthesizer {
    suspend fun synthesizeWav(text: String): AudioResult
}

class RouterEngine(
    private val dataSource: RouterDataSource,
    private val selector: CandidateSelector,
    private val ledger: RateLedger,
    private val cooldowns: CooldownManager,
    private val registry: ProviderRegistry,
    private val media: MediaAdapters,
    private val cache: ResponseCache,
    private val fusion: FusionOrchestrator,
    private val sticky: StickySessionStore = StickySessionStore(),
    private val localTts: LocalTtsSynthesizer? = null,
    private val defaultReconnectWaitMs: Long = DEFAULT_RECONNECT_WAIT_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }
) {
    private fun reconnectBudgetMs(snap: RouterSnapshot): Long {
        val settingSec = snap.settings["reconnect_wait_sec"]?.toLongOrNull()
        val ms = if (settingSec != null) settingSec * 1000L else defaultReconnectWaitMs
        return ms.coerceIn(0L, 180_000L)
    }

    private fun recordAttemptFailure(cand: RouteCandidate, error: Throwable): Pair<Int, String> {
        return if (error is ProviderHttpException) {
            val status = if (error.statusCode == 401 || error.statusCode == 403) 502 else error.statusCode
            val msg = "Upstream ${cand.model.platform.id} HTTP ${error.statusCode}"
            ledger.syncFromHeaders(cand.key.id, cand.model, error.responseHeaders)
            cooldowns.recordFailure(cand.key.id, cand.model.id, error.statusCode, error.retryAfterSec, error.dailyQuotaExhausted)
            status to msg
        } else {
            cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            502 to "${cand.model.platform.id}: ${error.message ?: "error"}"
        }
    }
    private fun shouldUseCache(settings: Map<String, String>, cacheHeader: String?): Boolean {
        return when (cacheHeader?.trim()?.lowercase()) {
            "on", "true", "1" -> true
            "off", "false", "0" -> false
            else -> settings["cache_enabled"] == "true"
        }
    }

    private fun configuredCompression(settings: Map<String, String>): CompressionMode =
        CompressionMode.parse(settings["compression_mode"]) ?: CompressionMode.OFF

    private fun inferTaskType(req: UnifiedChatRequest, header: String?): String {
        val h = header?.trim()?.lowercase()
        if (h == "code" || h == "chat") return h
        if (req.hasTools()) return "code"
        val lastText = req.messages.lastOrNull()?.textContent().orEmpty()
        return if (lastText.contains("```") || lastText.contains("Exception") || lastText.contains("fun ")) "code" else "auto"
    }

    suspend fun executeChat(req: UnifiedChatRequest, meta: RequestMeta): ChatOutcome {
        val start = System.currentTimeMillis()
        val snap = dataSource.snapshot()
        val comp = PromptCompressor.compress(req.messages, configuredCompression(snap.settings), meta.compressHeader)
        val compressedReq = req.copy(messages = comp.messages)
        val useCache = shouldUseCache(snap.settings, meta.cacheHeader)
        val cacheKey = if (useCache) cache.cacheKey(compressedReq.copy(stream = false), comp.effectiveMode) else null

        if (cacheKey != null) {
            cache.getResponse(cacheKey)?.let { cached ->
                val out = cached.copy(compressionHeader = comp.headerValue)
                dataSource.logRequest(
                    RequestLogEntry(
                        endpoint = meta.endpoint,
                        requestedModel = req.model,
                        routedVia = "${out.routedPlatform.id}/${out.routedUpstreamModel}",
                        statusCode = 200,
                        ttftMs = 0,
                        totalMs = 0,
                        promptTokens = 0,
                        completionTokens = 0,
                        savedTokens = out.usage.totalTokens + comp.savedTokensEstimate,
                        cacheHit = true,
                        compressed = comp.savedTokensEstimate > 0
                    )
                )
                return ChatOutcome.Success(out)
            }
        }

        if (req.model.equals("fusion", ignoreCase = true)) {
            return when (val f = fusion.executeFusion(compressedReq, snap, meta)) {
                is ChatOutcome.Success -> {
                    val finalResp = f.response.copy(compressionHeader = comp.headerValue)
                    if (cacheKey != null) cache.putResponse(cacheKey, finalResp)
                    dataSource.logRequest(
                        RequestLogEntry(
                            endpoint = meta.endpoint,
                            requestedModel = req.model,
                            routedVia = "fusion/${finalResp.routedPlatform.id}/${finalResp.routedUpstreamModel}",
                            statusCode = 200,
                            ttftMs = finalResp.ttftMs,
                            totalMs = finalResp.totalMs,
                            promptTokens = finalResp.usage.promptTokens,
                            completionTokens = finalResp.usage.completionTokens,
                            savedTokens = comp.savedTokensEstimate,
                            compressed = comp.savedTokensEstimate > 0
                        )
                    )
                    ChatOutcome.Success(finalResp)
                }
                is ChatOutcome.Error -> f
            }
        }

        val routeReq = RouteRequest(
            requestedModel = compressedReq.model,
            modality = Modality.CHAT,
            requiresVision = compressedReq.requiresVision(),
            hasTools = compressedReq.hasTools(),
            sessionKey = meta.sessionId,
            taskTypeHint = inferTaskType(compressedReq, meta.taskTypeHeader)
        )
        val deadline = clock() + reconnectBudgetMs(snap)
        var curSnap = snap
        var lastStatus = 503
        var lastError = "All candidate models failed."

        while (true) {
            val selection = selector.selectCandidates(routeReq, curSnap)
            val candidates = when (selection) {
                is SelectionResult.Error -> {
                    if (selection.code == "no_available_models") {
                        val remaining = (deadline - clock()).coerceAtLeast(0L)
                        val waitMs = selector.nextReconnectDelayMs(routeReq, curSnap, clock(), remaining)
                        if (waitMs != null && waitMs in 1..remaining) {
                            delayFn(waitMs)
                            curSnap = dataSource.snapshot()
                            continue
                        }
                    }
                    dataSource.logRequest(
                        RequestLogEntry(meta.endpoint, req.model, null, selection.statusCode, 0, clock() - start, 0, 0, errorSummary = selection.message)
                    )
                    return ChatOutcome.Error(selection.statusCode, selection.code, selection.message)
                }
                is SelectionResult.Success -> selection.candidates
            }

            for (cand in candidates) {
                if (cooldowns.isKeyCoolingDown(cand.key.id)) continue
                val estTokens = (compressedReq.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
                if (!ledger.reserveAndRecord(cand.key.id, cand.model, estTokens, 0)) continue

                val ctx = buildContext(cand)
                val attemptStart = clock()
                try {
                    val rawResp = registry.adapterFor(cand.model.platform).chat(ctx, compressedReq)
                    val elapsed = clock() - attemptStart
                    cooldowns.recordSuccess(cand.key.id, cand.model.id, rawResp.ttftMs, elapsed)
                    val extraPrompt = (rawResp.usage.promptTokens - estTokens).coerceAtLeast(0)
                    ledger.recordTokensOnly(cand.key.id, cand.model, extraPrompt, rawResp.usage.completionTokens)
                    meta.sessionId?.let { sticky.pin(it, cand.model.id) }

                    val finalResp = rawResp.copy(
                        ttftMs = rawResp.ttftMs.coerceAtLeast(1),
                        totalMs = elapsed.coerceAtLeast(1),
                        compressionHeader = comp.headerValue
                    )
                    if (cacheKey != null) cache.putResponse(cacheKey, finalResp)
                    val routedVia = "${cand.model.platform.id}/${cand.model.upstreamModelId}"
                    dataSource.logRequest(
                        RequestLogEntry(
                            endpoint = meta.endpoint,
                            requestedModel = req.model,
                            routedVia = routedVia,
                            statusCode = 200,
                            ttftMs = finalResp.ttftMs,
                            totalMs = finalResp.totalMs,
                            promptTokens = finalResp.usage.promptTokens,
                            completionTokens = finalResp.usage.completionTokens,
                            savedTokens = comp.savedTokensEstimate,
                            compressed = comp.savedTokensEstimate > 0
                        )
                    )
                    return ChatOutcome.Success(finalResp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val (st, msg) = recordAttemptFailure(cand, e)
                    lastStatus = st
                    lastError = msg
                }
            }

            val remaining = (deadline - clock()).coerceAtLeast(0L)
            val waitMs = selector.nextReconnectDelayMs(routeReq, curSnap, clock(), remaining)
            if (waitMs != null && waitMs in 1..remaining) {
                delayFn(waitMs)
                curSnap = dataSource.snapshot()
            } else {
                break
            }
        }

        dataSource.logRequest(
            RequestLogEntry(meta.endpoint, req.model, null, lastStatus, 0, clock() - start, 0, 0, errorSummary = lastError)
        )
        return ChatOutcome.Error(lastStatus, "upstream_exhausted", lastError)
    }

    fun streamChat(req: UnifiedChatRequest, meta: RequestMeta): Flow<UnifiedStreamEvent> = flow {
        when (val open = openChatStream(req, meta)) {
            is StreamOpenOutcome.Error -> emit(UnifiedStreamEvent.Error(open.statusCode, open.message))
            is StreamOpenOutcome.Ready -> emitAll(open.session.events)
        }
    }

    private sealed interface StreamOpenAttempt {
        data class Connected(
            val cand: RouteCandidate,
            val ch: kotlinx.coroutines.channels.ReceiveChannel<UnifiedStreamEvent>,
            val attemptJob: Job,
            val firstEvent: UnifiedStreamEvent?,
            val estTokens: Int,
            val attemptStart: Long
        ) : StreamOpenAttempt

        data class Failed(val statusCode: Int, val code: String, val message: String) : StreamOpenAttempt
    }

    @OptIn(FlowPreview::class)
    private suspend fun openStreamWithReconnect(
        routeReq: RouteRequest,
        streamReq: UnifiedChatRequest,
        initialSnap: RouterSnapshot,
        waitBudgetMs: Long
    ): StreamOpenAttempt {
        val deadline = clock() + waitBudgetMs
        var curSnap = initialSnap
        var lastStatus = 503
        var lastError = "All candidate models failed."

        while (true) {
            val candidates = when (val selection = selector.selectCandidates(routeReq, curSnap)) {
                is SelectionResult.Error -> {
                    if (selection.code == "no_available_models") {
                        val remaining = (deadline - clock()).coerceAtLeast(0L)
                        val waitMs = selector.nextReconnectDelayMs(routeReq, curSnap, clock(), remaining)
                        if (waitMs != null && waitMs in 1..remaining) {
                            delayFn(waitMs)
                            curSnap = dataSource.snapshot()
                            continue
                        }
                    }
                    return StreamOpenAttempt.Failed(selection.statusCode, selection.code, selection.message)
                }
                is SelectionResult.Success -> selection.candidates
            }

            for (cand in candidates) {
                if (cooldowns.isKeyCoolingDown(cand.key.id)) continue
                val estTokens = (streamReq.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
                if (!ledger.reserveAndRecord(cand.key.id, cand.model, estTokens, 0)) continue

                val ctx = buildContext(cand)
                val attemptStart = clock()
                // Standalone SupervisorJob prevents withContext callers from hanging on return while keeping cancellation atomic via finally
                val attemptJob = SupervisorJob()
                val attemptScope = CoroutineScope(Dispatchers.IO + attemptJob)
                var iteratorChannel: kotlinx.coroutines.channels.ReceiveChannel<UnifiedStreamEvent>? = null

                try {
                    val upstream = registry.adapterFor(cand.model.platform).chatStream(ctx, streamReq)
                    val ch = upstream.produceIn(attemptScope)
                    iteratorChannel = ch
                    // Pull first event before committing HTTP headers so pre-first-token 429/5xx fails over cleanly
                    val firstRes = ch.receiveCatching()
                    val firstEvent: UnifiedStreamEvent? = if (firstRes.isClosed) {
                        val cause = firstRes.exceptionOrNull()
                        if (cause != null) throw cause
                        null
                    } else {
                        firstRes.getOrThrow()
                    }
                    return StreamOpenAttempt.Connected(cand, ch, attemptJob, firstEvent, estTokens, attemptStart)
                } catch (e: CancellationException) {
                    iteratorChannel?.cancel()
                    attemptJob.cancel()
                    throw e
                } catch (e: Exception) {
                    iteratorChannel?.cancel()
                    attemptJob.cancel()
                    val (st, msg) = recordAttemptFailure(cand, e)
                    lastStatus = st
                    lastError = msg
                }
            }

            val remaining = (deadline - clock()).coerceAtLeast(0L)
            val waitMs = selector.nextReconnectDelayMs(routeReq, curSnap, clock(), remaining)
            if (waitMs != null && waitMs in 1..remaining) {
                delayFn(waitMs)
                curSnap = dataSource.snapshot()
            } else {
                break
            }
        }
        return StreamOpenAttempt.Failed(lastStatus, "upstream_exhausted", lastError)
    }

    private fun buildContinuationRequest(original: UnifiedChatRequest, partialText: String): UnifiedChatRequest {
        if (partialText.isEmpty()) return original
        val appended = original.messages + listOf(
            com.freellmrouter.app.domain.model.ChatMessage(role = "assistant", content = partialText),
            com.freellmrouter.app.domain.model.ChatMessage(
                role = "user",
                content = "Continue smoothly from exactly where you stopped above without repeating previous text."
            )
        )
        return original.copy(messages = appended)
    }

    @OptIn(FlowPreview::class)
    suspend fun openChatStream(req: UnifiedChatRequest, meta: RequestMeta): StreamOpenOutcome {
        val snap = dataSource.snapshot()
        val comp = PromptCompressor.compress(req.messages, configuredCompression(snap.settings), meta.compressHeader)
        val compressedReq = req.copy(messages = comp.messages, stream = true)
        val useCache = shouldUseCache(snap.settings, meta.cacheHeader)
        val cacheKey = if (useCache) cache.cacheKey(compressedReq, comp.effectiveMode) else null

        if (cacheKey != null) {
            cache.getStream(cacheKey)?.let { hit ->
                val savedUsage = hit.events.filterIsInstance<UnifiedStreamEvent.Usage>().lastOrNull()?.usage
                val savedTok = (savedUsage?.totalTokens ?: 0) + comp.savedTokensEstimate
                dataSource.logRequest(
                    RequestLogEntry(
                        endpoint = meta.endpoint,
                        requestedModel = req.model,
                        routedVia = hit.routedVia,
                        statusCode = 200,
                        ttftMs = 0,
                        totalMs = 0,
                        promptTokens = 0,
                        completionTokens = 0,
                        savedTokens = savedTok,
                        cacheHit = true,
                        compressed = comp.savedTokensEstimate > 0
                    )
                )
                return StreamOpenOutcome.Ready(
                    StreamSession(
                        routedVia = hit.routedVia,
                        compressionHeader = comp.headerValue,
                        cacheHit = true,
                        events = flowOf(*hit.events.toTypedArray())
                    )
                )
            }
        }

        if (req.model.equals("fusion", ignoreCase = true)) {
            return when (val f = fusion.executeFusion(compressedReq.copy(stream = false), snap, meta)) {
                is ChatOutcome.Error -> StreamOpenOutcome.Error(f.statusCode, f.code, f.message)
                is ChatOutcome.Success -> {
                    val r = f.response
                    val events = buildList {
                        if (!r.content.isNullOrEmpty()) add(UnifiedStreamEvent.Delta(contentDelta = r.content, finishReason = r.finishReason))
                        add(UnifiedStreamEvent.Usage(r.usage))
                        add(UnifiedStreamEvent.Done)
                    }
                    StreamOpenOutcome.Ready(
                        StreamSession(
                            routedVia = "fusion/${r.routedPlatform.id}/${r.routedUpstreamModel}",
                            compressionHeader = comp.headerValue,
                            cacheHit = false,
                            events = flowOf(*events.toTypedArray())
                        )
                    )
                }
            }
        }

        val routeReq = RouteRequest(
            requestedModel = compressedReq.model,
            modality = Modality.CHAT,
            requiresVision = compressedReq.requiresVision(),
            hasTools = compressedReq.hasTools(),
            sessionKey = meta.sessionId,
            taskTypeHint = inferTaskType(compressedReq, meta.taskTypeHeader)
        )
        val waitBudgetMs = reconnectBudgetMs(snap)
        val initial = when (val opened = openStreamWithReconnect(routeReq, compressedReq, snap, waitBudgetMs)) {
            is StreamOpenAttempt.Failed -> {
                dataSource.logRequest(
                    RequestLogEntry(meta.endpoint, req.model, null, opened.statusCode, 0, 0, 0, 0, errorSummary = opened.message)
                )
                return StreamOpenOutcome.Error(opened.statusCode, opened.code, opened.message)
            }
            is StreamOpenAttempt.Connected -> opened
        }

        val initialRoutedVia = "${initial.cand.model.platform.id}/${initial.cand.model.upstreamModelId}"
        val initialTtft = (clock() - initial.attemptStart).coerceAtLeast(1)
        val outFlow = flow {
            var active = initial
            val recorded = mutableListOf<UnifiedStreamEvent>()
            val streamedText = StringBuilder()
            var streamedTools = false
            var lastUsage = TokenUsage()
            var currentSegmentUsage = TokenUsage()

            try {
                suspend fun emitTracked(ev: UnifiedStreamEvent) {
                    if (ev is UnifiedStreamEvent.Delta) {
                        ev.contentDelta?.let { streamedText.append(it) }
                        if (ev.toolCallDeltas.isNotEmpty()) streamedTools = true
                    }
                    if (ev is UnifiedStreamEvent.Usage) {
                        currentSegmentUsage = ev.usage
                        lastUsage = TokenUsage(
                            promptTokens = lastUsage.promptTokens + ev.usage.promptTokens,
                            completionTokens = lastUsage.completionTokens + ev.usage.completionTokens
                        )
                        return
                    }
                    if (ev is UnifiedStreamEvent.Done) return
                    recorded += ev
                    emit(ev)
                }

                if (active.firstEvent != null) emitTracked(active.firstEvent!!)

                while (true) {
                    val res = active.ch.receiveCatching()
                    if (res.isClosed) {
                        val cause = res.exceptionOrNull()
                        if (cause == null) break
                        if (cause is CancellationException) throw cause

                        val (failStatus, failMsg) = recordAttemptFailure(active.cand, cause)
                        active.ch.cancel()
                        active.attemptJob.cancel()

                        // Seamlessly switch or wait up to waitBudgetMs to recover mid-stream when safe
                        val recovery = if (!streamedTools) {
                            val contReq = buildContinuationRequest(compressedReq, streamedText.toString())
                            openStreamWithReconnect(routeReq, contReq, dataSource.snapshot(), waitBudgetMs)
                        } else {
                            StreamOpenAttempt.Failed(failStatus, "stream_interrupted", failMsg)
                        }

                        when (recovery) {
                            is StreamOpenAttempt.Connected -> {
                                active = recovery
                                currentSegmentUsage = TokenUsage()
                                if (active.firstEvent != null) emitTracked(active.firstEvent!!)
                                continue
                            }
                            is StreamOpenAttempt.Failed -> {
                                dataSource.logRequest(
                                    RequestLogEntry(meta.endpoint, req.model, "${active.cand.model.platform.id}/${active.cand.model.upstreamModelId}", recovery.statusCode, initialTtft, (clock() - active.attemptStart).coerceAtLeast(1), lastUsage.promptTokens, lastUsage.completionTokens, comp.savedTokensEstimate, false, comp.savedTokensEstimate > 0, recovery.message)
                                )
                                emit(UnifiedStreamEvent.Error(recovery.statusCode, recovery.message))
                                return@flow
                            }
                        }
                    }
                    emitTracked(res.getOrThrow())
                }

                if (lastUsage.totalTokens == 0) {
                    val estOut = (streamedText.length / 4).coerceAtLeast(1)
                    lastUsage = TokenUsage(active.estTokens, estOut)
                }
                val finalUsageEvent = UnifiedStreamEvent.Usage(lastUsage)
                recorded += finalUsageEvent
                emit(finalUsageEvent)
                recorded += UnifiedStreamEvent.Done
                emit(UnifiedStreamEvent.Done)

                val totalMs = (clock() - active.attemptStart).coerceAtLeast(1)
                val routedVia = "${active.cand.model.platform.id}/${active.cand.model.upstreamModelId}"
                cooldowns.recordSuccess(active.cand.key.id, active.cand.model.id, initialTtft, totalMs)
                val extraPrompt = (currentSegmentUsage.promptTokens - active.estTokens).coerceAtLeast(0)
                ledger.recordTokensOnly(active.cand.key.id, active.cand.model, extraPrompt, currentSegmentUsage.completionTokens)
                meta.sessionId?.let { sticky.pin(it, active.cand.model.id) }
                if (cacheKey != null) cache.putStream(cacheKey, routedVia, recorded)
                dataSource.logRequest(
                    RequestLogEntry(meta.endpoint, req.model, routedVia, 200, initialTtft, totalMs, lastUsage.promptTokens, lastUsage.completionTokens, comp.savedTokensEstimate, false, comp.savedTokensEstimate > 0)
                )
            } finally {
                active.ch.cancel()
                active.attemptJob.cancel()
            }
        }
        return StreamOpenOutcome.Ready(StreamSession(initialRoutedVia, comp.headerValue, false, outFlow))
    }

    suspend fun executeEmbedding(model: String, inputs: List<String>, inputType: String?): MediaOutcome<EmbeddingResult> {
        val start = System.currentTimeMillis()
        val snap = dataSource.snapshot()
        val sel = selector.selectCandidates(RouteRequest(requestedModel = model, modality = Modality.EMBEDDING), snap)
        val candidates = when (sel) {
            is SelectionResult.Error -> {
                dataSource.logRequest(RequestLogEntry("/v1/embeddings", model, null, sel.statusCode, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = sel.message))
                return MediaOutcome.Error(sel.statusCode, sel.code, sel.message)
            }
            is SelectionResult.Success -> sel.candidates
        }
        for (cand in candidates) {
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, 10, 0)) continue
            try {
                val res = media.embed(buildContext(cand), inputs, inputType)
                val via = "${cand.model.platform.id}/${cand.model.upstreamModelId}"
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1)
                cooldowns.recordSuccess(cand.key.id, cand.model.id, elapsed, elapsed)
                ledger.recordTokensOnly(cand.key.id, cand.model, res.usage.promptTokens, 0)
                dataSource.logRequest(RequestLogEntry("/v1/embeddings", model, via, 200, elapsed, elapsed, res.usage.promptTokens, 0))
                return MediaOutcome.Success(res, via)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec, e.dailyQuotaExhausted)
            } catch (_: Exception) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }
        dataSource.logRequest(RequestLogEntry("/v1/embeddings", model, null, 503, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = "All embedding candidates failed"))
        return MediaOutcome.Error(503, "embedding_failed", "All embedding candidates failed.")
    }

    suspend fun executeImage(model: String, prompt: String, responseFormat: String, size: String?): MediaOutcome<ImageResult> {
        val start = System.currentTimeMillis()
        val snap = dataSource.snapshot()
        val sel = selector.selectCandidates(RouteRequest(requestedModel = model, modality = Modality.IMAGE), snap)
        val candidates = when (sel) {
            is SelectionResult.Error -> {
                dataSource.logRequest(RequestLogEntry("/v1/images/generations", model, null, sel.statusCode, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = sel.message))
                return MediaOutcome.Error(sel.statusCode, sel.code, sel.message)
            }
            is SelectionResult.Success -> sel.candidates
        }
        for (cand in candidates) {
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, 10, 0)) continue
            try {
                val res = media.generateImage(buildContext(cand), prompt, responseFormat, size)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1)
                cooldowns.recordSuccess(cand.key.id, cand.model.id, elapsed, elapsed)
                dataSource.logRequest(RequestLogEntry("/v1/images/generations", model, res.routedVia, 200, elapsed, elapsed, 0, 0))
                return MediaOutcome.Success(res, res.routedVia)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec)
            } catch (_: Exception) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }
        dataSource.logRequest(RequestLogEntry("/v1/images/generations", model, null, 503, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = "All image candidates failed"))
        return MediaOutcome.Error(503, "image_failed", "All image generation candidates failed.")
    }

    suspend fun executeSpeech(model: String, text: String, voice: String?, format: String): MediaOutcome<AudioResult> {
        val start = System.currentTimeMillis()
        val snap = dataSource.snapshot()
        val sel = selector.selectCandidates(RouteRequest(requestedModel = model, modality = Modality.TTS), snap)
        val candidates = (sel as? SelectionResult.Success)?.candidates.orEmpty()
        for (cand in candidates) {
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, 10, 0)) continue
            try {
                val res = media.speech(buildContext(cand), text, voice, format)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1)
                cooldowns.recordSuccess(cand.key.id, cand.model.id, elapsed, elapsed)
                dataSource.logRequest(RequestLogEntry("/v1/audio/speech", model, res.routedVia, 200, elapsed, elapsed, 0, 0))
                return MediaOutcome.Success(res, res.routedVia)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec)
            } catch (_: Exception) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }
        if (snap.settings["local_tts_fallback"] == "true" && localTts != null) {
            try {
                val localRes = localTts.synthesizeWav(text)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1)
                dataSource.logRequest(RequestLogEntry("/v1/audio/speech", model, localRes.routedVia, 200, elapsed, elapsed, 0, 0))
                return MediaOutcome.Success(localRes, localRes.routedVia)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
        val errCode = (sel as? SelectionResult.Error)?.statusCode ?: 503
        val errMsg = (sel as? SelectionResult.Error)?.message ?: "All TTS candidates failed."
        dataSource.logRequest(RequestLogEntry("/v1/audio/speech", model, null, errCode, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = errMsg))
        return MediaOutcome.Error(errCode, "tts_failed", errMsg)
    }

    suspend fun executeTranscription(model: String, bytes: ByteArray, fileName: String, mimeType: String): MediaOutcome<TranscriptionResult> {
        val start = System.currentTimeMillis()
        val snap = dataSource.snapshot()
        val sel = selector.selectCandidates(RouteRequest(requestedModel = model, modality = Modality.STT), snap)
        val candidates = when (sel) {
            is SelectionResult.Error -> {
                dataSource.logRequest(RequestLogEntry("/v1/audio/transcriptions", model, null, sel.statusCode, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = sel.message))
                return MediaOutcome.Error(sel.statusCode, sel.code, sel.message)
            }
            is SelectionResult.Success -> sel.candidates
        }
        for (cand in candidates) {
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, 10, 0)) continue
            try {
                val res = media.transcribe(buildContext(cand), bytes, fileName, mimeType)
                val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1)
                cooldowns.recordSuccess(cand.key.id, cand.model.id, elapsed, elapsed)
                dataSource.logRequest(RequestLogEntry("/v1/audio/transcriptions", model, res.routedVia, 200, elapsed, elapsed, 0, 0))
                return MediaOutcome.Success(res, res.routedVia)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec)
            } catch (_: Exception) {
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }
        dataSource.logRequest(RequestLogEntry("/v1/audio/transcriptions", model, null, 503, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = "All STT candidates failed"))
        return MediaOutcome.Error(503, "stt_failed", "All transcription candidates failed.")
    }

    private fun buildContext(cand: RouteCandidate): ProviderCallContext {
        val rawKey = dataSource.decryptKey(cand.key)
        return ProviderCallContext(
            platform = cand.model.platform,
            apiKey = rawKey,
            upstreamModelId = cand.model.upstreamModelId,
            canonicalModelId = cand.model.id,
            baseUrlOverride = cand.key.baseUrl,
            keyId = cand.key.id
        )
    }

    companion object {
        const val DEFAULT_RECONNECT_WAIT_MS = 90_000L
    }
}
