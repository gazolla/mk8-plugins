# tool-calendar

Local SQLite calendar for Kiwi (zero external account required): store holidays, optional holidays, events, birthdays and reminders in `data/calendar.db`, with recurrence expansion (`daily`, `weekly`, `monthly`, `yearly`), conflict detection, free-slot search, `.ics` import, and per-area isolation for family spaces.

## Setup

No credentials or external services are required.

Optional environment variable (also configurable in `plugin.json`):
- `MK8_CALENDAR_DB` — path to the SQLite database file (default: `data/calendar.db`).

## Capabilities

- `local.calendar.add` — create a single event or an idempotent batch (`events: [...]`), with optional flexible recurrence (`daily`/`weekly`/`monthly`/`yearly`, `interval`, `daysOfWeek`, `recurrenceUntil`). Duplicate entries (`area`, `date`, `startTime`, `title`) are skipped automatically.
- `local.calendar.list` — list events in a `[from, to]` date range with optional `area`, `category` (single or comma-separated, e.g. `holiday,optional_holiday`) and `query` filters, expanding recurrences and flagging timed conflicts.
- `local.calendar.update` — edit an existing event by `id` within the caller's areas (including moving it to another area the caller has access to).
- `local.calendar.delete` — delete an event by `id`, or delete a batch by `source` (optionally scoped by `year` and `area`).
- `local.calendar.free` — compute free time windows per day in `[from, to]`, respecting timed events and skipping days marked as `holiday` by default.
- `local.calendar.next` — return the next upcoming events/holidays with `daysUntil` countdown and `dayOfWeek`.
- `local.calendar.workdays` — deterministic business-day calculator (`op: "count"` in `[from, to]`, or `op: "add"` N business days) skipping weekends and calendar holidays.
- `local.calendar.import_ics` — import `VEVENT` entries from a workspace `.ics` file into the caller's area (including `INTERVAL` and `BYDAY`).
- `local.calendar.export_ics` — export events in `[from, to]` to an RFC 5545 `.ics` file in the caller's workspace/area and announce it to chat.
- `local.calendar.digest` — check today's (or next `daysAhead` days') events and publish `owner.notify` only when at least one matching event exists (silent on empty days — ideal for a single daily routine at `08:00` with zero LLM calls).
