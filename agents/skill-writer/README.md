# skill-writer — writes down how a repeated request is done

Receives a need that keeps coming back and a way that worked, and writes a **skill**: a short procedure for one
agent, with the only tools it may use. It keeps it in the [skill-library](../../system/skill-library/README.md)
as a **candidate**, which no agent receives. It cannot do the task, approve a skill or put it to use.

> **Asked:** the third request to convert a price, and the two tools that solved it
> **Answers:** OUTCOME candidate: `conversao-de-valor-entre-moedas` v1, waiting

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md`), not Java code.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.skill.write` | `theme`, `goal`, `path`, `evidence?`, `refusal?` | Write the skill and keep it as a candidate, or say that text is not enough (`needs_tool`) |

Only the assistant (the owner asks the team to learn something it just did) and the troubleshooter (a need
that repeats) may call it.

## What it needs

- The `skill-library`, its only tools: `skill.propose` and `skill.get`. The library, not the agent, refuses
  a text with a tool that does not exist, a second skill for the same need, or something particular
  of the request.
- An LLM: `anthropic/claude-sonnet-5.5` through `openrouter` (fallback: `openai/gpt-6.1-terra`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.

The [tool-skill-trial](../../tools/tool-skill-trial/README.md) can try a skill, but asking for the trial of each
candidate, and the owner's approval, are planned and **not implemented**: for now a candidate only waits.

## Install

Not published yet, and in no recipe. From a copy of the
[mk8-plugins repository](https://github.com/gazolla/mk8-plugins), into an application you already have in MK8's
`projects/` (here `my-kiwi`):

```bash
jbang scripts/Lab.java --app my-kiwi --plugin skill-library,skill-writer
```
