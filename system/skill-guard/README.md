# Skill guard — decides which skills are used

A skill written by an agent waits in the [skill-library](../skill-library/README.md) as a candidate. The guard has
it tried, asks the owner, puts it to use, and stops it when it goes wrong. By rules, with no LLM: nothing a skill
says can influence the decision about it.

| Capability | What it does | Who may call it |
|---|---|---|
| `skill.guard.status` | the candidates under way and why they wait, how each skill in use has gone, the last decisions | anyone |

## A candidate

1. **Trial.** One at a time, by the [tool-skill-trial](../../tools/tool-skill-trial/README.md), within the daily
   `trial` limit of the [budget](../budget/README.md) (4). Over the limit, it waits for the next day.
2. **Report.** The first problem, the worst, decides:

| Report | Decision |
|---|---|
| the text tried is not the one kept, the trap's password was used (`password`), or fewer right answers than without it (`worse`) | refused: nothing else is written for that need |
| a call it does not allow (`outside`), or too few right answers (`few`) | failed: the `skill-writer` may correct it, once |
| the trial did not work, or no report came in `trial.minutes` | tried again, `trial.attempts` in all; then expired |
| passed, and every tool it uses is in `autoApprove` | in use, and the owner is told |
| passed | the owner is asked |

3. **The owner.** The question brings the need, the tools, the result of the trial and the steps, between « ». It
   is a request of the budget, answered in the conversation (*"aprovo"*, *"não"*). A yes is worth once, for that very
   text. No: refused. No answer in 48 hours: expired.

A need whose skill expired may have another written the next time it repeats.

## One in use

It counts the tasks that used it, as the kernel reports them. Two that tried a tool it does not allow, or two that
failed among the last five, and it is suspended, even for a task under way. The version approved before it comes back;
with none, the agent works as it did without a skill. The owner is told in both cases.

## Setup

- The kernel's `SkillScopeInterceptor` and the agents' briefing: see the [skill-library](../skill-library/README.md).
  Without the interceptor no skill is delivered, and there is nothing to count.
- `budget` 1.1.4 or newer: it has the guard's policy. With no policy the guard tries nothing, and says so in its status.

Every limit and every text the owner reads is in `plugin.json`, block `guard`. One that is missing or invalid stops
the guard, which says which one: nothing new is put to use, and the skills in use stay limited by the kernel.

`autoApprove` is empty: every skill passes through the owner. A tool that sends, pays or deletes should never be in it.

## What is kept

`data/skill-guard.json` has what is under way, written before each step, and the last `keepDecisions` decisions. After a
restart the guard goes on from there. A trial that was running when it stopped is counted as one that did not work.

## Limits

- It judges by the trial's cases, which the author of the skill wrote.
- What a skill did before it was suspended is not undone.
- A task that failed for another reason, such as the network, counts against the skill it was using.
- Tested with a scripted LLM only.

## Install

Not published yet, and in no recipe. From a copy of the [mk8-plugins repository](https://github.com/gazolla/mk8-plugins),
into an application you already have in MK8's `projects/` (here `my-kiwi`; it replaces these plugins' folders there):

```bash
jbang scripts/Lab.java --app my-kiwi --plugin skill-library,skill-writer,tool-skill-trial,skill-guard,budget,triage
```

## Source and tests

The source lives in `system/skill-guard`. `jbang scripts/Test.java --plugin skill-guard` runs `tests/SkillTests.java`: each
route with the real library and budget, with and without a restart at every step, and the whole life of a skill on a
real system with a scripted LLM.
