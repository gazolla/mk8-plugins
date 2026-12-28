# Compute — exact answers from a small Java program

Language models are bad at arithmetic and at reading 5,000-row files. With this tool the agent
writes a short Java program, runs it, and reads back only what it prints. You get exact numbers
(percent change, averages, sums, money with `BigDecimal`, date math, statistics), and large data
stays in files instead of flooding the conversation. **No setup.** It needs **Java 26+** (the
program is a Java compact source).

| Capability | Input | Result |
|---|---|---|
| `tool.compute` | `code` (statements, or methods plus `void main()`), or `source` (a saved `.java` in the workspace); `inputs`: workspace files the program reads; `output`: a workspace file that receives everything printed (a `.json`: only the JSON; the answer says what was left out, or where it is broken) | What the program printed (the first 4,000 characters) |

```java
var rows = In.csv("vendas.csv");                       // one map per row; ',' or ';'
var total = rows.stream().map(r -> new BigDecimal(r.get("valor"))).reduce(BigDecimal.ZERO, BigDecimal::add);
IO.println("total=" + total + " rows=" + rows.size());
```

Inputs are read with `In.text`, `In.lines`, `In.json` (a Jackson `JsonNode`) and `In.csv`.
Libraries: Jackson, commons-csv and commons-math3 (statistics, regression).

## Safety

- **The gate.** Before anything runs, the code is checked. It may use computation (`java.lang`,
  `java.util`, `java.math`, `java.time`, `java.text`, the three libraries) and `In`. It may not
  name files, the network, processes, threads, reflection, native access, class loading, the
  environment or system properties. Code that does is refused before it runs.
- **The run.** A separate JVM limited to the `java.base` module, 256 MB of memory, 30 seconds,
  and an empty environment (so no secret leaks in). The inputs are *copied* into the run's own
  folder: the workspace itself is never handed over.
- **The gate is a text check, not an operating-system sandbox** (Java has no SecurityManager any more).
  It is a strong filter for agent-written code. It is not a jail for hostile code.
- Each run (code, inputs, output) is kept in `logs/compute/<id>` for 7 days, then deleted.

## Install

Ask Kiwi: *"install the tool-compute plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/tool-compute), checks its sha256, and the plugin installer runs its
`regression.json` on an isolated kernel before it goes live.

## Access

Optional and generic: a request the kernel stamped with a `principal` works in that principal's
areas (`helpers/Workspace.java`, `Workspace.locate`): a relative path is in her home area,
`<area>:path` in another of her areas (a space she shares); the primary's home is `workspace/`
itself, any other area `areas/<area>/`. A conversation of nobody the policy knows has no files.
No stamp: `workspace/`, exactly as before.

## Tests

`regression.json` runs on an isolated kernel when the plugin is installed. The plugin's source
lives in the [MK8 repository](https://github.com/gazolla/MK8) under `projects/Kiwi/tools/compute`.
