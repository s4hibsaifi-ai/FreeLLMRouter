# FreeLLMRouter

A native Android AI API gateway and multi-provider router, written in Kotlin
with Jetpack Compose.

FreeLLMRouter lets you add API keys from multiple LLM providers
(OpenAI, Anthropic, Gemini) and routes requests across them, so a single
provider hitting a quota or error does not have to stop your app.

## Features

- Multi-provider routing across OpenAI, Anthropic and Gemini API keys
- Automatic model switching based on quota headroom ranking
- Key-wide cooldown when a provider returns HTTP 402
- Mid-stream failover with SSE error recovery and a reconnect budget
- Per-model and total quota pool shown in the Models tab
- Add Key screen that marks providers you have already added
- Local gateway server built on Ktor, with OkHttp for upstream calls

## Requirements

- Android 8.0 (API 26) or newer
- JDK 17 to build

## Build

```sh
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`.

To run the unit tests:

```sh
./gradlew test
```

## Usage

1. Install the app and open the Add Key screen.
2. Add an API key for each provider you want to use.
3. Check the Models tab to see per-model and total quota.
4. Point your client at the local gateway and send requests as usual;
   FreeLLMRouter picks a provider/model and fails over when needed.

## Security notes

- This is a bring-your-own-key tool. Your provider API keys are yours:
  never commit real keys to this repository or share them in issues.
- Review the code before using it with keys that have billing enabled,
  and set spending limits with your providers where possible.

## Status

Early development (version 1.0.1). Expect rough edges; issues and pull
requests are welcome.

## License

MIT. See [LICENSE](LICENSE).
