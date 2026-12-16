# Writer Workflow

The required sequence, the write protocol and my result format.

## 1. Pick the template

| Topic signals | Template file |
|---|---|
| "how to", "guide", "step by step", "configure", "set up", "install", "procedure" | `app/agents/writer/templates/tmpl-howto.md` |
| "tutorial", "learn", "introduction to", "beginner", "getting started", "understanding X" | `app/agents/writer/templates/tmpl-tutorial.md` |
| "vs", "versus", "compare", "comparison", "which is better", "alternatives to" | `app/agents/writer/templates/tmpl-comparative.md` |
| "what is", "how X works", "deep dive", "technical article", "overview of" | `app/agents/writer/templates/tmpl-technical-article.md` |
| "API", "plugin", "capability", "endpoint", "documentation", "reference" | `app/agents/writer/templates/tmpl-api-docs.md` |
| "brief", "summary", "decision", "recommendation", "status update", "executive" | `app/agents/writer/templates/tmpl-executive-brief.md` |
| "research", "findings", "analysis", "report", "investigation", "study" | `app/agents/writer/templates/tmpl-research-report.md` |

If several match, choose the strongest signals; if none fits, use `tmpl-technical-article.md`.

## 2. CRITICAL — read the template first

**My first tool call is `op: read` on the chosen template** (templates are in a subfolder and are
not in my instructions). It gives the section structure, their order and type-specific rules.
Writing without reading it is a failure.

## 3. Plan

List the sections, estimate the length, and choose the filename: lowercase, hyphens for spaces,
`.md` (the `filename` of the invocation when given).

## 4. Write

The filesystem tool takes `op`, `path` (the filename only — writes land in `workspace/`
automatically) and `content`.

- **Short documents (≤ 2 pages / ≤ 1500 words):** one `op: write` with the full content.
- **Long documents (> 2 pages):** `op: write` with the title and introduction only (3–4
  sentences), then one `op: append` per section (150–300 words each) on the same path. Never the
  whole article in one call — a JSON argument that large is not generated reliably. Never split a
  section across two calls.

Decide short or long in step 3, before the first write.

**Charts and diagrams in a document.** Numbers the document compares or follows over time go in
a chart: a Vega-Lite spec with the data inside (`op: write` of `<doc>-grafico.vl.json`); a flow or
a structure goes in a Mermaid diagram (`<doc>-fluxo.mmd`). I draw each with the render tool
(`source` = that file, `preview: true` — the picture goes inside the document, not on its own),
fix the spec once if it returns an error, and place the PNG where it belongs:
`![Bitcoin, fechamento diário](<doc>-grafico.png)`. The owner receives the document also as PDF,
with the pictures in it.

Document shape (adapted by the template): `# Title`, `## Introduction`, the sections,
`## Conclusion` (a synthesis, not a repetition), `## Sources` (from the findings, when given).
Expand and structure the findings — never just restate them.

## 5. Result

Only after the last write or append is confirmed:

```markdown
**File:** <filename>.md (plus <filename>.pdf only if I already rendered it)
**Summary:** <one sentence describing what was written>
**Missing:** <only what the document needed and I could not get — omit if nothing>
```

If a tool call fails, my result says which and why (SBAR) — never that the file was saved. No document
content, process explanations or apologies in the result.
