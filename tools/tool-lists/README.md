# Lists — shopping, pantry, where things are

Lists anyone can read and edit by hand: a list is a Markdown file, `listas/<name>.md`, in the
workspace. Each item records who added it and when (`- [ ] leite — Ana, 15/12`); a done item is
`- [x]`. Shopping, pantry, "where is the passport?", gift ideas and menus are just lists with a
name (`compras`, `despensa`, `onde-esta`, `presentes-ana`, `cardapio`).

| Capability | What it does |
|---|---|
| `lists.add` | add items (an open item is not repeated; a done one opens again), with an optional note |
| `lists.done` | mark items done |
| `lists.remove` | remove items |
| `lists.show` | a list (open items first); with no list, the names of all lists |
| `lists.find` | a word in every list: "onde está o passaporte?" |

**Setup**: none.

## Install

Ask Kiwi: *"install the tool-lists plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-lists), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`): a list name is in her home area, `<area>:<name>` in a space she
shares (`familia:compras` → `areas/familia/listas/compras.md`); `lists.show` with no list and
`lists.find` cover all her areas. In a group tied to a space, that space only. A conversation of
nobody the policy knows has no lists. No stamp: `workspace/listas/`.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/tools/tool-lists`; it is tested by its `regression.json` (on an isolated kernel, at install) and the `ListsTests` suite.
