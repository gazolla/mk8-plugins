# creator — new plugins from a sentence

Builds a plugin from a description, end to end. The coder generates it and then reviews it; the plugin installer compiles and tests it on an isolated kernel, then installs it; finally the creator reports the new capabilities. With `modify: true` it changes an installed plugin instead. It only **proposes** that change: a diff checked against the plugin's regression suite, which the owner applies.

> **Asked:** create a plugin that tells me the tide times for my beach
> **Answers:** installed `tide-tool`: capability `tool.tide.get`, tested on an isolated kernel

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.create` | `spec`, `type?`, `name?`, `overwrite?`, `modify?` | Create a new MK8 plugin from a natural language spec. Generates code, reviews it, installs it in the correct directory, and spawns it. Returns confirmation with the plugin name and registered capabilities. With modify=true it changes an INSTALLED plugin instead (type and name required; spec = the change): it reads the current version, generates the changed one and only PROPOSES it (gated by its regression suite, with a reviewable diff) — nothing is installed; the result carries the proposalId. |

## What it needs

- The `coder` agent and the plugin installer (`plugin-installer`). It uses the `researcher` when the plugin needs an API it does not know.
- An LLM: `openai/gpt-6.1-terra` through `openrouter` (fallbacks: `anthropic/claude-sonnet-5.5`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"plugins": ["coder", "plugin-installer"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the creator agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/creator) and checks its SHA-256, and the plugin installer puts it
in `agents/creator/`. To remove it: *"remove the creator plugin"*.
