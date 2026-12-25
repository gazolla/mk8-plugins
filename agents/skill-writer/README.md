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

Only the assistant (the owner asks the team to learn something it just did), the troubleshooter (a need
that repeats) and the skill-guard (one correction, after a trial that failed) may call it.

## What it needs

- The `skill-library`, its only tools: `skill.propose` and `skill.get`. The library, not the agent, refuses
  a text with a tool that does not exist, a second skill for the same need, or something particular
  of the request.
- An LLM: `anthropic/claude-sonnet-5.5` through `openrouter` (fallback: `openai/gpt-6.1-terra`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.

The [skill-guard](../../system/skill-guard/README.md) has each candidate tried and asks the owner. Without it a
candidate only waits.

## Install

It needs MK8 1.2.0 or newer. Ask Kiwi: *"install the skill-writer plugin from the registry"*. The `mk8-registry` tool
fetches it from [mk8.tools](https://mk8.tools/plugins/skill-writer), checks its sha256, and the plugin installer
builds it on an isolated kernel before it goes live. It brings the
`skill-library` with it.
