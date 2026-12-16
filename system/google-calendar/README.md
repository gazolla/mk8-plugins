# Google Calendar — your agenda, from any Kiwi conversation

Ask about your day, schedule meetings with a Google Meet link, find a time that works for everyone,
answer invitations, and get a heads-up before each meeting. It works from any Kiwi channel
(Telegram, Discord, the console, the dashboard) and in any language.

```
You  ▸ o que tenho amanhã?
Kiwi ▸ Amanhã (sex, 12 dez)
       • 09:00–09:30  Daily · 🎥
       • 14:00–15:00  Revisão com a Ana · 📍 Sala 2 · ❔ convite sem resposta
You  ▸ aceita a revisão e marca 45 min com o Bruno na segunda à tarde, com Meet
Kiwi ▸ ✅ Aceito: Revisão com a Ana
       ✅ 15:00–15:45  Bruno · 🎥   (invitation sent to bruno@…)
                                     … 10 minutes before:
Kiwi ▸ 📅 Em 10 min (15:00): Bruno
       🎥 https://meet.google.com/abc-defg-hij
```

## Setup: once, guided from the chat (about 5 minutes)

Say **"conectar o Google Calendar"** ("connect Google Calendar") to Kiwi. Google does not offer a
simple password for calendar access, so Kiwi uses your **own** Google sign-in client. It is free,
belongs only to you, and Kiwi walks you through it one step at a time.

1. **Create your client**, in the Google account that owns the calendar:
   1. [Create a project](https://console.cloud.google.com/projectcreate). Any name works, for
      example *Kiwi*.
   2. [Enable the Google Calendar API](https://console.cloud.google.com/apis/library/calendar-json.googleapis.com).
   3. [Branding](https://console.cloud.google.com/auth/branding) → **Get started**. Use the app name
      *Kiwi*, your email, and the audience **External**, then **Create**.
   4. [Audience](https://console.cloud.google.com/auth/audience) → **Publish app**. If you skip
      this, Google ends the access every 7 days. No review is needed for your own use.
   5. [Clients](https://console.cloud.google.com/auth/clients) → **Create client**, application type
      **Desktop app**, then **Create**.
2. **Send the Client ID, then the Client secret**, when Kiwi asks. They go straight into the vault
   (`GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`), never into the conversation.
3. **Sign in.** Kiwi sends you a link. Open it, choose your account and allow access. Google says
   *"Google hasn't verified this app"* because it is your own app: choose **Advanced → Go to Kiwi
   → Continue**.
   - **On the computer that runs Kiwi**, the page shows 🥝📅 *Connected*, and Kiwi tells you what
     is still on today's agenda.
   - **On another device** (your phone), or when **Kiwi runs on a server (a VPS)**, the last page
     will not load. That is expected: copy its address (it starts with `http://127.0.0.1`) and send it
     to Kiwi. The code in it only works together with a one-time PKCE key that never leaves Kiwi's
     machine. On a Linux server with no screen, Kiwi gives this instruction first.

The sign-in uses OAuth with PKCE and a one-time listener on `127.0.0.1`. The resulting refresh token
is stored in the vault (`GOOGLE_CALENDAR_REFRESH_TOKEN`). To revoke it, say "desconectar o Google
Calendar" ("disconnect Google Calendar"), or remove Kiwi at
[myaccount.google.com/permissions](https://myaccount.google.com/permissions).

## What it can do

| Capability | What it does |
|---|---|
| `tool.calendar.agenda {from?, to?, days?, calendar?, query?, max?}` | Your events, recurring ones expanded, merged from every calendar you show in Google Calendar (or one, or `all`). Ready-to-show text grouped by day ("Hoje", "Amanhã"), with ❔ for invitations you have not answered. Also searches titles, descriptions, places and guests. |
| `tool.calendar.get {id, calendar?}` | One event in full: description, guests and their answers, organizer, reminders, recurrence, Meet link. |
| `tool.calendar.create {title, start, end? \| duration?, …}` | Creates an event. See the options below. |
| `tool.calendar.update {id, …, addAttendees?, removeAttendees?, moveTo?}` | Reschedules, keeping the length when only the start moves. Changes any field, adds or removes guests, adds Meet, moves to another calendar. An occurrence's id changes that occurrence only; `seriesId` changes the whole series. |
| `tool.calendar.delete {id, series?, notify?}` | Deletes one occurrence, or the whole recurring series. |
| `tool.calendar.respond {id, response, comment?}` | Accepts, declines or answers *maybe* to an invitation, with a note to the organizer. |
| `tool.calendar.free {from?, to?, duration?, attendees?, hours?, weekends?}` | Free slots of a given length, on quarter hours, inside your working hours, across your calendars and the guests' (Google free/busy). Calendars Google does not share are listed. |
| `tool.calendar.calendars {}` | Your calendars: name, id, access, time zone. |
| `tool.calendar.setup {action?}` | Onboarding and status (`status`, `connect`, `code`), `settings`, `disconnect`. |

Options for `create`:

- **Time:** `title` and `start`, then `end` or `duration` in minutes (default 60). A date alone
  makes an all-day event, and its end date is inclusive.
- **Guests:** `attendees`. Google emails them an invitation immediately.
- **Video and reminders:** `meet: true` adds a Google Meet link; `reminders` takes minutes, for
  example `[10, 60]`.
- **Recurrence:** `daily`, `weekdays`, `weekly`, `monthly` or `yearly`, optionally with
  `;COUNT=n` or `;UNTIL=…`, or any `RRULE`.
- **Look and visibility:** `color` (`tomato`, `basil`, `peacock`…); `busy: false` shows the time
  as free; `visibility: private`.
- **Where:** `calendar`, by name or id.
- **Special kinds:** `kind`, either `focus` or `outOfOffice` (Workspace accounts).
- **Quick add:** `text` alone, for example *"Dentista sexta 15h"*, uses Google's quick add.

The answer warns when the new event **overlaps** another one.

Calendars can be named loosely ("Trabalho", "trab", or the id). Times are written in your
calendar's time zone and returned the same way, so the agent never has to handle UTC offsets.

### Heads-ups and the morning agenda

While connected, the plugin tells you in your Kiwi channels:

- **📅 10 minutes before each meeting**, with the Meet link and the place. It skips all-day events
  and invitations you declined.
- **☀️ At 07:30, today's agenda.** If the day is empty, it says so.

Change these from the chat, for example "avise 5 minutos antes" ("remind me 5 minutes before") or
"sem resumo de manhã" ("no morning summary"). These call `setup {action: "settings",
reminderMinutes, briefingTime, workHours}` and are kept across restarts in
`data/google-calendar.json`.

## Configuration (`plugin.json` → `config`)

| Key | Default | Meaning |
|---|---|---|
| `language` | `auto` | Language of the plugin's own lines (`pt` or `en`). |
| `reminderMinutes` | `10` | Heads-up before each meeting (0 = off). |
| `briefingTime` | `07:30` | The morning agenda (empty = off). |
| `workHours` | `09:00-18:00` | The hours that `free` searches. |
| `defaultDurationMinutes` | `60` | Length of a new event when no end or duration is given. |

## Each person's own calendar

The Google client (`GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`) is the house's
(`"account": ["casa"]`): set up once, by who runs the house. Each person then signs in with her own
Google account: her refresh token is hers in the vault (`"account": ["pessoal"]`), her sign-in link
goes to her own conversations, and she sees only her own calendar — a family calendar is a Google
calendar they share. The plugin never learns who the person is: every request runs with the
connection of the token the vault gives for its conversation, one at a time.

- While the Google app is unverified, Google shows each person the "not verified" warning
  (Advanced → continue); with the app in *Testing*, each person must be added as a test user and
  the sign-in lasts 7 days.
- Reminders and the morning agenda stay the owner's (no conversation: the primary's token).

## Install

Ask Kiwi: *"install the google-calendar plugin from the registry"*. The `mk8-registry` tool fetches it
from [mk8.tools](https://mk8.tools/plugins/google-calendar), checks its sha256, and the plugin
installer runs its `regression.json` on an isolated kernel before it goes live.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/GoogleCalendarTests.java`.
The tests run offline against a fake Google: one local server plays the OAuth token endpoint (it
checks the PKCE verifier) and the Calendar API in memory. They cover:

- **Text and time:** time parsing, recurrence and colors; agenda text, free slots and reminders.
- **Onboarding:** the guided steps; the real loopback sign-in, with the refresh token stored in the
  vault; the address pasted from a phone, and a forged state refused.
- **Events:** agenda across calendars and search; create with Meet, guests, reminders, recurrence
  and the overlap warning; reschedule keeping the length; guests added and removed; moves; answers
  to invitations; deleting one occurrence or the series; quick add.
- **Free time:** with a guest's calendar.
- **Heads-ups:** reminders and the morning agenda, each sent once.
- **Access:** a revoked authorization, disconnect and settings.
- **Per person:** her own token or none, her own sign-in link, the house's client set by the house.

The `regression.json` cases (setup and agenda without a client, a bad setting) run on an isolated
kernel.
