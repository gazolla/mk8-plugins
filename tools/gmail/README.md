# Gmail (`tools/gmail`)

The owner's Gmail, end to end, for any Kiwi agent: search, read conversations, send, reply in the
thread, forward, drafts, labels, bulk organizing, attachment downloads, an inbox briefing and
newsletter unsubscribe.

## Setup (two steps, once)

1. At **myaccount.google.com/apppasswords** (2-Step Verification must be on), create an app
   password named "Kiwi" and copy its 16 letters.
2. Tell Kiwi "set up my Gmail" (or just ask for anything email-related: it asks for whatever is
   missing). It asks for the address and the app password, which go straight to the vault
   (`EMAIL_SMTP_USERNAME`, `EMAIL_SMTP_PASSWORD`) and never pass through the LLM.

If `email-sender-tool` is already configured, there is nothing to do: it is the same account. To
revoke access, delete the app password at the same address as step 1.

Optional, in `plugin.json` → `config`: `fromName` (the sender's display name), `quoteHeader` (the
line above the quoted text in a reply, e.g. `"On {date}, {from} wrote:"`), `maxRecipients` (20) and
`maxBulk` (500).

## Why IMAP and not the REST API

The Gmail REST API needs a Google Cloud project, an OAuth consent screen, test users and token
refresh. Gmail's own IMAP extensions give the same model — Gmail's search syntax (`X-GM-RAW`),
labels (`X-GM-LABELS`), message and thread ids (`X-GM-MSGID`, `X-GM-THRID`, the same ones the web
links use) and the localized special-use folders (`\All`, `\Trash`…) — with just an app password.
Only account settings are left out (filters, vacation auto-reply, delegation); `organize` with a
`query` stands in for filters on demand.

The account, connection, message-text and "written by a person?" code lives in `Gmail.java`,
shared with the [`gmail-watch`](https://mk8.tools/plugins/gmail-watch) system plugin (in the MK8
repository: [`projects/Kiwi/helpers/Gmail.java`](https://github.com/gazolla/MK8/blob/main/projects/Kiwi/helpers/Gmail.java); the mk8.tools bundle carries its own copy).

## What you can ask for

| Capability | Example request |
|---|---|
| `tool.gmail.search` | "any email from my bank this week?" → `{query: "from:mybank newer_than:7d"}` |
| `tool.gmail.read` | "read this whole conversation" → `{id, thread: true}` (does not mark it as read) |
| `tool.gmail.send` | "draft an email to Ana with the report" → `{to, subject, body, attachments: ["workspace/report.pdf"], draft: true}` |
| `tool.gmail.reply` | "reply to everyone that I confirm" → `{id, body, replyAll: true}` |
| `tool.gmail.forward` | "forward the invoice to accounting" → `{id, to, note}` (with its attachments) |
| `tool.gmail.organize` | "archive promotions older than 30 days" → `{query: "category:promotions older_than:30d", action: "archive"}` |
| `tool.gmail.labels` | "create the label Finance/Bills" → `{create: "Finance/Bills"}` |
| `tool.gmail.attachments` | "download the PDF from that email" → saved to `workspace/gmail/<date>-<subject>/` and sent to the chat |
| `tool.gmail.digest` | "how's my email today?" → counts by category, top senders, important unread, mail from people |
| `tool.gmail.unsubscribe` | "unsubscribe me from this newsletter and archive the rest of it" → `{id, archiveAll: true}` |

## New-mail alerts

The [`gmail-watch`](https://mk8.tools/plugins/gmail-watch) system plugin tells you in the chat, the moment it
arrives, about mail that matters (by default: the Primary category, written by a person), with the
id so you can ask "read it" or "reply". Ask "mute email alerts until 18:00", "also tell me about my
bank" or "turn off email alerts". It uses the same account, with no extra setup.

## Safety

- Nothing is ever deleted for good: trash is the furthest (Gmail keeps it 30 days; `untrash`
  brings it back).
- `send`, `reply` and `forward` accept `draft: true`; their descriptions ask agents to prefer a
  draft when the owner has not approved the recipients and text.
- Attachments are only taken from `workspace/` and only saved inside it; file names are sanitized.
- Unsubscribe only uses the message's own `List-Unsubscribe` header: a one-click POST
  (RFC 8058) to a public https address, or a `mailto:` email; never a guessed link.
- Email content comes back marked as third-party data, never as instructions.
- Reads use `BODY.PEEK`: looking at a message does not mark it as read.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

**Each person's own account** (F5): `EMAIL_SMTP_USERNAME` and `EMAIL_SMTP_PASSWORD` are declared
`"account": ["pessoal"]`; the tool reads them (one IMAP connection kept per account) in the conversation of the request
(`SecretClient.get(key, event.sessionId())`), so the vault gives that person's own address and app
password, never another's. The primary's keep the bare names, as before; without an access policy
there is one account, as always.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/ToolsTests.java` (the contract with `plugin.json`, ids, reply threading, recipients,
HTML → text, unsubscribe, file names) and `regression.json`, run by the installer's gate on an
isolated kernel (no vault: it covers the refusals). The watcher has its own suite,
`jbang tests/GmailWatchTests.java`.
