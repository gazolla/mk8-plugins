# Kiwi Family — user manual

One Kiwi for a whole household. Everyone talks to it in their own private conversations — and,
if you like, in a group with all of you — and each person's things stay theirs: their files,
lists, reminders and e-mail. Kiwi keeps the shared things too: the family's shopping
list, medicines with confirmation, chores in turns, birthdays, secret santa, family polls and
messages between people with read receipts.

The admins (you, to start) run the house: they invite people, approve what is irreversible and
hold the keys. A child gets a gentler Kiwi with limits you set.

This recipe pins every plugin at a published version: `jbang mk8 new family home` builds exactly this
Kiwi, checked, from [mk8.tools](https://mk8.tools).

> Talk to Kiwi in your own words, in your own language: the requests below are examples, not
> commands to type exactly.

---

## 1. What you get

| Role | Plugins |
|---|---|
| **The house** | `family` (people, roles including temporary `guest`, invites, spaces, messages between people), `family-care` (medicines, chores, important dates), `family-decide` (secret santa, polls), `family-home` (preventive maintenance, warranties, house facts), `family-finance` (expenses, recurring bills & subscriptions, price-hike alerts, expense splitting) |
| **The front door** | `assistant` — the agent everyone talks to; it knows who is talking |
| **The team** | `researcher`, `writer`, `planner`, `steward` (long-term goals), `troubleshooter` |
| **Channels** | `console` (the admin's terminal), `telegram` (everyone: private chats and a family group) |
| **Each person's own** | `gmail`, `gmail-watch` (per-person real-time inbox alerts), `email-sender-tool` — every person connects their own account |
| **Tools** | `tool-calendar` (local family & personal calendar, holidays, `.ics`), `tool-pdf` (school flyers, bills, documents), `tool-lists` (shopping, pantry, "where is…"), `tool-vision` (photos), `tool-audio` (voice), `tool-search`, `tool-browser` (read a page, watch one for a change), `tool-weather`, `tool-datetime`, `tool-filesystem`, `tool-render` |
| **Keeping it safe and running** | `vault`, `budget`, `workflow`, `heartbeat`, `triage`, `platform`, `context`, `plugin-installer` + `mk8-registry`, `dashboard` |

Compared with the [`kiwi`](https://mk8.tools/recipes/kiwi) recipe, it adds the five family
plugins (`family`, `family-care`, `family-decide`, `family-home`, `family-finance`) and leaves out
what a household rarely needs: the plugin-making agents (`creator`, `coder`), MCP, crypto prices,
RSS and the calculator.

> **Optional smart-home extension:** if you run Home Assistant, install `tool-home-assistant`
> directly from the chat ("install `tool-home-assistant` from mk8.tools") to query sensors,
> trigger safe lights/scenes and run admin-guarded lock/alarm actions.

## 2. Install

Install MK8 first — the installer also builds a personal `kiwi`, which you may keep or ignore:

```powershell
irm https://mk8.tools/install.ps1 | iex             # Windows (PowerShell)
```
```bash
curl -fsSL https://mk8.tools/install.sh | bash      # macOS / Linux
```

Then build the family's Kiwi under a name of your choice:

```bash
mk8 new family home                 # from a clone of MK8: jbang mk8 new family home
```

`mk8 new` downloads every plugin from mk8.tools (its SHA-256 checked), compiles it, starts the new
Kiwi on its own and runs every plugin's regression cases; if anything fails, nothing is left
behind. Then it offers the onboarding:

| Key | Needed? | What for |
|---|---|---|
| `OPENROUTER_API_KEY` | **yes** | the language model ([openrouter.ai](https://openrouter.ai)) |
| `TELEGRAM_BOT_TOKEN` | **yes**, for a family | the house's bot (@BotFather → `/newbot`) |
| `TELEGRAM_ALLOWED_USERS` | **yes** | **your** Telegram id only — the others join by invite (section 4) |
| `BRAVE_API_KEY` | recommended | web search |

```bash
mk8 onboard home                    # run it again;  --check: only what is set and what is missing
mk8 start home                      # start it, with the console
mk8 stop                            # stop it
```

Only one Kiwi per bot: if you also run a personal `kiwi`, give it another bot.

## 3. The first time

Send your bot a message. You are the house's first person and its admin, under a placeholder
name until you give yours ("my name in the house is Carla"). Kiwi offers a short setup: how you
like answers, Kiwi's identity (the house's rules, which you approve) and, if you want, a first
goal.

## 4. People

| You say (an admin) | What happens |
|---|---|
| "Invite Ana" | a one-time code (8 characters, valid 24 h). Ana sends `/join <code>` to the bot **in a private chat**, and she is in |
| "Invite Pedro as an admin" | an invite with the admin role |
| "Invite Bia as a child", then "Bia was born in 2017" | a child (section 6); with her birth year Kiwi talks to her for her age (and can enable Socratic homework tutor mode) |
| "Invite Maria as a guest for 48 hours" | a temporary guest with automatic expiration, limited to assigned spaces |
| "Who is in the house?" | the people and their roles |
| "Remove Pedro" | he is out at once — his conversations and routines included |

**Roles.** An **admin** runs the house: approvals, keys, installs, people, the house's rules. A
**member** uses everything that is theirs and the spaces they are in. A **child** is a member
with limits. A member who asks for something only an admin may do is told so, and Kiwi offers to
let an admin know.

**Spaces** are groups of people who share things. Everyone who joins is in the house's shared
space, `familia`; you can add others — a project, the kids: "Create a space called renovation
with Carla and Pedro".

**A family group.** Create a Telegram group with the bot and everyone, then an admin sends
`/space familia` in it: the group belongs to that space. In the group Kiwi answers whoever called
it, briefly, and only about the space's things; for anything personal it asks to continue in a
private chat.

## 5. Everyday use

**Messages between people**

| You say | What happens |
|---|---|
| "Tell Pedro dinner is at 8" | a message in Pedro's private chat, with a 👍 button to mark it seen (or `/seen`); you are told when he sees it. One he has not seen is brought up again when he next talks to Kiwi |
| "Send Ana a voice message: …" | the same, spoken |
| "Do I have messages?" / "Did Ana see it?" | your messages, and whether they were seen |

**Lists** — yours, or a space's ("the family list"; in the family group, the space's by default)

| You say | What happens |
|---|---|
| "Add milk and bread to the family shopping list" | added to the family's list (optionally grouped by supermarket aisle/section), with who added it and when |
| "I bought the milk" / "What's missing?" | marked done / the open items |
| A photo of the fridge or of groceries | Kiwi lists what it sees and offers to update the pantry |
| "I put the passport in the blue drawer" / "Where is the passport?" | a "where is…" list |
| "Plan this week's menu" | a menu, checked against the pantry, with the missing items offered for the shopping list |
| A photo or PDF of a school schedule / appointment | Kiwi extracts the dates and offers to add them to your or the family's local calendar (`tool-calendar`) |
| "Turn on our morning briefing at 7 am" / "Remind me of the school backpack at 8 pm" | ready-made household routines (morning briefing, backpack checklist, Sunday menu & shopping, weekly family summary) |

**Care**

| You say | What happens |
|---|---|
| "Remind grandma of her medicine at 8 am and 8 pm; if nobody confirms, tell me" | 💊 at each time in the family space; the 👍 button means *taken*; not confirmed in 30 min → ⚠️ to you |
| "Dishes in turns between Ana and Pedro, every day at 8 pm" | 🧹 to whoever's turn it is; "I did the dishes" scores a point; "Who's winning?" |
| "Grandma's birthday is May 3, 1948" | 🎂 7 days ahead, 1 day ahead and on the day, with her age |
| "Remind me of the school meeting on the 20th" / "The electricity bill is due on the 10th" | a reminder or recurring bill in `family-finance` — Kiwi never pays anything, nor asks for a card |
| "Track the water filter change every 6 months" / "Save the fridge warranty until 2028-05-01" | `family-home` reminds ahead of due/expiry dates and keeps house facts (water shutoff, pediatrician, vet) |
| "Log R$ 600 hotel in familia split between Ana and Pedro" / "Who owes whom?" | `family-finance` tracks shared expenses, monthly summaries, subscriptions and simplified balances |

**Deciding together**

| You say | What happens |
|---|---|
| "Organize the family secret santa; Ana and Pedro shouldn't draw each other" | each person is told **only their own** match, in private — not even the organizer sees the draw. "Who did I draw?" in a private chat |
| "Ask the family where to spend Christmas" | a private poll: each one answers in private (24 h); the result counts the votes, never who voted what |
| "Pizza or sushi tonight?" in the group | a quick vote (60 min) |
| "What did the family decide?" | a short summary of the result |

**Each person's own e-mail.** "Connect my e-mail" — in a private chat; the key is kept as that person's, and nobody else's requests use it. "What is
connected?" / "Disconnect my e-mail".

**The family's memory.** "Remember that Rex's vaccine is in March", said in the group or "for the
family" — later, "When is Rex's vaccine?". "I want a weekly family summary" sets a routine that
sends one to everyone.

## 6. A child

A person with the role child is never an admin, and gets:

- **Gentle talk**: simple words for her age, nothing adult or scary; serious things (health,
  fear, someone bothering her) gently taken to her guardians.
- **No sending outside the house** (by default): e-mail and the like are
  refused for her — Kiwi tells her to ask her guardian and offers to leave the guardian a message
  with what she wants.
- **Quiet hours** (21:00–07:00 by default): if she writes then, she gets a 🌙 time-to-rest reply
  saying when Kiwi is back; messages to her still arrive.
- **Guardians**: the house's admins, unless you name others (adults who share a space with her).

An admin changes them in words: "Bia may use Kiwi until 9:30 pm", "No quiet hours for Bia",
"Keep Bia off the open web too", "Bia's guardians are Carla and Pedro".

## 7. Privacy, in short

- Each person's files, lists, goals, reminders and e-mail are theirs alone.
- A space's things are seen by its members only.
- Kiwi never talks about one person to another, and in a group nothing personal is said.
- Approvals, keys, installs and people are admin things, and only in private.
- The checks are not only the assistant's good manners: the kernel refuses what a person may not
  do, whatever the language model decides.

## 8. Troubleshooting

| Symptom | Fix |
|---|---|
| Someone gets "Access denied" | they have not joined: an admin invites them, they send `/join <code>` in a **private** chat |
| `/join` refused | the code is wrong, used or older than 24 h (five wrong tries in an hour are blocked): ask for a new invite |
| A member asks to approve or install | only an admin can; Kiwi offers to tell one |
| In the group, Kiwi asks to continue in private | approvals, keys and personal things are never done in a group |
| Telegram: "another program is reading this bot (409)" | another Kiwi uses the same bot: stop it, or give it another bot |
| Something else | `mk8 health home`, and `projects/home/logs/` |

The full [User Manual](https://github.com/gazolla/MK8/blob/main/docs/en/USER_MANUAL.md) covers
Kiwi in detail; the README of the [family plugin](https://mk8.tools/plugins/family) explains how the house works
inside.

---

## 9. For developers: verifying a build

What was run to accept this recipe, from a clone of MK8. The tests that use a real language model
read the keys from a `.env` at the MK8 root (git ignores it): put **only** `OPENROUTER_API_KEY`
and `BRAVE_API_KEY` there — never your Telegram token, or a test Kiwi would read your bot's
messages and take them from your real Kiwi.

**Never run these next to a live Kiwi** (`jbang mk8 stop` first).

```bash
jbang mk8 new family t-check --no-onboard   # build from mk8.tools and verify: compile, isolated start, every regression case
jbang tests/Setup.java                      # projects/t-kiwi from the kiwi and family recipes (the plugin tests compile against it)
jbang tests/FamilyTests.java                # the house: people, invites, spaces, groups, messages, a child, and the leak tests
jbang tests/AccessTests.java                # the kernel's access policy: guarded capabilities, deny by tag
jbang tests/CareTests.java                  # medicines, chores, important dates
jbang tests/DecideTests.java                # secret santa and polls — nobody sees what is not theirs
jbang tests/ListsTests.java                 # lists in a person's and a space's areas
jbang tests/ChannelTests.java               # the channels: who gets in, groups, quiet hours
jbang tests/Smoke.java                      # Setup, build every file, run every demo project
jbang tests/RoutingEval.java                # live: where the assistant sends each request (real model, several minutes; on t-kiwi)
jbang mk8 health t-check
jbang mk8 dev t-check --assert-capability person.list
```

Every suite at once (bash):

```bash
for f in tests/*Tests.java; do jbang "$f" > "$(basename "$f" .java).log" 2>&1 && echo "OK   $f" || echo "FAIL $f"; done
```

A plugin's own gates — the plugin installer builds it and runs its regression cases on an
isolated kernel — run for each plugin before it reaches mk8.tools and again when you install it.
