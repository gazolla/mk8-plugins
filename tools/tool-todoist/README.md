# tool-todoist — Native Todoist API v1 Tool

Native MK8 tool for [Todoist](https://todoist.com) targeting the Unified REST API v1 (`/api/v1`, zero Node/`npx` required).

## Setup & Onboarding

- **Secret (`TODOIST_API_TOKEN`)**: stored in the encrypted MK8 Vault.
- **Optional environment variables (`envFrom`)**:
  - `TODOIST_API_URL`: overrides base URL (`https://api.todoist.com/api/v1`).
  - `TODOIST_PROJECT_ID`: default project ID when omitted in calls.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `userAgent`, `defaultProjectId`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.todoist.projects` `{op: "list|get|sections|labels", projectId?, limit?, cursor?}`
- `tool.todoist.tasks` `{op: "list|get|comments", taskId?, projectId?, sectionId?, label?, limit?, cursor?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.todoist.task_write` `{op: "create|update|close|reopen|comment", taskId?, projectId?, sectionId?, content?, description?, priority?, dueString?, dueDate?, labels?, body?}`

## Safety

- Base URLs are validated against local/private addresses via `Net.requirePublic`.
- Write actions are flagged `guarded` and `sensitive`; external task text is returned under the untrusted-data `notice`.
