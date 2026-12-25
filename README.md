# FreeLLMRouter

[![Android CI](https://github.com/s4hibsaifi-ai/FreeLLMRouter/actions/workflows/android.yml/badge.svg)](https://github.com/s4hibsaifi-ai/FreeLLMRouter/actions/workflows/android.yml)

**One local gateway on your Android phone, in front of dozens of free LLM providers — keyless ones included.**

FreeLLMRouter is a native Android app (Kotlin + Jetpack Compose) that runs a small API gateway on your device and routes requests across 61 built-in provider presets: 3 keyless providers that work with no account at all, 45 free tiers that need no card, and 13 providers whose free/trial tiers ask for a card. Add your own keys (bring-your-own-key), or point it at any custom OpenAI-compatible endpoint such as a local Ollama server.

Your apps and tools talk to **one local endpoint**; FreeLLMRouter picks a provider/model with quota left, fails over when one is rate-limited or down, and keeps track of usage per key and per model.

> **Note on wire formats:** the gateway speaks the OpenAI-compatible and Anthropic-compatible *wire formats* (plus a Gemini-style surface), so existing OpenAI/Anthropic/Gemini client code can point at it unchanged. OpenAI and Anthropic themselves are **not** built-in providers — the upstream providers are the free-tier services listed below.

## Download

**[Download the latest APK (v1.0.2)](https://github.com/s4hibsaifi-ai/FreeLLMRouter/releases/download/v1.0.2/FreeLLMRouter-v1.0.2.apk)** — Android 8.0+, 12.55 MB.
Install it, turn the gateway ON, and point any OpenAI-compatible client at `http://127.0.0.1:3001/v1`. Three providers work keyless, so it runs before you add any key.
The APK is debug-signed and not on the Play Store, so Android may show a sideload warning on install.
All releases: https://github.com/s4hibsaifi-ai/FreeLLMRouter/releases

## Highlights

- **Keyless out of the box** — Kilo Gateway, OVH AI Endpoints and AI Horde work with no account and no key, so the gateway is usable the moment you install it.
- **61 provider presets** with per-provider free-tier notes and key-portal links in the app, filterable by "no card" vs "card required".
- **46-model built-in catalog** (32 chat, 8 embedding, 3 image, 2 speech-to-text, 1 text-to-speech), each with context length, modality, vision/tool/reasoning flags and known rate limits.
- **Quota-aware routing** — candidates are ranked by quota headroom, reliability and speed (strategies: `auto`, `auto:balanced`, `auto:smart`, `auto:fast`, `auto:reliable`, `auto:cheap`), so requests go to keys/models that still have budget.
- **Failover built in** — rate-limited or failing providers are cooled down (including key-wide cooldown on `401`/`403`/`402`) and the request is retried on the next candidate, including mid-stream SSE error recovery.
- **Local-first & private** — keys are stored encrypted on-device; the gateway binds to `127.0.0.1:3001` by default, with optional Wi-Fi LAN exposure and bearer-token auth for serving your laptop.
- **Usage analytics** — per-model and total quota boards (RPM/RPD/TPM/TPD) in the Models and Analytics tabs.

## Gateway endpoints

Base URL (default): `http://127.0.0.1:3001`

| Method | Path | Description |
|---|---|---|
| GET | `/health` | Health check |
| GET | `/v1/models` | List catalog models |
| POST | `/v1/chat/completions` | OpenAI-compatible chat (streaming supported) |
| POST | `/v1/embeddings` | OpenAI-compatible embeddings |
| POST | `/v1/images/generations` | Image generation |
| POST | `/v1/audio/speech` | Text-to-speech |
| POST | `/v1/audio/transcriptions` | Speech-to-text |
| POST | `/v1/messages` | Anthropic-compatible messages |
| POST | `/v1/messages/count_tokens` | Anthropic-compatible token counting |
| GET | `/v1beta/models` | Gemini-style model list |
| POST | `/v1beta/models/{model}:generateContent` | Gemini-style generation |
| GET | `/v1/usage` | Quota/usage summary |
| GET | `/v1/openapi.json`, `/v1/docs` | OpenAPI spec and docs |

Example — let the router pick any model with quota left:

```bash
curl http://127.0.0.1:3001/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model": "auto", "messages": [{"role": "user", "content": "Hello!"}]}'
```

Or pin a specific catalog model, e.g. `"model": "groq/llama-3.3-70b-versatile"`. Any OpenAI-compatible client works by setting its base URL to `http://127.0.0.1:3001/v1`.

## Providers

Free tiers change often — the notes below mirror the presets in the app; always check the provider's own terms and limits.

### Keyless — no account, no key (3)

| Provider | Free tier | Get a key |
|---|---|---|
| Kilo Gateway | Keyless · optional personal key | [portal](https://app.kilo.ai) |
| OVH AI Endpoints | Keyless 2 req/min · card for project key | [portal](https://endpoints.ai.cloud.ovh.net/catalog) |
| AI Horde | Keyless volunteer queue · optional key | [portal](https://aihorde.net/register) |

### Free tier, no card required (45)

| Provider | Free tier | Get a key |
|---|---|---|
| Google Gemini | Free Flash/Pro tier · no card | [portal](https://aistudio.google.com/apikey) |
| Groq | Fast LPU free tier · no card | [portal](https://console.groq.com/keys) |
| Cerebras | Ultra-fast free tier · no card | [portal](https://cloud.cerebras.ai) |
| OpenRouter | :free models & embeddings · no card | [portal](https://openrouter.ai/keys) |
| Mistral | Free Experiment tier · phone verify | [portal](https://console.mistral.ai/api-keys/) |
| NVIDIA NIM | Free dev credits · no card | [portal](https://build.nvidia.com/settings/api-keys) |
| Cloudflare Workers AI | 10K neurons/day · no card | [portal](https://dash.cloudflare.com) |
| Cohere | Trial key (1K calls/mo) · no card | [portal](https://dashboard.cohere.com/api-keys) |
| HuggingFace Router | $0.10/mo router credit · no card | [portal](https://huggingface.co/settings/tokens) |
| Ollama Cloud | Free cloud models · no card | [portal](https://ollama.com/settings/keys) |
| Pollinations | Free text & image pollen · no card | [portal](https://enter.pollinations.ai) |
| Zhipu / Z.ai | Free flash tier (CN + z.ai) · no card | [portal](https://z.ai/manage-apikey/apikey-list) |
| LLM7.io | 100 req/hr free tier · no card | [portal](https://token.llm7.io) |
| SiliconFlow | Free Qwen/DeepSeek models · no card | [portal](https://cloud.siliconflow.com/account/ak) |
| SEA-LION (AI Singapore) | 10 RPM recurring · Google sign-in | [portal](https://sea-lion.ai) |
| Requesty | 200 req/day free tier · no card | [portal](https://www.requesty.ai) |
| Routeway | Daily free pool · no card | [portal](https://routeway.ai) |
| Api.Airforce | Daily free requests · no card | [portal](https://api.airforce) |
| OrcaRouter | Recurring $0 free aliases · no card | [portal](https://www.orcarouter.ai) |
| UnoRouter | :free routes · no card | [portal](https://unorouter.com) |
| xKiro | 5M tokens/day free tier · no card | [portal](https://xkiro.com) |
| Aion Labs | Free tier API key · no card | [portal](https://www.aionlabs.ai) |
| NavyAI | 150K tokens/day · no card | [portal](https://api.navy) |
| AnyAPI | Free basic models · no card | [portal](https://anyapi.ai) |
| BazaarLink | auto:free route · no card | [portal](https://bazaarlink.ai) |
| LongCat (Meituan) | Daily free quota · email signup | [portal](https://longcat.chat/platform) |
| cheapllm.shop | Free hourly quota · no card | [portal](https://cheapllm.shop/signup) |
| LLM.kiwi | 20 RPM auto router · no card | [portal](https://llm.kiwi/dashboard) |
| TokenReply | Free relay (Discord opt.) · no card | [portal](https://www.tokenreply.com/console/token) |
| PowerTokens | 0-credit glm-4.7-flash · no card | [portal](https://www.powertokens.ai) |
| ElectronHub | Shared weekly free credits · no card | [portal](https://app.electronhub.ai) |
| Experiential Labs | Shared monthly credits · no card | [portal](https://platform.experientiallabs.ai) |
| Router9 | Monthly free credits · no card | [portal](https://www.router9.com) |
| Septor Labs | Daily free-model quota · no card | [portal](https://septorlabs.com/dashboard) |
| CLoD | Daily free requests · no card | [portal](https://app.clod.io) |
| VoidAI | Daily credits · Discord verify | [portal](https://voidai.app/dashboard/settings) |
| IteraCompute | 30M free tokens/mo · no card | [portal](https://iteracompute.com/free/) |
| Agnes AI | Promo $0/token key · no card | [portal](https://platform.agnes-ai.com) |
| Novita AI | Trial credits & free auto · no card | [portal](https://novita.ai/) |
| FreeInference | Research free tier · no card | [portal](https://freeinference.org) |
| FreeModel | Monthly quota · Telegram verify | [portal](https://freemodel.in/dashboard) |
| ModelScope | Free daily quota · Aliyun CN auth | [portal](https://modelscope.cn/my/myaccesstoken) |
| MegaNova | Free chat tier · disable overages | [portal](https://console.meganova.ai) |
| Zro (MoonMath.ai) | Daily free quota · no card | [portal](https://zro.moonmath.ai/docs/api) |
| Unlid | 15 req/day free · 16K context · no card | [portal](https://unlid.ai) |

### Free/trial tier, card or billing verification required (13)

| Provider | Free tier | Get a key |
|---|---|---|
| Sail Research | $5/mo recurring · card required | [portal](https://app.sailresearch.com) |
| SambaNova Cloud | Starter trial · card required after | [portal](https://cloud.sambanova.ai/) |
| Scaleway Generative APIs | 1M free tokens · card KYC required | [portal](https://console.scaleway.com/) |
| Fireworks AI | $1 starter · card for ongoing | [portal](https://app.fireworks.ai/) |
| Nebius Token Factory | Trial credits · card verify | [portal](https://tokenfactory.nebius.com/) |
| Alibaba Model Studio (Intl) | 90-day trial quota · card verify | [portal](https://modelstudio.console.alibabacloud.com/) |
| DeepInfra | Pay-as-you-go · card required | [portal](https://deepinfra.com/dash/api_keys) |
| Together AI | Prepaid credit ($5-$15) · card | [portal](https://api.together.ai/) |
| Hyperbolic | Card required for Pro/full tier | [portal](https://app.hyperbolic.ai/settings/api-keys) |
| DeepSeek | Prepaid balance · card required | [portal](https://platform.deepseek.com/api_keys) |
| Reka | Prepaid credits · card required | [portal](https://platform.reka.ai) |
| OpenCode Zen | Card/deposit for API billing | [portal](https://opencode.ai/auth) |
| Chutes AI | Paid balance / subscription | [portal](https://chutes.ai) |

Plus a **Custom OpenAI-Compatible** preset for any other `/v1` endpoint (local Ollama, self-hosted servers, providers not listed above).

## Build & test

Requirements: JDK 17, Android SDK 37. Min SDK 26 (Android 8.0+), target SDK 37, version 1.0.2.

```bash
./gradlew testDebugUnitTest   # unit tests
./gradlew assembleDebug       # debug APK
```

CI runs both on every push and pull request (see the badge above) and uploads the debug APK as a build artifact.

## Tech stack

Kotlin, Jetpack Compose (Material 3), Ktor server (CIO) for the gateway, OkHttp (+ SSE) for upstream calls, kotlinx.serialization, ZXing for QR pairing.

## Security notes

- Bring your own keys: keys never leave the device except to the provider they belong to, and are stored encrypted at rest.
- The gateway is localhost-only by default. If you expose it on your Wi-Fi LAN, set a bearer token — anyone on the network could otherwise spend your free-tier quota.
- Never commit real API keys to issues, PRs or screenshots (see [SECURITY.md](SECURITY.md)).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) — including how to add a new provider preset.

## License

[MIT](LICENSE)
