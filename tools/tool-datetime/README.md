# Date & time — "now" in any time zone

Language models do not know what day it is. This tool tells them. **No setup.**

| Capability | Input | Result |
|---|---|---|
| `tool.datetime.now` | `timezone`: an IANA name such as `America/Sao_Paulo` or `Asia/Tokyo` (default: the host's); `format`: `date` for `YYYY-MM-DD` only | ISO-8601, e.g. `2026-12-11T09:30:12-03:00` |

An unknown time zone is an error, not a silent fallback to UTC. Agents use it before anything
date-sensitive: "today", "next Friday", deadlines, forecasts.

## Install

Ask Kiwi: *"install the tool-datetime plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-datetime), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/datetime`.
