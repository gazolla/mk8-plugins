# mk8-plugins

Official plugin and recipe catalog repository for [MK8](https://github.com/gazolla/MK8) and [mk8.tools](https://mk8.tools).

## Repository Layout

```text
mk8-plugins/
├── agents/                  # LLM agent personas + shared team.md (8 agents)
├── system/                  # Persistent system services and channels (17 plugins)
├── tools/                   # On-demand tools (28 plugins, including native GitHub/Firecrawl/Postgres/Obsidian/Cloudflare/Railway/Context7/SQLite/Linear/Todoist/Sentry/Notion/PDF)
├── shared/                  # DRY helpers embedded automatically at pack time (ApiClient, SqlKit, ToolKit, Channel, Pairing, ChatRender, Gmail, Chromium, ChromiumSetup, Reach)
├── recipes/                 # Application recipes (kiwi, kiwi-base, family, kiwi-dev, kiwi-exec, kiwi-intel, kiwi-finance) + manuals
├── tests/                   # Plugin contract, packaging and unit test suites
├── scripts/                 # Portable staging, verification and mk8.tools publishing tools
└── .github/workflows/       # CI workflow
```

## Prerequisites

- **JDK 21+**
- **[JBang](https://www.jbang.dev/download/)**
- An **MK8** platform checkout (auto-detected from `--mk8 <path>`, `MK8_ROOT`, `../MK8`, or `~/.mk8/platform`)

## Testing & Smoke Verification

Run contract, recipe, packaging, unit tests, and build checks for all plugins (or a subset):

```bash
# Full check (builds all 53 plugins, validates 7 recipes, runs NativeToolsTests + tool smoke gates)
jbang scripts/Test.java

# Offline / fast mode (skip network regression cases)
jbang scripts/Test.java --offline

# Target specific plugin(s) only
jbang scripts/Test.java --plugin tool-github,tool-postgres

# Explicit MK8 checkout path
jbang scripts/Test.java --mk8 ../MK8
```

## Trying Plugins Live (the lab)

Put plugins of this repository into an MK8 application, packed exactly as they would be published
(shared helpers embedded, registry rules checked); each plugin's folder there is replaced, its data
and secrets stay. A small application from the `kiwi-base` recipe is a good bench:

```bash
jbang mk8 new kiwi-base lab                                  # once, inside the MK8 checkout
jbang scripts/Lab.java --app lab --plugin context,troubleshooter
jbang mk8 dev lab                                            # restart it to load them
```

Change the plugin here, never in the application: the lab only runs what this repository packs.

## Packaging & Publishing to `mk8.tools`

Every plugin version on `mk8.tools` is immutable. Bump `"version"` in `plugin.json` (or `recipes/<name>.json`) before publishing.

Provide your publishing token via `MK8_TOOLS_TOKEN`, `--token-file <path>`, or `~/.mk8/token`:

```bash
# Dry-run: verifies, packs self-contained deterministic zips into dist/, skips upload
jbang scripts/Publish.java --plugin tool-github --dry-run

# Publish specific plugin(s) and verify SHA-256 download round-trip
jbang scripts/Publish.java --plugin tool-github --changelog "Release notes"

# Publish only plugins changed compared to origin/main
jbang scripts/Publish.java --changed

# Publish a recipe (validates against Recipe.problems and checks plugin versions exist on mk8.tools)
jbang scripts/Publish.java --recipe kiwi-base --dry-run
```

## Decoupling Rules

- Plugins communicate exclusively through MK8 kernel capabilities and events — never read or import another plugin's private files.
- Shared multi-plugin helpers belong in `shared/` (included via `//SOURCES ../../helpers/<Name>.java`). Platform-guaranteed helpers (`KernelClient`, `SecretClient`, `Net`, `Workspace`) stay in `MK8` and are never copied into `shared/`.
- All configuration limits, URLs, and timeouts belong in `plugin.json -> config` and `envFrom`, never hardcoded in Java code.
