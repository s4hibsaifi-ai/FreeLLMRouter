# FreeLLMRouter for Android — Design Specification

**Date:** 2026-12-16  
**Project Path:** `~/AndroidProjects/FreeLlmRouter`  
**Package:** `com.freellmrouter.app`  
**Status:** Ready for User Approval

---

## 1. Intent and Why

Turn an Android phone into a self-contained, local-first AI API gateway and chat client inspired by `tashfeenahmed/freellmapi`. The primary job is exposing a reliable localhost and Wi-Fi LAN `/v1` router (supporting OpenAI, Anthropic, and Gemini wire formats) so laptops, desktop IDEs, coding agents (Claude Code, Cline, Aider, Continue, OpenAI SDKs, Gemini CLI), and on-device scripts can consume stacked free-tier LLM capacity through one `freellmapi-…` bearer token—complete with an on-device Compose UI for key management, routing profiles, analytics, and chat playground.

---

## 2. Approaches Considered

| Approach | Summary | Verdict |
|---|---|---|
| **Embed Node.js + upstream `freellmapi` in an APK** | Bundle Node 22+ binaries + `node:sqlite` + React UI inside an Android wrapper | **Rejected** — ~70+ MB APK, fragile binary execution on API 34–37, conflicts with Android `SELinux` & lifecycle, bypasses Android Keystore |
| **Full 75-adapter upstream port in Kotlin** | Port all ~75 bespoke TypeScript adapters from `freellmapi` upfront | **Rejected** — Massive code bloat; dozens of niche promo providers require Telegram verification, rotating cookies, or break/402 frequently |
| **Config-driven native Kotlin/Compose + embedded Ktor router (Selected)** | Native Material 3 Compose app + Ktor CIO Foreground Service + shared OpenAI-compatible engine + dedicated adapters where protocols differ + curated verified providers + Custom endpoints + JSON catalog import | **Selected** — Fast, clean ~15–25 MB APK, hardware-backed Android Keystore encryption, reliable Foreground Service, every shipped provider and endpoint verified working |

---

## 3. Goals, Non-Goals, and Anti-Goals

### Goals
1. **Local & LAN API Gateway (`ForegroundService` + Ktor CIO):**
   - Binds to `127.0.0.1` (default) or `0.0.0.0` (LAN mode) on configurable port (default `3001`).
   - Persistent Android foreground notification displaying server state, LAN URL, active request count, and a `Stop` action; optional WakeLock + `WifiManager.WifiLock` toggle and battery-optimization guidance prompt.
   - Generates a random local unified bearer key (`freellmapi-<hex>`) and supports creating/revoking additional client keys.
   - One-tap copy & offline QR code pairing (`http://<lan-ip>:3001/v1` + token + client config snippets for OpenAI SDK/curl, Claude Code, and Gemini CLI).
2. **Unified API Surfaces (over one shared router pipeline):**
   - **OpenAI:** `GET /v1/models` (supports `?available=true`, `?ready=true`, `?execution_status=ready|needsKey|exhausted`, and optional "Only list ready models by default" setting), `GET /v1/models/{id}`, `POST /v1/chat/completions` (streaming SSE with trailing `choices: []` usage chunk + non-streaming + `tools`/`tool_choice` + `response_format` + vision `image_url`), `POST /v1/embeddings`, `POST /v1/images/generations`, `POST /v1/audio/speech`, `POST /v1/audio/transcriptions`, `GET /v1/usage`, `GET /v1/openapi.json`, and `GET /v1/docs`.
   - **Anthropic Messages:** `POST /v1/messages` (streaming SSE + non-streaming + `tools`/`tool_use`/`tool_result` + text `document` blocks + Claude alias resolution like `claude-sonnet-4-5` -> active router pool by default with optional per-family pinning in Settings + `X-Routed-Via`), `POST /v1/messages/count_tokens`. Accepts both `x-api-key` and `Authorization: Bearer`.
   - **Native Gemini:** `GET /v1beta/models`, `POST /v1beta/models/{model}:generateContent`, `POST /v1beta/models/{model}:streamGenerateContent` (`?alt=sse`), `POST /v1beta/models/{model}:countTokens`. Accepts `x-goog-api-key`, `Authorization: Bearer`, or `?key=` on `/v1beta/*`. By default, `gemini-*` names alias-route through the active free router pool (with reverse wire-translation from OpenAI-compat responses/SSE/tool calls back to Gemini JSON/SSE) so Gemini CLI works out-of-the-box on keyless/non-Google models, with optional per-family pinning in Settings.
3. **Verified Keyless + Top Free-Tier BYOK + Custom Providers:**
   - **Out-of-the-box keyless (live-verified during design recon):**
     - **Kilo Gateway** (`https://api.kilo.ai/api/gateway/v1`, validation `GET https://api.kilo.ai/api/gateway/models`, `:free` & `kilo-auto/free` routes, omits `Authorization` header when keyless).
     - **OVH AI Endpoints** (`https://oai.endpoints.kepler.ai.cloud.ovh.net/v1`, anonymous `2 req/min` per IP/model; chat + `nvr-tts-*` speech + `Qwen3-Embedding-8B` embeddings).
     - **AI Horde** (`https://oai.aihorde.net/v1`, sentinel anon key `0000000000` or user key for priority; dedicated adapter enforcing `max_tokens >= 16`, `stop` wrapped as array, tools stripped, non-streaming upstream wrapped into SSE chunk when streaming requested, 120s timeout, kudos-to-token estimation).
   - **First-class free-tier BYOK providers:**
     - **Google Gemini** (`https://generativelanguage.googleapis.com/v1beta`, `x-goog-api-key`, ASCII key validation, tool translation + `google_search` grounding tool, `thoughtSignature` in-memory TTL cache across multi-turn tool calls, `QuotaFailure` `PerDay` detection, `gemini-embedding-001`).
     - **Groq** (`https://api.groq.com/openai/v1`, chat, vision, Whisper STT `/audio/transcriptions`).
     - **Cerebras** (`https://api.cerebras.ai/v1`).
     - **OpenRouter** (`https://openrouter.ai/api/v1`, `HTTP-Referer` & `X-Title` headers, `/api/v1/key` quota probe, `:free` models + embeddings).
     - **Mistral** (`https://api.mistral.ai/v1`).
     - **NVIDIA NIM** (`https://integrate.api.nvidia.com/v1`, 180s timeout, single-tool-call safety option, NeMo embeddings with `input_type`).
     - **Cloudflare Workers AI** (`https://api.cloudflare.com/client/v4/accounts/{accountId}/ai/v1`, key stored as `accountId:apiToken`, null/array content flattening, local 10K neurons/day tracking, embeddings & FLUX image gen).
     - **Cohere** (`https://api.cohere.com/compatibility/v1` + `embed-v4.0`).
     - **HuggingFace Router** (`https://router.huggingface.co/v1` + embeddings/image/STT).
     - **Ollama Cloud** (`https://ollama.com/v1`, 120s timeout, `message.reasoning` normalization).
     - **Pollinations** (`https://gen.pollinations.ai/v1`, key validation against `/account/key`, chat + `/images/generations`).
     - **Zhipu / Z.ai** (`open.bigmodel.cn/api/paas/v4` with automatic fallback probe to `api.z.ai/api/paas/v4`, 60s timeout).
     - **LLM7** (`https://api.llm7.io/v1`, BYOK).
     - **Custom OpenAI-Compatible Endpoints:** Unlimited user-defined entries (`baseUrl`, optional `apiKey`, model IDs with vision/tools flags, optional modality tag: chat / embeddings / image / TTS / STT, 120s timeout).
   - **Dynamic Model Sync & Schema (`[Designer's Call]`):** Bundled `assets/catalog.json` snapshot seeded from MIT `tashfeenahmed/freellmapi` specs + live keyless catalogs, using an app-owned JSON schema (`version`, `models[]` with `id`, `platform`, `upstreamModelId`, `displayName`, `modality`, `unifiedGroup`, `contextLength`, `supportsVision`, `supportsTools`, `supportsReasoning`, `intelligenceTier`, `rpmLimit`, `rpdLimit`, `tpmLimit`, `tpdLimit`, `embeddingFamily`, `embeddingDimensions`, `isKeyless`). Supports one-tap "Sync provider models" (queries `/v1/models` on configured providers) plus JSON import supporting both the app schema and raw OpenAI `{"data":[{"id":...}]}` model lists.
4. **Smart Router, Quota Ledger & Reliability:**
   - **Canonical Model IDs (`[Designer's Call]`):** `/v1/models` exposes clean unified IDs (`llama-3.3-70b-instruct`, `kilo-auto/free`, `gemini-2.5-flash`) grouped by `unified_group` for multi-provider equivalence, while also accepting explicit `platform/model` prefixes (e.g., `groq/llama-3.3-70b-versatile`) to target a specific provider first.
   - Routing modes: `auto` (active fallback profile), `auto:balanced`, `auto:smart`, `auto:fast`, `auto:reliable`, `auto:cheap`, and `auto:<profileName>` (unknown profile -> HTTP 400).
   - **Pinned-Model Failover (User Decision):** When a request specifies a pinned model (e.g., `llama-3.3-70b-instruct` or `groq/llama-3.3-70b-versatile`), the router tries matching providers/same-family equivalents first; if all matching candidates are exhausted or fail (429/5xx), it always fails over down the active fallback chain so client requests keep succeeding, reporting the actual served model in `X-Routed-Via` and response `model`.
   - Scoring blends capability tier, live EWMA TTFT/latency, recent success rate, and quota headroom.
   - Per-key RPM / RPD / TPM / TPD tracking in SQLite (`America/Los_Angeles` midnight reset for Google, UTC midnight for provider-wide daily caps, 24h sliding window for per-model caps) + header inspection (`x-ratelimit-remaining-*`, `retry-after`).
   - Automatic failover across up to 20 candidate attempts on 429/5xx/network timeout with exponential cooldowns on failing `(platform, key, model)` tuples.
   - Capability filtering: vision payloads route only to vision models (HTTP 422 `no_vision_model` if none enabled); tool requests prefer tool-capable models.
   - **Embeddings Dimension Lock (`[Designer's Call]`):** `/v1/embeddings` accepts `model = "auto"`, which resolves to one fixed user-configured default embedding family in Settings (defaulting to `Qwen3-Embedding-8B` 4096-dim on keyless OVH or `gemini-embedding-001` 3072-dim when Google is configured). Failover is strictly locked to identical `(embedding_family, embedding_dimensions)` pairs; custom/dynamically synced embedding models without known `embedding_dimensions` are excluded from automatic failover.
   - **Tool-call rescue:** Parses JSON/XML tool invocations emitted inside plain assistant text into OpenAI `tool_calls` when `tools` are supplied.
   - **Sticky sessions:** Optional 30-minute conversation affinity via `X-Session-Id` or prompt prefix hash.
   - **Opt-in LRU Response Cache:** Exact-match SHA-256 cache (`X-FreeLLM-Cache: on|off`), including SSE stream replay; consumes zero quota on hit.
5. **Media, Fusion & Prompt Compression:**
   - **Fusion (`model = "fusion"`):** Parallel fan-out to top N (default 3) distinct ready models, followed by a judge model synthesis (falling back to the best panel draft if the judge budget expires).
   - **Prompt Compression (`off` default | `lossless` | `standard` | `aggressive`, `X-FreeLLM-Compress` can disable or downgrade):** Deterministic, fail-open pipeline (repeated-block deduplication, whitespace normalization, tool-output ANSI/length filtering, stale file-read supersession) guarded by a fidelity gate (preserves code fences, URLs, numbers, error lines, ≥90% JSON keys; discards transform if output grows or fails check).
   - **Media Routes:** `/v1/images/generations` (`url` and `b64_json` normalization), `/v1/audio/speech` (OVH TTS / custom TTS, optional local Android `TextToSpeech` WAV fallback toggle), `/v1/audio/transcriptions` (Groq Whisper / HF / custom STT).
6. **Encrypted Storage & Key Vault:**
   - Provider API keys and unified server bearer tokens encrypted via Android Keystore (`AES/GCM/NoPadding`, hardware-backed where available), decrypted strictly in-memory per request.
   - Bulk `.env` / multi-line key importer with auto-platform detection & preview; passphrase-encrypted (PBKDF2 + AES-GCM) backup export & restore.
7. **Material 3 Jetpack Compose UI (5 Tabs):**
   - **Server:** Start/Stop LAN & localhost server toggle, IP:port + URL + unified token copy, QR pairing code, client setup snippets, WakeLock/battery status, live request ticker.
   - **Models:** Strategy & profile manager (reorderable fallback chains), searchable model list with `ready`/`needsKey`/`exhausted` pills, capability badges, provider sync, Fusion settings.
   - **Keys:** Keyless provider toggles, BYOK provider setup + live `Test Key` health check, Custom endpoint form, `.env` paste importer, backup export/import.
   - **Playground:** Streaming chat UI, model/strategy picker (`auto`, `fusion`, pinned), camera/gallery image attach & text/code file attach, monospace code blocks with copy, edit/regenerate, `X-Routed-Via` + TTFT/latency badges, local chat history + Markdown/JSON export.
   - **Analytics & Settings:** 24h / 7d / 30d request & token metrics, saved tokens (cache + compression), per-provider stats, recent redacted request/error log inspector, compression/cache/security settings.

### Non-Goals
- No `freellmapi.co` paid cloud account sync or proprietary hosted live feed.
- No `/v1/videos/generations` endpoint in v1 (deferred to keep media handling lean and reliable).
- No internet-facing tunneling, reverse proxy, or multi-user account management (single-owner device/trusted LAN only).
- No porting the ~60 unverified/promo/Telegram-gated adapters from upstream `freellmapi`.

### Anti-Goals
- **Zero silent secret leakage:** Upstream provider keys must never appear in logs, error payloads, analytics, exports (unless user explicitly initiates a key backup), or QR codes (QR shares only the local server URL + unified `freellmapi-…` token).
- **Zero silent dimension corruption:** Never fail over `/v1/embeddings` across different embedding model families/dimensions.
- **Zero silent capability drops:** Never route an image-bearing request to a text-only model; fail fast with HTTP 422.
- **Zero external telemetry:** No analytics, crash reporting, or prompt logging sent outside the phone and the user's chosen LLM providers.

---

## 4. Technical Constraints & Architecture

### Build & Platform Constraints
- **Target environment:** Built directly on Android via `adev` (`AGP 9.5.1`, `Kotlin 2.4.21`, `Gradle 9.9.0`, `Compose BOM 2026.09.00`, `compileSdk = 37`, `targetSdk = 37`, `minSdk = 26`, `arm64-v8a`).
- **Build-speed / dependency discipline (`ponytail`):**
  - Use Android's built-in `SQLiteOpenHelper` (no Room/KSP annotation processor overhead).
  - Minimal proven libraries:
    - `io.ktor:ktor-server-core` + `io.ktor:ktor-server-cio` + `io.ktor:ktor-server-content-negotiation` + `io.ktor:ktor-serialization-kotlinx-json` (lightweight coroutine HTTP server, pure Kotlin, no Netty reflection headaches on Android).
    - `com.squareup.okhttp3:okhttp` + `okhttp-sse` (connection pooling, timeouts, clean SSE streaming client).
    - `org.jetbrains.kotlinx:kotlinx-serialization-json` (all JSON wire translation & catalog parsing).
    - `com.google.zxing:core` (offline QR code bitmap generation for LAN pairing).
    - `androidx.compose.material:material-icons-extended` (only if needed; prefer core material icons + minimal vector drawables to keep APK lean).
- **Project Layout & Run Config:**
  - Root: `~/AndroidProjects/FreeLlmRouter`
  - Includes `.antigem/run.json` matching `adev` workflows (`assembleDebug`, `termux-open`, `testDebugUnitTest`).

### High-Level Component Architecture

```
Compose UI (5 tabs) ──▶ AppViewModels / Repositories
                              │
   ┌──────────────────────────┼──────────────────────────┐
   ▼                          ▼                          ▼
CryptoVault (Keystore)   RouterDb (SQLite)      GatewayService (ForegroundService)
AES-256-GCM keys         models, keys_meta,        Ktor CIO HTTP Server (:3001)
                         rate_ledger, logs,         ├─ /v1/* (OpenAI)
                         profiles, chats            ├─ /v1/messages (Anthropic)
                                                    ├─ /v1beta/* (Gemini)
                                                    └─ /v1/docs, /v1/usage
                                                           │
                                                           ▼
                                               RouterEngine (Shared Core)
                                                ├─ PromptCompression (opt-in)
                                                ├─ ResponseCache (opt-in LRU)
                                                ├─ CandidateSelector + RateLedger
                                                ├─ CooldownManager + StickySession
                                                ├─ FusionOrchestrator
                                                └─ ProviderAdapters (OkHttp)
                                                    ├─ OpenAICompatAdapter
                                                    ├─ GoogleGeminiAdapter
                                                    ├─ CloudflareAdapter
                                                    ├─ AIHordeAdapter
                                                    ├─ PollinationsAdapter
                                                    └─ MediaAdapters (Img/TTS/STT)
```

### Data Model & Encryption Boundaries
- **`keys` table:** `id`, `platform`, `label`, `encrypted_key` (Base64 IV + ciphertext from Android Keystore AES-GCM), `key_hint` (last 4 chars only), `base_url` (custom/zhipu), `enabled`, `status` (`unknown`/`healthy`/`invalid`/`rate_limited`), `last_checked_at`, `last_error`.
- **`models` table:** `id` (canonical route id), `platform`, `upstream_model_id`, `display_name`, `unified_group`, `modality` (`chat`/`embedding`/`image`/`tts`/`stt`), `embedding_family`, `embedding_dimensions`, `context_length`, `supports_vision`, `supports_tools`, `supports_reasoning`, `intelligence_tier` (1–10), `rpm_limit`, `rpd_limit`, `tpm_limit`, `tpd_limit`, `enabled`, `is_keyless`.
- **`model_aliases` / family mappings (`settings` or table):** Maps `claude-*` and `gemini-*` families (plus the pinned default embedding family) to `auto` or a specific model ID.
- **`profiles` & `profile_items` tables:** Named fallback chains (`default`, `coding`, `vision`, custom) with explicit priority order.
- **`rate_ledger` & `cooldowns` tables:** Counters bucketed by `(key_id, model_id, window_type, window_key)` + cooldown expiry timestamps and consecutive failure count.
- **`request_logs` table:** Timestamp, endpoint surface, requested model, routed `platform/model`, status code, TTFT ms, total latency ms, prompt/completion tokens, cache/compression flags, short redacted error string.
- **`conversations` & `messages` tables:** Local playground chat sessions, attachments metadata, served-via metadata.
- **`server_tokens` table:** SHA-256 hash + display prefix (`freellmapi-••••abcd`) + label + created/revoked timestamps.

---

## 5. Decisions Already Settled vs. Left to the Builder

### Settled by User & Design
1. Native Kotlin + Jetpack Compose + embedded Ktor CIO server in `~/AndroidProjects/FreeLlmRouter`.
2. API-server-first experience (LAN/localhost `/v1` OpenAI + `/v1/messages` Anthropic + `/v1beta` Gemini) with full Playground, Encrypted Vault, Smart Router/Profiles, Analytics, and Media/Fusion/Compression.
3. Verified keyless defaults (`Kilo`, `OVH`, `AI Horde`) + curated top BYOK providers + Custom endpoints + JSON/live catalog refresh (NOT the 75 unverified upstream promo adapters).
4. Pinned chat models always fail over down the active fallback chain once matching providers are exhausted; `claude-*` (`/v1/messages`) and `gemini-*` (`/v1beta`) alias-route to the active free pool by default with optional per-family pinning.
5. `[Designer's Call]` Canonical unified `models.id` + `platform/model` prefix support; app-owned `catalog.json` schema + raw `/v1/models` JSON import; strict `(embedding_family, embedding_dimensions)` lock for `/v1/embeddings`; live verification of keyless providers + exhaustive `MockWebServer` JVM tests for all 13 BYOK adapters and API wire translators (with live `Test Key` in the Vault UI).
6. Built-in `SQLiteOpenHelper`, Android Keystore AES-GCM, OkHttp, `kotlinx.serialization`, ZXing QR.
7. `minSdk = 26`, `compileSdk = 37`, `targetSdk = 37`, `arm64-v8a` builds via `adev`.

### Left to the Builder
- Internal Kotlin package layout (`data`, `domain/router`, `server`, `ui/*`), view-model state classes, and Compose theme tokens (Material 3 dark/light).
- Exact SQLite table column types, indices, and migration versioning.
- Exact scoring weights for `balanced`/`smart`/`fast`/`reliable` presets and EWMA smoothing factor.
- Exact UI layout polish (cards, spacing, dialogs, snippet formatting, markdown/code-block rendering in Compose without heavy webviews).
- Unit & integration test implementations (verifying routing/failover, cooldowns, ledger resets, wire translation, tool-call rescue, compression fidelity gate, and Ktor `/v1` end-to-end tests with `MockWebServer`; keyless providers live-checked directly during verification).
