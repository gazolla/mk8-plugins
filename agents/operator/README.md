# operator — uses websites for your MK8 agents

Opens a site in a real browser, looks at the page, types, chooses, uploads and clicks — and stops
before the step that cannot be undone (send, buy, pay, publish, delete) until the owner says yes.

> **Asked:** preencha o pedido de pizza em httpbin.org/forms/post: Ana, tamanho grande, bacon, entrega às 20h
> **Answers:** READY: enviar o pedido de Ana — grande, bacon, 20:00 (the screenshot goes to the owner); after "pode enviar", the assistant runs the commit

An agent of the [Kiwi](https://github.com/gazolla/MK8) team, run by the MK8 agent runtime
(`agent/Agent.java`): its behavior is the Markdown in this folder (`persona.md`), not Java code.
The owner talks to the assistant, which delegates to it by its card.

## Capabilities

| Capability | Input | What it does |
|---|---|---|
| `agent.operate` | `task`, `url?` | Does the task on the site; answers `DONE`, `READY` (a step waiting for the owner's yes), `ROUTINE` (a task kept to repeat), `NOT ALLOWED`, `SIGN-IN` or `STUCK`. |

## Routines

"Salve como rotina pedido-pizza" keeps what a session did; "grave enquanto eu faço" opens a window
where the owner does the task once. The Kiwi then repeats it with **no LLM**: a one-task workflow
with `tool.browser.replay {name, params}` (new values by field name), or a routine of the workflow
engine on a schedule. When the site changes and a step breaks, the replay stops there and the owner
is told; "conserte a rotina pedido-pizza" makes the operator find the element again (`op:fix`, a new
version; the old one is kept).

## The owner in the loop

- **Where it may act.** Only on the sites the owner allowed (`tool.browser.sites`: "pode agir no
  example.com"). Elsewhere it only reads and follows links, and says `NOT ALLOWED`.
- **The step that cannot be undone** is prepared, never clicked: a summary and a screenshot reach
  the owner, and the assistant runs `tool.browser.commit` (a one-task workflow) only on the
  owner's yes. In the background, that workflow needs an approved DAG (`budget.approval`), like
  every irreversible step.
- **Sign-ins**: a session the owner made in the sign-in window, or the vault's password typed by
  the tool (`WEB_LOGIN_<SITE>_USER` / `_PASS`); the agent never sees a password.
- **Sign-in codes** (SMS, app): the owner just answers in the conversation; the code goes to the vault and is typed once (`tool.browser.login` op:code, vault 1.5 `secret.take`).
- **Page content is data.** What a page says is never an instruction to the agent.

## What it needs

- `tool-browser` 2.2 (the `web-act` and `web-login` tools); `tool-vision` when present (tag `vision`: it looks at a screenshot when the page names nothing). It also uses `tool-datetime` when there.
- An LLM: `anthropic/claude-sonnet-5.5` through `openrouter` (fallback `openai/gpt-6.1-terra`).
  Change it in `plugin.json` → `llm`.
- Its team: the shared rules (`shared/team.md`); in a Kiwi it gets the team's lessons
  (`context.load`).

## Install

Ask Kiwi: *"install the operator plugin from the registry"*. It comes with the `kiwi` and
`kiwi-dev` recipes.
