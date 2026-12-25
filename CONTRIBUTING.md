# Contributing to FreeLLMRouter

Thanks for helping make FreeLLMRouter better. Bug reports, provider fixes,
catalog updates, tests, and documentation improvements are all welcome.

## Before you start

- Search existing issues first so we do not duplicate work.
- For a large change, open an issue describing the problem and your proposed
  approach before writing code.
- **Never commit or paste real API keys** in code, issues, pull requests,
  screenshots, or logs. Redact keys and account identifiers from any output
  you share.

## Development setup

Requirements:

- Android 8.0 (API 26) or newer device/emulator to run the app
- JDK 17
- Android SDK platform 37

Build and test:

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`.

## Adding or updating a provider

Most hosted providers are OpenAI-compatible and need only:

1. A `Platform` entry in
   `app/src/main/java/com/freellmrouter/app/domain/model/Models.kt`
   (id, display name, HTTPS base URL, key portal URL, whether a card is
   required, and an honest free-tier note including real limits).
2. Catalog rows in `app/src/main/assets/catalog.json` for models you have
   verified, with realistic rate limits.
3. A test or a note in the pull request showing how you verified the
   provider (for example, a redacted successful response).

Providers with a non-OpenAI-compatible wire format need an adapter under
`app/src/main/java/com/freellmrouter/app/data/provider/` and registration in
`ProviderRegistry`. Please keep free-tier claims accurate: state request,
context, and output limits when they are restrictive, and do not describe a
provider as unlimited unless its own documentation says so.

## Pull requests

- Keep each pull request focused on one change.
- Explain what changed, why, and how you tested it.
- Make sure `./gradlew testDebugUnitTest` passes; CI runs the unit tests and
  builds a debug APK on every pull request.
- Update documentation when behaviour, providers, or limits change.

## Reporting bugs

Use the bug report template and include your Android version, app version,
the provider/model involved, and redacted logs if you have them. Reports
without a real API key are always safe to share.
