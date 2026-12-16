# Heartbeat — attention for the long-term goals

A clock. While a goal is active and the budget allows, it starts one steward cycle at a time for the
most overdue goal: when the goal's `Próximo ciclo:` line is reached, or every `fallbackSeconds` when
it names none. It asks `budget.authorize` before every cycle.

**Core**: part of every Kiwi; it cannot be removed.

A **scheduler**: it offers no capability, so it has no `regression.json`. Settings (`heartbeat` block
in `plugin.json`): `intervalSeconds` (900), `fallbackSeconds` (3600), `initialDelaySeconds` (120) and
the `target` it invokes (`agent.steward`).

**Setup**: none.

## Install

Ask Kiwi: *"install the heartbeat plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/heartbeat), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/heartbeat`; it is tested by the `WorkflowTests` suite.
