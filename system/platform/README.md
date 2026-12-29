# platform

MK8 platform control plugin (no LLM): lets the owner run official MK8 launcher operations from any channel (`console`, `telegram`, `discord`).

## Capabilities

| Capability | Guarded | Description |
|---|---|---|
| `system.platform.builder` | Yes | Opens `MK8Builder` in a detached window (survives `/restart`). |
| `system.platform.restart` | Yes | Requests a clean restart via `Boot` (`<socket>.ctrl`, authenticated by `MK8_CONTROL_TOKEN`). |
| `system.platform.stop` | Yes | Requests a clean shutdown via `Boot`. |
| `system.platform.health` | Yes | Runs `launcher/Health.java` for this application. |
| `system.platform.report` | Yes | Runs `launcher/TeamReport.java [--since YYYY-MM-DD]`. |
| `system.platform.version` | No | Returns MK8 platform `VERSION`, app name, and recipe. |

## Security

- Administrative capabilities are marked `"guarded": true` in `plugin.json` — `AccessInterceptor` automatically denies non-admins, revoked sessions, and group chats.
- `restart` and `stop` require `MK8_CONTROL_TOKEN` and `MK8_CONTROL_FILE`, generated per boot by `Boot.java` and exposed only to plugins declaring them in `envFrom`.
- Closed allowlist of official launcher scripts; arbitrary shell execution is never permitted.
