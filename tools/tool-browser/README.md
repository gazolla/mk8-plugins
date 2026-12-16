# Browser — read, fetch and download from the web

The research agents' window to the web. **No setup:** it drives the Edge or Chrome already
installed, headless.

| Capability | `op` | What it does |
|---|---|---|
| `tool.browser.fetch` | `read` | Opens the URL in a real browser, runs its JavaScript and returns the main content as clean **Markdown**, with absolute links and image URLs. Use it for modern sites, pages built in JavaScript, and sites that refuse plain HTTP clients (403). |
| | `fetch` | A raw HTTP GET that returns HTML, JSON or text. Fast, no JavaScript. |
| | `download` | Saves the bytes to the workspace (images, PDFs, ZIPs; at most 100 MB; an HTML response is refused). `preview: true` saves without sending to the chat. |

Inputs: `url`, `op`, `maxChars` (default 8,000, at most 100,000), `dest` (download file name).

## Safety

- **Only the public internet.** Every URL, and every redirect, must resolve to a public address:
  no localhost, no private network. In `read`, every request the page makes is checked the same
  way.
- In `read`, images, media, fonts, WebSockets, service workers and downloads are refused.
- The capability is marked `internal`. Research and writer agents see it; the conversational
  assistant delegates to them.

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
