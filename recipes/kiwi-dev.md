# Kiwi Dev — Engineering, SRE & Incident Copilot

A purpose-built Kiwi recipe for software engineers, SREs, and technical founders. It brings together GitHub, Sentry, Linear, Railway, Cloudflare, Context7 live docs, PostgreSQL, and SQLite with native MK8 human-approval gates (`guarded` / `sensitive`) before any external change or write runs.

## 1. Included Plugins

| Role | Plugins |
| :--- | :--- |
| **Front door & agents** | `assistant`, `coder`, `creator`, `operator` (uses websites; stops before any step that cannot be undone; keeps routines), `planner`, `researcher`, `steward`, `troubleshooter`, `writer` |
| **Channels & observability** | `console`, `telegram`, `dashboard` |
| **Code & docs** | `tool-browser` (read a page, act on the sites you allow, routines, page watchers), `tool-github`, `tool-context7`, `tool-firecrawl`, `tool-search`, `tool-filesystem`, `tool-compute`, `tool-pdf`, `tool-render`, `tool-datetime` |
| **Errors, issues & infra** | `tool-sentry`, `tool-linear`, `tool-railway`, `tool-cloudflare` |
| **Databases** | `tool-postgres` (read/write), `tool-sqlite` (workspace SQLite + CSV import/export) |
| **Platform & safety** | `vault`, `budget`, `context`, `heartbeat`, `workflow`, `triage`, `platform`, `evolver`, `plugin-installer`, `mk8-registry`, `mcp` |

## 2. Install & Configure

```bash
jbang mk8 new kiwi-dev dev-ops
jbang mk8 onboard dev-ops
jbang mk8 start dev-ops
```

Recommended secrets in the encrypted Vault (configured on demand during onboarding or in chat):
- **Required:** `OPENROUTER_API_KEY`
- **As needed by your stack:** `GITHUB_TOKEN`, `SENTRY_AUTH_TOKEN`, `LINEAR_API_KEY`, `RAILWAY_TOKEN`, `CLOUDFLARE_API_TOKEN`, `POSTGRES_URL`, `CONTEXT7_API_KEY`, `FIRECRAWL_API_KEY`, `BRAVE_API_KEY`, `TELEGRAM_BOT_TOKEN`

## 3. Real-World Playbooks

- **Production error triage (`Sentry -> GitHub -> Linear`):**
  *"Check unresolved Sentry errors from the last 24h (`tool-sentry`), inspect the latest event stacktrace, locate the offending file in our GitHub repo (`tool-github`), verify the library behavior in `tool-context7`, and propose a Linear bug ticket + fix plan for approval (`tool-linear`)."*
- **Safe database & deploy diagnostics (`Postgres + Railway + Cloudflare`):**
  *"Check the latest Railway deploy logs, verify Cloudflare DNS records, and inspect our PostgreSQL `orders` table schema and recent status counts read-only (`tool-postgres`)."*
- **Architecture & audit PDF deliverables (`tool-render` + `tool-pdf`):**
  *"Export post-mortem findings to Markdown + Mermaid diagram via `tool-render`, merge with compliance notes via `tool-pdf`, and post the PDF to Telegram."*
