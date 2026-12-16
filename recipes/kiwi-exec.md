# Kiwi Exec — Founder & Executive Chief of Staff

A lean operational assistant designed for founders, executives, and freelancers running on Telegram, Discord, or the terminal. Intentionally omits software code-generation agents (`coder`, `creator`) for a focused footprint while connecting Gmail, Google Calendar, Todoist, Notion, Obsidian, audio voice memos, and PDF/image documents.

## 1. Included Plugins

| Role | Plugins |
| :--- | :--- |
| **Front door & agents** | `assistant`, `planner`, `researcher`, `steward`, `troubleshooter`, `writer` |
| **Channels & triggers** | `console`, `telegram`, `discord`, `dashboard`, `gmail-watch` (IMAP IDLE alerts), `google-calendar` |
| **Mail, tasks & notes** | `gmail`, `email-sender-tool`, `tool-todoist`, `tool-notion`, `tool-obsidian` |
| **Documents, media & web** | `tool-pdf`, `tool-vision`, `tool-audio`, `tool-render`, `tool-firecrawl`, `tool-browser`, `tool-search`, `rss-news-tool`, `tool-compute`, `tool-filesystem`, `tool-datetime`, `tool-weather` |
| **Platform & safety** | `vault`, `budget`, `context`, `heartbeat`, `workflow`, `triage`, `plugin-installer`, `mk8-registry`, `mcp` |

## 2. Install & Configure

```bash
jbang mk8 new kiwi-exec exec-assistant
jbang mk8 onboard exec-assistant
jbang mk8 start exec-assistant
```

- Core keys: `OPENROUTER_API_KEY`, `TELEGRAM_BOT_TOKEN` (optional), Gmail address + App Password, Google Calendar OAuth, `TODOIST_API_TOKEN`, `NOTION_TOKEN`, `OBSIDIAN_VAULT_PATH`.
- All outbound actions (`gmail.send`, `tool.todoist.task_write`, `tool.notion.page_write`, `tool.pdf.sign`) enforce draft workflows or explicit owner approval gates.

## 3. Real-World Playbooks

- **Morning Executive Briefing (`Steward + Calendar + Gmail + Todoist`):**
  Ask `steward` via `heartbeat` to run at 08:00: inspect today's `google-calendar` meetings, unread `gmail` priority threads, overdue `tool-todoist` tasks, and weather (`tool-weather`), delivering a single concise Telegram digest.
- **Inbox Triage & Meeting Prep:**
  *"Read my unread Gmail thread with Acme Corp (`gmail`), save their contract PDF attachment, extract the key terms via `tool-pdf` (or `tool-vision` if scanned), append meeting notes in Notion (`tool-notion`), and save a reply draft in Gmail."*
- **PKM & Voice-to-Action:**
  Send a Telegram voice message (`tool-audio`) or receipt photo (`tool-vision`); Kiwi transcribes it, files a note in Obsidian (`tool-obsidian`), and queues Todoist follow-ups for confirmation.
