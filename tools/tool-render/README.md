# Render — diagrams, charts and documents as PNG or PDF

A chat shows images, not SVG, Mermaid or Markdown source. This tool turns a visual description
into a **PNG** or a **PDF** in the workspace. Kiwi's channels (Telegram, Discord, the dashboard)
use it to deliver charts and reports. **No setup:** it drives the Edge or Chrome already installed,
headless, through Playwright, so no browser is downloaded.

| Capability | Input | Result |
|---|---|---|
| `tool.render` | `source` (a workspace file) **or** `content` + `kind`; `format`: `png` (default) or `pdf`; `output`; `width`; `preview`; `pageFormat?` (`A4\|Letter\|Legal`), `landscape?`, `marginMm?`, `headerFooter?` | The file written in the workspace (sent to the owner's chat unless `preview`) |

| Kind | Extension | Drawn with |
|---|---|---|
| `svg` | `.svg` | the browser |
| `html` | `.html` `.htm` | the browser |
| `markdown` | `.md` | flexmark (tables, strikethrough) |
| `mermaid` | `.mmd` `.mermaid` | Mermaid: flowcharts, sequence, class, gantt… |
| `vega-lite` | `.vl.json` | Vega-Lite: bar, line, area, scatter… charts |

The agent can render with `preview: true` first. A syntax error comes back as an error to fix,
before the final file is sent.

## Safety

The page **never reaches the network**. Every request is answered by the tool itself: the page,
the bundled libraries in `lib/` and workspace files (a relative image in a Markdown file).
Everything else is aborted, WebSockets are closed and service workers are blocked. A rendered file
cannot send what it holds anywhere.

## Browser

It uses the Edge or Chrome already on the machine. On a server without one, set `MK8_BROWSER` to a
Chromium executable or to a Playwright channel name.

## Bundled libraries

`lib/` carries minified Mermaid 12.4.1 (MIT), Vega 6.4.0, Vega-Lite 6.5.0 and Vega-Embed 7.4.0
(BSD-3-Clause), served locally (no CDN). Versions and sha256 hashes are listed in
`lib/VERSIONS.txt`.

## Install

Ask Kiwi: *"install the tool-render plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-render), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/render`.
