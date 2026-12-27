# writer — turns findings into a finished document

Takes findings (usually from the researcher) and writes a structured Markdown article or report with a template, saves it in the workspace, and answers only after the file is on disk. When the document lacks one exact fact or link, it asks the researcher one short question; anything bigger it reports as missing.

> **Asked:** write a report on these findings
> **Answers:** `workspace/eu-ai-act-2026.md` saved, 6 sections, 12 sources

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.write` | `topic`, `findings`, `filename?`, `language?` | Compose a structured Markdown article or report from provided findings and save to workspace. |

Asked from a conversation, it works in the background: the chat stays free and the file arrives with a new message.

## What it needs

- A filesystem tool (`tool.filesystem.op`, Kiwi's `tool-filesystem`). With `tool-render` it can also deliver PDF or HTML, and with the `researcher` it can check a missing fact.
- An LLM: `anthropic/claude-sonnet-5.5` through `openrouter` (fallbacks: `openai/gpt-6.1-terra`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"capabilities": ["tool.filesystem.op"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the writer agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/writer) and checks its SHA-256, and the plugin installer puts it
in `agents/writer/`. To remove it: *"remove the writer plugin"*.
