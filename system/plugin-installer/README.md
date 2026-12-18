# Plugin installer — install, check, change and remove plugins

Everything that changes the installed plugins goes through it. An install validates the files,
builds them in a staging folder, checks what the plugin `requires`, and runs a smoke gate and the
plugin's `regression.json` on an isolated kernel; only then it replaces the installed version (with
a backup and rollback) and refreshes the catalog. A change can go through a reviewed proposal
(propose → the owner approves → apply), and an applied one can be rolled back to the version it
replaced. Core plugins are never removed.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `tool.plugin.install` | install a plugin from its files, behind the gates |
| `tool.plugin.propose` | build and check a change to an installed plugin, without installing it |
| `tool.plugin.apply` | install a reviewed proposal (the gates run again) |
| `tool.plugin.rollback` | put back the version an applied proposal replaced |
| `tool.plugin.proposals` | list the proposals and their status (read-only) |
| `tool.plugin.remove` | stop a plugin and delete its folder (never a core one) |
| `tool.plugin.check` | run the gates only |

**Setup**: none. It writes into the application tree, not only `workspace/`.

## Proposals and rollback

A proposal lives in `data/proposals/<id>/`: `diff.txt`, `request.json`, `meta.json` (status
`proposed` → `applied` → `rolled_back`, or `failed`). Applying keeps the replaced version in
`previous/` and the hash of what it installed (`appliedHash`). The owner says *"aplique a proposta
p-…"* or *"reverta a proposta p-…"*; the front door runs it as a one-task workflow.
`tool.plugin.proposals` lists them, each with the installed plugin's `plugin` id, `logName` and
`capabilities` (the names its incidents and logs carry), so a watcher such as the evolver can tell what happened
to that plugin after the change.

`tool.plugin.rollback` puts `previous/` back only when the proposal is `applied`, the plugin is
still exactly what it installed (a later change is never lost) and `previous/` is still the version
it was copied from. It restores code only: the plugin's `data/` is not touched. A proposal applied
by an installer older than 1.5.0 has no `appliedHash` and is not rolled back automatically.

A change made by the generator to an installed plugin keeps the files the new version does not
write (`README.md`, an agent's `mind.md` and `workspace.md`), except Java sources and
`regression.json`. A change to an installed agent must keep every capability and may not let it
see more: `seeInternalTools` cannot be turned on, `toolTags` cannot grow. A published bundle (an
update from mk8.tools) is the author's version and is installed as it is.

## Install

Ask Kiwi: *"install the plugin-installer plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/plugin-installer), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

`tool.plugin.install`, `tool.plugin.apply`, `tool.plugin.rollback` and `tool.plugin.remove` are `"guarded"` in `plugin.json`: called from a conversation, the kernel's `AccessInterceptor`
lets them through only for someone the application's access policy allows (with the `family`
plugin: an admin of the house). No code here knows about it; without an access policy provider,
nothing changes.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/plugin-installer`; it is tested by the `InstallerTests` suite.
