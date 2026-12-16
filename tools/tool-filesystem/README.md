# Filesystem — files for the agents

File operations with fences: writes stay inside `workspace/`; reads also cover this application's own
folder (read-only, under `app/`, whatever the application is named: an agent's templates and skill
files, an installed plugin) and the MK8 repository (read-only, under `mk8/`), except the runtime state (`mind/`, `data/`, `logs/`, scratch folders and
`.env`). An agent with an isolated workspace (the steward) writes in its own scratch, and a file
reaches the owner's workspace only through `tool.workspace.promote`.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `tool.filesystem.op` | read, write, list, move, delete — a relative path is the workspace |
| `tool.workspace.promote` | move a file from an agent's scratch into the owner's workspace |

**Setup**: none.

## Install

Ask Kiwi: *"install the tool-filesystem plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-filesystem), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.
An isolated agent's scratch for an area that is not the primary's home is
`scratch/<agent>/@<area>/`. In a shared area (not her home) a `write` must carry the `version` it
read (`"new"` for a new file). A read of the repository never reaches into a workspace or area
that is not hers.

## Source and tests

Its source is this package, published on [mk8.tools](https://mk8.tools/plugins/tool-filesystem); it is tested by its `regression.json` (on an isolated kernel, at install) and the `ToolsTests` suite of the [MK8 repository](https://github.com/gazolla/MK8).
