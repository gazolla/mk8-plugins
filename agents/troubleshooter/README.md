# troubleshooter — finds another way when something fails

Called when the direct way did not work: no capability fits the request, or a tool, delegation, workflow or routine failed. It looks for another way with what exists and carries it out when that is reversible. Otherwise it says exactly what is missing: a capability to create, or a step only the owner can take. Every answer is one outcome: `resolved`, `proposal` or `needs_owner`.

> **Asked:** the weather tool is down and the owner asked for tomorrow's forecast
> **Answers:** OUTCOME resolved: the forecast from the national weather service page, through the browser

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.troubleshoot` | `kind`, `goal`, `tried?`, `error?`, `source?`, `sessionId?`, `incident?`, `progress?` | Solve a problem the system hit: a request it could not serve the direct way (no fitting capability), or a failure (a delegation, tool, workflow or routine that errored). It looks for another way with the existing capabilities and carries it out when it is reversible; otherwise it says what to create or what only the owner can do. Give the goal, what was tried and the error. Slow (it may try a few things): submit it as a one-task background workflow, not as a direct call. Answers with OUTCOME: resolved | proposal | needs_owner and a short text for the owner. |

## What it needs

- The workflow engine (`workflow`): it is slow, so it runs as a background task. It works best next to the triage, which hands it failed routines and plugins with an incident number.
- An LLM: `anthropic/claude-sonnet-5.5` through `openrouter` (fallbacks: `anthropic/claude-haiku-5.5`, `openai/gpt-6-luna`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`). Every request
  it serves with no capability made for it is saved as a **gap lesson**
  (`gap <the need>: no capability for it → <capabilities, in order>`): the next similar request,
  by any agent, starts from that way instead of searching again. A gap is counted each time it
  comes back (`context.save` with `counted`); when the context plugin says it recurs (its
  configured number of times), it looks for a ready plugin on mk8.tools and offers it. With none, it asks
  the `skill-writer`, when installed, to write the way down as a candidate skill, once per need; without
  that agent, it offers the owner a capability of its own.
  A problem that took more than one way is saved counted too, its theme saying what kind it was
  (`tool <plugin>`, `agent <agent>` or `route <where it went>`), so the lessons show which plugins,
  agents and paths keep failing.

`plugin.json` → `requires` lists what must be installed first: `{"plugins": ["workflow"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the troubleshooter agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/troubleshooter) and checks its SHA-256, and the plugin installer puts it
in `agents/troubleshooter/`. To remove it: *"remove the troubleshooter plugin"*.
