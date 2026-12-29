# Kiwi — user manual

Kiwi is a personal assistant that runs on your own computer. You talk to it in a terminal or on
Telegram; behind the assistant works a team of agents — research, writing,
planning, plugin creation, long-term goals, problem solving — and the tools they use: Gmail,
the web, files, lists, photos, audio. Anything irreversible (sending, installing,
spending) waits for **your** approval.

This recipe pins every plugin at a published version: `jbang mk8 new kiwi my-kiwi` builds exactly this
Kiwi, checked, from [mk8.tools](https://mk8.tools).

> Talk to Kiwi in your own words, in your own language: the requests below are examples, not
> commands to type exactly.

---

## 1. What you get

| Role | Plugins |
|---|---|
| **The front door** | `assistant` — the agent you talk to; it decides who does the work |
| **The team** | `researcher` (sources from the web), `operator` (uses websites for you: fills forms, signs in — and asks before anything that cannot be undone; keeps a task as a routine the Kiwi repeats with no LLM), `writer` (articles, reports), `planner` (multi-step work as a workflow), `creator` + `coder` (new and changed plugins, reviewed and tested), `steward` (goals that last weeks), `troubleshooter` (another way when the direct one fails) |
| **Channels** | `console` (the terminal), `telegram` |
| **Mail** | `gmail` (read, search, reply, send), `gmail-watch` (tells you when important mail arrives), `email-sender-tool` |
| **Tools** | `tool-search` (web search), `tool-browser` (read a page, act on the sites you allow, repeat a kept routine, watch a page for a change), `rss-news-tool`, `tool-weather`, `tool-datetime`, `crypto-quote-tool`, `tool-compute` (calculations), `tool-filesystem` (your workspace), `tool-lists` (shopping, pantry, "where is…"), `tool-vision` (photos), `tool-audio` (voice messages), `tool-render` (charts, diagrams, PDFs) |
| **Keeping it safe and running** | `vault` (encrypted secrets), `budget` (daily limits), `workflow` (background work), `heartbeat` (routines, reminders), `triage` (numbered incidents), `platform` (slash commands for MK8Builder, restart, health, report and version), `evolver` (follows each change you accept to Kiwi's own plugins and undoes it if it made things worse), `context` (your profile and memory), `plugin-installer` + `mk8-registry` (install plugins from mk8.tools, tested first), `mcp` (external tools), `dashboard` (a web view of everything) |

## 2. Install

### The easy way

The installer sets up JDK 26+, git, JBang, the MK8 platform and this Kiwi, then runs the
onboarding:

```powershell
irm https://mk8.tools/install.ps1 | iex             # Windows (PowerShell)
```
```bash
curl -fsSL https://mk8.tools/install.sh | bash      # macOS / Linux
```

You get two commands: `kiwi` (start Kiwi) and `mk8` (everything else, from any folder). Running
the installer again updates MK8 and keeps your Kiwi.

### From a clone of MK8

You need JDK 26+ and [JBang](https://www.jbang.dev/download/):

```bash
git clone https://github.com/gazolla/MK8.git
cd MK8
jbang mk8 new kiwi my-kiwi          # builds projects/my-kiwi from this recipe, checks it, offers the onboarding
```

`mk8 new` downloads every plugin from mk8.tools (its SHA-256 checked), compiles it, starts the new
Kiwi on its own and runs every plugin's regression cases. If anything fails, nothing is left
behind. The first build takes a few minutes.

```bash
jbang mk8 new kiwi@1.1.27 my-kiwi    # this exact version of the recipe
jbang mk8 apps                      # your applications and the recipe each came from
```

### The keys

The onboarding asks for them, tests them and keeps them out of git (`projects/my-kiwi/.env`, the
vault in `~/.kiwi/`):

| Key | Needed? | What for |
|---|---|---|
| `OPENROUTER_API_KEY` | **yes** | the language model ([openrouter.ai](https://openrouter.ai); any OpenAI-compatible provider works) |
| `BRAVE_API_KEY` | recommended | web search |
| `TELEGRAM_BOT_TOKEN`, `TELEGRAM_ALLOWED_USERS` | optional | talking on Telegram (a bot from @BotFather, and your user id) |
| Gmail address + app password | optional | mail; Kiwi can also ask for it in the chat, into the vault |
| Google Calendar | optional, not in this recipe | "Install the google-calendar plugin" in the chat, then "Connect my calendar" |
| Discord (beta) | optional, not in this recipe | "Install the discord plugin" in the chat, then "Connect Discord" |

```bash
jbang mk8 onboard my-kiwi           # run it again
jbang mk8 onboard my-kiwi --check   # only what is set and what is missing
```

## 3. Run

```bash
jbang mk8 start my-kiwi             # Kiwi + the terminal console   (installer: kiwi)
jbang mk8 dev my-kiwi               # headless, until Ctrl+C
jbang mk8 stop                      # stop it
```

- **Console**: type and press Enter. `/help`, `/reset` (a new conversation), `/quit`.
- **Telegram**: talk to your bot. Only the ids in `TELEGRAM_ALLOWED_USERS` get in.
- **Dashboard**: <http://127.0.0.1:8080> — plugins, events, workflows, traces.

Specialists and tools start on first use, so the first question to each one takes a little
longer.

## 4. Everyday use

Ask in your own words; the assistant picks who works.

| You say | What happens |
|---|---|
| "What's the weather in Lisbon tomorrow?" | a tool answers at once |
| "Remind me in 20 minutes to take the cake out" | a one-time ⏰ reminder |
| "Research X and give me sources" | the researcher searches and reads pages |
| "Pode agir no example.com" / "Preencha o formulário de contato em example.com e envie" | the operator fills it, sends you a screenshot and asks "Posso confirmar?"; only your yes sends it |
| "Salve isso como rotina pedido-pizza" / "Grave enquanto eu faço" / "Faça o pedido-pizza toda sexta às 19h com o nome Ana" | the task kept as steps; then repeated with no LLM (once, or on a schedule after your yes); if the site changes, you are told — "conserte a rotina pedido-pizza" |
| A site asks for the code it sent by SMS | the Kiwi asks you in the chat; you just reply with the code — it goes to the vault, is typed once and deleted |
| "Me avise quando o preço desta TV ficar abaixo de 3000" | a watch reads the page every hour with no LLM and tells you once when it happens |
| "Write a report about X" | the writer saves a Markdown file in your workspace |
| "Do I have important e-mail?" / "Reply to Ana that…" | Gmail: read, search, reply; when you have not said the recipients and the text, it leaves a draft |
| "Add milk and bread to the list" / "What's missing?" | `tool-lists` |
| A photo of groceries or a receipt | described by `tool-vision`; Kiwi offers to update the pantry |
| A voice message | transcribed by `tool-audio`; "Answer me by voice" |
| "Keep an eye on the price of X until December" | a long-term goal for the steward |
| "Create a tool that…" | the creator writes, reviews and tests a new plugin; installing asks you |
| "Install the X plugin from the registry" | from mk8.tools, sha256 checked and tested before it goes live |

**Approvals.** Sending, installing, spending and creating capabilities come to you as 🔔. Answer
"I approve" or "No" in any channel; "What is pending?" lists them.

**Problems.** If something fails in the background you get a numbered note: 🔧 #12 when Kiwi is
working on it, ⚠️ #12 when it needs you, ✅ #12 when it is solved. "How is the system?" gives a
summary; "How is #12?" follows one.

**Secrets.** When a tool needs a key, Kiwi asks with 🔐: your next message goes straight into the
encrypted vault and is never shown to the language model.

## 5. Troubleshooting

| Symptom | Fix |
|---|---|
| "I cannot reach my language model" | `OPENROUTER_API_KEY` is missing or wrong: `jbang mk8 onboard my-kiwi` |
| "a kernel is already running" | another Kiwi uses the socket: `jbang mk8 stop` |
| Telegram: "Access denied" | add the id it shows to `TELEGRAM_ALLOWED_USERS` and restart |
| Telegram: "another program is reading this bot (409)" | another Kiwi uses the same bot: stop it |
| Kiwi starts and stays silent | it never speaks first: send it a message |
| Something else | `jbang mk8 health my-kiwi`, and `projects/my-kiwi/logs/` |

The full [User Manual](https://github.com/gazolla/MK8/blob/main/docs/en/USER_MANUAL.md) covers
every part in detail; [Request Examples](https://github.com/gazolla/MK8/blob/main/docs/en/PROMPTS.md)
lists ready-to-use requests.

---

## 6. For developers: verifying a build

What was run to accept this recipe, from a clone of MK8. The tests that use a real language model
read the keys from a `.env` at the MK8 root (git ignores it): put **only** `OPENROUTER_API_KEY`
and `BRAVE_API_KEY` there — never your Telegram token, or a test Kiwi would read your bot's
messages and take them from your real Kiwi.

**Never run these next to a live Kiwi** (`jbang mk8 stop` first).

```bash
jbang mk8 new kiwi t-check --no-onboard     # build from mk8.tools and verify: compile, isolated start, every regression case
jbang tests/Setup.java                      # projects/t-kiwi from the kiwi and family recipes (the plugin tests compile against it)
jbang tests/Smoke.java                      # Setup, build every file, run every demo project
jbang tests/KernelTests.java                # one suite; each tests/*Tests.java runs the same way
jbang tests/RoutingEval.java                # live: where the assistant sends each request (real model, several minutes; passes at 90%)
jbang mk8 health t-check                    # environment, kernel, capabilities, workspace
jbang mk8 dev t-check --assert-capability chat.respond    # a live one: tools register on first use, so assert them after an --invoke
jbang mk8 dev t-check --invoke tool.weather.get '{"city":"Lisbon"}'
jbang mk8 dev t-check --prompt "what time is it?"
```

Every suite at once (bash):

```bash
for f in tests/*Tests.java; do jbang "$f" > "$(basename "$f" .java).log" 2>&1 && echo "OK   $f" || echo "FAIL $f"; done
```

A plugin's own gates — the plugin installer builds it and runs its regression cases on an
isolated kernel — run for each plugin before it reaches mk8.tools and again when you install it.
