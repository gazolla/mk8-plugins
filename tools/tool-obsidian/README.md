# tool-obsidian — Native Obsidian Markdown Vault Tool

Native MK8 tool that reads, searches and writes directly in a local Obsidian Markdown vault directory (no Obsidian desktop app or external CLI required).

## Setup & Onboarding

- **Environment variable (`envFrom`)**:
  - `OBSIDIAN_VAULT_PATH`: absolute path to your Obsidian vault directory (or set `config.vaultPath` in `plugin.json`).
  - Configure via `jbang mk8 onboard <app>` or in `.env`.
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `vaultPath`, `vaultEnvVar`, `dailyFolder`, `dailyDateFormat`, `maxListResults`, `maxSearchResults`, `maxNoteChars`, `ignoredDirs`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "global"`)
- `tool.obsidian.list` `{folder?, tag?, limit?}`
- `tool.obsidian.search` `{query, folder?, tag?, caseSensitive?, limit?}`
- `tool.obsidian.read` `{path, includeLinks?, maxChars?}`

### Write (`guarded: true`, `sensitive: true`, tag `write`)
- `tool.obsidian.write` `{op: "create|update|append|daily_append", path?, content, frontmatter?, overwrite?}`

## Safety

- Strict confinement inside `OBSIDIAN_VAULT_PATH` using `toRealPath()` checks (blocks `..`, absolute paths, symlinks escaping the vault and `.obsidian`/`.git`/`.trash`).
- Atomic writes via `Workspace.writeAtomic` under per-file locks.
- Note contents are returned marked as untrusted external data (`notice` field).
