# Skill library — procedures an agent follows, and is held to

A skill is a short procedure for one kind of request, with the only tools it may use. Before an agent
starts a task, the library gives it the skill that fits, with the team lessons. From then on the
kernel refuses every call of that task outside the skill's list, until the agent answers.

| Capability | What it does | Who may call it |
|---|---|---|
| `skill.load` | the agent's briefing: the lessons about the task and at most one skill | agents |
| `skill.list` | the skills: id, agent, theme, version, status | anyone |
| `skill.get` | one skill whole: its text, and the procedure its agent receives | anyone |
| `skill.propose` | keeps a skill as a candidate, or says why not | `skill-writer` |
| `skill.activate` | puts to use the very text that was approved: a candidate, or a version in use before | `skill-guard` |
| `skill.block` | suspends a skill at once, even in a task already using it; refuses a candidate | the assistant, for the owner (`guarded`), and `skill-guard` |

No LLM, and it decides nothing: the [skill-guard](../skill-guard/README.md) has each candidate tried and asks the
owner. Without the guard a candidate only waits, and no agent receives it.

## Setup

**1. The kernel's guard.** Skills are delivered only when the kernel can hold the agent to them. Declare
MK8's `SkillScopeInterceptor` in the application's `app.json` (it needs a platform that has it):

```json
{
  "kernel": {
    "extraSources": ["interceptors/skill/SkillScopeInterceptor.java"],
    "interceptors": ["after:AccessInterceptor:SkillScopeInterceptor"]
  }
}
```

Without it the library delivers the lessons alone, and everything works as before.

**2. The agents.** An agent receives skills when its briefing asks the library, in its `plugin.json`:

```json
"briefing": { "capability": "skill.load", "title": "What the team knows about this task" }
```

The published agents ask `context.load` for the lessons, so none uses skills until you change it. The
library brings the same lessons (`skills.lessons` in its `plugin.json`).

## Writing a skill

```yaml
agent: researcher
theme: preço de produto em outra moeda
allow:
  - capability: tool.browser.fetch
    pins: { url: "https://www.example.com/*" }
  - capability: tool.search.query
  - capability: tool.compute
steps:
  - Abra a página do produto e copie preço e moeda.
  - Busque a cotação de hoje dessa moeda.
  - Calcule a conversão. Informe preço original, cotação, data e resultado.
```

- `theme` is the general need, never one request's values. A task gets the skill when at least two words
  of the theme (4 letters or more, accents aside) are in it. Two skills that match alike: neither.
  Choose words that tell it apart: "preço de produto" also matches a request with nothing to convert.
- `allow` takes only `tool.*`, never `tool.plugin.*` or `tool.skill.*`. `pins` ties an input field to a
  value, or to what it starts with when it ends in `*`. End a site's pin with `/*`: `https://shop.com*`
  also matches `https://shop.com.other.net`.
- Never write passwords or people's data in it: nothing checks that for you.

Add it from the plugin's folder, on the computer where Kiwi runs:

```bash
jbang SkillLibrary.java --add my-skill.yaml
```

It is active from the next task on. Adding the same theme again makes a new version, which takes its place.

## A skill proposed by an agent

When a need repeats, the `troubleshooter` asks the `skill-writer`, which writes the skill and proposes it here.
It is kept as a **candidate** only when:

- it follows the format above, and brings at least `minCases` cases: requests of the same kind, invented,
  each with what a right answer must have (`cases: [{ task: …, contains: [ … ] }]`);
- its agent is in `proposeFor` and installed, and every tool in `allow` exists in the system now;
- it repeats nothing particular of the request it came from: addresses, e-mails, numbers of two digits or
  more, and names (a capital inside a sentence).

One per need: while a skill for it is a candidate or active, or the owner refused one here, the answer is that one and
nothing is written. After one that was suspended, a new version may be proposed; after one the guard refused
(`correctableBy`), one more. These limits are in `plugin.json`, block
`skills`. The event `skill.proposed {id, version, agent}` announces each candidate.

To see one: *"mostre a habilidade <id>"*. To refuse it: *"recuse a habilidade <id>"*. A text of your own, added
with `--add`, takes its place.

## When a tool changes

Each time the catalog changes, the tools of the active skills are compared with it. One is missing, or
takes another input: the skill is suspended. Once its tools are all there it is a candidate again, to be tried and approved.
This includes a tool of an external server that is not connected when the catalog changes.

## What is kept

`data/skills/<id>/v<n>.yaml` is the text of each version, which never changes; `data/skills/index.json`
has the state and the sha256 of each. When a file no longer matches its sha256, an active skill is
suspended, a candidate is refused, and the triage opens an incident.

## Limits

- The search for what is particular to a request reads the words, not their meaning: a name that opens a
  sentence, or in capitals, passes. Read a candidate before you copy it into a skill of your own.
- The kernel checks the tool and the pinned fields, not whether what is asked of the tool makes sense.
- Suspending a skill stops what comes next; it does not undo what was done.
- Two tasks of one agent at once in the same conversation turn share the limit of the one with a skill.

## Install

It needs MK8 1.2.0 or newer. Ask Kiwi: *"install the skill-library plugin from the registry"*. The `mk8-registry` tool
fetches it from [mk8.tools](https://mk8.tools/plugins/skill-library), checks its sha256, and the plugin installer
builds it on an isolated kernel before it goes live.

## Source and tests

The source lives in `system/skill-library`. `jbang scripts/Test.java --plugin skill-library` runs
`tests/SkillTests.java`: the rules, and real systems with the agents and a scripted LLM; MK8's `SkillScopeTests` checks the
kernel's side.
