# tool-calendar

Local SQLite calendar for Kiwi (zero external account required): store holidays, optional holidays, events, birthdays and reminders in `data/calendar.db`, with recurrence expansion (`daily`, `weekly`, `monthly`, `yearly`), conflict detection, free-slot search, `.ics` import, and per-area isolation for family spaces.

## Setup

No credentials or external services are required.

Optional environment variable (also configurable in `plugin.json`):
- `MK8_CALENDAR_DB` — path to the SQLite database file (default: `data/calendar.db`).

## Capabilities

- `local.calendar.add` — create a single event or an idempotent batch (`events: [...]`). Duplicate entries (`area`, `date`, `startTime`, `title`) are skipped automatically.
- `local.calendar.list` — list events in a `[from, to]` date range with optional `area`, `category` and `query` filters, expanding recurrences and flagging timed conflicts.
- `local.calendar.update` — edit an existing event by `id` within the caller's areas.
- `local.calendar.delete` — delete an event by `id`, or delete a batch by `source` (optionally scoped by `year` and `area`).
- `local.calendar.free` — compute free time windows per day in `[from, to]`, respecting timed events and skipping days marked as `holiday` by default.
- `local.calendar.import_ics` — import `VEVENT` entries from a workspace `.ics` file into the caller's area.
