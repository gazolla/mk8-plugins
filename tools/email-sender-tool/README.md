# Email sender — one email over SMTP

Sends one email to exactly one recipient, with an optional attachment taken from `workspace/` (no
other file can be attached). Gmail's SMTP server by default.

| Capability | Input | Result |
|---|---|---|
| `tool.email.send` | `to` (one address), `subject`, `body` (plain text), `attachment` (optional: a file in `workspace/`, e.g. `workspace/report.pdf`) | that the email was sent |

## Setup

Two secrets, kept in the vault — never in a file, never seen by the LLM:

| Secret | What |
|---|---|
| `EMAIL_SMTP_USERNAME` | the sender's address (the SMTP account) |
| `EMAIL_SMTP_PASSWORD` | an app password for that account |

For Gmail: at **myaccount.google.com/apppasswords** (2-Step Verification must be on), create an app
password named "Kiwi" and copy its 16 letters. Kiwi asks for both secrets in the chat the first time
it sends an email, or the onboarding stores them ahead of time (`jbang mk8 onboard <app>`). The
`gmail` tool uses the same account. To revoke access, delete the app password at the same address.

## Install

Ask Kiwi: *"install the email-sender-tool plugin from the registry"*. The `mk8-registry` tool fetches
it from [mk8.tools](https://mk8.tools/plugins/email-sender-tool), checks its sha256, and the plugin
installer runs its `regression.json` on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

**Each person's own account** (F5): `EMAIL_SMTP_USERNAME` and `EMAIL_SMTP_PASSWORD` are declared
`"account": ["pessoal"]`; the tool reads them in the conversation of the request
(`SecretClient.get(key, event.sessionId())`), so the vault gives that person's own address and app
password, never another's. The primary's keep the bare names, as before; without an access policy
there is one account, as always.

## Tests

`regression.json` runs on an isolated kernel, which has no vault secrets: it checks that a missing
secret is named and that more than one recipient is refused. The source lives in the
[MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/email-sender-tool`.
