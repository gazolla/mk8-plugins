# Vault — secrets out of the code and out of the LLM

API keys, passwords and tokens live here, encrypted (AES-256-GCM) in `~/.kiwi/secrets.enc`
(`MK8_VAULT_DIR` moves it), never in a `plugin.json` and never in a prompt. A plugin reads its own
secret at run time; a missing one is asked of the owner in the chat, and the value goes from the
channel straight to the vault without passing through an agent.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `secret.set` | store a secret (from a channel, never from an agent) |
| `secret.get` | read a secret (a plugin, its own) |
| `secret.take` | read a secret and delete it at once — a one-time code (a plugin, its own) |
| `secret.has` | whether a secret exists |
| `secret.request` | ask for a missing secret (with the manifest's `help`) |
| `secret.connections` | "my connections": the plugins with a personal account and whether she connected each (never values) |
| `secret.forget` | "disconnect my e-mail": removes her own keys of that plugin |

**Setup**: the encryption key is generated on the first start, in `vault.key`; `KIWI_VAULT_KEY`, when
set, is used instead. The onboarding
(`jbang mk8 onboard <app>`) can also store the plugins' secrets ahead of time: its step
`VaultSetup.java` lists what each installed plugin declares and asks for what is missing
(`--all` asks without the per-plugin question).

## The key

In plain text, `vault.key` sits beside `secrets.enc`: a copy of the folder opens the vault. From
1.6.0 the system can keep the key for this computer account:

| System | Who keeps it | In `vault.key` |
|---|---|---|
| Windows | DPAPI | the key, encrypted (`dpapi:…`) |
| macOS | Keychain (`security`) | a reference (`keychain:…`) |
| Linux desktop | Secret Service (`secret-tool`, from libsecret) | a reference (`secret-service:…`) |
| Server, Docker | you, in `KIWI_VAULT_KEY` (32 bytes, base64) | not used |

A new key is born protected on Windows. An existing one changes only when you answer **y** to
"Protect it now?" in `jbang mk8 onboard <app>`; a plain key keeps working, and the vault says so when it starts.

Before protecting it:

- Every application that uses the folder needs vault 1.6.0 or newer: an older one no longer opens it.
- It opens only in this computer account. On another computer, or after reinstalling the system,
  the secrets are entered again. The vault never replaces a key it cannot open.
- It does not protect against a program running in your own account, nor older copies of the folder.
- On macOS and Linux, a Kiwi started in the background needs the Keychain or the Secret Service
  unlocked. This was tested on CI machines only, not on a desktop in daily use.

## Install

Ask Kiwi: *"install the vault plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/vault), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

Whose key a request means comes from two generic things (`Accounts.java`): the plugins' manifests
and the kernel's `principal` stamp (F2). A key declared `"account": ["pessoal"]` is each person's
own — stored as `KEY@<id>`, the primary's as the bare `KEY` (as before); `["casa"]` (the default) is
the house's, set only by someone the stamp marks `guarded` (an admin) or by a plugin calling with no
conversation; `["pessoal", "casa"]` is hers, else the house's. A name with `@` is refused, so neither
a tool nor the model ever picks an account; only a plugin that declared a key reads its value; a key
declared with different accounts is refused. No stamp (no access policy provider): one key per name,
exactly as before.

**A family of keys.** A plugin may declare keys by prefix — `{"key": "WEB_LOGIN_*"}` (the browser's
sign-ins, one pair per site). It covers a key no manifest declares by its exact name, never one
another plugin declared; the prefix must be upper case, at least 6 characters, ending in `_`. The
onboarding does not ask for them: each is set from the conversation (`secret.request`) when needed.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/vault`; it is tested by the `VaultTests`, `VaultSetupTests` and `SecurityTests` suites, and the family's
V16, V18–V21 in `FamilyTests`.

## Where a key may live (1.5.1)

A plugin reads a key it declares in `secrets` with `SecretClient.resolve` (platform 1.0.4):
the vault first, then the environment. The kernel passes a declared **house** key (no `account`,
or one with `casa`) on to the plugin from `.env`; a person's own key (`["pessoal"]`) only ever comes
from the vault. The setup step counts a house key set in `.env` as present, never a person's own,
and warns (names only) when a house key is both in the vault and in `.env` — the vault's is used.

## Where a key may live (1.5.1)

A plugin reads a key it declares in `secrets` with `SecretClient.resolve` (platform 1.0.4):
the vault first, then the environment. The kernel passes a declared **house** key (no `account`,
or one with `casa`) on to the plugin from `.env`; a person's own key (`["pessoal"]`) only ever comes
from the vault. The setup step counts a house key set in `.env` as present, never a person's own,
and warns (names only) when a house key is both in the vault and in `.env` — the vault's is used.

