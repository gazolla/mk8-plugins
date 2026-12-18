# Triage — the first line for problems

No LLM. Every unresolved problem (`system.error`) and every failed routine becomes a numbered
incident (#N) the owner can follow. Known problems are answered from `runbook.json` (the exact step
for the owner, or *wait* when it is transient). A sweep (`system.health`) finds plugins down, stuck
workflows, approvals about to expire, budgets used up and repeated security blocks. The rest go to
the troubleshooter agent, one at a time, within its budget, and the incident closes with the outcome.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `system.triage.incidents` | incidents: one with its steps, the open ones, one plugin's (`source`), those after a time (`since`), or today's; each says which runbook `rule` answered it and when it was last `seen` |
| `system.triage.level` | how much the owner hears (detalhado, normal, mínimo) |
| `system.triage.learn` | the owner teaches it the answer to a problem |
| `system.triage.resolve` | close an incident |
| `system.triage.restart` | restart a plugin that is down (for the troubleshooter) |
| `system.logs.tail` | the end of a plugin's log, secrets masked |
| `system.health` | how the system is, in one answer |

**Setup**: none. Settings: the `triage` block in `plugin.json`.

## Install

Ask Kiwi: *"install the triage plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/triage), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/triage`; it is tested by the `TriageTests` suite.
