# Kiwi Intel — Market, SEO & Competitor Intelligence Pipeline

Designed for recurring research, scraping, market monitoring, and client reporting workflows. Combines Firecrawl structured extraction, headless browser fallback, workspace SQLite snapshots, deterministic Java CSV/JSON analytics, PDF reading, and Vega-Lite/A4 PDF report generation.

## 1. Included Plugins

| Role | Plugins |
| :--- | :--- |
| **Front door & agents** | `assistant`, `planner`, `researcher`, `steward`, `troubleshooter`, `writer` |
| **Collection & documents** | `tool-firecrawl`, `tool-search`, `tool-browser`, `rss-news-tool`, `tool-pdf`, `tool-vision` |
| **Storage & exact compute** | `tool-sqlite` (read/write, CSV import/export), `tool-compute`, `tool-filesystem`, `tool-datetime` |
| **Publishing & delivery** | `tool-render` (charts & paginated PDFs), `tool-notion`, `tool-obsidian`, `gmail`, `email-sender-tool`, `telegram`, `console`, `dashboard` |
| **Platform & safety** | `vault`, `budget`, `context`, `heartbeat`, `workflow`, `triage`, `platform`, `plugin-installer`, `mk8-registry`, `mcp` |

## 2. Install & Configure

```bash
jbang mk8 new kiwi-intel intel-bot
jbang mk8 onboard intel-bot
jbang mk8 start intel-bot
```

Recommended keys: `OPENROUTER_API_KEY`, `FIRECRAWL_API_KEY`, `BRAVE_API_KEY`, and optionally `NOTION_TOKEN` / `OBSIDIAN_VAULT_PATH` / `TELEGRAM_BOT_TOKEN`.

## 3. Real-World Playbooks

- **Recurring Competitor Price Tracker (`Firecrawl -> SQLite -> Render PDF`):**
  *"Extract pricing tiers from these 5 competitor URLs using `tool-firecrawl` schema extraction, record timestamped rows in `intel.sqlite` (`tool-sqlite`), compare against last week using SQL, generate a Vega-Lite price chart + paginated PDF executive brief with `tool-render`, and notify me on Telegram."*
- **Industry Whitepaper / Report Synthesis (`PDF + Vision -> Notion`):**
  *"Extract key statistics from `report.pdf` via `tool-pdf` (rendering chart pages with `render_pages` for `tool-vision`), summarize findings cleanly with `writer`, export clean CSV tables from `tool-sqlite`, and publish a Notion page (`tool-notion`)."*
