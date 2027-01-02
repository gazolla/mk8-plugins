# Console — Kiwi in the terminal

The terminal channel: you type, Kiwi answers, with Vi/Emacs line editing, completion, ghost text, a
status bar (agents working, workflows running, today's budget) and Markdown rendered in color. It
follows the channel contract (`helpers/Channel.java`) like Telegram and Discord: it sends
`chat.prompt` and shows `chat.response`, `owner.notify` and the system's notes.

**Core**: part of every Kiwi; it cannot be removed.

A **channel**: it offers no capability, so it has no `regression.json` — its behavior is tested by
the application's suites. It starts with the application (`jbang mk8 start <app>`).

**Setup**: none.

## Install

Ask Kiwi: *"install the console plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/console), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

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

## What the channel says by itself

What every channel must say without the assistant — help, a secret, quiet hours — is in
`config.texts` of `plugin.json`, by language, for you to edit (keep what is between `{}`); a text
missing in a language is said in English. The console's own screens are there too: their labels in
the `screen…` texts, and the list `/help` shows in `config.screenCommands`. A symbol says what needs
no words: ⏳ asked, ✓ done, ✗ failed, ⌛ no answer in time. The assistant says the rest: when a photo,
a voice message or a file does not get through, or a secret is saved, refused by the vault or given
up, it gets a note and tells the person in their own language. A secret counts as saved only once
the vault confirms it.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/console`; it is tested by the `Smoke` test.
