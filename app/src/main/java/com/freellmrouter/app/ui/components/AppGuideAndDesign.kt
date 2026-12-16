package com.freellmrouter.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.ui.AppTab

data class GuideTopic(
    val id: String,
    val title: String,
    val badge: String,
    val summary: String,
    val targetTab: AppTab,
    val targetLabel: String,
    val steps: List<String>,
    val keywords: List<String> = emptyList()
)

object AppGuideData {
    val topics: List<GuideTopic> = listOf(
        GuideTopic(
            id = "overview",
            title = "What Is FreeLLMRouter?",
            badge = "Overview",
            summary = "Turn your Android phone into a local & Wi-Fi LLM API router plus AI chat workspace backed by keyless and stacked free-tier providers.",
            targetTab = AppTab.SERVER,
            targetLabel = "Open Server",
            steps = listOf(
                "Exposes OpenAI (/v1/*), Anthropic (/v1/messages), and Gemini (/v1beta/*) compatible endpoints over one local gateway.",
                "Combines zero-key defaults (Kilo Gateway, OVH AI Endpoints, AI Horde) with 55+ free-tier & trial providers and unlimited custom/local endpoints.",
                "Automatically tracks RPM, RPD, TPM, and TPD budgets, fails over mid-stream on token exhaustion or disconnects, and waits up to 90s for rate-limit recovery when needed.",
                "Encrypts every saved API key and client token on-device with Android Keystore AES-256-GCM and sends zero external telemetry."
            ),
            keywords = listOf("about", "architecture", "openai", "anthropic", "gemini", "privacy", "overview")
        ),
        GuideTopic(
            id = "quick_start",
            title = "Quick Start in 3 Steps",
            badge = "Start Here",
            summary = "Go from install to working API calls or on-device AI chat in under a minute.",
            targetTab = AppTab.SERVER,
            targetLabel = "Go to Server",
            steps = listOf(
                "Keyless models work right away. Optionally open Keys -> + Add Key, tap any free provider portal link (Groq, Gemini, OpenRouter, etc.), paste your key, and tap Test Key.",
                "Open Server and tap Start. Toggle Expose on Wi-Fi LAN (0.0.0.0) if you want laptops or other devices on the same Wi-Fi to connect.",
                "Copy the /v1 URL + Unified Token (or scan the QR code) into Claude Code, Gemini CLI, OpenAI Python SDK, or curl—or switch to the Chat tab to test on your phone."
            ),
            keywords = listOf("setup", "howto", "start", "install", "claude", "codex", "connect")
        ),
        GuideTopic(
            id = "server_pairing",
            title = "Gateway Server, LAN & Pairing",
            badge = "Server Tab",
            summary = "Control localhost vs Wi-Fi binding, ports, wake locks, bearer tokens, QR pairing, and IDE snippets.",
            targetTab = AppTab.SERVER,
            targetLabel = "Server Controls",
            steps = listOf(
                "Use 127.0.0.1 for apps running on this phone only, or switch Expose on Wi-Fi LAN (0.0.0.0) to serve laptops over your Wi-Fi IP.",
                "Change Port (1024-65535) anytime; invalid intermediate typing never overwrites your port while editing.",
                "Keep CPU & Wi-Fi awake enabled and tap Disable Battery Optimization so Android does not sleep the background foreground service during long streams.",
                "Use + New Token to issue multiple freellmapi-... keys for different tools, QR Pairing to scan on another device, or switch snippet tabs for Claude Code, Gemini CLI, Python, and curl."
            ),
            keywords = listOf("lan", "wifi", "port", "token", "qr", "battery", "wakelock", "curl", "python")
        ),
        GuideTopic(
            id = "keys_vault",
            title = "Free Key Providers & Vault",
            badge = "Keys Tab",
            summary = "Fetch free API keys from built-in portal links, bulk import .env files, test health, and back up your vault.",
            targetTab = AppTab.KEYS,
            targetLabel = "Manage Keys",
            steps = listOf(
                "Tap + Add Key to browse every hosted provider with its direct signup/key link; tapping Get Key opens the page and pre-selects that provider.",
                "For Cloudflare Workers AI, enter your key as account_id:api_token. For Custom endpoints (like local Ollama or LM Studio), leave API Key blank for keyless local access.",
                "Tap Paste .env to bulk import multi-line KEY=VALUE configs with automatic provider detection.",
                "Tap Test Key to verify health (and auto-detect Z.ai vs BigModel hosts), Sync Models to pull upstream /v1/models, and Backup/Restore Vault for passphrase-encrypted PBKDF2 backups."
            ),
            keywords = listOf("keyless", "byok", "kilo", "ovh", "aihorde", "groq", "google", "ollama", "env", "backup", "cloudflare", "zhipu")
        ),
        GuideTopic(
            id = "models_routing",
            title = "Smart Routing, Strategies & Profiles",
            badge = "Models Tab",
            summary = "Control how auto and pinned model names choose the fastest, smartest, or highest-headroom upstream provider.",
            targetTab = AppTab.MODELS,
            targetLabel = "Configure Models",
            steps = listOf(
                "Pick a default strategy: active (ordered fallback profile), balanced (blends quality, speed, headroom), smart (highest capability tier), fast (lowest EWMA TTFT), or reliable.",
                "Callers can also request auto:smart, auto:fast, auto:balanced, auto:reliable, auto:cheap, or auto:<profileName> per request.",
                "Pinned models (e.g. llama-3.3-70b-instruct or groq/...) try matching providers first and cleanly fail over down your active profile chain when rate-limited.",
                "Tap Reorder Chain or + Profile to build custom chains, search models by capability (Vision, Tools, Reasoning, Ready), or import custom JSON catalogs."
            ),
            keywords = listOf("strategy", "profile", "failover", "cooldown", "rate", "vision", "tools", "json", "sync")
        ),
        GuideTopic(
            id = "fusion_aliases",
            title = "Fusion, Claude/Gemini Aliases & Embeddings",
            badge = "Advanced Routing",
            summary = "Synthesize multiple free models in parallel with Fusion, alias Claude/Gemini clients, and keep vector dimensions locked.",
            targetTab = AppTab.MODELS,
            targetLabel = "Fusion & Aliases",
            steps = listOf(
                "Request model \"fusion\" (or select fusion in Chat) to query 2-5 distinct ready models in parallel and have a judge model merge their best answers (falling back to the top draft if the judge times out).",
                "Tap claude-* or gemini-* aliases to route Claude Code (/v1/messages) and Gemini CLI (/v1beta) across your entire free pool by default, or pin them to a specific model.",
                "Tap embed auto to set your default embedding family; /v1/embeddings enforces strict (family, dimension) locking so failover never corrupts vector stores."
            ),
            keywords = listOf("fusion", "alias", "claude-*", "gemini-*", "/v1/messages", "/v1beta", "embedding", "dimensions")
        ),
        GuideTopic(
            id = "playground",
            title = "Chat Playground",
            badge = "Chat Tab",
            summary = "Stream answers on-device with multimodal image & code attachments, routing badges, editing, and exports.",
            targetTab = AppTab.PLAYGROUND,
            targetLabel = "Open Chat",
            steps = listOf(
                "Tap Model at the top to search every chat model or pick quick chips (auto, auto:smart, auto:fast, fusion).",
                "Attach photos (Img) for vision-capable models or text/code files (File) to attach formatted code blocks cleanly to your prompt.",
                "Every reply displays which provider and latency served it (for example kilo/kilo-auto/free · 320ms) plus one-tap Copy buttons on code blocks.",
                "Tap Edit on your messages or Regenerate on the latest assistant reply, and export conversations as Markdown or JSON anytime."
            ),
            keywords = listOf("chat", "playground", "stream", "image", "file", "export", "markdown", "regenerate")
        ),
        GuideTopic(
            id = "compression_media",
            title = "Compression, Cache & Media Endpoints",
            badge = "Pipeline & Media",
            summary = "Stretch free quotas further with fidelity-gated compression, exact response caching, and media API routes.",
            targetTab = AppTab.ANALYTICS,
            targetLabel = "Pipeline Settings",
            steps = listOf(
                "Prompt Compression (off | lossless | standard | aggressive) deduplicates repeated blocks and trims noise while verifying code fences, URLs, numbers, and JSON keys stay intact (override per call with X-FreeLLM-Compress).",
                "Response Cache stores exact SHA-256 matches (including SSE streams) so repeated identical prompts consume zero upstream quota (toggle globally or via X-FreeLLM-Cache).",
                "Media routes support /v1/images/generations (url & b64_json), /v1/audio/transcriptions (Whisper STT), and /v1/audio/speech with optional on-device Android TTS WAV fallback."
            ),
            keywords = listOf("compression", "cache", "images", "tts", "stt", "speech", "audio", "transcriptions", "media")
        ),
        GuideTopic(
            id = "analytics_privacy",
            title = "Analytics, Logs & Theme",
            badge = "Analytics Tab",
            summary = "Inspect traffic windows, tokens saved, redacted logs, and appearance settings.",
            targetTab = AppTab.ANALYTICS,
            targetLabel = "View Analytics",
            steps = listOf(
                "Switch between 24h, 7d, and 30d windows to monitor request success %, prompt/output tokens, tokens saved by cache & compression, and average TTFT.",
                "Scroll through Redacted Request Logs to diagnose errors and confirm upstream routes—API keys and raw secrets are never written into logs.",
                "Pick System, Dark (Obsidian Slate), Light, or Dynamic (Android 12+ wallpaper colors) under Gateway Settings -> Theme."
            ),
            keywords = listOf("analytics", "logs", "stats", "metrics", "theme", "dark", "dynamic", "tokens", "saved")
        )
    )

    fun filterTopics(query: String): List<GuideTopic> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return topics
        return topics.filter { topic ->
            topic.title.lowercase().contains(q) ||
                topic.badge.lowercase().contains(q) ||
                topic.summary.lowercase().contains(q) ||
                topic.keywords.any { it.lowercase().contains(q) } ||
                topic.steps.any { it.lowercase().contains(q) }
        }
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier
                .padding(14.dp)
                .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content
        )
    }
}

@Composable
fun StatusPill(
    label: String,
    contentColor: Color,
    containerColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = containerColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun LivePulseDot(
    active: Boolean,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    inactiveColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier: Modifier = Modifier
) {
    val dotColor by animateColorAsState(
        targetValue = if (active) activeColor else inactiveColor,
        animationSpec = tween(250),
        label = "pulseColor"
    )
    val transition = rememberInfiniteTransition(label = "livePulse")
    val pulseAlpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (active) 0.3f else 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha"
    )
    Box(
        modifier = modifier
            .size(9.dp)
            .clip(CircleShape)
            .alpha(if (active) pulseAlpha else 0.7f)
            .background(dotColor)
    )
}

@Composable
fun KpiMetricTile(
    label: String,
    value: String,
    hint: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge, color = accent, fontWeight = FontWeight.Bold)
            Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppGuideSheet(
    onDismiss: () -> Unit,
    onNavigate: (AppTab) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var search by remember { mutableStateOf("") }
    var expandedIds by remember { mutableStateOf(setOf("overview", "quick_start")) }
    val matchingTopics = remember(search) { AppGuideData.filterTopics(search) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("FreeLLMRouter Guide", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "Every feature explained & step-by-step usage",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close Guide")
                }
            }

            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search features, routes, or tabs…") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (search.isNotEmpty()) {
                        IconButton(onClick = { search = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 540.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(matchingTopics, key = { it.id }) { topic ->
                    val isExpanded = search.isNotBlank() || topic.id in expandedIds
                    val chevronAngle by animateFloatAsState(
                        targetValue = if (isExpanded) 180f else 0f,
                        animationSpec = tween(200),
                        label = "guideChevron"
                    )
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(
                            1.dp,
                            if (isExpanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                expandedIds = if (topic.id in expandedIds) {
                                    expandedIds - topic.id
                                } else {
                                    expandedIds + topic.id
                                }
                            }
                    ) {
                        Column(
                            modifier = Modifier
                                .padding(14.dp)
                                .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    StatusPill(
                                        label = topic.badge,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        containerColor = MaterialTheme.colorScheme.primaryContainer
                                    )
                                    Text(topic.title, style = MaterialTheme.typography.titleMedium)
                                }
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = if (isExpanded) "Collapse" else "Expand",
                                    modifier = Modifier.rotate(chevronAngle)
                                )
                            }
                            Text(
                                text = topic.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AnimatedVisibility(
                                visible = isExpanded,
                                enter = expandVertically(tween(200)) + fadeIn(tween(200)),
                                exit = shrinkVertically(tween(150)) + fadeOut(tween(150))
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Spacer(Modifier.height(2.dp))
                                    topic.steps.forEachIndexed { idx, step ->
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                text = "${idx + 1}.",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                text = step,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    FilledTonalButton(
                                        onClick = { onNavigate(topic.targetTab) },
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("${topic.targetLabel} ->")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
