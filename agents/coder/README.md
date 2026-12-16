# coder — writes and reviews MK8 plugins

Generates a complete MK8 plugin from a description (`plugin.json` and the Java source, or `persona.md` for an agent), following the MK8 conventions it carries with it. It also reviews plugin code against its spec and reports only what blocks. It never installs or runs anything: that is the creator's and the installer's work.

> **Asked:** generate a tool that converts currencies
> **Answers:** `plugin.json` + `CurrencyTool.java`, with the assumptions it made

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.code.generate` | `spec`, `type`, `name`, `context?` | Generate a complete MK8 plugin: plugin.json + Java source (+ persona.md if agent type). Returns delimited sections: -- plugin.json --, -- java --, optionally -- persona.md --. |
| `agent.code.review` | `code`, `pluginJson`, `spec` | Review MK8 plugin Java code and plugin.json against the spec and MK8 conventions. Returns approved status, issues list, and optionally a fully corrected Java source. |

## What it needs

- A filesystem tool (`tool.filesystem.op`) to read reference code. Usually called by the `creator`.
- An LLM: `openai/gpt-6.2-sol` through `openrouter` (fallbacks: `anthropic/claude-sonnet-5.5`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"capabilities": ["tool.filesystem.op"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the coder agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/coder) and checks its SHA-256, and the plugin installer puts it
in `agents/coder/`. To remove it: *"remove the coder plugin"*.
