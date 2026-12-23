# Weather — daily forecast for any city

Ask *"vai chover em Lisboa amanhã?"* or *"weather in Tokyo next weekend"* and the agent gets a
daily forecast. Data comes from [Open-Meteo](https://open-meteo.com): free, and **no API key or
setup**.

| Capability | Input | Result |
|---|---|---|
| `tool.weather.get` | `city`, optionally `language` (of the name, e.g. `pt`), and either `date` or `startDate`/`endDate` (all `YYYY-MM-DD`) | The city it found (name, country, coordinates), the period, and one entry per day: `minTemp`, `maxTemp` (°C), `weatherCode` and `weatherDescription` (clear sky, rain, thunderstorm…) |

- The city is found with Open-Meteo's geocoding, by its name in `language` (this computer's language when not
  given) and in English. Of the places with that name, the most populous is used.
- With no date, **today** means today in the city's own time zone, not the server's.
- Open-Meteo forecasts about 16 days ahead. A date beyond that, or in the past, is an error that
  says so, so the agent does not invent a forecast.

## Install

Ask Kiwi: *"install the tool-weather plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-weather), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/weather-tool`.
