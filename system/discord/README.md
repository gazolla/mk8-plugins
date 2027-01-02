# Discord — your Kiwi, on Discord

> **Beta (1.0.0-beta.1).** The tests run against a simulated Discord: a local REST API and a real
> WebSocket gateway speaking Discord's protocol, covering the full DM flow, pairing, reconnect and
> resume. This version has not yet been run against the real Discord. If something misbehaves,
> please open an issue at <https://github.com/gazolla/MK8/issues>. Version 1.0.0 follows once a real
> run is confirmed.

Talk to your assistant on Discord. You can send it a DM, mention it in a server channel, or use
`/ask` in any channel it is in. Answers arrive with a live, animated status while Kiwi works. Files,
images and voice messages work in both directions. Secrets go into a private Discord form and never
appear in the chat.

```
You  ▸ qual a previsão para amanhã em Curitiba?           👀
Kiwi ▸ ⠹ Consultando a previsão do tempo…
       3s
       ⋯ (the same message turns into the answer)
Kiwi ▸ 🌤️ Amanhã em Curitiba: 14–23 °C, sol entre nuvens…   (your message gets ✅)
```

## Setup: everything happens in the chat (about 2 minutes)

Say **"conectar o Discord"** ("connect Discord") to Kiwi in any channel you already use (console,
Telegram, the dashboard).

1. **The bot token.** Kiwi asks for `DISCORD_BOT_TOKEN` and explains where to find it. Go to
   <https://discord.com/developers/applications>, choose **New Application** (any name, for
   example *Kiwi*), then **Bot → Reset Token**, and copy the token. Send it when Kiwi asks: it goes
   straight into the vault and never reaches the model. The bot is online seconds later.
2. **Invite the bot.** Kiwi answers with an invite link that already has the right permissions and
   the slash commands. Choose a server of yours. A server with only you in it is fine: Discord lets
   you DM a bot only if you share a server with it.
3. **Link your account.** Send the bot the code Kiwi gave you, either as a DM or with the command:
   `/pair 123456`. The code is single-use, valid for 30 minutes, and cancelled after 5 wrong tries.
   The bot confirms the account at once, the assistant welcomes you, and your other channels are
   told that a Discord account was linked.

From then on, only linked accounts can talk to this Kiwi. Anyone else who DMs the bot gets one
polite line. In servers, the bot reads only messages that mention it or reply to it.

To get a new code, say "novo código do Discord" ("new Discord code"); this calls `setup` with
`action: pair`. To unlink an account, use `action: unpair` with its user id.

The code is for **your** other devices and accounts: whoever uses it comes in as the owner, with
access to everything, and Kiwi says so with every code. Never give it to someone else: `pair` asks
`forWhom` it is (`owner` or `someone_else`), and for someone else no code is made. The `kiwi`
recipe serves one person; for several, use `family`, where each person is invited (`person.invite`)
and only an admin may call `setup`.

## Features

| | |
|---|---|
| **Live status** | One message animates while Kiwi works: a spinner, the agent's current step ("🔎 Searching the web…") and the elapsed time. That same message then becomes the answer, so the chat is not cluttered. |
| **Reactions** | 👀 when your message arrives, ✅ when the answer is ready, 🎉✨ on celebratory answers. |
| **Presence** | The bot's custom status is ✨, and 🧠 while busy (`idleStatus` and `busyStatus` in `config` change them). |
| **Markdown** | Discord renders it. Tables, which Discord cannot render, are aligned in a code block. Long answers are split at 2,000 characters without breaking a code block, which is closed and reopened with the same language. |
| **Notices** | `owner.notify` messages (approvals, reminders, 📧 new-mail alerts from `gmail-watch`…) arrive as colored embeds. |
| **Files in** | Files, images and documents you send are saved to `workspace/discord/<date>/`, and the assistant is told where they are. |
| **Voice** | Voice messages are transcribed (`tool.audio.transcribe`) and answered like typed text. While you speak, the answers come back as audio too. |
| **Files out** | Files Kiwi produces are attached to the answer. Charts and diagrams arrive as PNG, reports as PDF plus the original. |
| **Secrets** | When Kiwi needs a secret, a **🔐 Type it securely** button opens a Discord form (modal). The value goes to the vault and never appears in the chat. A secret typed as a message is stored too; in a server the bot deletes that message. In a DM, Discord does not let bots delete it, so you are asked to delete it yourself. |
| **Slash commands** | `/ask`, `/pair`, `/reset` (new conversation), `/status` (connection, ping, servers, linked accounts) and `/help` (with buttons). They work in servers and in the bot's DM and are localized for pt-BR. |
| **Polls** | Kiwi can start a native Discord poll. |

### Capabilities (for agents and workflows)

| Capability | What it does |
|---|---|
| `system.discord.send {message, sessionId?, title?, color?, imageUrl?, url?, silent?, links?}` | Sends a message to one conversation (`dc-<user>` or the user id, stable across restarts) or to every owner conversation. Adding `title`, `color`, an image, `silent` or link buttons (up to 5) turns it into a rich embed. Routines use this to post to Discord. |
| `system.discord.poll {question, answers[2..10], hours?, multiSelect?, sessionId?}` | Starts a native poll, open for 1 to 768 hours (default 24). |
| `system.discord.setup {action?: status\|pair\|unpair, userId?}` | Guided setup and status. With no token it answers that `DISCORD_BOT_TOKEN is not set`, plus how to get it, so the assistant asks you for it. With the token it returns the state, the bot, its servers, the invite link and a pairing code with the exact next step. |

## How it works

- **No library, no public URL.** The plugin keeps an outbound WebSocket to Discord's gateway (v10)
  and calls the REST API with `java.net.http`. Connection handling:
  - It sends the first heartbeat with jitter and later heartbeats at Discord's interval.
  - A missed ACK reconnects and resumes the session.
  - It handles Reconnect (op 7) and Invalid Session (op 9).
  - Reconnects back off from 1 s to 60 s.
  - Close codes it cannot recover from (bad token 4004, intents 4013/4014, sharding) stop the
    connection with an explanation of the fix.
  - REST calls respect Discord's rate limits (429 `retry_after`, exhausted buckets).
- **Intents.** By default only Guilds, Guild/DM Messages and Reactions, none of them privileged.
  Discord delivers message text in DMs and in messages that mention the bot without the privileged
  *Message Content* intent, so you have nothing to enable. Set `readAllMessages: true` (and enable
  the intent in the portal) only if you want the bot to read every message in a channel.
- **A Kiwi channel.** It implements the shared channel contract (`helpers/Channel.java`):
  - sessions `dc-<user>` (a DM) or `dc-c<channel>` (a server channel);
  - deny-by-default access;
  - secret capture;
  - `/reset`;
  - file delivery and rendering;
  - voice;
  - owner notices and `system.error`.
- **State** lives in `data/discord.json`: linked accounts, DM channels, the pending code and the
  hash of the registered commands. The token never leaves the vault. A new token in the vault (after
  a reset) reconnects within a minute.
- **Permissions requested by the invite:** view channels, send messages (and in threads), embed
  links, attach files, read message history, add reactions, external emoji, manage messages (only to
  delete a secret typed in a server) and slash commands. It never asks for Administrator.

## Configuration (`plugin.json` → `config`)

| Key | Default | Meaning |
|---|---|---|
| `language` | `auto` | Language of the plugin's own lines (`pt` or `en`; `auto` follows the system). The assistant always answers in the user's language. |
| `spinnerMs` | `1500` | How often the status line animates (at least 1000 ms). |
| `presence` | `true` | Show the ready/thinking custom status. |
| `guildMentions` | `true` | Answer mentions and replies in server channels (DMs and `/ask` always work). |
| `readAllMessages` | `false` | Request the privileged Message Content intent. It must also be enabled in the portal. |
| `maxUploadMB` | `10` | Largest file the bot sends. A larger one is referred to by its path. |
| `pairingMinutes` | `30` | How long a pairing code is valid. |

Optional: set the `DISCORD_ALLOWED_USERS` environment variable (user ids separated by commas) to
allow accounts without pairing.

## Access

Optional and generic (the same in every channel, `Channel.java`): on start and after a pairing the
channel announces the accounts it allows and its session prefix (`channel.accounts`), and it
applies the last `access.policy` it heard — a principal's account gets in and out with no restart
(a revoked session's does not), owner notices and system errors go only to principals with
`notices`, `owner.notify {to}` reaches only the conversations of the principals or areas named,
and a send stays in the conversations of whoever asks (the `principal` the kernel stamps on the
request). Someone not let in may send `/entrar <code>` in her private conversation: the channel
only passes it on as `channel.join {account, code}` and lets her in when the new policy arrives.
Files produced in an area (`areas/<area>/`) are delivered like the workspace's. No policy heard
(no `family` plugin): exactly as before. With a policy heard, a group gives each person her own session, `<prefix>-<group>:<user>` (the
policy decides what it reaches: in a group tied to a space, only that space), `/reset` there
resets only hers, and `/espaco <space>` is passed on as `channel.link {account, conversation,
space}`. A notice with `ack` (a recado) can be answered "seen" — `/visto <id>`, or a button where the
surface has one — which publishes `notice.ack {id, account}`; one with `voice` is also spoken.
A photo, with `describeWith` (`tool.vision.describe`), arrives as "📷 (foto) <description>" plus
its caption, like a voice note; the picture is deleted once described.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/DiscordTests.java`. The tests
run offline against a fake Discord: a local HTTP server stands in for the REST API and a minimal
WebSocket server for the gateway. They cover:

- tables and splitting;
- the gateway protocol: Identify, READY, heartbeats, zombie connections, op 7 and op 9, close codes,
  presence;
- pairing (single use, lock, expiry) and interactions;
- the secret modal and the slash command shapes;
- REST rate limits and multipart uploads;
- the whole flow: DM → 👀 → animated status → answer in the same message → ✅;
- strangers and pairing; buttons, commands and files that do not arrive;
- a real WebSocket identify → heartbeat → reconnect → resume.

The `regression.json` cases (setup without a token, an invalid poll, a send without a token) run on
an isolated kernel.

## Someone not let in

Their messages never reach the assistant: each is noted in the log (the account, not what was said) and
answered with one line, at most every 10 minutes. `/entrar <code>` (or `/join`) is an invite, passed on to
whoever keeps the access policy (the `family` plugin); with none, it gets that same line. What the channel
says without the assistant here is in `config.texts` of `plugin.json`, by language: `stranger`,
`inviteInvalid` and `inviteLocked` (`{id}` is the person's account); an empty one says nothing.

## What the channel says by itself

Only what must be said without the assistant — help, a secret, quiet hours, a refusal, a pairing code, an
account linked — and it is in `config.texts`, by language, for you to edit (keep what is between `{}`); a text
missing in a language is said in English, and an empty one says nothing. What needs no words is a symbol
(⏳, 👍). The assistant says the rest: when an account is linked, a photo, a voice message or a file does not get through, or a
secret is saved, refused by the vault or given up, it gets a note and tells the person in their own
language. A secret counts as saved only once the vault confirms it.
