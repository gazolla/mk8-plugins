# tool-railway — Native Railway GraphQL v2 Tool

Native MK8 tool for Railway over HTTPS GraphQL v2 (zero external `railway` CLI required).

## Setup & Onboarding

- **Secret (`RAILWAY_TOKEN`)**: Railway Account or Project API token kept encrypted in the Vault (`https://railway.com/account/tokens`).
  - Configure via `jbang mk8 onboard <app>` or in chat when prompted by `secret.elicit`.
- **Optional environment variables (`envFrom`)**:
  - `RAILWAY_API_URL`: overrides the GraphQL v2 endpoint (`https://backboard.railway.app/graphql/v2`).
  - `RAILWAY_PROJECT_ID`: default Railway project ID used when omitted in tool calls.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `defaultProjectId`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxLogsLines`, `maxChars`, `maxResponseBytes`, `maskVariableValues`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.railway.projects` `{op: "list|get", projectId?, limit?}`
- `tool.railway.deployments` `{op: "list|get|logs", projectId?, serviceId?, environmentId?, deploymentId?, limit?}`
- `tool.railway.variables` `{environmentId, projectId?, serviceId?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.railway.deploy_control` `{op: "redeploy|restart|rollback", deploymentId, serviceId?, environmentId?}`

## Safety

- Parameterized GraphQL queries/mutations only (zero dynamic GraphQL string interpolation).
- `tool.railway.variables` masks values (`"***"`) by default (`config.maskVariableValues: true`) so secrets never enter LLM chat history.
- Endpoint URLs are validated with `Net.requirePublic`.
- Mutation capabilities require explicit `guarded` approval in owner policies.
