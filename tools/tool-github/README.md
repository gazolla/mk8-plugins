# tool-github — Native GitHub REST API v3 Tool

Native MK8 tool for GitHub over HTTPS (no external `gh` CLI required). Supports public read operations out of the box and authenticated/private/write operations via the MK8 Vault.

## Setup & Onboarding

- **Secret (`GITHUB_TOKEN`)**: stored in the encrypted Vault (or read from environment during development). Optional for public read-only calls; required for private repositories and all write operations (`issue_write`, `pull_write`).
  - Create a fine-grained or classic token at `https://github.com/settings/tokens` with only the scopes you want Kiwi to use (`repo`, `issues`, `pull_requests`, `actions`).
  - Configure via `jbang mk8 onboard <app>` or in chat when prompted by `secret.elicit`.
- **Optional environment variables (`envFrom`)**:
  - `GITHUB_API_URL`: overrides the default REST base URL (`https://api.github.com`).
  - `GITHUB_DEFAULT_OWNER`: default owner/org used when calling with short repository names (`"MK8"` instead of `"gazolla/MK8"`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `apiVersion`, `userAgent`, `defaultOwner`, `timeoutSeconds`, `defaultPerPage`, `maxPerPage`, `maxBodyChars`, `maxDiffChars`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.github.search` `{kind: "repositories|code|issues|users", query, sort?, order?, limit?}`
- `tool.github.repo` `{op: "get|tree|file|releases", repo, path?, ref?, limit?}`
- `tool.github.issues` `{op: "list|get|comments", repo, number?, state?, labels?, limit?}`
- `tool.github.pulls` `{op: "list|get|files|diff|reviews", repo, number?, state?, limit?}`
- `tool.github.actions` `{op: "workflows|runs|jobs", repo, runId?, branch?, status?, limit?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.github.issue_write` `{op: "create|comment|close|reopen|add_labels", repo, number?, title?, body?, labels?}`
- `tool.github.pull_write` `{op: "create|comment|review|merge", repo, number?, title?, body?, head?, base?, event?, mergeMethod?}`

## Safety

- Public endpoints are validated against private/local/link-local addresses via `Net.requirePublic`.
- Repository slugs and paths reject path traversal (`..`).
- External repository/issue/PR text is returned as untrusted data (`notice` field).
