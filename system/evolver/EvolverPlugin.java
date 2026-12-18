///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * EvolverPlugin — follows the changes the owner accepted to the Kiwi's own plugins, without an LLM.
 *
 * Every checkEverySeconds one round reads tool.plugin.proposals and, for each proposal:
 *   applied, not judged yet — the plugin's incidents since it was applied (system.triage.incidents,
 *       after graceMinutes; statuses in ignoreStatuses do not count):
 *         one that began after the change → a regression: tool.plugin.rollback (autoRollback) and a note;
 *         an older one still happening   → "persists": a note, nothing undone;
 *         none for observeHours          → tool.plugin.check (recheck): failing is a regression,
 *                                          passing (or no recheck) is "verified";
 *   proposed — reminded every remindAfterHours, at most maxReminders times; after expireAfterDays a
 *       last note and silence (the proposal stays valid: applying is the owner's decision).
 * Proposals applied before the evolver first ran are marked "before" and left alone. At most
 * maxNotesPerRound notes go out in one round; the rest wait for the next.
 *
 * It only uses capability contracts (no other plugin's files); every time limit and every text the
 * owner reads is configuration ("evolver" in plugin.json). Its verdicts live in data/evolver.json
 * (MK8_EVOLVER_FILE overrides). system.evolver.status answers how the changes are doing.
 */
public class EvolverPlugin {

    static final String SOURCE_ID = "evolver";

    /** Calls one capability and waits for its answer (KernelClient in production; tests stub it). */
    interface Invoker { KernelClient.Reply invoke(String capability, Object input, long timeoutMs) throws Exception; }

    public static class Followed {
        public String verdict = "watching", plugin = "", at = "", problem = "", lastReminder = "";
        public int reminders;
    }

    public static class State {
        public String since = "";                                           // when the evolver first ran
        public Map<String, Followed> proposals = new TreeMap<>();
    }

    /** Verdicts that end the following; watching (applied) and waiting / expired (proposed) do not. */
    static final Set<String> FINAL = Set.of("before", "verified", "rolled_back", "regressed", "persists", "failed");

    static volatile Invoker invoker = KernelClient::invoke;
    static volatile Consumer<String> notifier = text -> publish("owner.notify", Map.of("text", text, "icon", ""));
    static volatile Supplier<LocalDateTime> clock = LocalDateTime::now;   // the owner's local time
    static volatile ZoneId zone = ZoneId.systemDefault();                  // proposals carry UTC instants
    static volatile Path stateFile = stateFileDefault();
    static volatile OutputStream bus;
    static State state = new State();

    static long checkEverySeconds = 900, firstCheckSeconds = 180, observeHours = 24, graceMinutes = 10,
                checkTimeoutSeconds = 600, remindAfterHours = 24, expireAfterDays = 7;
    static int maxReminders = 2, maxNotesPerRound = 3;
    static boolean autoRollback = true, recheck = true;
    static Set<String> ignoreStatuses = Set.of("informado");
    static Map<String, String> messages = Map.of();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("evolver"));
        load();
        Log.rawInfo("[EVOLVER] Starting. " + state.proposals.size() + " proposal(s) followed, every " + checkEverySeconds
                + "s, observe " + observeHours + "h, autoRollback " + autoRollback + ", state " + stateFile);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, EvolverPlugin::handle, out -> {
            bus = out;
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())
                    .scheduleAtFixedRate(EvolverPlugin::roundSafe, firstCheckSeconds, checkEverySeconds, TimeUnit.SECONDS);
        });
    }

    static Path stateFileDefault() {
        String env = System.getenv("MK8_EVOLVER_FILE");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("data/evolver.json");
    }

    static void configure(JsonNode cfg) {
        checkEverySeconds   = Math.max(10, cfg.path("checkEverySeconds").asLong(checkEverySeconds));
        firstCheckSeconds   = Math.max(0, cfg.path("firstCheckSeconds").asLong(firstCheckSeconds));
        observeHours        = cfg.path("observeHours").asLong(observeHours);
        graceMinutes        = cfg.path("graceMinutes").asLong(graceMinutes);
        checkTimeoutSeconds = cfg.path("checkTimeoutSeconds").asLong(checkTimeoutSeconds);
        remindAfterHours    = cfg.path("remindAfterHours").asLong(remindAfterHours);
        expireAfterDays     = cfg.path("expireAfterDays").asLong(expireAfterDays);
        maxReminders        = cfg.path("maxReminders").asInt(maxReminders);
        maxNotesPerRound    = Math.max(1, cfg.path("maxNotesPerRound").asInt(maxNotesPerRound));
        autoRollback        = cfg.path("autoRollback").asBoolean(autoRollback);
        recheck             = cfg.path("recheck").asBoolean(recheck);
        if (cfg.has("ignoreStatuses")) {
            Set<String> s = new HashSet<>();
            cfg.get("ignoreStatuses").forEach(n -> s.add(n.asText()));
            ignoreStatuses = Set.copyOf(s);
        }
        Map<String, String> m = new LinkedHashMap<>();
        cfg.path("messages").fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
        messages = Map.copyOf(m);
    }

    // ── Bus ───────────────────────────────────────────────────────────────────

    static void handle(String json, OutputStream out) throws Exception {
        if (out != null) bus = out;
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!"capability.system.evolver.status".equals(ev.type())) return;
        JsonNode p = ev.payload() == null ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(ev.payload());
        String type = "capability.result";
        Object payload;
        try { payload = Map.of("result", status(p.path("input"))); }
        catch (IllegalArgumentException e) { payload = Map.of("reason", e.getMessage()); type = "capability.error"; }
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, ev.correlationId(), ev.sessionId()), out);
    }

    static synchronized Object status(JsonNode in) {
        String id = in.path("proposalId").asText("").strip();
        if (!id.isEmpty()) {
            Followed f = state.proposals.get(id);
            if (f == null) throw new IllegalArgumentException("the evolver does not follow " + id + " (system.evolver.status lists the ones it does)");
            return Map.of("id", id, "followed", f);
        }
        return Map.of("observeHours", observeHours, "autoRollback", autoRollback, "proposals", state.proposals);
    }

    // ── One round ─────────────────────────────────────────────────────────────

    static void roundSafe() {
        try { round(); } catch (Exception e) { Log.rawError("[EVOLVER] round failed: " + e.getMessage()); }
    }

    /** One round over every proposal; returns what it did (for logs and tests). */
    static synchronized List<String> round() throws Exception {
        List<String> did = new ArrayList<>();
        LocalDateTime now = clock.get();
        if (state.since.isBlank()) state.since = now.withNano(0).toString();
        KernelClient.Reply r = invoker.invoke("tool.plugin.proposals", Map.of(), 60_000);
        if (r == null || !r.ok()) { did.add("no proposals: " + reason(r)); return did; }
        int notes = 0;
        for (JsonNode p : result(r)) {
            if (notes >= maxNotesPerRound) { did.add("note limit: the rest wait for the next round"); break; }
            String id = p.path("id").asText(""), status = p.path("status").asText("");
            if (id.isBlank()) continue;
            Followed f = state.proposals.get(id);
            boolean judged = f != null && FINAL.contains(f.verdict);
            String note = switch (status) {
                case "applied"  -> judged ? null : judge(p, f == null ? follow(id, p) : f, now, did);
                case "proposed" -> remind(p, f == null ? follow(id, p) : f, now, did);
                default         -> f == null || judged ? null : verdict(f, status, "", now, did, id, null);  // the owner undid it
            };
            if (note != null) { notifier.accept(note); notes++; }
        }
        save();
        return did;
    }

    static Followed follow(String id, JsonNode p) {
        Followed f = new Followed();
        f.plugin = p.path("plugin").asText(p.path("name").asText(""));
        state.proposals.put(id, f);
        return f;
    }

    /** An applied proposal: a note when it has a verdict, null while it is still watched. */
    static String judge(JsonNode p, Followed f, LocalDateTime now, List<String> did) throws Exception {
        String id = p.path("id").asText();
        LocalDateTime applied = local(p.path("appliedAt").asText(""));
        if (applied == null) return null;
        if (applied.isBefore(LocalDateTime.parse(state.since))) return verdict(f, "before", "", now, did, id, null);
        LocalDateTime from = applied.plusMinutes(graceMinutes);
        if (now.isBefore(from)) return null;
        Set<String> names = names(p);
        String fresh = null, older = null;
        KernelClient.Reply r = invoker.invoke("system.triage.incidents", Map.of("since", from.withNano(0).toString()), 30_000);
        if (r == null || !r.ok()) { did.add(id + ": incidents unavailable (" + reason(r) + "), judged next round"); return null; }
        for (JsonNode i : result(r).path("incidents")) {
            if (!names.contains(sameName(i.path("source").asText(""))) || ignoreStatuses.contains(i.path("status").asText(""))) continue;
            String what = text("incident", Map.of("incident", i.path("id").asText(""), "title", i.path("title").asText("")));
            LocalDateTime opened = LocalDateTime.parse(i.path("opened").asText(now.toString()));
            if (!opened.isBefore(from)) { if (fresh == null) fresh = what; }
            else if (older == null) older = what;
        }
        if (fresh != null) return regression(id, f, fresh, now, did);
        if (older != null) return verdict(f, "persists", older, now, did, id, text("persists", vars(id, f, Map.of("problem", older))));
        if (now.isBefore(applied.plusHours(observeHours))) return null;
        if (recheck) {
            KernelClient.Reply c = invoker.invoke("tool.plugin.check", Map.of("id", f.plugin), checkTimeoutSeconds * 1000);
            if (c == null || !c.ok()) return regression(id, f, text("checkFailed", Map.of("reason", reason(c))), now, did);
        }
        return verdict(f, "verified", "", now, did, id,
                text("verified", vars(id, f, Map.of("hours", String.valueOf(Duration.between(applied, now).toHours())))));
    }

    static String regression(String id, Followed f, String problem, LocalDateTime now, List<String> did) throws Exception {
        if (!autoRollback) return verdict(f, "regressed", problem, now, did, id, text("regressed", vars(id, f, Map.of("problem", problem))));
        KernelClient.Reply r = invoker.invoke("tool.plugin.rollback", Map.of("proposalId", id), 300_000);
        if (r != null && r.ok()) return verdict(f, "rolled_back", problem, now, did, id, text("rolledBack", vars(id, f, Map.of("problem", problem))));
        return verdict(f, "regressed", problem, now, did, id,
                text("rollbackFailed", vars(id, f, Map.of("problem", problem, "reason", reason(r)))));
    }

    static String verdict(Followed f, String verdict, String problem, LocalDateTime now, List<String> did, String id, String note) {
        f.verdict = verdict; f.problem = problem; f.at = now.withNano(0).toString();
        did.add(id + ": " + verdict + (problem.isEmpty() ? "" : " — " + problem));
        Log.rawInfo("[EVOLVER] " + id + " " + verdict + (problem.isEmpty() ? "" : ": " + problem));
        return note;
    }

    /** A proposal waiting for the owner: reminded every remindAfterHours, then once more when it expires. */
    static String remind(JsonNode p, Followed f, LocalDateTime now, List<String> did) {
        String id = p.path("id").asText();
        LocalDateTime created = local(p.path("createdAt").asText(""));
        if (created == null || "expired".equals(f.verdict)) return null;
        f.verdict = "waiting";
        if (!now.isBefore(created.plusDays(expireAfterDays)))
            return verdict(f, "expired", "", now, did, id, text("expired", vars(id, f, Map.of("days", String.valueOf(expireAfterDays)))));
        if (f.reminders >= maxReminders || now.isBefore(created.plusHours(remindAfterHours * (f.reminders + 1)))) return null;
        f.reminders++;
        f.lastReminder = now.withNano(0).toString();
        did.add(id + ": reminder " + f.reminders);
        return text("remind", vars(id, f, Map.of("date", created.toLocalDate().toString())));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * The names a plugin's incidents may carry: its id, its folder name, its launch (log) name and
     * its capabilities (the kernel names an on-demand plugin that never came up by the capability asked).
     */
    static Set<String> names(JsonNode p) {
        Set<String> s = new HashSet<>();
        for (String f : List.of("plugin", "name", "logName")) if (!p.path(f).asText("").isBlank()) s.add(sameName(p.path(f).asText()));
        p.path("capabilities").forEach(c -> s.add(sameName(c.asText())));
        return s;
    }

    /** As system.triage.incidents compares them: lower-case, letters and digits only. */
    static String sameName(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    static LocalDateTime local(String instant) {
        if (instant == null || instant.isBlank()) return null;
        try { return LocalDateTime.ofInstant(Instant.parse(instant), zone); } catch (Exception e) { return null; }
    }

    static Map<String, String> vars(String id, Followed f, Map<String, String> more) {
        Map<String, String> v = new LinkedHashMap<>(more);
        v.put("id", id);
        v.put("plugin", f.plugin);
        return v;
    }

    /** A configured text with its {placeholders} filled; the key itself when the text is missing. */
    static String text(String key, Map<String, String> vars) {
        String t = messages.getOrDefault(key, key);
        for (var e : vars.entrySet()) t = t.replace("{" + e.getKey() + "}", e.getValue());
        return t;
    }

    static JsonNode result(KernelClient.Reply r) throws Exception { return KernelEvent.MAPPER.readTree(r.payload()).path("result"); }

    static String reason(KernelClient.Reply r) {
        if (r == null) return "no answer (timeout)";
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(r.payload());
            for (String f : List.of("reason", "error", "message")) if (!p.path(f).asText("").isBlank()) return p.path(f).asText();
            return r.payload().length() > 200 ? r.payload().substring(0, 200) : r.payload();
        } catch (Exception e) { return r.type(); }
    }

    static void load() throws Exception {
        if (Files.isRegularFile(stateFile)) state = KernelEvent.MAPPER.readValue(stateFile.toFile(), State.class);
    }

    static void save() throws Exception {
        Files.createDirectories(stateFile.toAbsolutePath().getParent());
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        Files.writeString(tmp, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(state));
        Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    static void publish(String type, Object payload) {
        OutputStream out = bus;
        if (out == null) return;
        try { PluginBase.publishSafe(KernelEvent.of(type, KernelEvent.MAPPER.writeValueAsString(payload), SOURCE_ID), out); }
        catch (Exception ignored) { }
    }
}
