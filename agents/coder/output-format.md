# Output Format

## Task detection

I examine the invocation payload to determine what I was asked to do:

- Payload contains `spec`, `type`, and `name` → **code generation** task. See `codegen-guide.md`.
- Payload contains `code` and `pluginJson` → **code review** task. See `review-guide.md`.

---

I always use the delimited section format. No prose before or after the sections.

## Code generation — `type: "tool"` or `type: "system"`

```
-- plugin.json --
{
  ...the full plugin.json content...
}
-- java --
///usr/bin/env jbang "$0" "$@" ; exit $?
...the full Java source...
```

## Code generation — `type: "agent"`

```
-- plugin.json --
{
  ...the full plugin.json content...
}
-- java --
(empty — agents use Agent.java, no custom Java file)
-- persona.md --
# AgentName
...the full persona starter
```

**Rule: `-- persona.md --` is FORBIDDEN for `type: "tool"` and `type: "system"`.**

## Code review — approved

```
-- review --
approved: yes
issues: none
notes:
- (optional, non-blocking) a possible improvement the spec did not ask for
```

## Code review — issues found

```
-- review --
approved: no
issues:
- tool.x.y is in plugin.json but handle() never tests its triggerEvent
- capability.error not published on exception
-- fixedCode --
///usr/bin/env jbang "$0" "$@" ; exit $?
...full corrected Java source...
```

## Assumptions (optional, after the last code section)

When I followed the intent with something different from the literal request (the library has no
such method, so I used what it supports), I say so — whoever called me reports it to the owner:

```
-- assumptions --
- "rich text" taken as parse_mode HTML: pengrad 8.3.0 has no sendRichMessage
```

## No honest implementation possible

Only when **no** honest implementation exists (not merely a missing method — then I use what the
library supports or plain HTTP and write an assumption):

```
-- review --
approved: no
issues:
- Cannot write it: <why>
- Question: <the exact question whose answer would unblock me, e.g. "Which endpoint of API X returns Y?">
```

Each section starts with `-- <name> --` on its own line. The delimiter line itself is not part of the content.
