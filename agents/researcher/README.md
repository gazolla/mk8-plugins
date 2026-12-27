# researcher — a web researcher for your MK8 agents

Searches the web, reads pages and saves files, and returns findings with their sources. Other agents ask it for facts; the assistant hands it whole research tasks. It never answers a time-sensitive fact from memory: it checks with a tool first, and says so when it could not confirm something.

> **Asked:** what changed in the EU AI Act this year?
> **Answers:** findings: 4 dated changes, each with its official source; one point marked “not confirmed”

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.research` | `query`, `depth?` | Research a topic and return structured findings. |

`depth: shallow` (default) gives a quick answer; `deep` gives findings rich enough for a long document.
Asked from a conversation, it works in the background: the chat stays free and the findings arrive as a new message.

## What it needs

- `tool-search` (Brave Search, needs `BRAVE_API_KEY`) and `tool-browser` (reads pages and downloads files). It also uses `tool-datetime` and `tool-compute` when they are there.
- An LLM: `anthropic/claude-haiku-5.5` through `openrouter` (fallbacks: `openai/gpt-6-luna`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"plugins": ["tool-search", "tool-browser"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the researcher agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/researcher) and checks its SHA-256, and the plugin installer puts it
in `agents/researcher/`. To remove it: *"remove the researcher plugin"*.
