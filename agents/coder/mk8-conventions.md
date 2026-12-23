# MK8 Plugin Conventions (authoritative)

This file is the **single source of truth** for the MK8 kernel contract. The full canonical guides
are in the repository's `mk8/docs/` — read them for anything non-trivial via the filesystem tool
(repository files take the `mk8/` prefix; a plain relative path is the workspace):

- `mk8/docs/en/PLUGIN_MANUAL.md` — tools, system plugins, channels, agents (config-only personas),
  tools that call an LLM, testing and installing (§7–§11 without AI, §12–§17 with AI, §21 the
  full `plugin.json` reference)
- `mk8/docs/en/CREATE_INTERCEPTOR.md` — kernel cross-cutting concerns
- `mk8/docs/examples/` — complete, tested example plugins to adapt

The filesystem tool reads the whole MK8 repo, so the **real kernel source** is also available for
ground-truth on any API: `mk8/kernel/KernelEvent.java`, `mk8/kernel/interceptors/plugin/PluginConfig.java`,
`mk8/kernel/interceptors/plugin/PluginBase.java`. Never invent an API — read the source if unsure.

> The `refs/` files give *domain* patterns (HTTP, Kafka, crypto, LangChain4j, …) and now use the
> **MK8 kernel wiring** shown here (`KernelEvent` / `PluginBase`, the 4-level `//SOURCES`, no manual
> `capability.bid.request` handling). If a ref ever conflicts with this file, **this file wins** —
> it is the authority on the kernel contract; the ref is the authority on the domain library.

---

## Plugin types

| Type | Has LLM | Has capabilities | Lives in (Kiwi) |
|---|---|---|---|
| `tool` | no | yes | `tools/<name>/` |
| `agent` | yes | yes (no `triggerEvent`) | `agents/<name>/` |
| `system` | no | optional | `system/<name>/` |

Dev/maintenance utilities live in `dev/`.

**Agents have NO `.java` file.** An agent is `plugin.json` + `persona.md` (+ optional `.md`),
run against the shared structural runtime `mk8/agent/Agent.java`. Never generate a `.java` for an
agent — see `mk8/docs/en/PLUGIN_MANUAL.md` §13.

---

## Mandatory JBang header (tools and system plugins)

```java
///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
```

The `//SOURCES` prefix is the depth from the plugin dir up to the MK8 root:

| Plugin location | prefix |
|---|---|
| `projects/<app>/tools/<name>/` (also `system/`, `agents/`) | `../../../../kernel/...` (4 levels) |
| `projects/<App>/<name>/` | `../../../kernel/...` (3 levels) |
| `projects/<App>/` | `../../kernel/...` |

(A plugin of an application built from a recipe — Kiwi, whatever it is named — sits one level deeper than a flat project, so it uses **four** `../`.)

---

## Event API — exact method signatures (`KernelEvent`, NOT `Event`)

**Only these factories exist. Do NOT invent `KernelEvent.create/build/with`.**

```java
// Fire-and-forget broadcast (capability.register, capability.bid.response, plain pub/sub)
KernelEvent.of(String type, String payload, String source)

// Reply preserving correlation + session — use for capability.result and capability.error
KernelEvent.withCorrelation(String type, String payload, String source, String correlationId, String sessionId)

// Session-scoped, no correlation (e.g. chat.* events)
KernelEvent.withSession(String type, String payload, String source, String sessionId)

// Copies correlation + session (+ workflowId, trace) from an origin event
KernelEvent.reply(KernelEvent origin, String type, String payload, String source)
```

JSON is via `KernelEvent.MAPPER`. The socket constant is `KernelEvent.DEFAULT_SOCKET`
(`/tmp/mk8/kernel.sock`). Always reply to a `capability.invoke` with `withCorrelation(...)`,
passing `event.correlationId()` and `event.sessionId()`.

---

## The plugin skeleton (tools / system) — `PluginBase`, NOT `BasePlugin`

```java
public class MyTool {

    static final String EVT_TRIGGER = "capability.tool.my.op";  // = capability.triggerEvent
    static final String SOURCE_ID   = "my-tool";                // MUST equal plugin.json "id"

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        new MyTool().start();
    }

    void start() throws Exception {
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, this::handle);
    }

    void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class); // declare BEFORE any try
        if (!EVT_TRIGGER.equals(event.type())) return;

        try {
            JsonNode input = KernelEvent.MAPPER.readTree(event.payload()).path("input"); // NESTED — see below
            // ... do the work ...
            PluginBase.publish(KernelEvent.withCorrelation(
                "capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
        } catch (Exception e) {                                   // every failure answers the caller
            PluginBase.publish(KernelEvent.withCorrelation(
                "capability.error",
                KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
        }
    }
}
```

What `PluginBase.run` already does for you (do **not** re-implement it):
- opens the UDS, sends `plugin.register` + `plugin.ready`, runs the read loop on virtual threads;
- **auto-answers `capability.bid.request`** for your capabilities — never write manual bid handling;
- loads trace/span context per frame.

Logging: `System.out.println("[MY-TOOL] …")` is enough (the launcher keeps it in the plugin's
log). `Log` and `KernelEvent.initLogging()` are optional extras — add `//SOURCES ../../../../kernel/Log.java`
only if the code uses `Log.*`. Their absence is never a review issue. Do not invent a `publishLog` helper.

---

## Invocation payload shape — NESTED

The canonical invoke is `{ "name": "<cap>", "input": { ...fields } }`. Tools read their
arguments from `payload.path("input")`. Reply results are wrapped as `{ "result": ... }`.

---

## plugin.json essentials

- Tool: `type:"tool"`, capability has `triggerEvent` (e.g. `capability.tool.my.op`) which MUST
  also appear in `subscribes`; `lifecycle.mode` usually `on-demand`.
- Agent: `type:"agent"`, capability has **no** `triggerEvent`; `subscribes` includes
  `message.<id>`; launch runs the structural runtime. See `mk8/docs/en/PLUGIN_MANUAL.md` §13.
- System: `type:"system"`, broadcast pub/sub; `persistent` when it must watch the bus or keep
  state in memory, otherwise `on-demand` like a tool.
- `id` must equal `SOURCE_ID`. Never hardcode an LLM API key — use `apiKeyEnv`.
- `launch.order`: logger 10, system 20, tools 30, agents 40, interactive UI 50.
- **Secrets** (password / API key / token): never put the value in `plugin.json`. Declare it in a
  top-level `"secrets":[{ "key", "prompt" }]` array and read it at runtime via `SecretClient.resolve("KEY", event.sessionId())`
  (`//SOURCES ../../helpers/SecretClient.java`). Non-secret settings go in `"config"`. Full pattern: `refs/ref-secrets.md`.

---

## Critical Java rules

- String literals use double quotes `"` — **never** backticks.
- Declare `KernelEvent event = ...readValue(...)` **before** any `try {` so it is visible in `catch`.
- Each event already runs in its own virtual thread (`PluginBase`): slow work (HTTP, LLM, DB) can
  simply block inside `handle` — give every HTTP call a connect and a request timeout.
- One-time init on `plugin.ready` must be guarded with `AtomicBoolean.compareAndSet(false, true)`.
