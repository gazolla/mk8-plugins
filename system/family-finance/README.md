# family-finance

Household expense tracking, recurring bills & subscriptions with due-date reminders, price-hike detection, monthly summaries and shared-expense splitting in local SQLite (`data/family-finance.db` or `MK8_FINANCE_DB`).

Tracking and reminders only — never executes payments or stores card/bank credentials.

## Capabilities

- `finance.expense.add` — Record an expense (optionally split equally among `splitWith`).
- `finance.bill.add` — Register a monthly or yearly bill/subscription with due-date reminders.
- `finance.bill.paid` — Mark a bill paid, record expense and flag price hikes above `priceHikeAlertPercent`.
- `finance.summary` — Monthly or date-range spending summary by category + previous-period comparison.
- `finance.split.balance` — Simplified net balances ("who owes whom") for shared expenses.
- `finance.list` — List recent expenses, bills and subscriptions.
- `finance.remove` — Remove a record by id within caller's areas.
