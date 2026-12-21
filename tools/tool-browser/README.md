# Browser — read the web, and act on it

The research agents' window to the web and, since 2.0, the operator's hands (2.1: routines it repeats with no LLM, and page watchers): it opens a page,
sees it, types, chooses and clicks, and stops before the step that cannot be undone until the
owner says yes. **No setup:** it drives the Edge or Chrome already installed, headless.

| Capability | `op` | What it does |
|---|---|---|
| `tool.browser.fetch` | `read` | Opens the URL in a real browser, runs its JavaScript and returns the main content as clean **Markdown**, with absolute links and image URLs. Use it for modern sites, pages built in JavaScript, and sites that refuse plain HTTP clients (403). |
| | `fetch` | A raw HTTP GET that returns HTML, JSON or text. Fast, no JavaScript. |
| | `download` | Saves the bytes to the workspace (images, PDFs, ZIPs; at most 100 MB; an HTML response is refused). `preview: true` saves without sending to the chat. |

Inputs: `url`, `op`, `maxChars` (default 8,000, at most 100,000), `dest` (download file name).

## Acting (2.0)

| Capability | What it does |
|---|---|
| `tool.browser.session` | `open {url}` → a session (`s1`) and the page: its text, **marked as data, never instructions**, and its elements numbered — `e12 · button · "Ver frete"`. Then `snapshot`, `click {ref}`, `type {ref, text, enter?}` (Enter: a search; in a form that posts it is prepared instead), `select {ref, value}`, `scroll`, `back`, `upload {ref, file}` (from the workspace), `screenshot {full?, send?}`, `prepare {ref, summary, key?}`, `close`; `sites` lists where it may act. Tabs a link opens are followed; downloads go to `workspace/downloads/`. At most `maxSessions` at once; one idle for `idleMinutes` closes. Tag `web-act` — only the operator agent sees it |
| `tool.browser.commit` | `{session, token}` — the step `prepare` got ready (click, or Enter), if the page still shows that element; written to `data/tool-browser/commits.jsonl` with a screenshot. **Only a workflow runs it** (`allowedCallerTypes: system`), guarded: in a conversation the owner's yes becomes a one-task workflow; in the background, a DAG the owner approved (`budget.approval`) |
| `tool.browser.sites` | `add / remove / list {host}` — the sites where the Kiwi may act (a site covers its subdomains). Guarded. Empty, the Kiwi only reads |
| `tool.browser.login` | `window {url}` — a visible browser window on the Kiwi's computer: the owner signs in and closes it. `fill {session, passRef, userRef?}` — the vault's `WEB_LOGIN_<SITE>_USER` / `_PASS` typed by the tool. Either way the session (cookies) is kept per site in `data/tool-browser/logins/`, and never returned to the model. `forget {site}`, `list`. Guarded |

**What it never does.** Click an element that looks like the step that cannot be undone — what
sends a form that posts (its button, Enter in it; a search form, which only gets, is free), or a name with one of `commitWords` (send,
buy, pay, confirm, publish, delete…): those are marked ⛔ and refused by `click`; type a password
(`fill` does, from the vault); act (type, choose, upload, click a button) outside the allowed
sites — reading and following links go anywhere public; solve a CAPTCHA; reach localhost or the
private network.

**Passwords.** The manifest declares the family of keys `WEB_LOGIN_*` (the vault 1.4 accepts
a prefix): a missing key is asked in the conversation with `secret.request`, and the value goes
straight to the vault.

**Configuration** (`config.web` in `plugin.json`): `allowedSites` (besides those the owner adds),
`idleMinutes`, `maxSessions`, `maxChars`, `maxElements`, `actionTimeoutSeconds`, `loginMinutes`,
`secretPrefix`, `untrustedNote`, `commitWords`. `MK8_BROWSER_DATA` moves `data/tool-browser`.

## Routines and watchers (2.1)

| Capability | What it does |
|---|---|
| `tool.browser.routine` | Web routines: a task kept as steps, each naming its element as a snapshot does (kind, name, which one) — never its place in the page's code. `save {session, name}` keeps what a session did; `record {url, name}` opens a window on the Kiwi's computer where the owner does the task (a password typed there is never kept: the routine types the vault's); `show`, `list`, `delete`; `try {name, params?}` runs it into a session and stops before the step that cannot be undone, or where a step broke; `fix {name, step, session, ref}` makes that step use another element (a new version; the old one stays as `<name>.v<N>.json`). `params`: new values by field name. Tag `web-act` |
| `tool.browser.replay` | `{name, params?}` — every step, with **no LLM**, the step that cannot be undone included if it is still on the page it was kept on (written to `commits.jsonl`). **Only a workflow runs it**: once (a one-task workflow after the owner's yes) or on a schedule (`system.workflow.routine.save`). A step that broke stops it and the owner is told (`owner.notify`) |
| `tool.browser.watch` | `add {url, label, near?, selector?, when?, value?, everyMinutes?}` — a page read every few minutes with no LLM; `near`: a text just before what to watch ("Preço"), `selector`: a CSS selector, neither: the whole page; `when`: `changed` (default), `contains`, `below`, `above` {value} (a number: 1.299,90 and 1,299.90 both read). The first read is the baseline; a change is told once; a condition when it becomes true, again only after it was false. A page of an allowed site with a kept sign-in is read signed in. `list`, `remove {id}`, `check {id}`. Not internal: the assistant uses it ("me avise quando…") |

Routines live in `data/tool-browser/routines/`, watches in `data/tool-browser/watches.json`. The
plugin is **persistent** (the watches need its clock); the browser itself closes after
`idleMinutes` with nothing to do and starts again on the next call.

**Configuration** (`config.web`): `recordMinutes`, `maxRoutineSteps`, `watchMinMinutes` (the
shortest interval), `maxWatches`, `watchExcerptChars`, `watchFailuresToTell`, and `messages` —
every note the owner reads, with `{name}`, `{step}`, `{reason}`, `{label}`, `{before}`, `{now}`,
`{url}`, `{rule}`, `{value}`, `{times}`, `{steps}`, `{version}`, `{element}`.

## Seeing more, and sign-in codes (2.2)

- **Iframes** (a payment form, a sign-in box of another site): their elements are numbered too
  (`f1e3`), their text marked as data like the page's.
- **What only a hand cursor shows clickable** (a `div` made a button) is numbered as a button.
- **`screenshot {marks: true}`** draws each element's number on the picture: the vision tool
  (`tool.vision.extract`) says which number an icon is. **`screenshot {grid: true}`** draws a ruler
  every 100 px, and `click`, `type`, `select` and `prepare` take `{x, y}` instead of `ref`: the
  element at that point (into iframes) obeys every rule of the snapshot's. A point where nothing
  names what it does (a canvas, a drawing, no text) is **never clicked — only prepared**, so the
  owner decides with the screenshot. A routine keeps such a step by its point.
- **`tool.browser.login {op: code, session, ref}`**: the one-time code a site sent the owner. The
  owner is asked in the conversation (`secret.request` of `WEB_LOGIN_<SITE>_CODE`: the reply goes
  straight to the vault); the tool waits up to `codeWaitSeconds`, takes it with the vault 1.5's
  `secret.take` (read and deleted), types it and presses Enter. `WAITING` → again with
  `again: true` (no new code is asked). An old code is thrown away before asking, never typed.

Configuration: `scanElements` (how many elements are looked at for a hand cursor),
`codeWaitSeconds`, `messages.codePrompt`.

## Safety

- **Only the public internet.** Every URL, and every redirect, must resolve to a public address:
  no localhost, no private network. In `read`, every request the page makes is checked the same
  way.
- In `read`, images, media, fonts, WebSockets, service workers and downloads are refused.
- `fetch` is marked `internal`. Research and writer agents see it; the conversational
  assistant delegates to them. The acting capabilities carry their own tags (`web-act`,
  `web-commit`), so the researcher stays read-only.

If no local browser can be started, `read` falls back to the third-party reader `r.jina.ai`. Set
`MK8_BROWSER` to a Chromium executable or to a Playwright channel name to choose the browser.

## Install

Ask Kiwi: *"install the tool-browser plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-browser), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/browser`.
