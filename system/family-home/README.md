# family-home

Household assets, preventive maintenance, warranties and quick-reference house facts for Kiwi.

## Capabilities

- `home.maint.add` — Register a recurring maintenance task (`everyMonths` or `everyDays`) with advance reminders.
- `home.maint.done` — Record completion (with optional cost/notes) and advance `nextDue`.
- `home.warranty.add` — Register a product warranty with optional workspace receipt path (`docPath`) and expiry alerts.
- `home.fact.set` — Store or update a quick-reference house fact (`registro-agua`, `pediatra`, `veterinario`, filter sizes).
- `home.list` — List maintenance tasks, warranties and house facts visible to the caller.
- `home.remove` — Remove an item by id within the caller's accessible areas.
