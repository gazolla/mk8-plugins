# evolver

Follows each change the owner accepted to the Kiwi's own plugins — without an LLM — and undoes it
when it made things worse. Applying a change stays the owner's decision ("aplique a proposta p-…");
the evolver only watches what happens next.

| Capability | What it does |
|---|---|
| `system.evolver.status` | read-only: each proposal it follows, its verdict and when; `{proposalId}` for one |

## How it decides

Every `checkEverySeconds` one round reads `tool.plugin.proposals` (plugin-installer ≥ 1.5.1) and,
for each proposal:

| Proposal | What the evolver sees | Verdict and action |
|---|---|---|
| applied | an incident of that plugin that happened after `appliedAt + graceMinutes` — a new one, or an old one again (the change did not fix it) (`system.triage.incidents`, triage ≥ 1.1.0), not answered by a runbook rule in `ignoreRules` | **rolled_back**: `tool.plugin.rollback` (when `autoRollback`) and a note; **regressed** when off or refused, with how to undo it |
| applied | nothing for `observeHours` | `tool.plugin.check` (when `recheck`) — failing is a regression, passing is **verified** |
| proposed | waiting longer than `remindAfterHours` | a reminder, at most `maxReminders` |
| proposed | waiting `expireAfterDays` | one last note, then silence (the proposal stays valid) |

"Verified" means no new problem appeared in that plugin and its regression cases pass; nothing
links a proposal to the problem that motivated it, so the evolver never claims it was solved.
A plugin's incidents are matched by its id, folder, launch name and capabilities, compared lower-case with
letters and digits only. Proposals applied before the evolver first ran are marked **before** and
left alone; one rolled back by the owner while watched is recorded as such. At most
`maxNotesPerRound` notes go out per round.

## Configuration

`ignoreRules` lists the triage's runbook rules that say nothing about a change — the network, a
rate limit, a key or secret the owner must give, a file in use, a blocked address: an incident one
of them answered is the environment, not the new version. A plugin that crashed (`plugin-crashed`)
or an error no rule knows does count.

Everything is in `plugin.json` → `evolver`: the time limits above, `checkTimeoutSeconds`, and
`messages` — every text the owner reads, with `{id}`, `{plugin}`, `{problem}`, `{reason}`,
`{hours}`, `{days}`, `{date}`, `{incident}` and `{title}` filled in. Verdicts are kept in
`data/evolver.json` (`MK8_EVOLVER_FILE` overrides).

Notes go to the owner as `owner.notify`, like the triage's. Requires plugin-installer ≥ 1.5.1 and
triage ≥ 1.1.0.

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) tests
(`tests/EvolverTests.java`) and in [mk8-plugins](https://github.com/gazolla/mk8-plugins).
