# tool-notion — Native Notion REST API Tool

Native MK8 tool for [Notion](https://notion.so) over the official REST API (zero Node/MCP bridge required).

## Setup & Onboarding

- **Secret (`NOTION_TOKEN`)**: internal integration secret stored in the encrypted MK8 Vault. Remember to share target Notion pages or databases with your integration.
- **Optional environment variables (`envFrom`)**:
  - `NOTION_API_URL`: API base URL override (defaults to `https://api.notion.com/v1`).
  - `NOTION_VERSION`: `Notion-Version` header override (defaults to `2025-09-03`; supports `2022-06-28` as well).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `notionVersion`, `userAgent`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxChars`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.notion.search` `{query?, objectType?: "page|data_source", limit?, startCursor?}`
- `tool.notion.pages` `{op: "read|blocks|query_data_source", pageId?, databaseId?, dataSourceId?, filterJson?, limit?, startCursor?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.notion.page_write` `{op: "create|append", parentPageId?, dataSourceId?, pageId?, title?, content?, propertiesJson?}`

## Safety

- Base URLs are validated against local/private addresses via `Net.requirePublic`.
- Retrieved Notion content is truncated (`maxChars`) and tagged as untrusted external data (`notice` field).
- Write operations are flagged `guarded` and `sensitive`.
