# FreeLLMRouter for Android Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a standalone native Android APK (`com.freellmrouter.app`) in `~/AndroidProjects/FreeLlmRouter` that runs a localhost/LAN OpenAI, Anthropic, and Gemini API gateway with smart routing, failover, encrypted key vault, playground chat, analytics, media routes, Fusion, and prompt compression.

**Architecture:** Single-module Android Kotlin + Jetpack Compose app backed by Android `SQLiteOpenHelper`, Android Keystore AES-256-GCM encryption, OkHttp for outbound provider calls/SSE, and an embedded Ktor CIO server running inside a `ForegroundService`. All `/v1/*`, `/v1/messages`, and `/v1beta/*` requests share one `RouterEngine` pipeline (compression, LRU cache, quota ledger, cooldowns, failover, Fusion, and media routing).

**Tech Stack:** Kotlin 2.4.21, AGP 9.5.1, Gradle 9.9.0, Jetpack Compose BOM 2026.09.00, Material 3, Ktor CIO 3.6.2, OkHttp + okhttp-sse + MockWebServer 5.5.1, kotlinx-serialization-json 1.13.0, ZXing core 3.5.4, kotlinx-coroutines-test 1.11.0, Android SDK `SQLiteOpenHelper` & Keystore.

**Spec:** `/data/user/0/ai.antigem/files/home/AndroidProjects/FreeLlmRouter/docs/specs/2026-12-16-freellmapi-android-design.md`

## Global Constraints

- Project lives at `~/AndroidProjects/FreeLlmRouter` (`com.freellmrouter.app`) with `.antigem/run.json` kept in sync.
- `minSdk = 26`, `compileSdk = 37`, `targetSdk = 37`, `arm64-v8a` phone builds via `adev ./gradlew ... --console=plain`.
- Zero Room/KSP or native C/C++ NDK dependencies; use built-in `SQLiteOpenHelper` and pure Kotlin/JVM dependencies.
- Never leak decrypted upstream keys in logs, HTTP error responses, analytics, or QR payloads (QR shares only server URL + unified `freellmapi-…` token).
- Pinned chat models always try matching providers/families first and fail over to the active fallback chain when exhausted; `claude-*` (`/v1/messages`) and `gemini-*` (`/v1beta`) alias-route to the active free pool by default.
- `/v1/embeddings` failover is strictly locked to identical `(embedding_family, embedding_dimensions)`.
- Vision payloads route only to vision-capable models (HTTP 422 `no_vision_model` when none are enabled).

## Review Focus

- **Client socket disconnect mid-SSE stream:** When an OpenAI/Anthropic/Gemini client aborts mid-stream, upstream OkHttp call cancels immediately and must not trigger a provider cooldown. (Test in Task 7.)
- **Multi-turn Gemini `thoughtSignature` preservation:** Tool calls from Gemini re-sent by OpenAI/Anthropic clients (even with rewritten tool call IDs) reattach cached `thoughtSignature`. (Test in Task 6.)
- **Malformed `.env` paste & non-ASCII keys / SSRF custom URLs:** Non-printable or non-ASCII key chars (e.g. `…`) and non-http(s) custom URLs fail validation cleanly before touching OkHttp headers or the DB. (Test in Task 3.)
- **Concurrent Fusion / burst rate-ledger atomicity:** Parallel requests under `fusion` or bursts never pick duplicate models in one panel or race past RPM/RPD caps. (Test in Task 4 & Task 7.)
- **Busy port / missing Wi-Fi when starting LAN server:** Port bind failure or missing LAN IP surfaces an explicit error state to the UI without crashing `GatewayService`. (Test in Task 7.)

---

### Task 1: Project Scaffold, Dependencies & Manifest

**Files:**
- Create: `~/AndroidProjects/FreeLlmRouter/` (via `adev-new compose`)
- Modify: `gradle/libs.versions.toml`
- Modify: `build.gradle.kts`
- Modify: `app/build.gradle.kts`
- Modify: `app/src/main/AndroidManifest.xml`
- Modify: `.antigem/run.json`
- Test: `app/src/test/java/com/freellmrouter/app/SanityTest.kt`

**Interfaces:**
- Produces: Buildable AGP 9.5.1 / Kotlin 2.4.21 project with Ktor 3.6.2, OkHttp 5.5.1, kotlinx-serialization-json 1.13.0, ZXing 3.5.4, JUnit 4, MockWebServer, `ktor-server-test-host`, and `kotlinx-coroutines-test`.

- [ ] **Step 1: Scaffold the base Compose project with `adev-new` and initialize git**

```bash
adev-new compose ~/AndroidProjects/FreeLlmRouter --package com.freellmrouter.app --name "FreeLLMRouter"
cd ~/AndroidProjects/FreeLlmRouter && git init && git add . && git commit -m "chore: scaffold compose project"
```

- [ ] **Step 2: Configure `gradle/libs.versions.toml`, `build.gradle.kts`, `app/build.gradle.kts`, and `AndroidManifest.xml`**

Add `kotlin-serialization` plugin (`2.4.21`), Ktor (`ktor-server-core`, `ktor-server-cio`, `ktor-server-content-negotiation`, `ktor-serialization-kotlinx-json`, `ktor-server-test-host` `3.6.2`), OkHttp (`okhttp`, `okhttp-sse`, `mockwebserver` `5.5.1`), `kotlinx-serialization-json` (`1.13.0`), `com.google.zxing:core` (`3.5.4`), `junit:junit` (`4.13.2`), and `kotlinx-coroutines-test` (`1.11.0`). Set `minSdk = 26`, `compileSdk = 37`, `targetSdk = 37`. Add `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WAKE_LOCK` permissions and `<service android:name=".service.GatewayService" android:foregroundServiceType="dataSync" android:exported="false" />`. Update `.antigem/run.json` to include `Run unit tests` (`adev ./gradlew testDebugUnitTest --console=plain`).

- [ ] **Step 3: Write failing sanity test and verify test runner works**

```kotlin
package com.freellmrouter.app
import org.junit.Assert.assertEquals
import org.junit.Test

class SanityTest {
    @Test fun packageConfigured() { assertEquals("com.freellmrouter.app", SanityCheck.PACKAGE) }
}
```

Run `cd ~/AndroidProjects/FreeLlmRouter && adev ./gradlew testDebugUnitTest --console=plain` -> Expected: FAIL (unresolved `SanityCheck`).

- [ ] **Step 4: Add `SanityCheck` object in `app/src/main/java/com/freellmrouter/app/SanityCheck.kt` and re-run test**

Run `adev ./gradlew testDebugUnitTest --console=plain` -> Expected: PASS. Commit.

---

### Task 2: Domain Models & Bundled Catalog (`assets/catalog.json`)

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/domain/model/Models.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/catalog/CatalogLoader.kt`
- Create: `app/src/main/assets/catalog.json`
- Test: `app/src/test/java/com/freellmrouter/app/CatalogLoaderTest.kt`

**Interfaces:**
- Produces:
  - `enum class Platform(val id: String, val displayName: String, val defaultBaseUrl: String, val keylessSupported: Boolean)` covering `KILO`, `OVH`, `AIHORDE`, `GOOGLE`, `GROQ`, `CEREBRAS`, `OPENROUTER`, `MISTRAL`, `NVIDIA`, `CLOUDFLARE`, `COHERE`, `HUGGINGFACE`, `OLLAMA`, `POLLINATIONS`, `ZHIPU`, `LLM7`, `CUSTOM`.
  - `enum class Modality { CHAT, EMBEDDING, IMAGE, TTS, STT }`
  - `enum class RoutingStrategy { ACTIVE_CHAIN, BALANCED, SMART, FAST, RELIABLE, CHEAP }`
  - `data class CatalogModel(...)`, `data class KeyRecord(...)`, `data class UnifiedChatRequest(...)`, `data class UnifiedChatResponse(...)`, `data class UnifiedStreamEvent(...)`
  - `object CatalogLoader { fun parseAppCatalog(jsonText: String): List<CatalogModel>; fun parseOpenAiModelsList(platform: Platform, jsonText: String): List<CatalogModel> }`

- [ ] **Step 1: Write failing tests in `CatalogLoaderTest.kt`**

Test `parseAppCatalog` parses bundled schema with `unifiedGroup`, `embeddingFamily`, `embeddingDimensions`, `isKeyless`, and rejects malformed items; test `parseOpenAiModelsList` maps `{"data":[{"id":"llama-3.1-8b-instant"}]}` to `CatalogModel` entries with `embeddingDimensions = null` (excluded from embedding failover).

- [ ] **Step 2: Run test to verify it fails**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.CatalogLoaderTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement `Models.kt`, `CatalogLoader.kt`, and curated `assets/catalog.json`**

Populate `assets/catalog.json` from verified MIT `freellmapi` specs + live keyless catalogs (`Kilo`, `OVH`, `AI Horde`, plus top models & rate limits for all 13 BYOK platforms and standard embedding families `Qwen3-Embedding-8B`, `gemini-embedding-001`, `embed-v4.0`, `bge-m3`, `nv-embedqa-e5-v5`).

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.CatalogLoaderTest --console=plain` -> Expected: PASS. Commit.

---

### Task 3: Crypto Vault, Input Validation & SQLite Persistence

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/data/crypto/CryptoVault.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/crypto/EnvKeyImporter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/db/RouterDbHelper.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/db/RouterRepository.kt`
- Test: `app/src/test/java/com/freellmrouter/app/CryptoAndImportTest.kt`

**Interfaces:**
- Consumes: `Platform`, `CatalogModel`, `KeyRecord` (Task 2)
- Produces:
  - `interface SecretCipher { fun encrypt(plain: String): String; fun decrypt(encoded: String): String }`
  - `class AesGcmSecretCipher(keyBytes: ByteArray) : SecretCipher` (unit-testable) and `class AndroidKeyStoreCipher(alias: String) : SecretCipher`
  - `object KeyValidator { fun validatePrintableAsciiKey(key: String): String?; fun validateCustomBaseUrl(url: String): String? }`
  - `object EnvKeyImporter { fun preview(rawText: String, existingHints: Set<String>): List<ParsedEnvKey> }`
  - `object VaultBackupCodec { fun exportEncrypted(passphrase: String, payload: BackupPayload): String; fun importEncrypted(passphrase: String, blob: String): BackupPayload }` (PBKDF2WithHmacSHA256 + AES-256-GCM so exported backups never leave keys plaintext)
  - `class RouterRepository(db: SQLiteOpenHelper, cipher: SecretCipher)` with CRUD for keys, models, aliases, profiles, rate ledger, cooldowns, logs, conversations, messages, server tokens, settings, and encrypted vault backup export & import.

- [ ] **Step 1: Write failing tests in `CryptoAndImportTest.kt` (including Review Focus non-ASCII & URL SSRF/scheme validation)**

Assert:
1. `AesGcmSecretCipher` encrypts `"gsk_secret_123"` to distinct ciphertext per call and decrypts back identically.
2. `KeyValidator.validatePrintableAsciiKey("AIzaSy…truncated")` returns a descriptive error mentioning non-ASCII index; `validatePrintableAsciiKey("AIzaSyValid123")` returns `null`.
3. `KeyValidator.validateCustomBaseUrl("javascript:alert(1)")` and `validateCustomBaseUrl("ftp://host")` return errors; `https://api.example.com/v1` and LAN `http://192.168.1.5:11434/v1` return `null`.
4. `EnvKeyImporter.preview("GROQ_API_KEY=gsk_abc123\nGEMINI_API_KEY=AIzaSyXYZ\nCUSTOM_URL=https://local/v1")` auto-detects `Platform.GROQ`, `Platform.GOOGLE` and skips/flags bad chars.
5. `VaultBackupCodec.exportEncrypted` + `importEncrypted` round-trips keys with the right passphrase and throws on a wrong passphrase.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.CryptoAndImportTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement `CryptoVault.kt`, `EnvKeyImporter.kt`, `RouterDbHelper.kt`, and `RouterRepository.kt`**

Ensure `RouterDbHelper` seeds keyless sentinel entries (`Kilo`, `OVH`, `AI Horde`), bundled `CatalogLoader` models, default `default` / `coding` / `vision` fallback profiles, initial `freellmapi-<hex>` hashed server token, and default aliases (`claude-* -> auto`, `gemini-* -> auto`, default embedding family `Qwen3-Embedding-8B`). Keys are never stored plaintext in SQLite and `request_logs` never persist credentials.

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.CryptoAndImportTest --console=plain` -> Expected: PASS. Commit.

---

### Task 4: Rate-Limit Ledger, Cooldowns & Smart Candidate Selection

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/domain/router/RateLedger.kt`
- Create: `app/src/main/java/com/freellmrouter/app/domain/router/CooldownManager.kt`
- Create: `app/src/main/java/com/freellmrouter/app/domain/router/CandidateSelector.kt`
- Test: `app/src/test/java/com/freellmrouter/app/RouterSelectionTest.kt`

**Interfaces:**
- Consumes: `Models.kt`, `RouterRepository` (Tasks 2–3)
- Produces:
  - `class RateLedger(clock: () -> Long, store: LedgerStore)`: `synchronized`/`Mutex`-protected `canAccept(keyId, model): Boolean`, `reserveAndRecord(keyId, model, promptTokens, completionTokens)`, `syncFromHeaders(keyId, model, headers)`, window key computation (`America/Los_Angeles` date for `GOOGLE`, UTC date for provider daily cap, rolling 24h for per-model daily, minute bucket for RPM/TPM).
  - `class CooldownManager(clock: () -> Long)`: `recordFailure(keyId, modelId, httpStatus, retryAfterSec)`, `recordSuccess(keyId, modelId, ttftMs, totalMs)`, `isCoolingDown(keyId, modelId): Boolean`, EWMA speed & reliability stats.
  - `class StickySessionStore(clock: () -> Long, ttlMs: Long = 1_800_000L)`: tracks 30-min `(sessionKey -> modelId)` affinity from `X-Session-Id` or prompt prefix hash.
  - `class CandidateSelector(ledger: RateLedger, cooldowns: CooldownManager, sticky: StickySessionStore)`: `selectCandidates(request: RouteRequest, snapshot: RouterSnapshot): SelectionResult` returning ordered `List<RouteCandidate>` or typed failure (`UnknownProfile`, `NoVisionModel`, `IncompatibleEmbedding`).

- [ ] **Step 1: Write failing tests in `RouterSelectionTest.kt` (including Review Focus concurrency & embedding dimension tests)**

Assert:
1. Pinned model `llama-3.3-70b-instruct` places matching providers first, followed by active fallback chain models when matching keys are on 429 cooldown.
2. Vision request with zero enabled vision models returns `SelectionResult.Error(422, "no_vision_model")`.
3. `auto:<unknown>` returns `SelectionResult.Error(400, "unknown_profile")`.
4. Embedding `auto` resolves to configured default family; failover occurs only between `bge-m3` 1024-dim providers and never crosses to 4096-dim or `embeddingDimensions == null`.
5. Concurrent `reserveAndRecord` coroutines respect `rpmLimit = 2` atomically without over-admitting.
6. Google RPD resets at `America/Los_Angeles` midnight while UTC provider caps reset at UTC midnight.
7. `StickySessionStore` prefers the pinned session model within 30 minutes and clears affinity after expiry.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.RouterSelectionTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement `RateLedger.kt`, `CooldownManager.kt`, and `CandidateSelector.kt`**

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.RouterSelectionTest --console=plain` -> Expected: PASS. Commit.

---

### Task 5: Prompt Compression Pipeline, Response Cache & Tool-Call Rescue

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/domain/pipeline/PromptCompressor.kt`
- Create: `app/src/main/java/com/freellmrouter/app/domain/pipeline/ResponseCache.kt`
- Create: `app/src/main/java/com/freellmrouter/app/domain/pipeline/ToolCallRescue.kt`
- Test: `app/src/test/java/com/freellmrouter/app/PipelineTest.kt`

**Interfaces:**
- Consumes: `UnifiedChatRequest`, `UnifiedChatResponse`, `UnifiedStreamEvent` (Task 2)
- Produces:
  - `enum class CompressionMode { OFF, LOSSLESS, STANDARD, AGGRESSIVE }`
  - `object PromptCompressor { fun compress(messages: List<ChatMessage>, configured: CompressionMode, headerOverride: String?): CompressionResult }`
  - `class ResponseCache(maxEntries: Int = 128, ttlMs: Long = 3_600_000L)`: SHA-256 keyed LRU cache storing complete non-stream response or SSE event list.
  - `object ToolCallRescue { fun rescueIfNeeded(content: String?, toolsPresent: Boolean): List<ToolCall>? }`

- [ ] **Step 1: Write failing tests in `PipelineTest.kt`**

Assert:
1. Header `X-FreeLLM-Compress: aggressive` cannot elevate `configured = STANDARD` above `STANDARD`, whereas `lossless` or `off` downgrades it; `configured = OFF` stays `OFF`.
2. Fidelity gate discards compression if a fenced code block, URL, error line, numeric literal, or >10% of JSON keys are lost, or if byte length grows.
3. `Standard` collapses ANSI codes and repetitive log middle lines while keeping head/tail error lines.
4. `ResponseCache` differentiates entries by compression config + model + messages and replays stored SSE events verbatim without hitting upstream.
5. `ToolCallRescue` parses `{"name":"get_weather","arguments":{"city":"Lahore"}}` or `<tool_call>...</tool_call>` from plain text into structured `ToolCall` when `toolsPresent = true`.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.PipelineTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement `PromptCompressor.kt`, `ResponseCache.kt`, and `ToolCallRescue.kt`**

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.PipelineTest --console=plain` -> Expected: PASS. Commit.

---

### Task 6: Outbound Provider Adapters & Media Routers

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/ProviderAdapter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/OpenAICompatAdapter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/GoogleGeminiAdapter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/CloudflareAdapter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/AIHordeAdapter.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/PollinationsAndZhipuAdapters.kt`
- Create: `app/src/main/java/com/freellmrouter/app/data/provider/MediaAdapters.kt`
- Test: `app/src/test/java/com/freellmrouter/app/ProviderAdaptersTest.kt`

**Interfaces:**
- Consumes: `Models.kt`, `OkHttpClient`, `ToolCallRescue` (Tasks 2, 5)
- Produces:
  - `interface ProviderAdapter { suspend fun chat(ctx: ProviderCallContext, req: UnifiedChatRequest): UnifiedChatResponse; fun chatStream(ctx: ProviderCallContext, req: UnifiedChatRequest): Flow<UnifiedStreamEvent>; suspend fun validateKey(ctx: ProviderCallContext): KeyValidationStatus; suspend fun fetchModels(ctx: ProviderCallContext): List<String> }`
  - `class ProviderRegistry(client: OkHttpClient)` resolving every `Platform` + `CUSTOM` `baseUrl`.
  - `class MediaAdapters(client: OkHttpClient)` implementing `embed(...)`, `generateImage(...)` (`url` and `b64_json`), `speech(...)`, and `transcribe(...)`.

- [ ] **Step 1: Write failing `MockWebServer` tests in `ProviderAdaptersTest.kt` (including Review Focus `thoughtSignature` test)**

Assert:
1. `OpenAICompatAdapter`: sends/parses non-stream & SSE deltas, injects `HTTP-Referer`/`X-Title` for OpenRouter, omits `Authorization` for keyless Kilo, validates Kilo via `/api/gateway/models`, normalizes Ollama `message.reasoning`, enforces `forceSingleToolCall` for NVIDIA.
2. `GoogleGeminiAdapter`: translates OpenAI tools + `google_search` grounding to `functionDeclarations`/`googleSearch`; caches `thoughtSignature` by tool call ID and `(name, args)` fingerprint and echoes it back on the next turn even when the client rewrote the tool call ID; detects `QuotaFailure` `PerDay` on 429.
3. `CloudflareAdapter`: splits `accountId:token`, flattens `content = null` on assistant tool messages, enforces 10K daily neuron budget.
4. `AIHordeAdapter`: uses `0000000000` when keyless, floors `max_tokens >= 16`, wraps `stop` string into array, strips `tools`, converts kudos response to estimated token counts, wraps non-stream reply into SSE when `stream = true`.
5. `PollinationsAdapter` validates `/account/key` (401 invalid, 402/200 valid); `ZhipuAdapter` falls back from `open.bigmodel.cn` to `api.z.ai` on 401.
6. `MediaAdapters`: embeddings pass `input_type` only to NVIDIA/asymmetric custom; image gen converts URL <-> `b64_json` when requested; Groq STT multipart upload and OVH TTS return valid audio bytes.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.ProviderAdaptersTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement all provider & media adapters cleanly around shared OkHttp + SSE parsing helpers**

Ensure cancellation of upstream `Call` in `awaitClose` / `invokeOnCancellation` whenever downstream coroutine/client closes.

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.ProviderAdaptersTest --console=plain` -> Expected: PASS. Commit.

---

### Task 7: `RouterEngine`, Fusion, Protocol Translators, Embedded Ktor Server & `GatewayService`

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/domain/router/RouterEngine.kt`
- Create: `app/src/main/java/com/freellmrouter/app/domain/router/FusionOrchestrator.kt`
- Create: `app/src/main/java/com/freellmrouter/app/server/WireTranslators.kt` (Anthropic `/v1/messages` + Gemini `/v1beta` bidirectional request/response/SSE translation + OpenAPI JSON & HTML `/v1/docs`)
- Create: `app/src/main/java/com/freellmrouter/app/server/GatewayServer.kt`
- Create: `app/src/main/java/com/freellmrouter/app/service/GatewayService.kt`
- Test: `app/src/test/java/com/freellmrouter/app/GatewayServerTest.kt`

**Interfaces:**
- Consumes: `RouterRepository`, `CandidateSelector`, `PromptCompressor`, `ResponseCache`, `ProviderRegistry`, `MediaAdapters` (Tasks 3–6)
- Produces:
  - `class RouterEngine(...)`: `suspend fun executeChat(req: UnifiedChatRequest, meta: RequestMeta): ChatOutcome`, `fun streamChat(req: UnifiedChatRequest, meta: RequestMeta): Flow<UnifiedStreamEvent>`, plus `executeEmbedding`, `executeImage`, `executeSpeech`, `executeTranscription`.
  - `class FusionOrchestrator(...)`: `executeFusion(...)` running up to 3 distinct ready models concurrently and synthesizing with a judge (falling back to best draft if judge exceeds budget).
  - `class GatewayServer(engine: RouterEngine, repo: RouterRepository)` with `fun Application.configureGateway()` (usable both by `embeddedServer(CIO, ...)` and Ktor `testApplication`).
  - `class GatewayService : Service()` managing `embeddedServer(CIO)`, persistent notification, WakeLock/WifiLock, `StateFlow<ServerState>` (Stopped / Running(host, port, url) / Error(message)).

- [ ] **Step 1: Write failing tests in `GatewayServerTest.kt` (covering Review Focus disconnect, concurrency & bind errors)**

Using Ktor `testApplication` + `MockWebServer`:
1. Auth enforcement: missing/bad bearer key -> 401; valid `freellmapi-…` -> 200; `GET /v1/models` honors `?available=true` and `?execution_status=ready|needsKey|exhausted` plus "ready only by default" setting.
2. `POST /v1/chat/completions` failover from 429 provider to second provider sets `X-Routed-Via`; streaming ends with `choices: []` usage chunk + `[DONE]`.
3. `POST /v1/messages` translates Anthropic messages/tools/claude alias and emits `message_start` / `content_block_delta` / `message_delta` / `message_stop` SSE + `X-Routed-Via`.
4. `POST /v1beta/models/gemini-2.5-flash:generateContent` and `:streamGenerateContent?alt=sse` alias-route through an OpenAI-compat mock upstream and reverse-translate back to valid Gemini JSON/SSE.
5. `model = "fusion"` selects 3 distinct models in parallel and synthesizes via judge (and falls back to top draft when judge times out).
6. Aborting an active SSE client cancels the upstream `MockWebServer` stream without putting the healthy provider into cooldown.
7. Starting `GatewayServer` on an already-occupied TCP port returns a clean `Result.failure` / `ServerState.Error` rather than throwing uncaught.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.GatewayServerTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement `RouterEngine.kt`, `FusionOrchestrator.kt`, `WireTranslators.kt`, `GatewayServer.kt`, and `GatewayService.kt`**

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.GatewayServerTest --console=plain` -> Expected: PASS. Commit.

---

### Task 8: Jetpack Compose Material 3 UI (5 Tabs + QR Pairing + Vault + Playground + Analytics)

**Files:**
- Create: `app/src/main/java/com/freellmrouter/app/ui/theme/Theme.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/AppViewModel.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/components/QrAndCodeBlocks.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/screens/ServerScreen.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/screens/ModelsScreen.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/screens/KeysScreen.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/screens/PlaygroundScreen.kt`
- Create: `app/src/main/java/com/freellmrouter/app/ui/screens/AnalyticsScreen.kt`
- Modify: `app/src/main/java/com/freellmrouter/app/MainActivity.kt`
- Test: `app/src/test/java/com/freellmrouter/app/AppViewModelAndQrTest.kt`

**Interfaces:**
- Consumes: `RouterRepository`, `RouterEngine`, `ProviderRegistry`, `GatewayService`, ZXing `QRCodeWriter` (Tasks 3–7)
- Produces: Complete 5-tab Material 3 UI (`Server`, `Models`, `Keys`, `Playground`, `Analytics`), QR bitmap generator, `.env` paste preview dialog, JSON/Markdown chat exporter, JSON vault backup export/import, client snippet generator (`Claude Code`, `OpenAI Python`, `curl`, `Gemini CLI`).

- [ ] **Step 1: Write failing unit tests in `AppViewModelAndQrTest.kt`**

Test snippet generation (`ANTHROPIC_BASE_URL`, `OPENAI_BASE_URL`, `GEMINI_API_KEY_BASE`), QR bitmap encoding returns non-empty square `BitMatrix` containing only server URL + unified token (never upstream provider keys), and `exportChatMarkdown` / `exportChatJson` formatting.

- [ ] **Step 2: Run test to verify failure**

Run: `adev ./gradlew testDebugUnitTest --tests com.freellmrouter.app.AppViewModelAndQrTest --console=plain` -> Expected: FAIL.

- [ ] **Step 3: Implement Theme, ViewModel, QR/Snippet components, 5 screens, and `MainActivity`**

Keep each screen focused and clean; request `POST_NOTIFICATIONS` permission on API 33+ when starting the server, include a battery-optimization exemption status check/shortcut button on `ServerScreen`, and support camera/gallery image picker + document picker (`ActivityResultContracts`) in `PlaygroundScreen`.

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `adev ./gradlew testDebugUnitTest --console=plain` -> Expected: ALL PASS. Commit.

---

### Task 9: APK Build, Live Keyless Verification & Install Prep

**Files:**
- Verify: `~/AndroidProjects/FreeLlmRouter/app/build/outputs/apk/debug/app-debug.apk`
- Create/Run: `app/src/test/java/com/freellmrouter/app/LiveKeylessSmokeCheck.kt` (optional `@Ignore` or standalone CLI check / curl verification)

- [ ] **Step 1: Run full JVM test suite after final edits**

Run: `cd ~/AndroidProjects/FreeLlmRouter && adev ./gradlew testDebugUnitTest --console=plain` -> Expected: 0 failures.

- [ ] **Step 2: Build debug APK (`arm64-v8a`)**

Run: `cd ~/AndroidProjects/FreeLlmRouter && adev ./gradlew assembleDebug --console=plain` -> Expected: `BUILD SUCCESSFUL` and `app/build/outputs/apk/debug/app-debug.apk` exists.

- [ ] **Step 3: Live-verify keyless provider paths (`Kilo`, `OVH`, `AI Horde`) against live endpoints from this phone**

Confirm all three return valid responses matching the adapters' parsed shapes, and run `termux-open app/build/outputs/apk/debug/app-debug.apk` (or `adb install -r` if user paired ADB) so the user can install and launch immediately.
