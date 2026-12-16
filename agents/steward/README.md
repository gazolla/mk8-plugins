# steward — keeps your long-term goals moving

Keeps the owner's long-term goals, each with its own folder and journal. It reports how a goal is going, proposes the next steps and, on its heartbeat cycle, runs reversible work within its budget. An irreversible step, a new capability (through the creator) or a change to an existing one waits for the owner's approval of that exact plan.

> **Asked:** my goal: publish a book by June — 2 chapters a month
> **Answers:** goal recorded; next step proposed: an outline of chapter 1 by Friday

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md` and its guides), not
Java code. Agents call it as a tool; the owner talks to the assistant, which delegates to it.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.steward` | `pasta?`, `action`, `goal?`, `criteria?`, `notes?` | The owner's long-term goal keeper. action=set_goal: record a new or changed goal (goal = what the owner wants, criteria = how success is measured, optional). action=status: how the goal is going, with the next proposed step. action=propose: a concrete step-by-step plan for the goal. action=reflect: condense the journal into the summary (durable learnings). action=cycle: one autonomous step (called by the heartbeat). action=close: the owner concluded the goal (context.goal.status concluido) — final deliverable, final reflection, archive. Asked by the user it only proposes; it never executes the plan. |

## What it needs

- Kiwi's goal and memory store (`context`), the workflow engine (`workflow`), approvals and limits (`budget`) and the cycle that wakes it up (`heartbeat`). It is made for a full Kiwi.
- An LLM: `openai/gpt-6-luna` through `openrouter` (fallbacks: `anthropic/claude-haiku-5.5`), with the
  application's provider key. Change the model in `plugin.json` → `llm`.
- Its team: the shared rules of how agents work together travel with it (`shared/team.md`), and
  who is on the team is read from the system catalog when it starts. It only counts on colleagues that
  are really installed: its card (the end of its capability's description) is how the others
  see it. In a Kiwi it also gets the lessons the team has learned (`context.load`).

`plugin.json` → `requires` lists what must be installed first: `{"plugins": ["context", "workflow", "budget", "heartbeat"]}`. The
installer checks it and refuses with the reason when something is missing.

## Install

Ask Kiwi: *"install the steward agent from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/steward) and checks its SHA-256, and the plugin installer puts it
in `agents/steward/`. To remove it: *"remove the steward plugin"*.
