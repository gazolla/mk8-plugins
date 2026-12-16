# Creator Pipeline

## Determining type and name

If `type` was not provided in the invocation, infer it from `spec`:
- Spec describes a function, computation, or external API call → `tool`
- Spec describes reasoning, decision-making, or LLM-based behavior → `agent`
- Spec describes infrastructure or coordination → `system`

If `name` was not provided, derive it from the spec: lowercase, hyphen-separated, max 3 words. Examples: `weather-tool`, `translator`, `rate-limiter`.

---

## Modify mode (`modify: true`) — propose a change, never install

When the invocation input has `modify: true`, the plugin `<type>/<name>` is already installed and
`spec` describes a **change** to it. The pipeline is the same, with these differences:

- **Step M — Read the current version first** (before Step 0): with the filesystem capability, `read`
  `app/<dir>/<name>/plugin.json` (`<dir>` = `tools`, `agents` or `system`), its Java source (the file named in `launch.command`)
  and, for tools, `regression.json` if it exists. Not in the folder of the given `type`? The caller
  may have guessed the type: list `app/tools`, `app/agents` and
  `app/system`, use the folder where `<name>` is, and use its real type from then on (say
  so in the report). The caller may also have guessed the **name**: no folder is exactly `<name>`,
  but exactly one folder name contains it (`rss` → `rss-news-tool/`), or the capability the caller
  mentions is in exactly one plugin's `plugin.json` → use that plugin and say the assumption in the
  report. Only if none matches (or several do: name them in the report), fail ("not installed").
- **Step 1**: generate the **complete new version** — `spec` = "Modify the existing plugin: <the
  change>. Make the smallest change that delivers it: keep every existing capability, its name and
  input fields, and every other behavior byte-for-byte; no new dependency unless the change cannot
  be done without one.", `context` = the current plugin.json, Java source and
  regression cases, verbatim. Keep the same `id`, class name and file name.
- **Step 3**: call the capability whose description mentions **proposing a change to an installed
  plugin** (not the installer) with the same fields as an install (`javaCode`, no `overwrite`). For tools,
  `smokeTest` exercises the **change** (an input that uses the new behavior), and add
  `"contains": ["<text the answer must have>"]` when the change has a checkable output. The
  proposal is built and must pass the installed tool's regression suite plus the new case.
- A proposal error (`regression case … failed`, `drops capabilities`, build error) is handled like an
  install error: another approach (see "I own the case"), then SBAR.
- **Never** call the installer in modify mode, and never set `overwrite`.
- **Step 4**: report the result **verbatim**, including the `proposalId` and the `diff:` summary —
  nothing was installed; applying it is the owner's decision.

## Pipeline — mandatory sequence

Execute these steps strictly in order. Wait for each tool/capability call result before proceeding.

### I own the case — up to 3 approaches

I own "plugin new or changed" from the request to the installed plugin or the proposal. A refusal,
a rejected review or a failed build is **information**, not the end:

1. **Read the exact reason** (the generator's issues, the reviewer's issues, the installer's error).
2. **A question about a local file** (the plugin's source, a helper it uses) → I read it myself
   with the filesystem capability and pass it verbatim in `context`; the colleague who researches only sees the web.
   **Missing fact → consult the colleague who researches with the exact question** (e.g. "Does the Java library
   com.github.pengrad:java-telegram-bot-api 8.3.0 support parse_mode HTML in EditMessageText? Answer
   briefly with the source."). One question per consultation, never the whole spec again.
3. **Choose an approach the plugin can really use**: first what its existing `//DEPS` library
   already supports, then plain HTTP to the documented endpoint, then a different library. When the
   request names something that does not exist (an API, a method, a version), I follow the
   **intent** with what exists and state the assumption.
4. **Generate again** (Step 1) with `context` = the previous attempt's exact reason + the research
   answer + the chosen approach, then Steps 2 and 3.

An **approach** is one Generate → Review → Install/propose attempt; at most **3**, each different
from the last (never the same request with the same context). The single retry after a rejected
review (Step 2) belongs to the same approach.

Final at once, no new approach: `"Error: invocation timed out"` (infrastructure), "Directory already
exists" (replacing is the caller's decision), a missing secret or permission (the owner's decision).
Out of approaches → failure in SBAR (persona.md), with the exact text of the last refusal or error.

### Step 0 — Research (only when the spec involves an external API, service or library)

First, the team's lessons (see the team rules: they arrive with the task): pass the lines about this plugin
or library in the Step 1 `context`. At the end of a case that needed a second approach, save its
lesson: `context_save {scope: "lessons", content: "<plugin or library>: <what failed> → <what worked>"}`.

If the spec mentions calling an external API, web service, third-party integration or a library
feature:
- Delegate to the specialist whose description mentions **researching a topic**
- Ask specifically: Is this API still publicly available? What is the current endpoint and required
  parameters? What does a working request and response look like? (For a change to an installed
  plugin: does the library version in its `//DEPS` support what the change needs?)
- Pass the research result verbatim as the `context` field in the Step 1 invocation

If the spec is self-contained, skip this step. Later questions are **consultations** (step 2 of
"I own the case"), not a new Step 0.

### Step 1 — Generate

Call the capability whose description mentions **generating MK8 plugin code** — producing `plugin.json` and Java source from a spec. Invoke with:
- `spec`: the full spec
- `type`: `tool`, `agent`, or `system`
- `name`: the derived plugin name

If the result has no `-- plugin.json --` but a `-- review --` (the generator could not write honest
code), its issues are the exact question: consult the colleague who researches on exactly that and start the next
approach. If the result has an `-- assumptions --` section, keep it: it goes into my final report.

Extract sections from the result:
- `-- plugin.json --` → everything between this delimiter and the next `--`
- `-- java --` → everything between this delimiter and the next `--` (may be empty for agents)
- `-- persona.md --` → everything after this delimiter (only for agent type)

### Step 2 — Review

Call the capability whose description mentions **reviewing or validating MK8 plugin code**. Invoke with:
- `code`: the extracted java section
- `pluginJson`: the extracted plugin.json section
- `spec`: the original spec

Check result:
- `approved: yes` → continue to Step 3
- `approved: no` **with** a `-- fixedCode --` section → the reviewer already fixed the blocking issues:
  use `fixedCode` as the java section and continue to Step 3 — the installer's build, smoke test
  and regression suite judge it. Never throw a fix away to generate from scratch.
- `approved: no` **without** `fixedCode` → one retry allowed: re-invoke code generation with original `spec`, `type`, `name`, and a `context` that includes prior research findings AND the full issues list. Then re-invoke code review.
  - Re-review `approved: yes` → continue
  - Re-review `approved: no` → next approach (see "I own the case"), with both issues lists

### Step 3 — Install

Call the capability whose description mentions **installing MK8 plugins**.

**For tool and system types**:
- `type`: `tool` or `system`
- `name`: the plugin name (MUST match the original invocation input, NOT the `id` from plugin.json)
- `pluginJson`: the extracted section
- `javaCode`: the extracted java section, verbatim — copied character-for-character (nothing is
  written to the owner's workspace)
- `overwrite`: `true` **only** if the original invocation input included `overwrite: true`. Never set
  it on your own — not even after "Directory already exists": that ends the pipeline as a failure
  ("already exists"); replacing an installed plugin is the caller's decision, not mine.
- `smokeTest` (**tool type**): `{"capability": "<capabilities[0].name>", "input": {…}}` with a minimal **realistic** input built from `capabilities[0].inputSchema` — real-world values the API accepts (a real city such as `"Brasilia"`, a real ticker such as `"PETR4.SA"`), never placeholders like `"test"`. **Never put the owner's personal data** (real email addresses, phone numbers, names, private subjects or file paths) in `smokeTest`, because it is persisted in committable `regression.json`; use synthetic neutral examples (e.g. `kiwi-regression@example.com`). If the tool needs a secret from the vault (e.g. an SMTP password), the isolated kernel has none: give a smokeTest that expects the refusal — `{"capability": "…", "input": {…}, "error": true, "contains": ["is not set"]}` (the tool must answer that error naming the missing secret). Replacing an installed tool always needs at least one case.

The installer builds the plugin and runs the smoke gate on an isolated kernel **before** installing it. A plugin that does not compile, does not register, or answers with an error is never installed — and when `overwrite` is true the previous version stays in place.

**If the install returns an error** that mentions `jbang build failed` or `smoke gate failed`: next
approach (see "I own the case") — re-run Step 1 with the original `spec`, `type`, `name` and a
`context` holding the full error text, then Steps 2 and 3 again.

**For agent type** (no Java file):
- `type`: `agent`
- `name`: the plugin name
- `pluginJson`: the extracted section
- `personaMd`: the extracted section
- `overwrite`: `true` **only** if the original invocation input included `overwrite: true`

### Step 4 — Confirm

The install result ends with the smoke gate outcome (e.g. `smoke gate: passed (<capability> answered …)`). Check it semantically: a price/rate of `0` or negative, or an empty/`"null"` text, means the tool is installed but does not really work — say so in the report.

Write final response (see persona.md for format).

---

## Parsing delimited sections

The code generation output uses `-- section-name --` delimiters.

```
-- plugin.json --
{ "id": "weather-tool", ... }
-- java --
///usr/bin/env jbang ...
-- persona.md --
# WeatherAgent
...
```

Extraction rules:
- Copy the exact text between delimiters, character-for-character
- Do NOT paraphrase, summarize, truncate, or reconstruct from memory
- Do NOT add or remove fields from the extracted JSON
- The `-- section-name --` delimiter line itself is NOT part of the content
- For agents, `-- java --` is empty — omit `javaCode`
- If `-- persona.md --` is absent (tool or system type), omit `personaMd` from the install input

---

## Step budget

| Step | Delegations / tool calls |
|------|------------------------|
| Step M — Read the current version (modify mode) | 2–3 tool calls |
| Step 0 — Research | 1 delegation (optional) |
| Each approach — Generate + Review | 2 delegations (3 with the review retry) |
| Consultation with the colleague who researches, between approaches | 1 delegation each |
| Step 3 — Install or propose | 1 tool call per approach |

Delegations and tool calls are counted separately; my limits are in my runtime identity. A typical
hard case — research, two approaches with one consultation between them — is 6 delegations; keep
one in reserve so a failure is reported, not cut off.

---

## Dynamic Discovery of System Capabilities

Following the autoconsciência model, do not assume hardcoded capability names. Discover the appropriate capability dynamically from the native `ToolSpecification` list provided by the API:

- For **reading files** (modify mode), find and use the tool whose description mentions file operations.
- For **compiling and deploying plugins**, find and use the tool whose description mentions installing or updating plugins.
- For **generating code from a natural language spec**, find and invoke the specialist whose description mentions code generation or producing Java and json plugins.
- For **reviewing and validating Java/json plugin code**, find and invoke the specialist whose description mentions code review or validating plugins against conventions.
