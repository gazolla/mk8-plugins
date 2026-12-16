# Crypto quote — live cryptocurrency prices

*"Quanto está o bitcoin?"*, *"SOL price"*, *"ETH/USD"*: the agent gets the current price and the
24-hour change. Data comes from [DIA](https://www.diadata.org) (3,000+ tokens from 100+ exchanges):
free, and **no API key or setup**.

| Capability | Input | Result |
|---|---|---|
| `tool.crypto.quote` | `query`: a pair (`BTC/USD`), a coin name (`Solana`) or a symbol (`ETH`) | `price` (USD), `change24h`, and a one-line `result` text |

Coin names are mapped to their symbols (Bitcoin → BTC, Solana → SOL…). An unknown token is an
error, never a made-up price. This is market data, not financial advice.

## Install

Ask Kiwi: *"install the crypto-quote-tool plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/crypto-quote-tool), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/crypto-quote-tool`.
