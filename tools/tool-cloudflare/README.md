# tool-cloudflare — Native Cloudflare REST API v4 Tool

Native MK8 tool for Cloudflare over HTTPS (zero external `wrangler`/`cf` CLI required).

## Setup & Onboarding

- **Secret (`CLOUDFLARE_API_TOKEN`)**: scoped API token kept encrypted in the Vault (`https://dash.cloudflare.com/profile/api-tokens`).
  - Configure via `jbang mk8 onboard <app>` or in chat when prompted by `secret.elicit`.
- **Optional environment variables (`envFrom`)**:
  - `CLOUDFLARE_API_URL`: overrides the REST v4 base URL (`https://api.cloudflare.com/client/v4`).
  - `CLOUDFLARE_ACCOUNT_ID`: default Cloudflare Account ID used by `tool.cloudflare.workers`.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `defaultAccountId`, `timeoutSeconds`, `defaultPerPage`, `maxPerPage`, `maxBodyChars`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.cloudflare.zones` `{op: "list|get", zoneId?, name?, limit?}`
- `tool.cloudflare.dns` `{op: "list", zoneId, type?, name?, limit?}`
- `tool.cloudflare.workers` `{op: "list|routes|kv_namespaces|kv_keys|kv_get", accountId?, zoneId?, namespaceId?, key?, limit?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.cloudflare.dns_write` `{op: "create|update|delete", zoneId, recordId?, type?, name?, content?, ttl?, proxied?}`
- `tool.cloudflare.cache_purge` `{zoneId, purgeEverything?, files?, tags?, hosts?}`

## Safety

- Endpoints are verified with `Net.requirePublic`; resource IDs are strictly validated.
- Write/purge operations require explicit `guarded` approval in owner policies.
- External API payloads are returned tagged as untrusted data (`notice` field).
