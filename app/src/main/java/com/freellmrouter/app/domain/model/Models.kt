package com.freellmrouter.app.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
enum class Platform(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val keylessSupported: Boolean,
    val keyPortalUrl: String? = null
) {
    KILO("kilo", "Kilo Gateway", "https://api.kilo.ai/api/gateway/v1", true, "https://app.kilo.ai"),
    OVH("ovh", "OVH AI Endpoints", "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1", true, "https://endpoints.ai.cloud.ovh.net/catalog"),
    AIHORDE("aihorde", "AI Horde", "https://oai.aihorde.net/v1", true, "https://aihorde.net"),
    GOOGLE("google", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", false, "https://aistudio.google.com/apikey"),
    GROQ("groq", "Groq", "https://api.groq.com/openai/v1", false, "https://console.groq.com/keys"),
    CEREBRAS("cerebras", "Cerebras", "https://api.cerebras.ai/v1", false, "https://cloud.cerebras.ai"),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", false, "https://openrouter.ai/keys"),
    MISTRAL("mistral", "Mistral", "https://api.mistral.ai/v1", false, "https://console.mistral.ai/api-keys"),
    NVIDIA("nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", false, "https://build.nvidia.com"),
    CLOUDFLARE("cloudflare", "Cloudflare Workers AI", "https://api.cloudflare.com/client/v4", false, "https://dash.cloudflare.com"),
    COHERE("cohere", "Cohere", "https://api.cohere.com/compatibility/v1", false, "https://dashboard.cohere.com/api-keys"),
    HUGGINGFACE("huggingface", "HuggingFace Router", "https://router.huggingface.co/v1", false, "https://huggingface.co/settings/tokens"),
    OLLAMA("ollama", "Ollama Cloud", "https://ollama.com/v1", false, "https://ollama.com/settings/keys"),
    POLLINATIONS("pollinations", "Pollinations", "https://gen.pollinations.ai/v1", false, "https://enter.pollinations.ai"),
    ZHIPU("zhipu", "Zhipu / Z.ai", "https://open.bigmodel.cn/api/paas/v4", false, "https://z.ai"),
    LLM7("llm7", "LLM7.io", "https://api.llm7.io/v1", false, "https://token.llm7.io"),
    CUSTOM("custom", "Custom OpenAI-Compatible", "", false, null);

    companion object {
        fun fromId(id: String): Platform? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

        fun filterDirectory(query: String): List<Platform> {
            val q = query.trim().lowercase()
            if (q.isEmpty()) return entries
            return entries.filter { p ->
                p.displayName.lowercase().contains(q) ||
                    p.id.lowercase().contains(q) ||
                    (p.keyPortalUrl?.lowercase()?.contains(q) == true) ||
                    (p.keylessSupported && "keyless".contains(q))
            }
        }
    }
}

@Serializable
enum class Modality(val id: String) {
    @SerialName("chat") CHAT("chat"),
    @SerialName("embedding") EMBEDDING("embedding"),
    @SerialName("image") IMAGE("image"),
    @SerialName("tts") TTS("tts"),
    @SerialName("stt") STT("stt");

    companion object {
        fun fromId(id: String): Modality? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
    }
}

enum class RoutingStrategy(val id: String) {
    ACTIVE_CHAIN("active"),
    BALANCED("balanced"),
    SMART("smart"),
    FAST("fast"),
    RELIABLE("reliable"),
    CHEAP("cheap");

    companion object {
        fun parse(raw: String): RoutingStrategy? = when (raw.trim().lowercase()) {
            "auto", "auto:active" -> ACTIVE_CHAIN
            "auto:balanced", "balanced" -> BALANCED
            "auto:smart", "auto:smartest", "smart", "smartest" -> SMART
            "auto:fast", "auto:fastest", "auto:speed", "fast", "fastest", "speed" -> FAST
            "auto:reliable", "reliable" -> RELIABLE
            "auto:cheap", "auto:cheapest", "auto:budget", "cheap" -> CHEAP
            else -> null
        }
    }
}

enum class KeyStatus(val id: String) {
    UNKNOWN("unknown"),
    HEALTHY("healthy"),
    INVALID("invalid"),
    RATE_LIMITED("rate_limited");

    companion object {
        fun fromId(id: String): KeyStatus =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: UNKNOWN
    }
}

enum class ExecutionStatus(val wireName: String) {
    READY("ready"),
    NEEDS_KEY("needsKey"),
    EXHAUSTED("exhausted")
}

@Serializable
data class CatalogModel(
    val id: String,
    val platform: Platform,
    val upstreamModelId: String,
    val displayName: String,
    val unifiedGroup: String? = null,
    val modality: Modality = Modality.CHAT,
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

data class KeyRecord(
    val id: Long,
    val platform: Platform,
    val label: String,
    val encryptedKey: String,
    val keyHint: String,
    val baseUrl: String? = null,
    val enabled: Boolean = true,
    val status: KeyStatus = KeyStatus.UNKNOWN,
    val lastCheckedAt: Long? = null,
    val lastError: String? = null,
    val isKeylessSentinel: Boolean = false
)

@Serializable
sealed interface ContentPart {
    @Serializable
    @SerialName("text")
    data class TextPart(val text: String) : ContentPart

    @Serializable
    @SerialName("image_url")
    data class ImageUrlPart(val url: String, val detail: String? = null) : ContentPart
}

@Serializable
data class ToolCallFunction(
    val name: String,
    val arguments: String
)

@Serializable
data class ToolCall(
    val id: String,
    val type: String = "function",
    val function: ToolCallFunction
)

@Serializable
data class ToolFunctionDef(
    val name: String,
    val description: String? = null,
    val parameters: JsonElement? = null
)

@Serializable
data class ToolDefinition(
    val type: String = "function",
    val function: ToolFunctionDef
)

@Serializable
data class ChatMessage(
    val role: String,
    val content: String? = null,
    val parts: List<ContentPart> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null
) {
    fun textContent(): String = when {
        parts.isNotEmpty() -> parts.filterIsInstance<ContentPart.TextPart>().joinToString("\n") { it.text }
        else -> content.orEmpty()
    }

    fun hasImages(): Boolean = parts.any { it is ContentPart.ImageUrlPart }
}

data class UnifiedChatRequest(
    val model: String = "auto",
    val messages: List<ChatMessage>,
    val stream: Boolean = false,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val topP: Double? = null,
    val stop: List<String> = emptyList(),
    val tools: List<ToolDefinition> = emptyList(),
    val toolChoice: JsonElement? = null,
    val responseFormat: JsonObject? = null,
    val seed: Long? = null,
    val presencePenalty: Double? = null,
    val frequencyPenalty: Double? = null
) {
    fun requiresVision(): Boolean = messages.any { it.hasImages() }
    fun hasTools(): Boolean = tools.isNotEmpty()
}

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = promptTokens + completionTokens
)

data class UnifiedChatResponse(
    val id: String,
    val model: String,
    val routedPlatform: Platform,
    val routedUpstreamModel: String,
    val content: String?,
    val reasoning: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val finishReason: String = if (toolCalls.isNotEmpty()) "tool_calls" else "stop",
    val usage: TokenUsage = TokenUsage(),
    val ttftMs: Long = 0,
    val totalMs: Long = 0,
    val cacheHit: Boolean = false,
    val compressionHeader: String? = null
)

data class ToolCallDelta(
    val index: Int,
    val id: String? = null,
    val name: String? = null,
    val argumentsDelta: String? = null
)

sealed interface UnifiedStreamEvent {
    data class Delta(
        val contentDelta: String? = null,
        val reasoningDelta: String? = null,
        val toolCallDeltas: List<ToolCallDelta> = emptyList(),
        val finishReason: String? = null
    ) : UnifiedStreamEvent

    data class Usage(val usage: TokenUsage) : UnifiedStreamEvent
    data object Done : UnifiedStreamEvent
    data class Error(val statusCode: Int, val message: String) : UnifiedStreamEvent
}
