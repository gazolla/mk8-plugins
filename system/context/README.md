# Context — Kiwi's identity files

The only door to the files that make Kiwi who it is: `mind/Soul.md` (who Kiwi is, its values and
hard rules), `User.md` (the owner's profile), the long-term goals (`mind/goals/<Pasta>.md` and their
summaries), `Journal.md` and `Lessons.md`. Each file has owners (`context` block in `plugin.json`):
only they write it; a save carries the version it read, so a changed file is never overwritten.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `context.status` | which identity files exist, and whether the Soul is ratified |
| `context.load` | read one file (soul, user, goal, journal, lessons, …) |
| `context.save` | write one file (its owners only) |
| `context.goal.status` | pause, resume or finish a goal (when the owner asks) |
| `context.goal.archive` | move a concluded goal to `mind/arquivo/` |
| `context.search` | full-text search over the whole journal |

**Setup**: none. New files start from `templates/`.

## Counted lessons

`context.save {scope: lessons, counted: true}` keeps one line per theme (the text before `:`):
saved again, the line is replaced by the newest and its count goes up, with the day it was last
seen (shown as `(×N, AAAA-MM-DD)` at its end; older lines with `(×N)` or nothing are read too).
The answer adds `lastSeen`, the previous time, when the line had one.
The answer is `{saved, seen, recurring, repeated}`; `recurring` is true once, when `seen` reaches
`context.lessonsRecurringAfter` in `plugin.json`, so whoever saves it can act on a repetition
(for example, offer the owner a capability of its own). `repeated` is true from that time on. Without `counted`, a lesson is appended as
before.

## Install

Ask Kiwi: *"install the context plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/context), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` (an access policy is
installed) is that principal's. Each one has her own profile — the primary one keeps
`mind/User.md`, anyone else `mind/users/<id>/User.md` — and her own goals, summaries, journal,
archive and search index, in her area: the primary's home is `mind/` itself, any other area
`mind/areas/<area>/`; the optional `area` input names another of her areas (a space she shares).
A search never crosses areas. `context.status` says who is talking (`you`); only a principal with
`guarded` ratifies the Soul, which is the house's. A conversation of nobody the policy knows sees
nothing of anyone's. No stamp: one owner, as before. In a shared conversation (a group, `shared` in the stamp) nobody's profile is read or saved.

## Source and tests

The source lives in the [mk8-plugins repository](https://github.com/gazolla/mk8-plugins) under
`system/context`; it is tested by MK8's `ContextTests`, `AgentTests` and `SecurityTests` suites.
