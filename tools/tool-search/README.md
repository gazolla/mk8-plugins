# Search — web, image and news search (Brave)

*"Pesquise reviews do Pixel 10"*, *"fotos da aurora boreal"*, *"notícias sobre a COP"*: web,
image and news results from the [Brave Search API](https://brave.com/search/api/).

| Capability | Input | Result |
|---|---|---|
| `tool.search.query` | `query`; `type`: `web` (default), `images` or `news`; `count`: 1–20 (default 5) | **web:** title, URL and description · **images:** direct image URLs, ready for `tool.browser.fetch op:download` · **news:** recent articles with source and date |

Identical searches within 5 minutes are answered from the kernel's cache. The results are public
data, so the cache is shared (`cacheScope: global`).

## Setup: from the chat

You need a free Brave Search API key, `BRAVE_API_KEY`. The first time an agent searches without
it, the tool answers that `BRAVE_API_KEY is not set` and where to get one. Kiwi then asks you for
the key, and it goes straight into the vault, never into the conversation.

1. Go to <https://api.search.brave.com/app/keys> and sign up. The free plan is enough.
2. Choose **Add API key** and copy it.
3. Paste it when Kiwi asks. An environment variable of the same name also works.

## Install

Ask Kiwi: *"install the tool-search plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-search), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/search`.
