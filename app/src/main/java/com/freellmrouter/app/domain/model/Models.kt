package com.freellmrouter.app.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

enum class CardFilter(val label: String) {
    ALL("All"),
    NO_CARD("No Card"),
    CARD_REQUIRED("Card Required")
}

@Serializable
enum class Platform(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val keylessSupported: Boolean,
    val keyPortalUrl: String? = null,
    val cardRequired: Boolean = false,
    val tierNote: String = "Free tier"
) {
    // Keyless (no card, no account required)
    KILO("kilo", "Kilo Gateway", "https://api.kilo.ai/api/gateway/v1", true, "https://app.kilo.ai", false, "Keyless · optional personal key"),
    OVH("ovh", "OVH AI Endpoints", "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1", true, "https://endpoints.ai.cloud.ovh.net/catalog", false, "Keyless 2 req/min · card for project key"),
    AIHORDE("aihorde", "AI Horde", "https://oai.aihorde.net/v1", true, "https://aihorde.net/register", false, "Keyless volunteer queue · optional key"),

    // Major & community free-tier providers (No Card Required)
    GOOGLE("google", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", false, "https://aistudio.google.com/apikey", false, "Free Flash/Pro tier · no card"),
    GROQ("groq", "Groq", "https://api.groq.com/openai/v1", false, "https://console.groq.com/keys", false, "Fast LPU free tier · no card"),
    CEREBRAS("cerebras", "Cerebras", "https://api.cerebras.ai/v1", false, "https://cloud.cerebras.ai", false, "Ultra-fast free tier · no card"),
    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", false, "https://openrouter.ai/keys", false, ":free models & embeddings · no card"),
    MISTRAL("mistral", "Mistral", "https://api.mistral.ai/v1", false, "https://console.mistral.ai/api-keys/", false, "Free Experiment tier · phone verify"),
    NVIDIA("nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1", false, "https://build.nvidia.com/settings/api-keys", false, "Free dev credits · no card"),
    CLOUDFLARE("cloudflare", "Cloudflare Workers AI", "https://api.cloudflare.com/client/v4", false, "https://dash.cloudflare.com", false, "10K neurons/day · no card"),
    COHERE("cohere", "Cohere", "https://api.cohere.com/compatibility/v1", false, "https://dashboard.cohere.com/api-keys", false, "Trial key (1K calls/mo) · no card"),
    HUGGINGFACE("huggingface", "HuggingFace Router", "https://router.huggingface.co/v1", false, "https://huggingface.co/settings/tokens", false, "$0.10/mo router credit · no card"),
    OLLAMA("ollama", "Ollama Cloud", "https://ollama.com/v1", false, "https://ollama.com/settings/keys", false, "Free cloud models · no card"),
    POLLINATIONS("pollinations", "Pollinations", "https://gen.pollinations.ai/v1", false, "https://enter.pollinations.ai", false, "Free text & image pollen · no card"),
    ZHIPU("zhipu", "Zhipu / Z.ai", "https://open.bigmodel.cn/api/paas/v4", false, "https://z.ai/manage-apikey/apikey-list", false, "Free flash tier (CN + z.ai) · no card"),
    LLM7("llm7", "LLM7.io", "https://api.llm7.io/v1", false, "https://token.llm7.io", false, "100 req/hr free tier · no card"),
    SILICONFLOW("siliconflow", "SiliconFlow", "https://api.siliconflow.com/v1", false, "https://cloud.siliconflow.com/account/ak", false, "Free Qwen/DeepSeek models · no card"),
    SEALION("sealion", "SEA-LION (AI Singapore)", "https://api.sea-lion.ai/v1", false, "https://sea-lion.ai", false, "10 RPM recurring · Google sign-in"),
    REQUESTY("requesty", "Requesty", "https://router.requesty.ai/v1", false, "https://www.requesty.ai", false, "200 req/day free tier · no card"),
    ROUTEWAY("routeway", "Routeway", "https://api.routeway.ai/v1", false, "https://routeway.ai", false, "Daily free pool · no card"),
    AIRFORCE("airforce", "Api.Airforce", "https://api.airforce/v1", false, "https://api.airforce", false, "Daily free requests · no card"),
    ORCAROUTER("orcarouter", "OrcaRouter", "https://api.orcarouter.ai/v1", false, "https://www.orcarouter.ai", false, "Recurring $0 free aliases · no card"),
    UNOROUTER("unorouter", "UnoRouter", "https://api.unorouter.com/v1", false, "https://unorouter.com", false, ":free routes · no card"),
    XKIRO("xkiro", "xKiro", "https://api.xkiro.com/v1", false, "https://xkiro.com", false, "5M tokens/day free tier · no card"),
    AION("aion", "Aion Labs", "https://api.aionlabs.ai/v1", false, "https://www.aionlabs.ai", false, "Free tier API key · no card"),
    NAVY("navy", "NavyAI", "https://api.navy/v1", false, "https://api.navy", false, "150K tokens/day · no card"),
    ANYAPI("anyapi", "AnyAPI", "https://api.anyapi.ai/v1", false, "https://anyapi.ai", false, "Free basic models · no card"),
    BAZAARLINK("bazaarlink", "BazaarLink", "https://bazaarlink.ai/api/v1", false, "https://bazaarlink.ai", false, "auto:free route · no card"),
    LONGCAT("longcat", "LongCat (Meituan)", "https://api.longcat.chat/openai/v1", false, "https://longcat.chat/platform", false, "Daily free quota · email signup"),
    CHEAPLLM("cheapllm", "cheapllm.shop", "https://cheapllm.shop/v1", false, "https://cheapllm.shop/signup", false, "Free hourly quota · no card"),
    LLMKIWI("llmkiwi", "LLM.kiwi", "https://api.llm.kiwi/v1", false, "https://llm.kiwi/dashboard", false, "20 RPM auto router · no card"),
    TOKENREPLY("tokenreply", "TokenReply", "https://api.tokenreply.com/v1", false, "https://www.tokenreply.com/console/token", false, "Free relay (Discord opt.) · no card"),
    POWERTOKENS("powertokens", "PowerTokens", "https://api.powertokens.ai/v1", false, "https://www.powertokens.ai", false, "0-credit glm-4.7-flash · no card"),
    ELECTRONHUB("electronhub", "ElectronHub", "https://api.electronhub.ai/v1", false, "https://app.electronhub.ai", false, "Shared weekly free credits · no card"),
    EXPERIENTIAL("experiential", "Experiential Labs", "https://api.experientiallabs.ai/v1", false, "https://platform.experientiallabs.ai", false, "Shared monthly credits · no card"),
    ROUTER9("router9", "Router9", "https://api.router9.com/v1", false, "https://www.router9.com", false, "Monthly free credits · no card"),
    SEPTOR("septor", "Septor Labs", "https://api.septorlabs.com/v1", false, "https://septorlabs.com/dashboard", false, "Daily free-model quota · no card"),
    CLOD("clod", "CLoD", "https://api.clod.io/v1", false, "https://app.clod.io", false, "Daily free requests · no card"),
    VOIDAI("voidai", "VoidAI", "https://api.voidai.app/v1", false, "https://voidai.app/dashboard/settings", false, "Daily credits · Discord verify"),
    ITERACOMPUTE("iteracompute", "IteraCompute", "https://api.iteracompute.com/v1", false, "https://iteracompute.com/free/", false, "30M free tokens/mo · no card"),
    AGNES("agnes", "Agnes AI", "https://apihub.agnes-ai.com/v1", false, "https://platform.agnes-ai.com", false, "Promo $0/token key · no card"),
    NOVITA("novita", "Novita AI", "https://api.novita.ai/v3/openai", false, "https://novita.ai/", false, "Trial credits & free auto · no card"),
    FREEINFERENCE("freeinference", "FreeInference", "https://freeinference.org/v1", false, "https://freeinference.org", false, "Research free tier · no card"),
    FREEMODEL("freemodel", "FreeModel", "https://freemodel.in/v1", false, "https://freemodel.in/dashboard", false, "Monthly quota · Telegram verify"),
    MODELSCOPE("modelscope", "ModelScope", "https://api-inference.modelscope.cn/v1", false, "https://modelscope.cn/my/myaccesstoken", false, "Free daily quota · Aliyun CN auth"),
    MEGANOVA("meganova", "MegaNova", "https://api.meganova.ai/v1", false, "https://console.meganova.ai", false, "Free chat tier · disable overages"),
    ZRO("zro", "Zro (MoonMath.ai)", "https://zro.moonmath.ai/v1", false, "https://zro.moonmath.ai/docs/api", false, "Daily free quota · no card"),
    UNLID("unlid", "Unlid", "https://api.unlid.ai/v1", false, "https://unlid.ai", false, "15 req/day free · 16K context · no card"),

    // Card / Payment Method / Billing Verification Required
    SAIL("sail", "Sail Research", "https://api.sailresearch.com/v1", false, "https://app.sailresearch.com", true, "$5/mo recurring · card required"),
    SAMBANOVA("sambanova", "SambaNova Cloud", "https://api.sambanova.ai/v1", false, "https://cloud.sambanova.ai/", true, "Starter trial · card required after"),
    SCALEWAY("scaleway", "Scaleway Generative APIs", "https://api.scaleway.ai/v1", false, "https://console.scaleway.com/", true, "1M free tokens · card KYC required"),
    FIREWORKS("fireworks", "Fireworks AI", "https://api.fireworks.ai/inference/v1", false, "https://app.fireworks.ai/", true, "$1 starter · card for ongoing"),
    NEBIUS("nebius", "Nebius Token Factory", "https://api.tokenfactory.nebius.com/v1", false, "https://tokenfactory.nebius.com/", true, "Trial credits · card verify"),
    ALIBABA("alibaba", "Alibaba Model Studio (Intl)", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", false, "https://modelstudio.console.alibabacloud.com/", true, "90-day trial quota · card verify"),
    DEEPINFRA("deepinfra", "DeepInfra", "https://api.deepinfra.com/v1/openai", false, "https://deepinfra.com/dash/api_keys", true, "Pay-as-you-go · card required"),
    TOGETHER("together", "Together AI", "https://api.together.xyz/v1", false, "https://api.together.ai/", true, "Prepaid credit ($5-$15) · card"),
    HYPERBOLIC("hyperbolic", "Hyperbolic", "https://api.hyperbolic.xyz/v1", false, "https://app.hyperbolic.ai/settings/api-keys", true, "Card required for Pro/full tier"),
    DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1", false, "https://platform.deepseek.com/api_keys", true, "Prepaid balance · card required"),
    REKA("reka", "Reka", "https://api.reka.ai/v1", false, "https://platform.reka.ai", true, "Prepaid credits · card required"),
    OPENCODE("opencode", "OpenCode Zen", "https://opencode.ai/zen/v1", false, "https://opencode.ai/auth", true, "Card/deposit for API billing"),
    CHUTES("chutes", "Chutes AI", "https://llm.chutes.ai/v1", false, "https://chutes.ai", true, "Paid balance / subscription"),

    // User-supplied OpenAI-compatible / local Ollama endpoint
    CUSTOM("custom", "Custom OpenAI-Compatible", "", false, null, false, "Local Ollama or custom /v1 URL");

    companion object {
        fun fromId(id: String): Platform? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

        fun filterDirectory(query: String, cardFilter: CardFilter = CardFilter.ALL): List<Platform> {
            val q = query.trim().lowercase()
            return entries.filter { p ->
                val matchesCard = when (cardFilter) {
                    CardFilter.ALL -> true
                    CardFilter.NO_CARD -> !p.cardRequired
                    CardFilter.CARD_REQUIRED -> p.cardRequired
                }
                if (!matchesCard) return@filter false
                if (q.isEmpty()) return@filter true
                p.displayName.lowercase().contains(q) ||
                    p.id.lowercase().contains(q) ||
                    p.tierNote.lowercase().contains(q) ||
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

data class ModelQuotaInfo(
    val activeKeyCount: Int = 0,
    val rpmUsed: Int = 0,
    val rpmLimit: Int? = null,
    val rpdUsed: Int = 0,
    val rpdLimit: Int? = null,
    val tpmUsed: Int = 0,
    val tpmLimit: Int? = null,
    val tpdUsed: Int = 0,
    val tpdLimit: Int? = null
) {
    val rpmRemaining: Int? get() = rpmLimit?.let { (it - rpmUsed).coerceAtLeast(0) }
    val rpdRemaining: Int? get() = rpdLimit?.let { (it - rpdUsed).coerceAtLeast(0) }
    val tpmRemaining: Int? get() = tpmLimit?.let { (it - tpmUsed).coerceAtLeast(0) }
    val tpdRemaining: Int? get() = tpdLimit?.let { (it - tpdUsed).coerceAtLeast(0) }
}

data class TotalQuotaSummary(
    val readyModelCount: Int = 0,
    val totalModelCount: Int = 0,
    val configuredRpdUsed: Int = 0,
    val configuredRpdLimit: Int = 0,
    val configuredRpmUsed: Int = 0,
    val configuredRpmLimit: Int = 0,
    val configuredTpdUsed: Int = 0,
    val configuredTpdLimit: Int = 0,
    val configuredTpmLimit: Int = 0,
    val catalogRpdTotal: Long = 0L,
    val catalogTpdTotal: Long = 0L
)

data class QuotaBoard(
    val perModel: Map<String, ModelQuotaInfo> = emptyMap(),
    val total: TotalQuotaSummary = TotalQuotaSummary()
)

object QuotaFormatter {
    fun formatCount(value: Long): String = when {
        value >= 1_000_000L -> {
            val s = String.format(java.util.Locale.US, "%.1f", value / 1_000_000.0).removeSuffix(".0")
            "${s}M"
        }
        value >= 1_000L -> {
            val s = String.format(java.util.Locale.US, "%.1f", value / 1_000.0).removeSuffix(".0")
            "${s}K"
        }
        else -> value.toString()
    }

    fun formatCount(value: Int): String = formatCount(value.toLong())
}
