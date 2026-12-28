# Workflow — DAGs and routines

Runs multi-task workflows: a DAG of capability calls in parallel layers, with data passed between
tasks (`{{taskId.output.result}}`) and failure policies, in the background. It keeps every workflow for 7
days, across restarts, and finds repeated work. It also runs **routines**: named DAGs on a schedule
(daily at a time, every N hours, or once — a reminder) with no LLM per run; a routine that fails 3
times in a row is suspended. Each run is checked with `budget.authorize`.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `system.workflow.submit` | run a DAG in the background |
| `system.workflow.status` | a workflow's state, or all of them |
| `system.workflow.cancel` | cancel a running workflow |
| `system.workflow.patterns` | repeated sequences, candidates for a routine |
| `system.workflow.routine.save` | save a routine |
| `system.workflow.routine.list` | routines with their schedule and last run |
| `system.workflow.routine.run` | run a routine now |
| `system.workflow.routine.delete` | delete a routine |

**Setup**: none.

**Retries**: `onFailure: retryTask` repeats a failed task. The exception is a provider that dropped
before answering (`"outcome": "unknown"`, MK8 1.3.1): the work may have been done, so the task is
repeated only if its capability is `idempotent`; otherwise it fails and says why.

**Plans with a mistake** (1.2.0): a new plan is read before anything starts, against the kernel's
catalog.

| What comes | What happens |
|---|---|
| one character wrong in the JSON, and all corrections that make a valid plan make the same one | corrected and run |
| `depends` for `dependsOn`, `tool_x` for `tool.x`, an output used but not declared as a dependency | corrected and run |
| a corrected plan with a capability tagged `external`, or a quote that may be the slip itself | nothing starts; the corrected plan goes back to be confirmed |
| a cut plan, two slips, a cycle, an unknown capability, a field a tool does not have, a missing required field | nothing starts; the reply lists every problem, with its task and field |

What was corrected is in the reply and in the log. An approved plan (`approvalId`) is never changed.
`routine.save` follows the same rules; plans already stored are read as they are. A slip that leaves
valid JSON (a wrong letter inside a text) cannot be seen.

## Install

Ask Kiwi: *"install the workflow plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/workflow), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

A routine is saved with the conversation it was saved in (`session_id`) and the person the kernel
stamped there (`person`); each run is a workflow in that conversation, so the kernel says whose it
is at every run — her files, her notes, her budget — and refuses it at once if her access is
revoked. Someone else's routine is not listed, run or deleted (one who takes care of the house,
`guarded`, sees all). The budget is asked in the DAG's conversation. No stamp: as before.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/workflow`; it is tested by the `WorkflowTests` suite, and
the reading of plans by `tests/PlanReaderTests.java` of mk8-plugins.
