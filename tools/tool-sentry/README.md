# tool-sentry — Native Sentry REST API Tool

Native MK8 tool for [Sentry](https://sentry.io) (SaaS and self-hosted) over REST API `/api/0` with zero external CLI required.

## Setup & Onboarding

- **Secret (`SENTRY_AUTH_TOKEN`)**: stored in the encrypted MK8 Vault.
- **Optional environment variables (`envFrom`)**:
  - `SENTRY_API_URL`: base URL override for self-hosted Sentry (defaults to `https://sentry.io/api/0`).
  - `SENTRY_ORG`: default organization slug when omitted in calls.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `userAgent`, `defaultOrg`, `defaultStatsPeriod`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxFrames`, `maxBodyChars`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.sentry.projects` `{op: "organizations|list", org?, limit?}`
- `tool.sentry.issues` `{op: "list|get|latest_event", org?, project?, issueId?, query?, sort?, statsPeriod?, limit?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.sentry.issue_write` `{op: "resolve|ignore|reopen", issueId, org?}`

## Safety

- Base URLs are validated against local/private addresses via `Net.requirePublic`.
- Stacktraces and error payloads are trimmed (`maxFrames`, `maxBodyChars`) and returned with the untrusted external-data `notice`.
- Issue state transitions are flagged `guarded` and `sensitive`.
