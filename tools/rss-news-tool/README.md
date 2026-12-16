# RSS news — the latest headlines of any site

*"Últimas notícias do g1"*, *"what's new on Hacker News?"*: give a site (or a feed) and the agent
gets its latest items. **No API key or setup.**

| Capability | Input | Result |
|---|---|---|
| `tool.rss.fetch` | `url`: a site or a feed | Up to 20 `news` items (title, link, description, date, author), `feedUrl`, `newest`, `stale`, `rssSupported`, and a ready-to-show `text` (numbered headlines, each link on the next line) |

How it finds the feed:

1. The URL is already a feed (RSS or Atom).
2. The page links one (`<link type="application/rss+xml">`).
3. The common paths (`/rss`, `/feed`, `/atom.xml`…) are tried, within a total deadline.

Honest answers:

- `rssSupported: false` when the site has no feed.
- `stale: true` when the newest item is more than 7 days old. Some big outlets froze their feeds
  years ago, so the agent should switch to a news search instead of presenting old items as news.
- An unreachable site is a network error ("retry later"), not "no feed".

Text is decoded with the charset the server or the XML declares (many feeds are still
ISO-8859-1). Only public internet URLs are fetched: no localhost, no private network.

## Install

Ask Kiwi: *"install the rss-news-tool plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/rss-news-tool), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/rss-news-tool`.
