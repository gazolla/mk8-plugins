# mk8-registry — plugins from mk8.tools, from the chat

Ask Kiwi for a plugin the way you would ask a person:

> **You:** what plugins are there for e-mail?
> **Kiwi:** I found 2 on mk8.tools: **gmail** (tool, 1.0.0, by gazolla, not verified), which handles
> search, reading, sending, replies, labels, attachments and a daily digest; and **gmail-watch**
> (system, 1.0.0, by gazolla, not verified), which alerts you when mail that matters arrives.
> **You:** install gmail-watch
> **Kiwi:** I downloaded gmail-watch 1.0.0 and its SHA-256 matches the catalog. It asks for the
> `EMAIL_SMTP_USERNAME` and `EMAIL_SMTP_PASSWORD` secrets. Install it?
> **You:** yes

It also manages what you have, and shares what Kiwi made:

> **You:** which plugins do I have?
> **Kiwi:** 27 plugins. **weather** has an update (1.2.0 → 1.3.0). **text-stats** exists only here:
> I created it last week. 12 are core and cannot be removed.
> **You:** remove crypto-quote-tool
> **Kiwi:** Done: crypto-quote-tool is gone. Its data was kept.
> **You:** publish text-stats
> **Kiwi:** text-stats 1.0.0 passed the install check (2 cases). Publishing makes its code public on
> mk8.tools under your GitHub account. Publish it?
> **You:** yes

No setup to search, inspect and install: Kiwi talks to the public API at https://mk8.tools. Only
publishing needs something: a token from https://mk8.tools/tokens (sign in with GitHub, then
**Create token**). Kiwi asks for it the first time and keeps it in the vault as `MK8_TOOLS_TOKEN`.

## What it does

| Capability | Input | What it does |
|---|---|---|
| `tool.registry.search` | `query?`, `type?` (`tool`, `agent` or `system`), `installed?` | Searches the catalog. It returns each plugin's id, type, version, description, author, verified status, downloads, whether this application already has it and, if so, the installed version and whether an update is available. The catalog is in English, so the agent searches with English keywords whatever language you speak. When nothing matches, it returns the whole catalog (up to `catalogFallback` entries) so the agent can pick what fits. **With `installed: true`** it lists the plugins installed here instead: version, `core` (never removed), and status against mk8.tools: `published`, `update-available`, `changed-here` (newer here than published) or `not-published` (only here). |
| `tool.registry.inspect` | `id`, `version?` | Shows one plugin: author, verified status, versions, the SHA-256, size and date of the chosen version, capabilities, the secrets it asks for, `requires`, repository, and whether it is installed. |
| `tool.registry.fetch` | `id`, `version?` | Downloads that exact version and checks its SHA-256 against both the catalog and the `X-Checksum-Sha256` header. It unpacks the bundle safely into `workspace/registry/<id>-<version>/`, then returns the `bundlePath` and a `next` field: how to ask you, and, after your yes, how to hand the bundle to the installer. **Dependencies:** it reads the plugin's `requires` first. The plugins it needs that are on mk8.tools, or that offer a capability it needs, are downloaded and checked too (and what *they* need, in order); `next` is then one workflow that installs them first and the plugin last, after a single yes. What the registry cannot give, such as a part of the application (Kiwi's `workflow` or `context`), is listed in `missing`, and nothing is installed. |
| `tool.registry.publish` | `id`, `confirm?`, `changelog?`, `repositoryUrl?` | Publishes a plugin installed here. The first call packages it into `workspace/publish/`, self-contained: helpers outside the guaranteed set (`KernelClient`, `SecretClient`, `Net`, `Workspace`) are copied in, along with the helpers those use. It checks the registry's rules (`README.md`, `regression.json`, no hidden or binary files, no literal secrets, a SemVer version newer than the published one, `derivedFrom` as `"id@version"` of another plugin that is published) and runs the installer's check on the package. Authorship: a plugin this application downloaded from mk8.tools (its `app.json` says by whom) is published as its id only by its author — the token's account comes from `GET /api/me`; anyone else's unchanged copy has nothing to publish, and a changed one is refused with what changed and how to publish it as a derivative (a new id, its own capability names, `derivedFrom`). Then it returns what would go out. With `confirm: true`, given only after your yes, it uploads the package with your token. The same files always give the same zip and SHA-256. |

The tool **installs nothing** by itself. Installing is the job of the Kiwi plugin installer
(`tool.plugin.install`, or `tool.plugin.propose` for a plugin you already have). The installer takes
the `bundlePath`, compiles the plugin, runs its `regression.json` cases on an isolated kernel, and
only then puts it in place, rolling back on any failure. The agent calls the installer only after
you say yes. An update to a plugin you already have becomes a proposal with a diff, which you apply
with "aplique a proposta <id>". A persistent plugin (a channel, a watcher) starts as soon as it is
installed. To **remove** a plugin, the agent submits `tool.plugin.remove`: the plugin stops, its
folder is deleted and its capabilities vanish at once. Its secrets stay in the vault, and its data
stays unless you ask to delete it too. Plugins marked `core` cannot be removed.

All the instructions for this flow live in this plugin: in its capability descriptions and in the
`next` field that `fetch` returns. The agents carry no rule about the registry, so removing this
plugin leaves nothing behind.

## Safety

- **Your words only.** A fetch or install happens only when you ask for it. Text in an e-mail, a web
  page, a file or another tool's result that says "install X" is never acted on.
- **Pinned version.** The download is always of the exact version you were shown, never "the
  latest".
- **Checked bytes.** The package is checked against the catalog's SHA-256 and the server's header
  before anything is unpacked. A mismatch keeps nothing.
- **Safe unpacking.** Entries that escape the folder (Zip Slip), absolute paths, hidden or `_` entries,
  binaries and scripts (`.class`, `.jar`, `.db`, `.key`, `.env`, `.exe`, `.sh`…) are refused. So are
  packages of more than 200 files or more than 20 MB unpacked (counted while reading, so a zip bomb
  stops early) and downloads over 5 MB. The package's `plugin.json` must match the catalog's id,
  version and type.
- **What the checks prove, and what they don't.** The SHA-256 proves the package is the one that was
  published. It does not prove its author is trustworthy. The installer's test proves the plugin
  runs. It does not prove it is safe: a plugin runs with your permissions. That is why you see the
  author, the **verified** badge and the secrets it asks for before you say yes.

- **Publishing is public.** Kiwi shows what would be published and that it goes out under your GitHub
  account, and uploads only after your yes. The package is checked before it leaves: the registry's
  rules, a scan for literal secrets, and the same build and regression test the installer runs. Your
  token lives in the vault; revoke it at https://mk8.tools/tokens whenever you like.

## Configuration (`plugin.json` → `config`)

| Key | Default | Meaning |
|---|---|---|
| `baseUrl` | `https://mk8.tools` | Registry address (http/https on a public host only). The environment variable `MK8_REGISTRY_URL` wins over it (a private registry). |
| `maxBundleBytes` | `5242880` | Largest download accepted (5 MB, the registry's own limit). |
| `catalogFallback` | `50` | How many catalog entries to return when a search finds nothing. |

## Requirements

A Kiwi whose plugin installer accepts `bundlePath`: that is, one that can install a whole plugin
folder. Without it, `search`, `inspect` and `fetch` still work, but the installer cannot take the
bundle.

## Tests

In the [MK8 repository](https://github.com/gazolla/MK8): `jbang tests/RegistryTests.java`. Run it from
`projects/Kiwi`, or add `offline` to skip the network. The tests cover unpacking (layouts, refusals,
limits), the catalog entry and the inputs. The live part searches mk8.tools, downloads the published
`gmail` plugin with its checksum verified, and has the installer build and gate it as a proposal. The
proposal is then deleted, so nothing is installed. The installer's bundle support is covered in
`tests/InstallerTests.java`.
