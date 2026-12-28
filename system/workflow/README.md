# Workflow — DAGs and routines

Runs multi-task workflows: a DAG of capability calls in parallel layers, with data passed between
tasks (`{{taskId.output}}`) and failure policies, in the background. It keeps every workflow for 7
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
`projects/Kiwi/system/workflow`; it is tested by the `WorkflowTests` suite.
