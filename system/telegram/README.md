# Telegram — your Kiwi, on Telegram

Talk to your assistant in a private Telegram chat, from your phone or desktop. Answers arrive in
place of a live status line. Files, photos and voice messages work in both directions. Long-polling
means no public URL and no webhook.

```
You  ▸ resuma meus e-mails de hoje                    👀
Kiwi ▸ ⏳ Lendo a caixa de entrada…
       (the same message turns into the answer)
Kiwi ▸ 📧 3 e-mails importantes hoje: …               (your message gets 👍)
```

## Setup: everything happens in the chat (about 1 minute)

Say **"conectar o Telegram"** ("connect Telegram") to Kiwi in any channel you already use (the
console, the dashboard, Discord).

1. **The bot token.** Kiwi asks for `TELEGRAM_BOT_TOKEN` and explains how to get it. In Telegram,
   open [@BotFather](https://t.me/BotFather), send `/newbot`, choose a name (for example *Kiwi*)
   and a username ending in `bot`. BotFather answers with the token. Send it when Kiwi asks: it
   goes straight into the vault, and the chat message is deleted. The bot is online seconds later.
2. **One tap to link your account.** Kiwi answers with a link like
   `https://t.me/YourKiwiBot?start=123456`. Open it on your phone and tap **Start**, and your account
   is linked. Sending `/pair 123456` to the bot works too. The code is single-use, valid for 30
   minutes, and cancelled after 5 wrong tries. The bot confirms the account at once, the assistant
   welcomes you, and your other channels are told that a Telegram account was linked.

From then on, only linked accounts can talk to this Kiwi. Anyone else who writes to the bot gets
one polite line (at most every 10 minutes). Group chats from unknown people are ignored.

To get a new code, say "novo código do Telegram" ("new Telegram code"); this calls `setup` with
`action: pair`. To unlink an account, use `action: unpair` with its user id.

The code is for **your** other devices and accounts: whoever uses it comes in as the owner, with
access to everything, and Kiwi says so with every code. Never give it to someone else: `pair` asks
`forWhom` it is (`owner` or `someone_else`), and for someone else no code is made. The `kiwi`
recipe serves one person; for several, use `family`, where each person is invited (`person.invite`)
and only an admin may call `setup`.

**Already have it in `.env`?** A `TELEGRAM_BOT_TOKEN` in Kiwi's `.env` (or the environment) still
works and takes priority over the vault. `TELEGRAM_ALLOWED_USERS` (user ids separated by commas)
still allows accounts without pairing. Existing installations keep working unchanged.

## Features

| | |
|---|---|
| **Live status** | One status line shows what the agent is doing ("🔎 Searching the web…") and is edited into the answer, so the chat stays clean. A typing indicator runs while there is nothing to show yet. |
| **Reactions** | 👀 when your message arrives, 👍 when the answer is ready. |
| **Rich text** | Markdown becomes Telegram HTML: bold, italic, code blocks with a language, expandable quotes, aligned tables, safe links, custom animated emojis. Long answers are split at 4,000 characters without breaking tags. |
| **Message effects** | 🎉 confetti, 🔥, ❤️, 👍 on celebratory answers, in private chats (`MK8_TELEGRAM_EFFECTS=false` turns them off). |
| **Files** | Files Kiwi produces arrive as photos or documents. A chart or diagram (`.svg`, `.mmd`, `.vl.json`) arrives as its PNG, and a report (`.md`, `.html`) as a PDF plus the original, rendered by `tool.render`. **Inbound documents** (PDF, TXT, MD, CSV, ICS, uncompressed images, etc., up to `maxDownloadMb`) are saved into your workspace (or your own `areas/<home>/` in `family`) under `telegram/<YYYY-MM-DD>/` and handed to the assistant; images sent as documents are preserved on disk and also described automatically via `tool-vision`. |
| **Voice** | Voice notes and audio files (up to 10 minutes and Telegram's 20 MB) are transcribed by `tool.audio.transcribe` and answered like typed text. While you talk by voice, the answers come back as voice too (`tool.audio.speak`). |
| **Secrets** | When Kiwi asks for a secret, your next message goes straight to the vault and is deleted from the chat. |
| **Commands** | `/help`, `/reset` (new conversation), `/cancel`, `/pair`. |
| **Notices** | `owner.notify` messages (approvals, reminders, 📧 new-mail alerts from `gmail-watch`…) reach your linked chats. |

### Capabilities (for agents and workflows)

| Capability | What it does |
|---|---|
| `system.telegram.send {message, sessionId?, effect?, silent?, protect?}` | Sends a message to one chat (`tg-<chat>`, or the chat id, which stays stable across restarts) or to every owner chat. The options are an animated `effect` (`confetti`, `fire`, `heart`, `thumbs_up`), no notification sound (`silent`), and no forwarding or saving (`protect`). Routines use this to post to Telegram. |
| `system.telegram.setup {action?: status\|pair\|unpair, userId?}` | Guided setup and status. With no token it answers that `TELEGRAM_BOT_TOKEN is not set`, plus the BotFather steps, so the assistant asks you for it. With the token it returns the state, `@bot`, the linked accounts and, while nobody is linked, the one-tap `pairingLink` with the exact next step. |

## How it works

- **The token** is read from the environment first and from the vault second. Without it the plugin
  stays connected but idle, and tells your other channels once that it is installed. A token stored
  or changed later is picked up within a minute. A token Telegram refuses (401) is reported once,
  with the fix, and not retried.
- **Polling.** Long-polling with `getUpdates`. Isolated errors (`502`, timeouts) retry every 3 s
  and are reported only after 3 in a row. Updates of one chat are handled in order, and different
  chats in parallel.
- **A Kiwi channel.** It implements the shared channel contract (`helpers/Channel.java`):
  - sessions `tg-<chat>`;
  - deny-by-default access;
  - secret capture;
  - `/reset`;
  - file delivery and rendering;
  - voice;
  - owner notices and `system.error`.
- **State** lives in `data/telegram.json`: linked accounts and the pending code. The token never
  leaves the vault.

## Configuration (`plugin.json` → `config`)

| Key | Default | Meaning |
|---|---|---|
| `language` | `auto` | Language of the plugin's own lines (`pt` or `en`; `auto` follows the system). The assistant always answers in the user's language. |
| `pairingMinutes` | `30` | How long a pairing code is valid. |
| `maxDownloadMb` | `20` | Maximum inbound document size in MB (capped at Telegram's 20 MB Bot API limit). |
| `blockedExtensions` | `.key, .pem, .db, .sqlite, .exe, .bat, .cmd, .ps1, .sh, .dll, .msi` | File extensions refused on upload (`.env` / `.env.*` are always blocked). |

## Install

Ask Kiwi: *"install the telegram plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/telegram), checks its sha256, and the plugin installer runs
its `regression.json` on an isolated kernel before it goes live.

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
space}`. In a group the bot answers only when called: a command, a mention of the bot (taken out of the text) or a reply to one of its messages; a voice note only as a reply. A notice with `ack` (a recado) can be answered "seen" — `/visto <id>`, or a button where the
surface has one — which publishes `notice.ack {id, account}`; one with `voice` is also spoken.
A photo, with `describeWith` (`tool.vision.describe`), arrives as "📷 (foto) <description>" plus
its caption, like a voice note; the picture is deleted once described. Photos are received (the largest size, up to 20 MB; in a group only when Kiwi is called) and a recado comes with a 👍 Visto button.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/TelegramTests.java`. The tests
run offline against a fake Telegram, a local HTTP server speaking the Bot API. They cover:

- rich text and message splitting;
- message effects;
- updates in order;
- poll error escalation;
- strangers, and pairing through the deep link;
- setup with and without a token, and unpair;
- a refused token.

The `regression.json` cases (setup and send without a token) run on an isolated kernel.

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
