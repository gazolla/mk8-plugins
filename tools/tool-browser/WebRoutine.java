// Part of tool-browser — included via //SOURCES in BrowserTool.java. No JBang header.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

/**
 * WebRoutine — web routines (tool-browser 2.1): a task done once on a site, kept as steps and done
 * again with no LLM.
 *
 *   tool.browser.routine {op, …}  save (a session's steps) · record (a window where the owner does it)
 *                                  · list · show · delete · try (into a session, stopping before a step
 *                                  that cannot be undone or where it breaks) · fix (a broken step, from
 *                                  an element of a session).
 *   tool.browser.replay {name, params}  the whole routine, the step that cannot be undone included;
 *                                  only the workflow engine runs it (allowedCallerTypes: system).
 *
 * A step names its element as a snapshot does (kind, name, nth), never by its place in the page's
 * code: a page that moved things around still works; one whose element is gone breaks the routine
 * at that step — it stops there and the owner is told. Values typed are the recorded ones unless
 * params names the field ({"CEP": "…"}). Passwords are never kept: a sign-in step types the vault's.
 * Every text the owner reads is in plugin.json → "web" → "messages".
 */
final class WebRoutine {

    private WebRoutine() {}

    static int recordMinutes = 15, maxSteps = 80;
    static Map<String, String> messages = Map.of();
    /** Sends the owner a note (owner.notify); tests replace it. */
    static volatile Consumer<String> notifier = text -> {};
    /** The recording window opens headless and this drives it (tests); null in production. */
    static volatile Consumer<Page> recordDriver;

    static void configure(JsonNode cfg) {
        recordMinutes = cfg.path("recordMinutes").asInt(recordMinutes);
        maxSteps = cfg.path("maxRoutineSteps").asInt(maxSteps);
        Map<String, String> m = new HashMap<>();
        cfg.path("messages").fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
        messages = Map.copyOf(m);
    }

    /** A configured message with its {placeholders} filled. */
    static String msg(String key, String... kv) {
        String t = messages.getOrDefault(key, key);
        for (int i = 0; i + 1 < kv.length; i += 2) t = t.replace("{" + kv[i] + "}", kv[i + 1]);
        return t;
    }

    // ── Kept routines (dataDir/routines/<name>.json; older versions beside it) ──

    static Path dir() { return WebSession.dataDir.resolve("routines"); }

    static String name(String n) {
        String s = n == null ? "" : n.strip().toLowerCase(Locale.ROOT);
        if (!s.matches("[a-z0-9][a-z0-9-]{0,59}")) throw new IllegalArgumentException("name: lowercase letters, digits and '-', e.g. 'pedido-pizza'");
        return s;
    }

    static ObjectNode load(String name) throws Exception {
        Path f = dir().resolve(name(name) + ".json");
        if (!Files.isRegularFile(f)) throw new IllegalArgumentException("no routine '" + name + "'" + (names().isEmpty() ? "" : "; routines: " + names()));
        return (ObjectNode) KernelEvent.MAPPER.readTree(f.toFile());
    }

    static List<String> names() {
        try (var l = Files.list(dir())) {
            return l.map(p -> p.getFileName().toString()).filter(n -> n.matches("[a-z0-9-]+\\.json")).map(n -> n.replaceFirst("\\.json$", "")).sorted().toList();
        } catch (Exception e) { return List.of(); }
    }

    /** Keeps a routine; one with that name already becomes <name>.v<version>.json (it can be put back). */
    static synchronized ObjectNode store(String name, String source, List<ObjectNode> steps) throws Exception {
        if (steps.isEmpty() || !"open".equals(steps.get(0).path("do").asText()))
            throw new IllegalArgumentException("a routine starts by opening a page: nothing to keep");
        if (steps.size() > maxSteps) throw new IllegalArgumentException("more than " + maxSteps + " steps: split the task");
        Files.createDirectories(dir());
        Path f = dir().resolve(name(name) + ".json");
        int version = 1;
        if (Files.isRegularFile(f)) {
            version = KernelEvent.MAPPER.readTree(f.toFile()).path("version").asInt(1);
            Files.copy(f, dir().resolve(name + ".v" + version + ".json"), StandardCopyOption.REPLACE_EXISTING);
            version++;
        }
        ObjectNode r = KernelEvent.MAPPER.createObjectNode()
                .put("name", name).put("site", WebSession.site(steps.get(0).path("url").asText()))
                .put("version", version).put("source", source).put("saved", LocalDateTime.now().withNano(0).toString());
        ArrayNode a = r.putArray("steps");
        steps.forEach(a::add);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, r.toPrettyString());
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        return r;
    }

    /** The routine as the owner reads it: one line per step, and the fields that may change. */
    static String describe(ObjectNode r) {
        StringBuilder b = new StringBuilder("Routine ").append(r.path("name").asText()).append(" (v").append(r.path("version").asInt())
                .append(", ").append(r.path("source").asText()).append(", ").append(r.path("site").asText()).append("):\n");
        Set<String> fields = new LinkedHashSet<>();
        int i = 0;
        for (JsonNode st : r.path("steps")) {
            i++;
            String what = st.path("do").asText(), name = st.path("target").path("name").asText();
            b.append(i).append(". ").append(switch (what) {
                case "open"   -> "open " + st.path("url").asText();
                case "back"   -> "go back";
                case "click"  -> "click \"" + name + "\"";
                case "type"   -> "type \"" + st.path("text").asText() + "\" in \"" + name + "\"" + (st.path("enter").asBoolean() ? " + Enter" : "");
                case "select" -> "choose \"" + st.path("value").asText() + "\" in \"" + name + "\"";
                case "upload" -> "send the file " + st.path("file").asText() + " in \"" + name + "\"";
                case "secret" -> "the vault's " + (st.path("part").asText().equals("PASS") ? "password" : "user") + " in \"" + name + "\"" + (st.path("enter").asBoolean() ? " + Enter" : "");
                case "commit" -> "⛔ " + (st.path("key").asText().isEmpty() ? "click \"" + name + "\"" : "Enter in \"" + name + "\"")
                        + " — cannot be undone: " + st.path("summary").asText();
                default       -> what;
            }).append('\n');
            if (what.equals("type") || what.equals("select")) fields.add(name);
        }
        if (!fields.isEmpty()) b.append("Fields that params may change: ").append(String.join(", ", fields)).append('\n');
        if (b.indexOf("⛔") >= 0) b.append("tool.browser.replay does every step, the ⛔ one too: it SENDS (ask the owner first). op:try stops before it.\n");
        return b.toString();
    }

    // ── tool.browser.routine ──────────────────────────────────────────────────

    /** Every op but record (which opens its own window): on the browser's thread. */
    static String routine(Browser browser, JsonNode in, Path root, String sessionId, Consumer<Path> show) throws Exception {
        String op = in.path("op").asText("");
        return switch (op) {
            case "save" -> {
                WebSession.Session s = WebSession.get(in.path("session").asText(""));
                List<ObjectNode> steps = new ArrayList<>(s.steps);
                s.pending.values().stream().reduce((a, b) -> b)                    // READY, not yet confirmed: the prepared step ends it
                        .ifPresent(p -> steps.add(p.step().deepCopy()));
                yield "saved.\n" + describe(store(in.path("name").asText(""), "session " + s.id, steps));
            }
            case "list" -> names().isEmpty() ? "No routine kept yet." : "Routines: " + String.join(", ", names());
            case "show" -> describe(load(in.path("name").asText("")));
            case "delete" -> {
                String n = name(in.path("name").asText(""));
                load(n);
                Files.delete(dir().resolve(n + ".json"));
                yield "deleted routine " + n + " (its older versions stay in " + dir().getFileName() + "/)";
            }
            case "try" -> run(browser, load(in.path("name").asText("")), in.path("params"), root, sessionId, false, show);
            case "fix" -> fix(in);
            default -> throw new IllegalArgumentException("op must be save, record, list, show, delete, try or fix");
        };
    }

    /** tool.browser.replay — every step, the one that cannot be undone included. */
    static String replay(Browser browser, JsonNode in, Path root, String sessionId, Consumer<Path> show) throws Exception {
        return run(browser, load(in.path("name").asText("")), in.path("params"), root, sessionId, true, show);
    }

    /** Thrown where a step cannot be done as kept: the routine stops there. */
    static final class Broken extends RuntimeException {
        final int step;
        Broken(int step, String why) { super(why); this.step = step; }
    }

    /**
     * Does the routine's steps in a new session. {@code all}: the replay — the steps that cannot be
     * undone too, the session closed after, the owner told when it breaks. Otherwise (try) it
     * stops before the first of them, or where it breaks, and the session stays open there.
     */
    static String run(Browser browser, ObjectNode r, JsonNode params, Path root, String sessionId, boolean all, Consumer<Path> show) throws Exception {
        String name = r.path("name").asText();
        List<JsonNode> steps = new ArrayList<>();
        r.path("steps").forEach(steps::add);
        Map<String, String> values = new LinkedHashMap<>();
        if (params != null && params.isObject()) params.fields().forEachRemaining(e -> values.put(WebSession.fold(e.getKey()), e.getValue().asText()));
        Set<String> fields = new HashSet<>();
        for (JsonNode st : steps) if (st.path("do").asText().matches("type|select")) fields.add(WebSession.fold(st.path("target").path("name").asText()));
        for (String k : values.keySet())
            if (!fields.contains(k)) throw new IllegalArgumentException("routine " + name + " has no field '" + k + "': " + describe(r).lines().reduce((a, b) -> b).orElse(""));

        WebSession.Session s = WebSession.openSession(browser, steps.get(0).path("url").asText(), root);
        int i = 1;
        try {
            for (; i < steps.size(); i++) {
                JsonNode st = steps.get(i);
                String what = st.path("do").asText();
                if (what.equals("commit") && !all)
                    return "STOPPED before step " + (i + 1) + " — it cannot be undone (" + st.path("summary").asText() + "); "
                            + "steps 1–" + i + " done. Only tool.browser.replay does it (a workflow, after the owner's yes).\n\n" + WebSession.snapshot(s);
                if (what.equals("back")) { s.page.goBack(new Page.GoBackOptions().setTimeout(WebSession.ms())); WebSession.settle(s.page); continue; }
                if (what.equals("open")) { s.page.navigate(st.path("url").asText(), new Page.NavigateOptions().setTimeout(WebSession.ms() * 2)); WebSession.settle(s.page); continue; }
                WebSession.snapshot(s);
                WebSession.El e = find(s, st.path("target"), i + 1);
                String field = WebSession.fold(e.name());
                try {
                    switch (what) {
                        case "click"  -> {
                            if (WebSession.commits(e)) throw new Broken(i + 1, "\"" + e.name() + "\" now looks like a step that cannot be undone");
                            WebSession.click(s, e);
                        }
                        case "type"   -> WebSession.type(s, e, values.getOrDefault(field, st.path("text").asText()), st.path("enter").asBoolean());
                        case "select" -> WebSession.select(s, e, values.getOrDefault(field, st.path("value").asText()));
                        case "upload" -> WebSession.upload(s, e, st.path("file").asText());
                        case "secret" -> WebSession.fillSecret(s, e, st.path("part").asText("PASS"), st.path("enter").asBoolean(), sessionId);
                        case "commit" -> {
                            String site = WebSession.requireAllowed(s, "do step " + (i + 1));
                            if (!samePage(s.page.url(), st.path("url").asText()))
                                throw new Broken(i + 1, "the step that cannot be undone was kept on " + st.path("url").asText() + ", the page is now " + s.page.url());
                            String summary = values.isEmpty() ? st.path("summary").asText()                 // what was kept, and the values that changed
                                    : st.path("summary").asText() + " — " + msg("routineValues", "values", params.toString());
                            WebSession.doCommit(s, e, WebSession.locator(s, e), st.path("key").asText(""), summary,
                                    site, "routine " + name + " v" + r.path("version").asInt(), show);
                        }
                        default -> throw new Broken(i + 1, "unknown step '" + what + "'");
                    }
                } catch (Broken b) { throw b; }
                catch (SecurityException | IllegalStateException | IllegalArgumentException | PlaywrightException x) {
                    throw new Broken(i + 1, x.getMessage() == null ? x.toString() : x.getMessage().lines().findFirst().orElse(""));
                }
            }
            String page = WebSession.snapshot(s);
            String done = "DONE: routine " + name + " (" + steps.size() + " steps)\n\n" + page;
            if (all) WebSession.close(s);
            return done;
        } catch (Broken b) {
            String shot = "";
            try { shot = WebSession.screenshot(s, false, all ? show : null); } catch (Exception ignored) {}
            if (all) {
                WebSession.close(s);
                notifier.accept(msg("routineBroken", "name", name, "step", String.valueOf(b.step), "reason", b.getMessage()));
                throw new IllegalStateException("routine " + name + " broke at step " + b.step + ": " + b.getMessage() + " (" + shot + ")");
            }
            return "BROKEN at step " + b.step + " of routine " + name + ": " + b.getMessage() + "\n" + shot
                    + "\nThe session " + s.id + " stays on that page: find the element now, do the step by hand (tool.browser.session), "
                    + "then tool.browser.routine {op:fix, name, step: " + b.step + ", session, ref} — and op:try again.\n\n" + WebSession.snapshot(s);
        }
    }

    /** The element a step names: same kind and name (case and accents aside), the nth of them. */
    static WebSession.El find(WebSession.Session s, JsonNode t, int step) {
        String kind = t.path("kind").asText(), name = WebSession.fold(t.path("name").asText());
        int nth = t.path("nth").asInt(0);
        if (name.isEmpty() && t.has("x") && t.has("y")) {                     // nothing named it: the point it was at
            WebSession.El e = WebSession.point(s, t.path("x").asDouble(), t.path("y").asDouble());
            if (!WebSession.kind(e).equals(kind)) throw new Broken(step, "at " + t.path("x").asInt() + "," + t.path("y").asInt() + " there is now a " + WebSession.kind(e) + ", not a " + kind);
            return e;
        }
        List<WebSession.El> same = s.elements.values().stream()
                .filter(e -> WebSession.kind(e).equals(kind) && WebSession.fold(e.name()).equals(name)).toList();
        if (same.isEmpty()) throw new Broken(step, "no " + kind + " \"" + t.path("name").asText() + "\" on " + s.page.url());
        return same.get(Math.min(nth, same.size() - 1));
    }

    /** Same site, same path (the query may differ: a search, a session id). */
    static boolean samePage(String a, String b) {
        try {
            var x = java.net.URI.create(a); var y = java.net.URI.create(b);
            return WebSession.site(x.getHost()).equals(WebSession.site(y.getHost()))
                    && Objects.equals(x.getPath().replaceFirst("/$", ""), y.getPath().replaceFirst("/$", ""));
        } catch (Exception e) { return false; }
    }

    /** tool.browser.routine {op: fix, name, step, session, ref} — the step now names that element (a new version). */
    static String fix(JsonNode in) throws Exception {
        ObjectNode r = load(in.path("name").asText(""));
        WebSession.Session s = WebSession.get(in.path("session").asText(""));
        WebSession.El e = WebSession.element(s, in);
        int n = in.path("step").asInt(0);
        List<ObjectNode> steps = new ArrayList<>();
        r.path("steps").forEach(x -> steps.add((ObjectNode) x.deepCopy()));
        if (n < 2 || n > steps.size()) throw new IllegalArgumentException("step: 2.." + steps.size());
        ObjectNode st = steps.get(n - 1);
        if (!st.has("target")) throw new IllegalArgumentException("step " + n + " names no element");
        String was = st.path("target").path("kind").asText();
        if (!WebSession.kind(e).equals(was)) throw new IllegalArgumentException(e.ref() + " is a " + WebSession.kind(e) + "; step " + n + " needs a " + was);
        if (st.path("do").asText().equals("commit") && !WebSession.commits(e))
            throw new IllegalArgumentException(e.ref() + " does not look like the step that cannot be undone that step " + n + " is");
        int nth = 0;
        for (WebSession.El o : s.elements.values()) {
            if (o.ref().equals(e.ref())) break;
            if (WebSession.kind(o).equals(WebSession.kind(e)) && WebSession.fold(o.name()).equals(WebSession.fold(e.name()))) nth++;
        }
        st.set("target", WebSession.target(e).put("nth", nth));
        if (st.path("do").asText().equals("commit")) st.put("url", s.page.url());
        ObjectNode saved = store(r.path("name").asText(), r.path("source").asText() + ", fixed step " + n, steps);
        return "fixed step " + n + " (v" + saved.path("version").asInt() + "; v" + (saved.path("version").asInt() - 1) + " kept)\n" + describe(saved);
    }

    // ── Recording: the owner does it in a window, the steps are kept ────────────

    /** The recorder, in every page of the window: each act of the owner, as a snapshot names its element. */
    static final String RECORD_JS = "(() => {\nif (window.__mk8rec) return; window.__mk8rec = true;\n" + WebSession.DESCRIBE_JS + """
            let pend = null;
            const send = (o) => { try { window.mk8Record(o); } catch (x) {} };
            const text = (e) => { const d = mk8Describe(e); return { el: d, text: d.password ? '' : String(e.value || e.innerText || '') }; };
            const flush = (enter) => { if (pend) { const t = text(pend); send({ do: 'type', el: t.el, text: t.text, enter: !!enter }); pend = null; } };
            const plain = (e) => e && e.matches && e.matches('input,textarea,[contenteditable=true]')
                && !['checkbox', 'radio', 'file', 'submit', 'button', 'reset', 'image'].includes((e.getAttribute('type') || '').toLowerCase());
            document.addEventListener('input', ev => { const e = ev.target; if (!plain(e)) return; if (pend && pend !== e) flush(false); pend = e; }, true);
            document.addEventListener('change', ev => {
              const e = ev.target;
              if (e.tagName === 'SELECT') { flush(false); send({ do: 'select', el: mk8Describe(e), value: e.value }); }
              else if ((e.getAttribute('type') || '').toLowerCase() === 'file') { flush(false); send({ do: 'upload', el: mk8Describe(e), file: e.files && e.files[0] ? e.files[0].name : '' }); }
            }, true);
            document.addEventListener('keydown', ev => { if (ev.key === 'Enter' && plain(ev.target)) { if (pend !== ev.target) { flush(false); pend = ev.target; } flush(true); } }, true);
            document.addEventListener('click', ev => {
              const e = mk8Target(ev.target);
              if (!e) return; const d = mk8Describe(e); if (d.editable) return;
              flush(false); send({ do: 'click', el: d });
            }, true);
            window.addEventListener('pagehide', () => flush(false), true);
            })()""";

    /**
     * tool.browser.routine {op: record, url, name} — a window on the Kiwi's computer where the owner
     * does the task; when it closes (or after recordMinutes) the steps become the routine. Answers
     * at once; the owner is told when it is kept.
     */
    static String record(String url, String name) throws Exception {
        String n = name(name);
        String site = WebSession.allowedSite(WebSession.host(url));
        if (site == null) throw new SecurityException("record only on an allowed site; " + WebSession.host(url) + " is not: tool.browser.sites {op:add} first");
        if (WebSession.fixture == null) Net.requirePublic(java.net.URI.create(url));
        synchronized (WebSession.class) {
            if (WebSession.windowOpen != null) throw new IllegalStateException("a window is already open for " + WebSession.windowOpen + ": wait until the owner closes it");
            WebSession.windowOpen = site;
        }
        WebSession.WINDOW.submit(() -> {
            List<ObjectNode> steps = Collections.synchronizedList(new ArrayList<>());
            try (Playwright pw = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")))) {
                Consumer<Page> driver = recordDriver;
                Browser b = Chromium.launch(pw, driver != null);
                Browser.NewContextOptions o = new Browser.NewContextOptions().setLocale("pt-BR").setViewportSize(1200, 860);
                if (Files.isRegularFile(WebSession.loginFile(site))) o.setStorageStatePath(WebSession.loginFile(site));
                BrowserContext ctx = b.newContext(o);
                WebSession.route(ctx);
                ctx.exposeBinding("mk8Record", (src, args) -> {
                    try { add(steps, KernelEvent.MAPPER.valueToTree(args[0]), src.page().url()); } catch (Exception ignored) {}
                    return null;
                });
                ctx.addInitScript(RECORD_JS);
                Page p = ctx.newPage();
                p.navigate(url, new Page.NavigateOptions().setTimeout(WebSession.ms() * 2));
                steps.add(KernelEvent.MAPPER.createObjectNode().put("do", "open").put("url", url));
                if (driver != null) driver.accept(p);
                long until = System.currentTimeMillis() + recordMinutes * 60_000L;
                while (System.currentTimeMillis() < until && b.isConnected() && !p.isClosed()) {
                    try { p.waitForClose(new Page.WaitForCloseOptions().setTimeout(2_000), () -> {}); }
                    catch (TimeoutError stillOpen) { /* the owner is still at it */ }
                }
                try { if (!p.isClosed()) p.evaluate("() => window.dispatchEvent(new Event('pagehide'))"); } catch (Exception ignored) {}
                try { ctx.close(); } catch (Exception ignored) {}
            } catch (Exception e) {
                BrowserTool.log("recording " + n + " failed: " + e.getMessage(), null);
            } finally {
                WebSession.windowOpen = null;
            }
            try {
                if (steps.size() < 2) { notifier.accept(msg("routineEmpty", "name", n)); return; }
                ObjectNode r = store(n, "recorded", List.copyOf(steps));
                notifier.accept(msg("routineRecorded", "name", n, "steps", String.valueOf(steps.size()), "version", String.valueOf(r.path("version").asInt())));
            } catch (Exception e) {
                BrowserTool.log("recording " + n + " not kept: " + e.getMessage(), null);
            }
        });
        return "A browser window opened on the Kiwi's computer at " + url + ". Ask the owner to do the task there, as always, and close the window "
                + "(it closes by itself after " + recordMinutes + " min). Every step becomes the routine '" + n + "'; the owner is told when it is kept "
                + "(then: tool.browser.routine {op:show, name: \"" + n + "\"}). A password typed there is never kept: the routine types the vault's.";
    }

    /** One act of the owner as a step: a password becomes the vault's; a click that signs in becomes Enter there. */
    static void add(List<ObjectNode> steps, JsonNode j, String url) {
        WebSession.El e = WebSession.el(j.path("el"));
        String what = j.path("do").asText();
        ObjectNode st = KernelEvent.MAPPER.createObjectNode().put("do", what).put("url", url);
        st.set("target", WebSession.target(e).put("nth", 0));
        switch (what) {
            case "type" -> {
                if (e.password()) { st.put("do", "secret").put("part", "PASS").put("enter", j.path("enter").asBoolean()); break; }
                boolean enter = j.path("enter").asBoolean();
                if (enter && e.formPost()) {                                    // Enter that sends a form: kept as the step that cannot be undone
                    steps.add(KernelEvent.MAPPER.createObjectNode().put("do", "type").put("url", url).put("text", j.path("text").asText()).put("enter", false)
                            .set("target", WebSession.target(e).put("nth", 0)));
                    st.put("do", "commit").put("key", "Enter").put("summary", msg("recordedStep", "element", e.name()));
                    break;
                }
                st.put("text", j.path("text").asText()).put("enter", enter);
            }
            case "select" -> st.put("value", j.path("value").asText());
            case "upload" -> st.put("file", j.path("file").asText());
            case "click" -> {
                if (!WebSession.commits(e)) break;
                ObjectNode last = steps.isEmpty() ? null : steps.get(steps.size() - 1);
                if (last != null && "secret".equals(last.path("do").asText()) && url.equals(last.path("url").asText())) {
                    last.put("enter", true);                                    // the sign-in's button: Enter in the password field instead
                    return;
                }
                st.put("do", "commit").put("key", "").put("summary", msg("recordedStep", "element", e.name()));
            }
            default -> { return; }
        }
        if (steps.size() < maxSteps) steps.add(st);
    }
}
