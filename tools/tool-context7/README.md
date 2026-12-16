# tool-context7 — Native Context7 Documentation Tool

Native MK8 tool for [Context7](https://context7.com) over HTTPS (zero Node/`npx` CLI required). Retrieves current, version-specific documentation and code examples directly into agent workflows.

## Setup & Onboarding

- **Secret (`CONTEXT7_API_KEY`, optional)**: stored in the encrypted MK8 Vault. Anonymous calls work at low volume; add a key from your Context7 dashboard for reliable production rate limits.
- **Optional environment variable (`envFrom`)**:
  - `CONTEXT7_API_URL`: overrides the default API base URL (`https://context7.com`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `userAgent`, `requireApiKey`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxChars`, `maxResponseBytes`.

## Capabilities

All capabilities are read-only (`idempotent: true`, `cacheScope: "session"`):
- `tool.context7.resolve` `{libraryName, query, limit?}` — searches `/api/v2/libs/search` to find exact Context7 library IDs (e.g., `/vercel/next.js`).
- `tool.context7.docs` `{op: "search|context|fetch", query?, libraryId?, libraryName?, url?, limit?, maxChars?}` — queries `/api/v3/search` directly, `/api/v2/context` for a specific `libraryId`, or `/api/v3/fetch` for a documentation URL.

## Safety

- Base URLs and `fetch` target URLs are validated against local/private addresses via `Net.requirePublic`.
- Retrieved documentation is tagged as untrusted external data (`notice` field) and truncated to configured limits.
