# tool-home-assistant

Home Assistant smart-home integration over its REST API.

## Setup

- Environment / config: `HA_BASE_URL` (e.g. `http://homeassistant.local:8123`)
- Vault secret (house key, admin only): `HA_ACCESS_TOKEN` (Home Assistant Long-Lived Access Token)

## Capabilities

- `tool.ha.states` — Read-only query of entity/sensor states.
- `tool.ha.call` — Call safe domains (`light`, `switch`, `climate`, `scene`, `fan`, `media_player`, `script`, `input_boolean`). Tagged `external`.
- `tool.ha.critical` — Admin-only (`guarded: true`, `sensitive: true`) calls for `lock`, `alarm_control_panel`, `cover`.
