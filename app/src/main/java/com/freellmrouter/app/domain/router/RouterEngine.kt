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
    private val localTts: LocalTtsSynthesizer? = null
) {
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
        val selection = selector.selectCandidates(routeReq, snap)
        val candidates = when (selection) {
            is SelectionResult.Error -> {
                dataSource.logRequest(
                    RequestLogEntry(meta.endpoint, req.model, null, selection.statusCode, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = selection.message)
                )
                return ChatOutcome.Error(selection.statusCode, selection.code, selection.message)
            }
            is SelectionResult.Success -> selection.candidates
        }

        var lastStatus = 503
        var lastError = "All candidate models failed."
        for (cand in candidates) {
            val estTokens = (compressedReq.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, estTokens, 0)) continue

            val ctx = buildContext(cand)
            val attemptStart = System.currentTimeMillis()
            try {
                val rawResp = registry.adapterFor(cand.model.platform).chat(ctx, compressedReq)
                val elapsed = System.currentTimeMillis() - attemptStart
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
            } catch (e: ProviderHttpException) {
                lastStatus = if (e.statusCode == 401 || e.statusCode == 403) 502 else e.statusCode
                lastError = "Upstream ${cand.model.platform.id} HTTP ${e.statusCode}"
                ledger.syncFromHeaders(cand.key.id, cand.model, e.responseHeaders)
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec, e.dailyQuotaExhausted)
            } catch (e: Exception) {
                lastStatus = 502
                lastError = "${cand.model.platform.id}: ${e.message ?: "error"}"
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }

        dataSource.logRequest(
            RequestLogEntry(meta.endpoint, req.model, null, lastStatus, 0, System.currentTimeMillis() - start, 0, 0, errorSummary = lastError)
        )
        return ChatOutcome.Error(lastStatus, "upstream_exhausted", lastError)
    }

    fun streamChat(req: UnifiedChatRequest, meta: RequestMeta): Flow<UnifiedStreamEvent> = flow {
        when (val open = openChatStream(req, meta)) {
            is StreamOpenOutcome.Error -> emit(UnifiedStreamEvent.Error(open.statusCode, open.message))
            is StreamOpenOutcome.Ready -> emitAll(open.session.events)
        }
    }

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
        val candidates = when (val selection = selector.selectCandidates(routeReq, snap)) {
            is SelectionResult.Error -> return StreamOpenOutcome.Error(selection.statusCode, selection.code, selection.message)
            is SelectionResult.Success -> selection.candidates
        }

        var lastStatus = 503
        var lastError = "All candidate models failed."

        @OptIn(FlowPreview::class)
        for (cand in candidates) {
            val estTokens = (compressedReq.messages.sumOf { it.textContent().length } / 4).coerceAtLeast(1)
            if (!ledger.reserveAndRecord(cand.key.id, cand.model, estTokens, 0)) continue

            val ctx = buildContext(cand)
            val attemptStart = System.currentTimeMillis()
            // Standalone SupervisorJob prevents withContext callers from hanging on return while keeping cancellation atomic via finally
            val attemptJob = SupervisorJob()
            val attemptScope = CoroutineScope(Dispatchers.IO + attemptJob)
            var iteratorChannel: kotlinx.coroutines.channels.ReceiveChannel<UnifiedStreamEvent>? = null

            try {
                val upstream = registry.adapterFor(cand.model.platform).chatStream(ctx, compressedReq)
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
                val routedVia = "${cand.model.platform.id}/${cand.model.upstreamModelId}"
                val ttft = (System.currentTimeMillis() - attemptStart).coerceAtLeast(1)
                val outFlow = flow {
                    val recorded = mutableListOf<UnifiedStreamEvent>()
                    var usage = TokenUsage()
                    try {
                        suspend fun emitRecorded(ev: UnifiedStreamEvent) {
                            recorded += ev
                            if (ev is UnifiedStreamEvent.Usage) usage = ev.usage
                            emit(ev)
                        }
                        if (firstEvent != null) emitRecorded(firstEvent)
                        while (true) {
                            val res = ch.receiveCatching()
                            if (res.isClosed) {
                                val cause = res.exceptionOrNull()
                                if (cause != null) {
                                    if (cause is CancellationException) throw cause
                                    val status = (cause as? ProviderHttpException)?.statusCode ?: 502
                                    cooldowns.recordFailure(cand.key.id, cand.model.id, status)
                                    emit(UnifiedStreamEvent.Error(status, cause.message ?: "Stream interrupted"))
                                    return@flow
                                }
                                break
                            }
                            val ev = res.getOrThrow()
                            if (ev is UnifiedStreamEvent.Done) continue
                            emitRecorded(ev)
                        }
                        if (usage.totalTokens == 0) {
                            val estOut = recorded.filterIsInstance<UnifiedStreamEvent.Delta>()
                                .sumOf { it.contentDelta?.length ?: 0 } / 4
                            usage = TokenUsage(estTokens, estOut.coerceAtLeast(1))
                        }
                        if (recorded.none { it is UnifiedStreamEvent.Usage }) {
                            emitRecorded(UnifiedStreamEvent.Usage(usage))
                        }
                        emitRecorded(UnifiedStreamEvent.Done)
                        val totalMs = (System.currentTimeMillis() - attemptStart).coerceAtLeast(1)
                        cooldowns.recordSuccess(cand.key.id, cand.model.id, ttft, totalMs)
                        ledger.recordTokensOnly(cand.key.id, cand.model, (usage.promptTokens - estTokens).coerceAtLeast(0), usage.completionTokens)
                        meta.sessionId?.let { sticky.pin(it, cand.model.id) }
                        if (cacheKey != null) cache.putStream(cacheKey, routedVia, recorded)
                        dataSource.logRequest(
                            RequestLogEntry(meta.endpoint, req.model, routedVia, 200, ttft, totalMs, usage.promptTokens, usage.completionTokens, comp.savedTokensEstimate, false, comp.savedTokensEstimate > 0)
                        )
                    } finally {
                        ch.cancel()
                        attemptJob.cancel()
                    }
                }
                return StreamOpenOutcome.Ready(StreamSession(routedVia, comp.headerValue, false, outFlow))
            } catch (e: CancellationException) {
                iteratorChannel?.cancel()
                attemptJob.cancel()
                throw e
            } catch (e: ProviderHttpException) {
                iteratorChannel?.cancel()
                attemptJob.cancel()
                lastStatus = if (e.statusCode == 401 || e.statusCode == 403) 502 else e.statusCode
                lastError = "Upstream ${cand.model.platform.id} HTTP ${e.statusCode}"
                ledger.syncFromHeaders(cand.key.id, cand.model, e.responseHeaders)
                cooldowns.recordFailure(cand.key.id, cand.model.id, e.statusCode, e.retryAfterSec, e.dailyQuotaExhausted)
            } catch (e: Exception) {
                iteratorChannel?.cancel()
                attemptJob.cancel()
                lastStatus = 502
                lastError = "${cand.model.platform.id}: ${e.message ?: "error"}"
                cooldowns.recordFailure(cand.key.id, cand.model.id, 502)
            }
        }
        return StreamOpenOutcome.Error(lastStatus, "upstream_exhausted", lastError)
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
}
