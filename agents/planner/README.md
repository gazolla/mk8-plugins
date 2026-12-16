# planner — breaks a task into a workflow

Turns a multi-step task into an executable plan: a DAG of tasks, each one a capability that really exists in the kernel catalog, with dependencies and failure policies. It plans and never executes. When a step has no capability, it names the missing one instead of inventing it.

> **Asked:** every Monday, collect the week's news on solar energy and email me a summary
> **Answers:** a 3-task DAG: news search → write → email, as a weekly routine

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.plan` | `task`, `context?` | Analyze a complex multi-step task and return an executable DAG. The DAG maps sub-tasks to available capabilities with dependencies and failure policies. |

## What it needs

- The workflow engine (`workflow`), which runs its plans. It reads the catalog of whatever is installed, so the more tools there are, the more it can plan.
- An LLM: `anthropic/claude-haiku-5.5` through `openrouter` (fallbacks: `openai/gpt-6.1-terra`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"plugins": ["workflow"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the planner agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/planner) and checks its SHA-256, and the plugin installer puts it
in `agents/planner/`. To remove it: *"remove the planner plugin"*.
