# tool-linear — Native Linear GraphQL Tool

Native MK8 tool for [Linear](https://linear.app) using parameterized GraphQL queries and mutations over HTTPS (zero external CLI or Node server required).

## Setup & Onboarding

- **Secret (`LINEAR_API_KEY`)**: Personal API Key stored in the encrypted MK8 Vault. (Or pass an OAuth token via `config.authHeaderPrefix = "Bearer"`.)
- **Optional environment variables (`envFrom`)**:
  - `LINEAR_API_URL`: GraphQL endpoint override (defaults to `https://api.linear.app/graphql`).
  - `LINEAR_TEAM_ID`: default team UUID when omitted from calls.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `apiBaseUrl`, `userAgent`, `authHeaderPrefix`, `defaultTeamId`, `timeoutSeconds`, `defaultLimit`, `maxLimit`, `maxBodyChars`, `maxResponseBytes`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.linear.teams` `{op: "list|states|cycles", teamId?, limit?}` — lists workspace teams or fetches workflow states and cycles.
- `tool.linear.issues` `{op: "list|search|get", issueId?, teamId?, state?, query?, limit?}` — lists, searches, or inspects full issue details and comments.

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.linear.issue_write` `{op: "create|update|comment", teamId?, issueId?, title?, description?, stateId?, priority?, assigneeId?, body?}` — creates/updates issues or posts comments.

## Safety

- Endpoint is verified against local/private addresses via `Net.requirePublic`.
- Uses parameterized GraphQL `$variables` (never concatenates user strings into GraphQL syntax).
- Write mutations are flagged `guarded` and `sensitive`; returned issue descriptions are marked untrusted data.
