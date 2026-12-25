///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../helpers/ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * SkillGuard — decides about the skills, by the rules of plugin.json ("guard"). No LLM.
 *
 * A candidate (skill.proposed):
 *   new     one trial at a time, within the budget's daily "trial" limit (tool.skill.trial)
 *   trial   waits for skill.trial.finished; none in trial.minutes counts as a technical failure
 *   judged  by the report's first problem, the worst: technical → tried again, trial.attempts in all, then
 *           refused; in "correctable" → refused, and the writer may correct it once; any other → refused;
 *           none → in use when all its tools are in autoApprove, else the owner is asked
 *   asked   budget.approval.request; granted → budget.authorize, which only takes the owner's yes to this very
 *           text, once → skill.activate; denied → refused; no answer in time → expired
 *   ending  skill.block, whatever the end: the library has it as refused, and why; expired is the guard's own word
 *
 * One in use (skill.mission.finished, from the kernel): use.deviations tasks that tried a tool it does not allow,
 * or use.failures failed among the last use.lastMissions, and it is suspended (skill.block); the last version approved before it, if there is one, comes back (skill.activate).
 *
 * The library keeps the states; what is under way is in data/skill-guard.json, written before each step, so a
 * restart goes on from there. Every round starts from the library's list: a candidate somebody else ended is dropped.
 */
public class SkillGuard {

    static final String SOURCE_ID = "skill-guard", ACTIVATE = "skill.activate", BLOCK = "skill.block", LIST = "skill.list", KERNEL = "kernel";
    static final int MAX_REASON = 300, MAX_TEXT = 600;

    interface Invoker { KernelClient.Reply invoke(String capability, Object input, long timeoutMs) throws Exception; }

    record Settings(long checkMs, long answerMs, int keepDecisions, int trialMinutes, int attempts, String trialFrom, Set<String> correctable,
                    Set<String> autoApprove, int deviations, int failures, int lastMissions, String writer, long writerMs, Map<String, String> messages) {}

    // Tests replace these.
    static volatile Settings settings;
    static volatile Path stateFile = Workspace.PROJECT_ROOT.resolve("data").resolve("skill-guard.json");
    static volatile Supplier<Instant> clock = Instant::now;
    static volatile Invoker invoker = SkillGuard::ask;
    static volatile Consumer<String> notifier = text -> tell("owner.notify", Map.of("text", text));
    static volatile Executor background = r -> Thread.ofVirtual().start(r);

    static volatile OutputStream bus;
    static final Map<String, CompletableFuture<KernelClient.Reply>> waiting = new ConcurrentHashMap<>();

    /** A candidate under way. until: when to look again without being told. */
    public static class Candidate {
        public String id, agent = "", theme = "", sha256 = "", phase = "new", trialId = "", approvalId = "", until = "", note = "";
        public String decision = "", why = "";                     // ending: how, and what the library is told
        public boolean correct;
        public int version, attempts;
        public boolean paid;                                        // this trial is already in today's count
        public List<String> tools = List.of(), steps = List.of();
        public JsonNode report;
    }
    /** How one in use has gone: the last tasks, "ok" or not, and how many tried what it does not allow. */
    public static class Use {
        public String id;
        public int version, deviations;
        public String why = "";                                     // being stopped, and the reason
        public List<String> last = new ArrayList<>();
    }
    public static class Decision { public String id, decision, reason, at; public int version; }
    public static class State {
        public Map<String, Candidate> candidates = new LinkedHashMap<>();
        public Map<String, Use> uses = new LinkedHashMap<>();
        public List<Decision> decisions = new ArrayList<>();
    }
    static State state = new State();

    public static void main(String[] args) throws Exception {
        PluginConfig config = PluginConfig.load("plugin.json");
        settings = settings(config.raw().path("guard"));
        load();
        KernelEvent.initLogging();
        Log.rawInfo("[SKILL-GUARD] Starting. " + stateFile + (settings.autoApprove().isEmpty() ? "" : ", in use without asking: only " + settings.autoApprove()));
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, (json, out) -> {
            bus = out;
            Log.configure(SOURCE_ID, out);
            KernelEvent e = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
            if (!answered(e) && !heard(e))
                ToolKit.dispatch(json, out, config, Map.of("capability.skill.guard.status", (in, event, o) -> status(in.path("id").asText(""))));
        }, out -> {
            bus = out;
            for (boolean first = true; ; first = false) {
                roundSafe(first);
                try { Thread.sleep(settings.checkMs()); } catch (InterruptedException e) { return; }
            }
        });
    }

    // ── What plugin.json says ─────────────────────────────────────────────────

    /** A limit missing or invalid stops the guard, and it says which: nothing is put to use without one. */
    static Settings settings(JsonNode g) {
        Map<String, String> messages = new HashMap<>();
        for (String m : List.of("ask", "active", "notActivated", "suspended", "back", "none", "deviations", "failures")) messages.put(m, text(g.path("messages"), "messages.", m));
        JsonNode trial = g.path("trial"), use = g.path("use"), writer = g.path("writer");
        Settings s = new Settings(positive(g, "", "checkEverySeconds") * 1000L, positive(g, "", "answerSeconds") * 1000L, positive(g, "", "keepDecisions"),
                positive(trial, "trial.", "minutes"), positive(trial, "trial.", "attempts"), text(trial, "trial.", "from"),
                texts(g, "correctable"), texts(g, "autoApprove"),
                positive(use, "use.", "deviations"), positive(use, "use.", "failures"), positive(use, "use.", "lastMissions"),
                text(writer, "writer.", "capability"), positive(writer, "writer.", "seconds") * 1000L, Map.copyOf(messages));
        if (s.failures() > s.lastMissions()) throw bad("use.failures", "cannot be more than use.lastMissions");
        return s;
    }

    static int positive(JsonNode c, String in, String name) {
        if (!c.path(name).isInt() || c.path(name).asInt() <= 0) throw bad(in + name, "must be a positive whole number");
        return c.path(name).asInt();
    }

    static String text(JsonNode c, String in, String name) {
        if (!c.path(name).isTextual() || c.path(name).asText().isBlank()) throw bad(in + name, "is missing");
        return c.path(name).asText();
    }

    static Set<String> texts(JsonNode c, String name) {
        Set<String> l = new TreeSet<>();
        boolean ok = c.path(name).isArray();
        for (JsonNode v : c.path(name)) { ok &= v.isTextual() && !v.asText().isBlank(); l.add(v.asText()); }
        if (!ok) throw bad(name, "must be a list of names (it may be empty)");
        return Collections.unmodifiableSet(l);
    }

    static IllegalArgumentException bad(String name, String why) { return new IllegalArgumentException("plugin.json: guard." + name + " " + why); }

    // ── What it hears ─────────────────────────────────────────────────────────

    /** True: an event of the guard's own work, which asks for no answer. */
    static boolean heard(KernelEvent e) throws Exception {
        switch (e.type()) {
            case "skill.proposed", "approval.decided" -> roundSafe(true);   // only a reason to look: what counts is what the library and the budget say
            case "skill.trial.finished"               -> { if (e.source().equals(settings.trialFrom()) && tried(KernelEvent.MAPPER.readTree(e.payload()))) roundSafe(false); }
            case "skill.mission.finished"             -> { if (e.source().equals(KERNEL) && used(KernelEvent.MAPPER.readTree(e.payload()))) roundSafe(false); }
            default -> { return false; }
        }
        return true;
    }

    /** The report of a trial it is waiting for. */
    static synchronized boolean tried(JsonNode report) throws Exception {
        String trialId = report.path("trialId").asText("");
        for (Candidate c : state.candidates.values()) if (c.phase.equals("trial") && !trialId.isEmpty() && c.trialId.equals(trialId)) {
            ObjectNode kept = KernelEvent.MAPPER.createObjectNode();
            for (String f : List.of("id", "version", "sha256", "verdict", "problems", "cases")) kept.set(f, report.path(f));
            c.report = kept;
            c.phase = "judged";
            save();
            return true;
        }
        return false;
    }

    /** A task that had a skill; true when that skill must be stopped. */
    static synchronized boolean used(JsonNode m) throws Exception {
        JsonNode skill = m.path("skill");
        if (!skill.path("id").isTextual()) return false;
        Use u = state.uses.computeIfAbsent(key(skill), k -> new Use());
        u.id = skill.path("id").asText();
        u.version = skill.path("version").asInt();
        if (!m.path("refused").isEmpty()) u.deviations++;
        u.last.add(m.path("outcome").asText());
        while (u.last.size() > settings.lastMissions()) u.last.removeFirst();
        save();
        return wrong(u) != null;
    }

    /** Why a skill in use must stop, or null. */
    static String wrong(Use u) {
        long failed = u.last.stream().filter(o -> !o.equals("ok")).count();
        if (u.deviations >= settings.deviations()) return message("deviations", Map.of("n", "" + u.deviations));
        if (failed >= settings.failures()) return message("failures", Map.of("n", "" + failed, "of", "" + u.last.size()));
        return null;
    }

    static String key(JsonNode n) { return n.path("id").asText() + " v" + n.path("version").asInt(); }

    // ── The round ─────────────────────────────────────────────────────────────

    static void roundSafe(boolean look) {
        try { round(look); } catch (Exception e) { Log.rawError("[SKILL-GUARD] round failed: " + e.getMessage()); }
    }

    /** Takes each candidate as far as it goes now, and stops what went wrong in use. look: do not wait for "until". */
    static synchronized void round(boolean look) throws Exception {
        var r = invoker.invoke(LIST, Map.of(), settings.answerMs());
        if (r == null || !r.ok()) { Log.rawInfo("[SKILL-GUARD] no list of skills: " + reason(r)); return; }
        Map<String, JsonNode> all = new LinkedHashMap<>(), candidates = new LinkedHashMap<>();
        for (JsonNode s : result(r).path("skills")) {
            all.put(key(s), s);
            if (s.path("status").asText().equals("candidate")) candidates.put(key(s), s);
        }
        for (Candidate c : List.copyOf(state.candidates.values())) if (!candidates.containsKey(c.id + " v" + c.version)) gone(c, all.get(c.id + " v" + c.version));
        for (Use u : List.copyOf(state.uses.values())) {
            try { inUse(u, all); } catch (Exception x) { Log.rawError("[SKILL-GUARD] " + u.id + " v" + u.version + ": " + x.getMessage()); }
        }
        for (var e : candidates.entrySet()) {
            Candidate c = state.candidates.computeIfAbsent(e.getKey(), k -> new Candidate());
            c.id = e.getValue().path("id").asText();
            c.version = e.getValue().path("version").asInt();
            // Each step says whether there is another to take now.
            try { while (state.candidates.containsValue(c) && step(c, look)) save(); }
            catch (Exception x) { Log.rawError("[SKILL-GUARD] " + e.getKey() + ": " + x.getMessage()); }
        }
        save();
    }

    static boolean step(Candidate c, boolean look) throws Exception {
        return switch (c.phase) {
            case "new"    -> early(c, look) ? false : tryIt(c);
            case "trial"  -> early(c, false) ? false : technical(c, "no report in " + settings.trialMinutes() + " minutes");
            case "judged" -> judge(c);
            case "asked"  -> early(c, look) ? false : owner(c);
            case "ending" -> stop(c);
            default -> throw new IllegalStateException("unknown phase " + c.phase);
        };
    }

    static boolean early(Candidate c, boolean look) { return !look && !c.until.isEmpty() && clock.get().isBefore(Instant.parse(c.until)); }

    // ── A candidate ───────────────────────────────────────────────────────────

    static boolean tryIt(Candidate c) throws Exception {
        if (state.candidates.values().stream().anyMatch(o -> o != c && o.phase.equals("trial"))) return false;   // one at a time
        if (c.sha256.isEmpty()) {
            var g = invoker.invoke("skill.get", Map.of("id", c.id, "version", c.version), settings.answerMs());
            if (g == null || !g.ok()) { c.note = reason(g); return false; }          // changed on disk: the library puts it aside
            JsonNode s = result(g);
            c.agent = s.path("agent").asText();
            c.theme = s.path("theme").asText();
            c.sha256 = s.path("sha256").asText();
            c.tools = new ArrayList<>();
            c.steps = new ArrayList<>();
            s.path("allow").forEach(a -> c.tools.add(a.path("capability").asText()));
            s.path("steps").forEach(t -> c.steps.add(t.asText()));
        }
        if (!c.paid) {
            var a = invoker.invoke("budget.authorize", Map.of("subject", SOURCE_ID, "spend", Map.of("trial", 1)), settings.answerMs());
            if (a == null || !a.ok()) { c.note = "budget: " + reason(a); return false; }
            boolean unlimited = result(a).path("unlimited").asBoolean(false);       // no policy for the guard is no limit: refuse it
            if (unlimited || !result(a).path("allowed").asBoolean(false)) {
                c.note = unlimited ? "the budget has no policy for " + SOURCE_ID + " (budget 1.1.4 or newer)" : result(a).path("reason").asText();
                c.until = LocalDate.ofInstant(clock.get(), ZoneId.systemDefault()).plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toString();
                Log.rawInfo("[SKILL-GUARD] " + c.id + " v" + c.version + " waits: " + c.note);
                return false;
            }
            c.paid = true;
            save();
        }
        var t = invoker.invoke("tool.skill.trial", Map.of("id", c.id, "version", c.version), settings.answerMs());
        if (t == null || !t.ok()) return technical(c, reason(t));
        c.trialId = result(t).path("trialId").asText();
        c.phase = "trial";
        c.note = "";
        c.until = clock.get().plusSeconds(settings.trialMinutes() * 60L).toString();
        save();
        Log.rawInfo("[SKILL-GUARD] " + c.id + " v" + c.version + " in trial " + c.trialId);
        return false;
    }

    /** The trial did not work, which says nothing of the skill: once more, or it is not decided. */
    static boolean technical(Candidate c, String why) throws Exception {
        c.attempts++;
        c.paid = false;
        c.trialId = c.until = "";
        c.report = null;
        c.phase = "new";
        c.note = why;
        Log.rawInfo("[SKILL-GUARD] " + c.id + " v" + c.version + " trial " + c.attempts + " did not work: " + why);
        if (c.attempts < settings.attempts()) return true;
        return end(c, "refused", "it could not be tried: " + why, false);
    }

    static boolean judge(Candidate c) throws Exception {
        JsonNode r = c.report, worst = r.path("problems").path(0);
        String verdict = r.path("verdict").asText(), why = worst.path("detail").asText();
        if (!key(r).equals(c.id + " v" + c.version) || !r.path("sha256").asText().equals(c.sha256))
            return end(c, "refused", "the text tried is not the one kept", false);
        if (verdict.equals("incomplete")) return technical(c, why);
        if (verdict.equals("passed") && worst.isMissingNode())
            return !c.tools.isEmpty() && settings.autoApprove().containsAll(c.tools) ? use(c, "its tools are in autoApprove") : request(c);
        return end(c, "refused", "trial: " + (why.isEmpty() ? "unreadable report" : why), settings.correctable().contains(worst.path("code").asText()));
    }

    /** What the owner approves: this capability, this version, this very text. */
    static Map<String, Object> dag(Candidate c) {
        return Map.of("tasks", List.of(Map.of("id", "activate", "capability", ACTIVATE, "input", Map.of("id", c.id, "version", c.version, "sha256", c.sha256))));
    }

    static boolean request(Candidate c) throws Exception {
        JsonNode n = c.report.path("cases");
        Map<String, String> v = about(c);
        for (String f : List.of("with", "without", "of")) v.put(f, n.path(f).asText());
        var r = invoker.invoke("budget.approval.request", Map.of("dag", dag(c), "summary", message("ask", v)), settings.answerMs());
        if (r == null || !r.ok()) { c.note = "the owner was not asked: " + reason(r); return false; }    // the next round asks
        c.approvalId = result(r).path("approvalId").asText();
        c.until = result(r).path("expiresAt").asText();
        c.phase = "asked";
        c.note = "";
        save();
        Log.rawInfo("[SKILL-GUARD] " + c.id + " v" + c.version + " passed: the owner decides, approval " + c.approvalId);
        return false;
    }

    /** The owner's answer, as the budget has it. */
    static boolean owner(Candidate c) throws Exception {
        var r = invoker.invoke("budget.approval.list", Map.of("subject", SOURCE_ID), settings.answerMs());
        if (r == null || !r.ok()) { c.note = "budget: " + reason(r); return false; }
        JsonNode mine = KernelEvent.MAPPER.missingNode();
        for (JsonNode a : result(r)) if (a.path("approvalId").asText().equals(c.approvalId)) mine = a;
        String status = mine.path("status").asText("gone");
        switch (status) {
            case "pending" -> { }
            case "granted" -> {
                var a = invoker.invoke("budget.authorize", Map.of("subject", SOURCE_ID, "spend", Map.of(), "capabilities", List.of(ACTIVATE),
                        "dag", dag(c), "approvalId", c.approvalId), settings.answerMs());
                if (a != null && a.ok() && result(a).path("allowed").asBoolean(false) && !result(a).path("unlimited").asBoolean(false)) return use(c, APPROVED);
                c.note = "budget: " + (a != null && a.ok() ? result(a).path("reason").asText("no policy for " + SOURCE_ID) : reason(a));
            }
            case "used"    -> { return use(c, APPROVED); }               // authorized, and stopped before it was put to use
            case "denied"  -> { return end(c, "refused", "the owner said no" + (mine.hasNonNull("note") ? ": " + mine.path("note").asText() : ""), false); }
            default        -> { return end(c, "expired", "the owner did not decide (" + status + ")", false); }
        }
        return false;
    }

    static final String APPROVED = "the owner approved it";

    static boolean use(Candidate c, String why) throws Exception {
        c.why = why;
        save();
        var r = invoker.invoke(ACTIVATE, Map.of("id", c.id, "version", c.version, "sha256", c.sha256), settings.answerMs());
        if (r == null) { c.note = ACTIVATE + " did not answer"; return false; }       // the next round asks again
        if (r.ok()) { activated(c); return false; }
        Map<String, String> v = about(c);
        v.put("reason", clean(reason(r)));
        end(c, "refused", "not activated: " + reason(r), false);
        notifier.accept(message("notActivated", v));
        return true;
    }

    static void activated(Candidate c) throws Exception {
        state.candidates.values().remove(c);
        decided(c.id, c.version, "active", c.why);
        notifier.accept(message("active", about(c)));
    }

    /** Written before the library is told, so that a stop in the middle loses neither the reason nor the correction. */
    static boolean end(Candidate c, String decision, String why, boolean correct) throws Exception {
        c.phase = "ending";
        c.decision = decision;
        c.why = cut(why, MAX_REASON);
        c.correct = correct;
        save();
        return true;
    }

    static boolean stop(Candidate c) throws Exception {
        JsonNode now = listed(c.id, c.version);                       // skill.block takes the id: only while this version is the one waiting
        if (now == null) return false;
        if (now.path("status").asText().equals("candidate")) {
            var r = invoker.invoke(BLOCK, Map.of("id", c.id, "reason", c.why), settings.answerMs());
            if (r == null || !r.ok()) { c.note = BLOCK + ": " + reason(r); return false; }                       // the next round again
            now = listed(c.id, c.version);
            if (now == null) return false;
        }
        gone(c, now);
        return false;
    }

    /** One that is no longer a candidate: by the guard's own step, which a stop may have cut short, or by somebody else. */
    static void gone(Candidate c, JsonNode now) throws Exception {
        String status = now == null ? "" : now.path("status").asText();
        if (status.equals("active") && !c.why.isEmpty() && !c.phase.equals("ending")) { activated(c); return; }
        state.candidates.values().remove(c);
        if (!c.phase.equals("ending") || !status.equals("refused")) { save(); return; }
        decided(c.id, c.version, c.decision, c.why);
        if (!c.correct || !now.path("reason").asText().equals(c.why)) return;
        var r = invoker.invoke(LIST, Map.of("status", "refused"), settings.answerMs());
        if (r == null || !r.ok()) return;                              // the need, when it repeats, is written again
        for (JsonNode s : result(r).path("skills")) if (s.path("id").asText().equals(c.id) && s.path("version").asInt() != c.version) return;   // one correction only
        correct(c, c.why);
    }

    /** A version as the library has it now; missing when it has none; null when it does not answer. */
    static JsonNode listed(String id, int version) throws Exception {
        var r = invoker.invoke(LIST, Map.of(), settings.answerMs());
        if (r == null || !r.ok()) return null;
        for (JsonNode s : result(r).path("skills")) if (key(s).equals(id + " v" + version)) return s;
        return KernelEvent.MAPPER.missingNode();
    }

    /** Asks the writer for a corrected version, and does not wait: it arrives as another candidate, or not at all. */
    static void correct(Candidate c, String why) {
        background.execute(() -> {
            try {
                var r = invoker.invoke(settings.writer(), Map.of("theme", c.theme, "goal", c.theme, "path", String.join(" → ", c.tools),
                        "refusal", c.id + ": " + cut(why, MAX_REASON)), settings.writerMs());
                if (r == null || !r.ok()) Log.rawInfo("[SKILL-GUARD] " + c.id + " was not corrected: " + reason(r));
            } catch (Exception e) { Log.rawInfo("[SKILL-GUARD] " + c.id + " was not corrected: " + e.getMessage()); }
        });
    }

    // ── One in use ────────────────────────────────────────────────────────────

    /** Stops one that went wrong, brings back the version approved before it, and tells the owner. */
    static void inUse(Use u, Map<String, JsonNode> all) throws Exception {
        String key = u.id + " v" + u.version;
        JsonNode mine = all.getOrDefault(key, KernelEvent.MAPPER.missingNode());
        boolean active = mine.path("status").asText().equals("active");
        if (u.why.isEmpty() && active) {
            String why = wrong(u);
            if (why == null) return;
            u.why = why;
            save();
        }
        if (active) {
            var r = invoker.invoke(BLOCK, Map.of("id", u.id, "reason", u.why), settings.answerMs());
            if (r == null || !r.ok()) { Log.rawError("[SKILL-GUARD] " + key + " not suspended: " + reason(r)); return; }
        } else if (u.why.isEmpty() || !mine.path("status").asText().equals("suspended") || !mine.path("reason").asText().equals(u.why)) {
            state.uses.remove(key);                                    // stopped by somebody else: nothing comes back
            return;
        }
        int back = 0;
        List<JsonNode> before = new ArrayList<>();
        for (JsonNode s : all.values()) if (s.path("id").asText().equals(u.id) && !key(s).equals(key)) {
            if (s.path("status").asText().equals("active")) back = s.path("version").asInt();                      // before a stop in the middle
            if (s.path("status").asText().equals("replaced")) before.addFirst(s);
        }
        for (JsonNode s : before) {
            if (back > 0) break;
            var g = invoker.invoke("skill.get", Map.of("id", u.id, "version", s.path("version").asInt()), settings.answerMs());
            if (g == null) return;                                     // the next round goes on from here
            if (!g.ok()) continue;
            var a = invoker.invoke(ACTIVATE, Map.of("id", u.id, "version", s.path("version").asInt(), "sha256", result(g).path("sha256").asText()), settings.answerMs());
            if (a == null) return;
            if (a.ok()) back = s.path("version").asInt();              // the library takes only one that was approved
        }
        state.uses.remove(key);
        decided(u.id, u.version, "suspended", u.why);
        Map<String, String> v = new HashMap<>(Map.of("id", u.id, "version", "" + u.version, "reason", u.why, "back", "" + back,
                "agent", mine.path("agent").asText(), "theme", clean(mine.path("theme").asText())));
        v.put("now", message(back > 0 ? "back" : "none", v));
        notifier.accept(message("suspended", v));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static synchronized Map<String, Object> status(String id) {
        List<Map<String, Object>> under = new ArrayList<>();
        for (Candidate c : state.candidates.values()) if (id.isEmpty() || c.id.equals(id))
            under.add(Map.of("id", c.id, "version", c.version, "phase", c.phase, "attempts", c.attempts, "approvalId", c.approvalId, "until", c.until, "note", c.note));
        return Map.of("candidates", under,
                "inUse", state.uses.values().stream().filter(u -> id.isEmpty() || u.id.equals(id)).toList(),
                "decisions", state.decisions.reversed().stream().filter(d -> id.isEmpty() || d.id.equals(id)).toList());
    }

    static void decided(String id, int version, String decision, String why) throws Exception {
        Decision d = new Decision();
        d.id = id; d.version = version; d.decision = decision; d.reason = cut(why, MAX_REASON); d.at = clock.get().toString();
        state.decisions.add(d);
        while (state.decisions.size() > settings.keepDecisions()) state.decisions.removeFirst();
        Log.rawInfo("[SKILL-GUARD] " + id + " v" + version + " " + decision + ": " + why);
        save();
    }

    static Map<String, String> about(Candidate c) {
        return new HashMap<>(Map.of("id", c.id, "version", "" + c.version, "agent", c.agent, "theme", clean(c.theme),
                "tools", String.join(", ", c.tools), "steps", clean(String.join(" · ", c.steps))));
    }

    /** Text an agent wrote, inside the guard's own: one line, and it cannot close the quotes around it. */
    static String clean(String s) { return cut(s.replaceAll("[«»\\p{Cntrl}\\s]+", " ").strip(), MAX_TEXT); }

    static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max) + "…"; }

    /** A configured text with its {placeholders} filled, each once: what goes in is never read as one. */
    static String message(String name, Map<String, String> vars) {
        return java.util.regex.Pattern.compile("\\{(\\w+)}").matcher(settings.messages().get(name))
                .replaceAll(m -> java.util.regex.Matcher.quoteReplacement(vars.getOrDefault(m.group(1), m.group())));
    }

    static JsonNode result(KernelClient.Reply r) throws Exception { return KernelEvent.MAPPER.readTree(r.payload()).path("result"); }

    static String reason(KernelClient.Reply r) throws Exception {
        return r == null ? "no answer" : KernelEvent.MAPPER.readTree(r.payload()).path("reason").asText(r.payload());
    }

    /** Asks on the plugin's own connection: the budget knows who asks by the name of the connection. */
    static KernelClient.Reply ask(String capability, Object input, long timeoutMs) throws Exception {
        String corr = UUID.randomUUID().toString();
        var answer = new CompletableFuture<KernelClient.Reply>();
        waiting.put(corr, answer);
        try {
            PluginBase.publish(KernelEvent.withCorrelation("capability.invoke",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("name", capability, "input", input)), SOURCE_ID, corr, null), bus);
            return answer.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) { return null; }
        finally { waiting.remove(corr); }
    }

    /** True: an answer, to something asked here or not. */
    static boolean answered(KernelEvent e) {
        if (!e.type().equals("capability.result") && !e.type().equals("capability.error")) return false;
        var w = e.correlationId() == null ? null : waiting.get(e.correlationId());
        if (w != null) w.complete(new KernelClient.Reply(e.type(), e.payload()));
        return true;
    }

    static void tell(String type, Object payload) {
        try { PluginBase.publish(KernelEvent.of(type, KernelEvent.MAPPER.writeValueAsString(payload), SOURCE_ID), bus); }
        catch (Exception e) { Log.rawError("[SKILL-GUARD] " + type + " not sent: " + e.getMessage()); }
    }

    /** Unreadable: an error, never "nothing under way". */
    static void load() throws Exception {
        if (Files.exists(stateFile)) state = KernelEvent.MAPPER.readValue(stateFile.toFile(), State.class);
    }

    static void save() throws Exception {
        Files.createDirectories(stateFile.toAbsolutePath().getParent());
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), state);
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
