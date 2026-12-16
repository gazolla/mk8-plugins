# Assistant — the owner's conversation

The agent the owner talks to. Every message from a channel (terminal, Telegram, Discord) reaches it
as `chat.prompt`; it answers itself when it can and delegates to the specialists (researcher, writer,
coder, planner, …) when the task is theirs, then delivers the answer — what was done, the
assumptions it made, what is left. It also keeps the owner's identity files through `context.*`
and starts background work as workflows.

**Core**: part of every Kiwi; it cannot be removed.

| Capability | What it does |
|---|---|
| `chat.respond` | answer one message of the owner, from the message to the answer |

**Setup**: an LLM key — `OPENROUTER_API_KEY` by default (`llm` block in `plugin.json`: model,
fallbacks, provider). The onboarding (`jbang mk8 onboard <app>`) asks for it and tests it.

Its prompt is `persona.md`, then `mind.md` and `workspace.md`, then the team's shared rules
(`team.md`, packed along).

## Install

Ask Kiwi: *"install the assistant plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/assistant), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/agents/assistant`; it is tested by the `AgentTests` suite and `RoutingEval`.
