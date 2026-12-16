# tool-firecrawl — Native Firecrawl REST API v1 Tool

Native MK8 tool for Firecrawl over HTTPS (zero external CLI). Complements single-page browsing with site URL mapping, multi-page crawling and structured JSON extraction.

## Setup & Onboarding

- **Secret (`FIRECRAWL_API_KEY`)**: required in the encrypted Vault (or environment during development).
  - Obtain a key at `https://firecrawl.dev/app/api-keys`.
  - Configure via `jbang mk8 onboard <app>` or in chat when prompted by `secret.elicit`.
- **Optional environment variable (`envFrom`)**:
  - `FIRECRAWL_API_URL`: overrides the Firecrawl REST base URL (defaults to `https://api.firecrawl.dev/v1`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `timeoutSeconds`, `pollIntervalMs`, `pollTimeoutSeconds`, `defaultLimit`, `maxLimit`, `maxChars`, `maxResponseBytes`.

## Capabilities (`idempotent: true`, `cacheScope: "session"`)

- `tool.firecrawl.scrape` `{url, formats?, onlyMainContent?, waitForMs?, maxChars?}`
- `tool.firecrawl.map` `{url, search?, limit?, includeSubdomains?}`
- `tool.firecrawl.crawl` `{op: "start|status|wait", url?, jobId?, limit?, maxDepth?, includePaths?, excludePaths?, saveDir?, preview?}`
- `tool.firecrawl.extract` `{urls, prompt?, schema?, enableWebSearch?}`

## Safety

- Every target URL (and `FIRECRAWL_API_URL`) is validated against loopback/private/link-local addresses via `Net.requirePublic` before leaving the tool.
- `saveDir` is confined strictly inside the caller's `workspace/` area via `Workspace.resolve`.
- Crawled/scraped content is tagged as untrusted external data.
