# Browser — read the web, and act on it

The research agents' window to the web and, since 2.0, the operator's hands: it opens a page,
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
