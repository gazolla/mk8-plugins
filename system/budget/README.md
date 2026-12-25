# Budget — daily limits and approvals

Limits that hold whatever an agent decides. The workflow engine, the heartbeat and the triage ask it
before acting: a subject (e.g. `steward`, `troubleshooter`) may spend so many cycles, workflows or
tasks a day, and use only the capabilities on its allow-list. Anything outside the list —
irreversible things such as sending or deleting — needs the owner's approval, asked for and
recorded here.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `budget.authorize` | may this subject spend these amounts and use these capabilities today? |
| `budget.status` | today's limits, usage and allow-lists |
| `budget.approval.request` | ask the owner to approve one DAG outside the allow-list |
| `budget.approval.list` | approval requests, newest first |
| `budget.approval.decide` | record the owner's answer (grant or deny) |
| `budget.approval.revoke` | end a standing agreement |
| `owner.inform` | one short note to the owner |

**Setup**: none. The policies are the `budget` block in `plugin.json`. The one of the `skill-guard` limits the trials of
skills in a day (`trial`), and gives it nothing to do without your approval.

## Install

Ask Kiwi: *"install the budget plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/budget), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

`budget.approval.decide` and `budget.approval.revoke` are `"guarded"` in `plugin.json`: called from
a conversation, the kernel's `AccessInterceptor` lets them through only for someone the
application's access policy allows (with the `family` plugin: an admin of the house).
`budget.authorize` asked from a conversation the kernel stamped with a non-primary `principal`
counts under `<subject>@<person>` (each person has the subject's daily quota; the primary keeps the
subject's own counter) and `<subject>@casa` adds everybody up; a caller can never name the person.
`owner.inform` from a principal who does not get the owner's notices goes to her alone
(`owner.notify {to}`). Without an access policy provider, nothing changes.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/budget`; it is tested by the `WorkflowTests` and `SecurityTests` suites.
