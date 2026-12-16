package com.freellmrouter.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.freellmrouter.app.data.catalog.CatalogLoader
import com.freellmrouter.app.data.crypto.EnvKeyImporter
import com.freellmrouter.app.data.crypto.ParsedEnvKey
import com.freellmrouter.app.data.db.AnalyticsSummary
import com.freellmrouter.app.data.db.ConversationRow
import com.freellmrouter.app.data.db.ProfileSummary
import com.freellmrouter.app.data.db.RequestLogRow
import com.freellmrouter.app.data.db.RouterRepository
import com.freellmrouter.app.data.db.ServerTokenInfo
import com.freellmrouter.app.data.db.StoredChatMessage
import com.freellmrouter.app.data.provider.KeyValidationStatus
import com.freellmrouter.app.data.provider.ProviderCallContext
import com.freellmrouter.app.domain.model.CatalogModel
import com.freellmrouter.app.domain.model.ChatMessage
import com.freellmrouter.app.domain.model.ContentPart
import com.freellmrouter.app.domain.model.ExecutionStatus
import com.freellmrouter.app.domain.model.KeyRecord
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.ModelQuotaInfo
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.domain.model.TotalQuotaSummary
import com.freellmrouter.app.domain.model.UnifiedChatRequest
import com.freellmrouter.app.domain.model.UnifiedStreamEvent
import com.freellmrouter.app.domain.router.RequestMeta
import com.freellmrouter.app.domain.router.StreamOpenOutcome
import com.freellmrouter.app.service.FreeLlmAppContainer
import com.freellmrouter.app.service.GatewayService
import com.freellmrouter.app.service.ServerState
import com.freellmrouter.app.ui.components.PortValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

enum class AppTab(val label: String) {
    SERVER("Server"),
    MODELS("Models"),
    KEYS("Keys"),
    PLAYGROUND("Chat"),
    ANALYTICS("Analytics")
}

data class UiState(
    val serverState: ServerState = ServerState.Stopped,
    val lanMode: Boolean = false,
    val port: Int = 3001,
    val keepAwake: Boolean = true,
    val lanIp: String? = null,
    val tokens: List<ServerTokenInfo> = emptyList(),
    val models: List<CatalogModel> = emptyList(),
    val modelStatuses: Map<String, ExecutionStatus> = emptyMap(),
    val modelQuotas: Map<String, ModelQuotaInfo> = emptyMap(),
    val totalQuota: TotalQuotaSummary = TotalQuotaSummary(),
    val profiles: List<ProfileSummary> = emptyList(),
    val activeProfile: String = "default",
    val routingStrategy: String = "balanced",
    val aliases: Map<String, String> = emptyMap(),
    val keys: List<KeyRecord> = emptyList(),
    val logs: List<RequestLogRow> = emptyList(),
    val analyticsWindowMs: Long = 24 * 60 * 60 * 1000L,
    val analytics: AnalyticsSummary = AnalyticsSummary(0, 0, 0, 0, 0, 0, 0, emptyMap()),
    val conversations: List<ConversationRow> = emptyList(),
    val activeConversationId: String? = null,
    val chatMessages: List<StoredChatMessage> = emptyList(),
    val streamingBuffer: String = "",
    val isStreaming: Boolean = false,
    val selectedChatModel: String = "auto",
    val compressionMode: String = "off",
    val cacheEnabled: Boolean = false,
    val readyModelsOnly: Boolean = false,
    val localTtsFallback: Boolean = true,
    val fusionPanelSize: Int = 3,
    val fusionJudgeBudgetMs: Long = 90_000L,
    val reconnectWaitSec: Int = 90,
    val themeMode: String = "system",
    val quickStartDismissed: Boolean = false,
    val envPreview: List<ParsedEnvKey> = emptyList(),
    val exportedBackupBlob: String? = null,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val components = FreeLlmAppContainer.get(application)
    private val repo = components.repository
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui
    private var streamJob: Job? = null

    init {
        viewModelScope.launch {
            GatewayService.state.collect { st ->
                _ui.update { it.copy(serverState = st, lanIp = GatewayService.findLanIpv4()) }
                refreshLogsAndAnalytics()
            }
        }
        refreshAll()
    }

    fun refreshAll() {
        viewModelScope.launch(Dispatchers.IO) {
            val snap = repo.snapshot()
            val statuses = snap.models.associate { it.id to components.selector.executionStatus(it, snap) }
            val quotaBoard = components.selector.summarizeQuotas(snap)
            val tokens = repo.listServerTokens()
            val profiles = repo.listProfiles()
            val convos = repo.listConversations()
            val activeConvo = _ui.value.activeConversationId
                ?.takeIf { id -> convos.any { it.id == id } }
                ?: convos.firstOrNull()?.id
            val msgs = activeConvo?.let { repo.listMessages(it) }.orEmpty()
            val winMs = _ui.value.analyticsWindowMs
            val summary = repo.analyticsSummary(winMs)
            val logs = repo.recentLogs(80)
            val host = snap.settings["server_host"] ?: "127.0.0.1"
            val port = snap.settings["server_port"]?.toIntOrNull() ?: 3001
            _ui.update {
                it.copy(
                    lanMode = host == "0.0.0.0",
                    port = port,
                    lanIp = GatewayService.findLanIpv4(),
                    tokens = tokens,
                    models = snap.models,
                    modelStatuses = statuses,
                    modelQuotas = quotaBoard.perModel,
                    totalQuota = quotaBoard.total,
                    profiles = profiles,
                    activeProfile = snap.activeProfile,
                    routingStrategy = snap.settings["routing_strategy"] ?: "balanced",
                    aliases = snap.aliases,
                    keys = snap.keys,
                    logs = logs,
                    analytics = summary,
                    conversations = convos,
                    activeConversationId = activeConvo,
                    chatMessages = msgs,
                    compressionMode = snap.settings["compression_mode"] ?: "off",
                    cacheEnabled = snap.settings["cache_enabled"] == "true",
                    readyModelsOnly = snap.settings["ready_models_only"] == "true",
                    localTtsFallback = snap.settings["local_tts_fallback"] != "false",
                    fusionPanelSize = snap.settings["fusion_panel_size"]?.toIntOrNull() ?: 3,
                    fusionJudgeBudgetMs = snap.settings["fusion_judge_budget_ms"]?.toLongOrNull() ?: 90_000L,
                    reconnectWaitSec = snap.settings["reconnect_wait_sec"]?.toIntOrNull() ?: 90,
                    themeMode = snap.settings["theme_mode"] ?: "system",
                    quickStartDismissed = snap.settings["guide_quick_start_dismissed"] == "true"
                )
            }
        }
    }

    private fun refreshLogsAndAnalytics() {
        viewModelScope.launch(Dispatchers.IO) {
            val logs = repo.recentLogs(80)
            val summary = repo.analyticsSummary(_ui.value.analyticsWindowMs)
            _ui.update { it.copy(logs = logs, analytics = summary) }
        }
    }

    fun clearBanner() = _ui.update { it.copy(bannerMessage = null, bannerIsError = false) }

    private fun showBanner(msg: String, isError: Boolean = false) =
        _ui.update { it.copy(bannerMessage = msg, bannerIsError = isError) }

    // ---- Server Controls ----
    fun setLanMode(enabled: Boolean) {
        val host = if (enabled) "0.0.0.0" else "127.0.0.1"
        _ui.update { it.copy(lanMode = enabled, lanIp = GatewayService.findLanIpv4()) }
        viewModelScope.launch(Dispatchers.IO) { repo.setSetting("server_host", host) }
    }

    fun setPort(portText: String) {
        val parsed = PortValidator.parseValidPort(portText) ?: return
        _ui.update { it.copy(port = parsed) }
        viewModelScope.launch(Dispatchers.IO) { repo.setSetting("server_port", parsed.toString()) }
    }

    fun setKeepAwake(enabled: Boolean) = _ui.update { it.copy(keepAwake = enabled) }

    fun startServer() {
        val st = _ui.value
        val host = if (st.lanMode) "0.0.0.0" else "127.0.0.1"
        GatewayService.start(getApplication(), host, st.port, st.keepAwake)
    }

    fun stopServer() = GatewayService.stop(getApplication())

    fun createToken(label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.createServerToken(label)
            refreshAll()
            showBanner("Created new unified API token")
        }
    }

    fun revokeToken(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.revokeServerToken(id)
            refreshAll()
            showBanner("Revoked token")
        }
    }

    // ---- Models & Router ----
    fun setRoutingStrategy(strategy: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("routing_strategy", strategy)
            refreshAll()
        }
    }

    fun setActiveProfile(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setActiveProfile(name)
            refreshAll()
        }
    }

    fun toggleModelEnabled(modelId: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setModelEnabled(modelId, enabled)
            refreshAll()
        }
    }

    fun moveProfileModel(profileName: String, index: Int, delta: Int) {
        val prof = _ui.value.profiles.firstOrNull { it.name == profileName } ?: return
        val list = prof.modelIds.toMutableList()
        val target = index + delta
        if (index !in list.indices || target !in list.indices) return
        val item = list.removeAt(index)
        list.add(target, item)
        viewModelScope.launch(Dispatchers.IO) {
            repo.createOrUpdateProfileChain(prof.name, prof.displayName, list)
            refreshAll()
        }
    }

    fun createProfile(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val chatIds = _ui.value.models.filter { it.enabled }.map { it.id }
            repo.createOrUpdateProfileChain(name, name, chatIds)
            refreshAll()
            showBanner("Created fallback profile '$name'")
        }
    }

    fun setAlias(pattern: String, target: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setAlias(pattern, target)
            refreshAll()
        }
    }

    fun syncModelsFromKey(key: KeyRecord) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val rawKey = repo.decryptKey(key)
                val ctx = ProviderCallContext(key.platform, rawKey, "", "", key.baseUrl, keyId = key.id)
                val ids = components.registry.adapterFor(key.platform).fetchModels(ctx)
                val jsonPayload = """{"data":[${ids.joinToString(",") { "{\"id\":\"${it.replace("\"", "")}\"}" }}]}"""
                val parsed = CatalogLoader.parseOpenAiModelsList(key.platform, jsonPayload)
                repo.upsertModels(parsed)
                refreshAll()
                showBanner("Synced ${parsed.size} models from ${key.platform.displayName}")
            } catch (e: Exception) {
                showBanner("Sync failed: ${e.message}", isError = true)
            }
        }
    }

    fun importCatalogJson(jsonText: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val models = runCatching { CatalogLoader.parseAppCatalog(jsonText) }
                    .getOrElse { CatalogLoader.parseOpenAiModelsList(Platform.CUSTOM, jsonText) }
                repo.upsertModels(models)
                refreshAll()
                showBanner("Imported ${models.size} catalog models")
            } catch (e: Exception) {
                showBanner("Import failed: ${e.message}", isError = true)
            }
        }
    }

    // ---- Keys Vault ----
    fun addKey(platform: Platform, label: String, rawApiKey: String, customBaseUrl: String?, customModelId: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val insertedId = repo.addKey(platform, label, rawApiKey, customBaseUrl)
                var syncedCount = 0
                if (platform == Platform.CUSTOM && !customModelId.isNullOrBlank()) {
                    val m = CatalogModel(
                        id = "custom/${customModelId.trim()}",
                        platform = Platform.CUSTOM,
                        upstreamModelId = customModelId.trim(),
                        displayName = "${customModelId.trim()} (Custom)",
                        supportsTools = true,
                        isKeyless = rawApiKey.isBlank()
                    )
                    repo.upsertModels(listOf(m))
                } else if (platform != Platform.CUSTOM && rawApiKey.isNotBlank() && repo.snapshot().models.none { it.platform == platform }) {
                    val key = repo.listKeys().firstOrNull { it.id == insertedId }
                    if (key != null) {
                        runCatching {
                            val raw = repo.decryptKey(key)
                            val ctx = ProviderCallContext(platform, raw, "", "", key.baseUrl, keyId = key.id)
                            val ids = components.registry.adapterFor(platform).fetchModels(ctx)
                            val jsonPayload = """{"data":[${ids.joinToString(",") { "{\"id\":\"${it.replace("\"", "")}\"}" }}]}"""
                            val parsed = CatalogLoader.parseOpenAiModelsList(platform, jsonPayload)
                            if (parsed.isNotEmpty()) {
                                repo.upsertModels(parsed)
                                syncedCount = parsed.size
                            }
                        }
                    }
                }
                refreshAll()
                val suffix = if (syncedCount > 0) " (synced $syncedCount models)" else ""
                showBanner("Saved ${platform.displayName} key$suffix")
            } catch (e: Exception) {
                showBanner(e.message ?: "Invalid key", isError = true)
            }
        }
    }

    fun toggleKey(keyId: Long, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setKeyEnabled(keyId, enabled)
            refreshAll()
        }
    }

    fun deleteKey(keyId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteKey(keyId)
            refreshAll()
        }
    }

    fun testKey(key: KeyRecord) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val raw = repo.decryptKey(key)
                val ctx = ProviderCallContext(key.platform, raw, "", "", key.baseUrl, keyId = key.id)
                when (val result = components.registry.adapterFor(key.platform).validateKey(ctx)) {
                    is KeyValidationStatus.Valid -> {
                        if (key.platform == Platform.ZHIPU && !result.resolvedBaseUrl.isNullOrBlank() && key.baseUrl.isNullOrBlank()) {
                            repo.updateKeyBaseUrl(key.id, result.resolvedBaseUrl)
                        }
                        repo.updateKeyHealth(key.id, KeyStatus.HEALTHY, null)
                        showBanner("${key.label}: healthy")
                    }
                    is KeyValidationStatus.Invalid -> {
                        repo.updateKeyHealth(key.id, KeyStatus.INVALID, result.reason)
                        showBanner("${key.label}: invalid (${result.statusCode})", isError = true)
                    }
                    is KeyValidationStatus.RateLimited -> {
                        repo.updateKeyHealth(key.id, KeyStatus.RATE_LIMITED, result.reason)
                        showBanner("${key.label}: rate-limited", isError = true)
                    }
                    is KeyValidationStatus.Inconclusive -> {
                        showBanner("${key.label}: inconclusive — ${result.reason}", isError = true)
                    }
                }
            } catch (e: Exception) {
                repo.updateKeyHealth(key.id, KeyStatus.INVALID, e.message)
                showBanner("${key.label}: test failed — ${e.message}", isError = true)
            }
            refreshAll()
        }
    }

    fun previewEnvPaste(rawText: String) {
        val hints = _ui.value.keys.map { it.keyHint }.toSet()
        _ui.update { it.copy(envPreview = EnvKeyImporter.preview(rawText, hints)) }
    }

    fun commitEnvKeys(selected: List<Pair<ParsedEnvKey, Platform>>) {
        viewModelScope.launch(Dispatchers.IO) {
            var count = 0
            selected.forEach { (parsed, plat) ->
                if (parsed.validationError == null) {
                    runCatching {
                        repo.addKey(plat, parsed.keyName, parsed.keyValue)
                        count++
                    }
                }
            }
            _ui.update { it.copy(envPreview = emptyList()) }
            refreshAll()
            showBanner("Imported $count key(s)")
        }
    }

    fun exportVault(passphrase: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val blob = repo.exportEncryptedBackup(passphrase)
                _ui.update { it.copy(exportedBackupBlob = blob) }
            } catch (e: Exception) {
                showBanner(e.message ?: "Export failed", isError = true)
            }
        }
    }

    fun clearExportedBlob() = _ui.update { it.copy(exportedBackupBlob = null) }

    fun importVault(passphrase: String, blob: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val n = repo.importEncryptedBackup(passphrase, blob)
                refreshAll()
                showBanner("Restored $n key(s) from encrypted backup")
            } catch (e: Exception) {
                showBanner("Restore failed: wrong passphrase or corrupt backup", isError = true)
            }
        }
    }

    // ---- Playground ----
    fun selectChatModel(modelId: String) = _ui.update { it.copy(selectedChatModel = modelId) }

    fun newConversation() {
        _ui.update { it.copy(activeConversationId = null, chatMessages = emptyList(), streamingBuffer = "") }
    }

    fun selectConversation(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val msgs = repo.listMessages(id)
            _ui.update { it.copy(activeConversationId = id, chatMessages = msgs) }
        }
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteConversation(id)
            if (_ui.value.activeConversationId == id) {
                _ui.update { it.copy(activeConversationId = null, chatMessages = emptyList()) }
            }
            refreshAll()
        }
    }

    fun sendChatMessage(
        prompt: String,
        imageDataUrl: String? = null,
        attachedTextLabel: String? = null,
        attachedTextBody: String? = null
    ) {
        if (prompt.isBlank() && imageDataUrl == null && attachedTextBody == null) return
        val fullPrompt = buildString {
            append(prompt.trim())
            if (!attachedTextBody.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("```${attachedTextLabel ?: "text"}\n$attachedTextBody\n```")
            }
        }
        streamJob?.cancel()
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            val convoId = _ui.value.activeConversationId ?: UUID.randomUUID().toString()
            val modelId = _ui.value.selectedChatModel
            repo.ensureConversation(convoId, fullPrompt.take(40).ifBlank { "Image chat" }, modelId)
            repo.appendMessage(StoredChatMessage(conversationId = convoId, role = "user", content = fullPrompt, imageBase64 = imageDataUrl))
            val history = repo.listMessages(convoId)
            _ui.update { it.copy(activeConversationId = convoId, chatMessages = history, isStreaming = true, streamingBuffer = "") }
            runStreamingTurn(convoId, modelId, history)
        }
    }

    fun editAndResend(message: StoredChatMessage, newText: String) {
        val convoId = _ui.value.activeConversationId ?: return
        streamJob?.cancel()
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            repo.deleteMessagesFrom(convoId, message.id)
            repo.appendMessage(StoredChatMessage(conversationId = convoId, role = "user", content = newText, imageBase64 = message.imageBase64))
            val history = repo.listMessages(convoId)
            _ui.update { it.copy(chatMessages = history, isStreaming = true, streamingBuffer = "") }
            runStreamingTurn(convoId, _ui.value.selectedChatModel, history)
        }
    }

    fun regenerateLast() {
        val convoId = _ui.value.activeConversationId ?: return
        val msgs = _ui.value.chatMessages
        val lastAssistant = msgs.lastOrNull { it.role == "assistant" } ?: return
        streamJob?.cancel()
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            repo.deleteMessagesFrom(convoId, lastAssistant.id)
            val history = repo.listMessages(convoId)
            _ui.update { it.copy(chatMessages = history, isStreaming = true, streamingBuffer = "") }
            runStreamingTurn(convoId, _ui.value.selectedChatModel, history)
        }
    }

    fun stopStreaming() {
        streamJob?.cancel()
        _ui.update { it.copy(isStreaming = false) }
    }

    private suspend fun runStreamingTurn(convoId: String, modelId: String, history: List<StoredChatMessage>) {
        val reqMsgs = history.map { m ->
            if (!m.imageBase64.isNullOrBlank()) {
                ChatMessage(
                    role = m.role,
                    parts = listOf(ContentPart.TextPart(m.content), ContentPart.ImageUrlPart(m.imageBase64))
                )
            } else {
                ChatMessage(role = m.role, content = m.content)
            }
        }
        val req = UnifiedChatRequest(model = modelId, messages = reqMsgs, stream = true)
        val start = System.currentTimeMillis()
        when (val open = components.engine.openChatStream(req, RequestMeta(endpoint = "/playground", sessionId = convoId))) {
            is StreamOpenOutcome.Error -> {
                _ui.update { it.copy(isStreaming = false, streamingBuffer = "") }
                showBanner(open.message, isError = true)
            }
            is StreamOpenOutcome.Ready -> {
                val sb = StringBuilder()
                var hadStreamError = false
                open.session.events.collect { ev ->
                    when (ev) {
                        is UnifiedStreamEvent.Delta -> {
                            ev.contentDelta?.let {
                                sb.append(it)
                                _ui.update { st -> st.copy(streamingBuffer = sb.toString()) }
                            }
                        }
                        is UnifiedStreamEvent.Error -> {
                            hadStreamError = true
                            showBanner(ev.message, isError = true)
                        }
                        else -> {}
                    }
                }
                val elapsed = System.currentTimeMillis() - start
                val finalText = sb.toString().ifBlank { "(empty response)" }
                if (finalText == "(empty response)") {
                    hadStreamError = true
                }
                repo.appendMessage(
                    StoredChatMessage(
                        conversationId = convoId,
                        role = "assistant",
                        content = finalText,
                        routedVia = open.session.routedVia,
                        latencyMs = elapsed
                    )
                )
                val isAutoMode = modelId == "auto" || modelId.lowercase().startsWith("auto:") || modelId.equals("fusion", ignoreCase = true)
                val selectedObj = _ui.value.models.firstOrNull { it.id.equals(modelId, ignoreCase = true) }
                val expectedRoute = selectedObj?.let { "${it.platform.id}/${it.upstreamModelId}" }
                if (!hadStreamError && !isAutoMode && expectedRoute != null && !open.session.routedVia.equals(expectedRoute, ignoreCase = true)) {
                    val fallbackId = _ui.value.models.firstOrNull {
                        "${it.platform.id}/${it.upstreamModelId}".equals(open.session.routedVia, ignoreCase = true)
                    }?.id ?: "auto"
                    _ui.update { it.copy(selectedChatModel = fallbackId, isStreaming = false, streamingBuffer = "") }
                    showBanner("Switched from $modelId to $fallbackId (provider exhausted/unavailable)")
                } else {
                    _ui.update { it.copy(isStreaming = false, streamingBuffer = "") }
                }
                refreshAll()
            }
        }
    }

    fun exportActiveChatMarkdown(): String {
        val st = _ui.value
        val title = st.conversations.firstOrNull { it.id == st.activeConversationId }?.title ?: "FreeLLMRouter Chat"
        return RouterRepository.exportChatMarkdown(title, st.chatMessages)
    }

    fun exportActiveChatJson(): String = RouterRepository.exportChatJson(_ui.value.chatMessages)

    // ---- Analytics & Settings ----
    fun setAnalyticsWindow(windowMs: Long) {
        _ui.update { it.copy(analyticsWindowMs = windowMs) }
        refreshLogsAndAnalytics()
    }

    fun setCompressionMode(mode: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("compression_mode", mode)
            refreshAll()
        }
    }

    fun setCacheEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("cache_enabled", enabled.toString())
            refreshAll()
        }
    }

    fun setReadyOnlyDefault(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("ready_models_only", enabled.toString())
            refreshAll()
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("theme_mode", mode)
            refreshAll()
        }
    }

    fun setLocalTtsFallback(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("local_tts_fallback", enabled.toString())
            refreshAll()
        }
    }

    fun setFusionConfig(panelSize: Int, judgeBudgetMs: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("fusion_panel_size", panelSize.coerceIn(2, 5).toString())
            repo.setSetting("fusion_judge_budget_ms", judgeBudgetMs.coerceIn(5_000L, 180_000L).toString())
            refreshAll()
        }
    }

    fun setQuickStartDismissed(dismissed: Boolean) {
        _ui.update { it.copy(quickStartDismissed = dismissed) }
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("guide_quick_start_dismissed", dismissed.toString())
        }
    }

    fun setReconnectWaitSec(seconds: Int) {
        val clamped = seconds.coerceIn(0, 180)
        _ui.update { it.copy(reconnectWaitSec = clamped) }
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSetting("reconnect_wait_sec", clamped.toString())
        }
    }
}
