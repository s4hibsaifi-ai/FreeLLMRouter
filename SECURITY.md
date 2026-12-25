# Security Policy

FreeLLMRouter is a bring-your-own-key tool: it stores and uses API keys for
third-party LLM providers on your device.

## Protect your keys

- Never commit real API keys to this repository or paste them into issues,
  pull requests, screenshots, or logs.
- Set spending limits with your providers where possible, especially for
  keys with billing enabled.
- If a key is exposed, revoke it with the provider immediately and create a
  new one. Removing it from a commit is not enough.

## Reporting a vulnerability

Please do not open a public issue for a security vulnerability, and never
include a real API key in a report. Instead, contact the maintainer
privately through GitHub (for example, via a private vulnerability report
if enabled on this repository) with:

- A description of the issue and its impact
- Steps to reproduce, using fake or redacted keys
- The app version and Android version affected

We will acknowledge the report and work on a fix before any public
disclosure.
