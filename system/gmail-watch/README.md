# Gmail Watch (`system/gmail-watch`)

New-mail alerts the moment mail arrives. A persistent system plugin that keeps one IMAP IDLE
connection to the owner's Gmail inbox and, for each new message that matters, sends one alert to
every owner conversation (`owner.notify`: Telegram, console):

```
📧 Ana <ana@example.com>
Dinner on Friday
Shall we meet at 8? I booked the usual place…
(id 1a25cd2ce9fc5a5a)
```

The id works with the [Gmail tool](https://mk8.tools/plugins/gmail) (companion plugin, recommended): "read it", "reply that I'll be there",
"archive it".

## Setup

None beyond the Gmail tool's: it uses the same vault account (`EMAIL_SMTP_USERNAME` +
`EMAIL_SMTP_PASSWORD`, a Google app password — see the [Gmail tool's setup](https://mk8.tools/plugins/gmail)).
It starts with Kiwi. Without the secrets it waits quietly: one log line, then a new try every
`retryMinutes`, never an error.

## What triggers an alert

A new inbox message is announced when **both** hold:

1. it matches `notifyQuery`, a Gmail search (default `category:primary`), checked by Gmail itself;
2. with `peopleOnly` (default `true`), it was written by a person: no `List-Unsubscribe` header
   (not a mailing list) and not a no-reply robot.

Everything else (promotions, newsletters, notifications) stays silent.

## Silence, catch-up and no repeats

- **Quiet hours** (`quietHours`, default `23:00-07:00`, across midnight is fine) and a **mute** hold
  alerts. When the silence ends, the held ones arrive as one summary.
- **Downtime**: mail that arrived while Kiwi was off is caught up on the next start — the newest
  `maxCatchUp` (5) one by one, the older ones as one summary.
- **Never twice**: announced ids and the inbox position are kept in `data/gmail-watch.json`, so a
  reconnect or a restart does not repeat an alert. The first run starts from "now" (no flood of old
  mail).
- **Never lost**: an alert that cannot be sent (kernel unreachable) is held and sent by the next
  minute's flush.

## Control from the chat

| Ask Kiwi | Capability |
|---|---|
| "are email alerts on?" | `system.gmail.watch.status` → status (`watching`, `waiting-secrets`, `paused`, `reconnecting`, `login-refused`), alerts sent, alerts held, mute, quiet hours, query |
| "mute email alerts until 18:00" / "for 2 hours" / "turn them back on" | `system.gmail.watch.mute {until}` / `{minutes}` / `{off: true}` |
| "also tell me about emails from my bank" | `system.gmail.watch.config {notifyQuery: "category:primary OR from:mybank.com"}` |
| "include newsletters too" | `system.gmail.watch.config {peopleOnly: false}` |
| "quiet hours from 22:00 to 06:00" / "no quiet hours" | `system.gmail.watch.config {quietHours: "22:00-06:00"}` / `{quietHours: "off"}` |
| "turn off email alerts" | `system.gmail.watch.config {enabled: false}` |
| "back to the defaults" | `system.gmail.watch.config {reset: true}` |

Changes made from the chat are kept across restarts (in the state file) and take effect at once.

## Configuration (`plugin.json` → `config`)

| Key | Default | Meaning |
|---|---|---|
| `notifyQuery` | `category:primary` | Gmail search a new message must match |
| `peopleOnly` | `true` | only mail written by people |
| `quietHours` | `23:00-07:00` | when alerts are held (blank: never) |
| `enabled` | `true` | `false`: do not watch |
| `template` | `📧 {from}\n{subject}\n{snippet}\n(id {id})` | the alert text |
| `maxCatchUp` | `5` | after downtime, how many are announced one by one |
| `idleRefreshMinutes` | `25` | IDLE is renewed this often (Gmail drops it at ~29 min; capped at 28) |
| `retryMinutes` | `5` | how often to retry while the secrets are missing |

## How it works

- **IMAP IDLE** on the INBOX: Gmail pushes a notice when mail arrives; no polling. IDLE is renewed
  every `idleRefreshMinutes`, and the connection's read timeout is set above that.
- **New mail** = UIDs above the last one seen; the query check runs on Gmail (`X-GM-RAW`) over just
  those messages, and the body is fetched only for messages that will be announced (as a peek: it
  stays unread).
- **Failures**: a lost connection comes back with backoff (5 s doubling to 5 min); a refused login
  waits 15 min and the status says `login-refused`; a changed account in the vault restarts the
  watch. Status changes are logged once, not on every retry.
- Shared with the Gmail tool: `Gmail.java` (account, connection, message text, "written by a
  person?"; in the MK8 repository [`projects/Kiwi/helpers/Gmail.java`](https://github.com/gazolla/MK8/blob/main/projects/Kiwi/helpers/Gmail.java); the mk8.tools
  bundle carries its own copy).

## Access

Its keys are declared `"account": ["pessoal"]`, like the `gmail` tool's. It runs with no
conversation, so the vault gives it the primary's account (the bare names, as before): it watches
the owner's mailbox only. Watching each person's mailbox is for a later phase.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/GmailWatchTests.java` — quiet hours, the alert decision (query, people only, already
announced, mute, quiet hours), mute parsing, the bounded memory of ids, alerts and catch-up
summaries, held alerts flushed after a silence, a failed send held, the state file across a
restart, chat settings, the `plugin.json` contract, and `regression.json` run by the installer's
gate on an isolated kernel. `--offline` skips the gate.
