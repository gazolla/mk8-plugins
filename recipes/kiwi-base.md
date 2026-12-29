# Kiwi Base — user manual

Kiwi Base is the clean Kiwi: a personal assistant that runs on your own computer, with only what
it needs to talk to you, look things up on the web and **grow**. You talk to it in a terminal or on
Telegram; behind the assistant there is one specialist, the researcher. Everything else — mail,
calendar, writing, planning, long-term goals, new tools — is a plugin you add when you need it,
in the chat. Anything irreversible (sending, installing, spending) waits for **your** approval.

This recipe pins every plugin at a published version, the same versions as the
[`kiwi`](https://mk8.tools/recipes/kiwi) recipe: `jbang mk8 new kiwi-base my-kiwi` builds exactly this
Kiwi, checked, from [mk8.tools](https://mk8.tools).

> Talk to Kiwi in your own words, in your own language: the requests below are examples, not
> commands to type exactly.

---

## 1. What you get

| Role | Plugins |
|---|---|
| **The front door** | `assistant` — the agent you talk to; it answers, or hands the work to a specialist |
| **The team** | `researcher` (finds facts on the web, with sources; downloads files) |
| **Channels** | `console` (the terminal), `telegram` |
| **Tools** | `tool-search` (web search), `tool-browser` (read a page, watch one for a change), `tool-datetime`, `tool-filesystem` (your workspace) |
| **Keeping it safe and running** | `vault` (encrypted secrets), `budget` (daily limits and approvals), `workflow` (background work), `heartbeat` (routines, reminders), `triage` (numbered incidents), `platform` (slash commands for MK8Builder, restart, health, report and version), `context` (your profile and memory), `plugin-installer` + `mk8-registry` (install plugins from mk8.tools, tested first), `dashboard` (a web view of everything) |

**What is not here**, and comes with the [`kiwi`](https://mk8.tools/recipes/kiwi) recipe or one
plugin at a time: the writer, planner, creator, coder, steward and troubleshooter; Gmail and
Google Calendar; Discord; lists, photos, voice, charts, weather, news.

## 2. Install

You need JDK 26+ and [JBang](https://www.jbang.dev/download/):

```bash
git clone https://github.com/gazolla/MK8.git
cd MK8
jbang mk8 new kiwi-base my-kiwi     # builds projects/my-kiwi from this recipe, checks it, offers the onboarding
```

`mk8 new` downloads every plugin from mk8.tools (its SHA-256 checked), compiles it, starts the new
Kiwi on its own and runs every plugin's regression cases. If anything fails, nothing is left
behind.

```bash
jbang mk8 new kiwi-base@1.0.22 my-kiwi   # this exact version of the recipe
jbang mk8 apps                          # your applications and the recipe each came from
```

### The keys

The onboarding asks for them, tests them and keeps them out of git (`projects/my-kiwi/.env`, the
vault in `~/.kiwi/`):

| Key | Needed? | What for |
|---|---|---|
| `OPENROUTER_API_KEY` | **yes** | the language model ([openrouter.ai](https://openrouter.ai); any OpenAI-compatible provider works) |
| `BRAVE_API_KEY` | recommended | web search — the researcher's main tool |
| `TELEGRAM_BOT_TOKEN`, `TELEGRAM_ALLOWED_USERS` | optional | talking on Telegram (a bot from @BotFather, and your user id) |

```bash
jbang mk8 onboard my-kiwi           # run it again
jbang mk8 onboard my-kiwi --check   # only what is set and what is missing
```

## 3. Run

```bash
jbang mk8 start my-kiwi             # Kiwi + the terminal console
jbang mk8 dev my-kiwi               # headless, until Ctrl+C
jbang mk8 stop                      # stop it
```

- **Console**: type and press Enter. `/help`, `/reset` (a new conversation), `/quit`.
- **Telegram**: talk to your bot. Only the ids in `TELEGRAM_ALLOWED_USERS` get in.
- **Dashboard**: <http://127.0.0.1:8080> — plugins, events, workflows, traces.

## 4. Everyday use

| You say | What happens |
|---|---|
| "What time is it in Tokyo?" | a tool answers at once |
| "Remind me in 20 minutes to take the cake out" | a one-time ⏰ reminder |
| "Research X and give me sources" | the researcher searches and reads pages |
| "Download the PDF of X" | the researcher saves it in your workspace |
| "What can you do?" | the assistant lists what is installed, and what could be |

**Approvals.** Installing, sending and spending come to you as 🔔. Answer "I approve" or "No" in
any channel; "What is pending?" lists them.

**Secrets.** When a tool needs a key, Kiwi asks with 🔐: your next message goes straight into the
encrypted vault and is never shown to the language model.

## 5. Growing it

Kiwi Base is made to grow from the conversation. Ask for what you need and the assistant installs
it from mk8.tools — its SHA-256 checked, tested on an isolated kernel, and only after your 🔔
approval:

| You say | What happens |
|---|---|
| "Install the writer" | the assistant shows the plugin (author, checksum, secrets it needs), asks you, installs it; the writer joins the team without a restart |
| "Write a short report about X and save it" (with the writer installed) | the researcher finds the facts, the writer saves a Markdown file in your workspace |
| "What plugins are there for X?" | a search on mk8.tools |

When the assistant lacks a specialist for a request, it says so and offers to install one instead
of guessing. To get the whole team at once, build the [`kiwi`](https://mk8.tools/recipes/kiwi)
recipe; for a household, the [`family`](https://mk8.tools/recipes/family) recipe.

## 6. Troubleshooting

| Symptom | Fix |
|---|---|
| "I cannot reach my language model" | `OPENROUTER_API_KEY` is missing or wrong: `jbang mk8 onboard my-kiwi` |
| Research comes back empty | `BRAVE_API_KEY` is missing: `jbang mk8 onboard my-kiwi` |
| "a kernel is already running" | another Kiwi uses the socket: `jbang mk8 stop` |
| Telegram: "Access denied" | add the id it shows to `TELEGRAM_ALLOWED_USERS` and restart |
| Kiwi starts and stays silent | it never speaks first: send it a message |
| Something else | `jbang mk8 health my-kiwi`, and `projects/my-kiwi/logs/` |

The full [User Manual](https://github.com/gazolla/MK8/blob/main/docs/en/USER_MANUAL.md) covers
every part in detail.

---

## 7. For developers: verifying a build

The tests that use a real language model read the keys from a `.env` at the MK8 root (git ignores
it): put **only** `OPENROUTER_API_KEY` and `BRAVE_API_KEY` there. **Never run these next to a live
Kiwi** (`jbang mk8 stop` first).

```bash
jbang mk8 new kiwi-base t-check --no-onboard   # build and verify: compile, isolated start, every regression case
jbang tests/RecipeTests.java                   # the recipe: valid, curated, pinned like kiwi, its manual
jbang tests/Smoke.java --recipe kiwi-base      # the recipe assembles, boots isolated and passes its cases
jbang mk8 dev t-check --prompt "research the latest JDK release, with sources"
```
