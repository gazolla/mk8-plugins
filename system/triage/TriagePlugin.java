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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * TriagePlugin — the first line for problems (no LLM). Every problem becomes a numbered incident
 * (#N) the owner can follow; the ones someone can try to fix go to the troubleshooter.
 *
 *   system.error {source, message}  — a problem nobody resolved (kernel). The runbook
 *                                     (runbook.json: pattern → action) is read first, against the
 *                                     message and, when a plugin stopped, the end of its log:
 *                                       owner  — only the owner can fix it: "⚠️ #N Precisa de você: …"
 *                                       wait   — transient (429, network, a locked file): counted;
 *                                                told once if it repeats waitRepeats times
 *                                       record — counted, nothing said
 *                                     No rule fits → the troubleshooter, as for a failed routine.
 *                                     With the triage alive (triage.alive), channels show its
 *                                     notes instead of the raw system.error.
 *   workflow.dag.error              — a routine run (or a DAG no agent owns) failed: opens an
 *                                     incident "🔧 #N …, estou cuidando", and hands it to the
 *                                     troubleshooter (agent.troubleshoot) — one at a time, budget
 *                                     gated, at most triesPerDay per incident — then closes it with
 *                                     its outcome: ✅ resolved · 💡 proposal · ⚠️ needs you.
 *
 * The same problem again (same signature: source + message without numbers/ids) counts on its open
 * incident instead of opening another (a storm is one incident). At most maxMessages notes per
 * incident besides its closing one; the owner's level (system.triage.level) filters them:
 * detalhado (everything, the troubleshooter's progress too) · normal · mínimo (only what needs them).
 * Incidents survive restarts (data/triage.json, MK8_TRIAGE_FILE) for keepDays.
 *
 * Capabilities: system.triage.incidents {id?, open?} · system.triage.level {level?} ·
 * system.logs.tail {source, lines?} (the end of a plugin's log, secrets and ids masked) ·
 * system.triage.restart {plugin} (the kernel's system.plugin.restart, at most once per plugin
 * every restartMinutes — for the troubleshooter) · system.health {} (plugins, incidents,
 * workflows, approvals, budget and security blocks, in one answer) · system.triage.learn {id,
 * action} (the owner teaches it: the same problem again is answered at once, or ignored) ·
 * system.triage.resolve {id, note?} (closes an incident shown resolved outside the triage's own run).
 *
 * A sweep every sweepMinutes (the first one firstSweepSeconds after it connects — the start-up
 * check) acts on what system.health finds: a plugin not alive with no incident → incident; a
 * workflow RUNNING for stuckMinutes → the troubleshooter; a pending approval expiring within
 * remindHours → reminded once; a daily budget used up → noted (detalhado); the same security
 * block blockedRepeats times in a day → told (never worked around).
 */
public class TriagePlugin {

    static final String SOURCE_ID = "triage";
    static final String ALIVE = "triage.alive";
    static final Set<String> LEVELS = Set.of("detalhado", "normal", "mínimo");

    /** Calls one capability and waits for its answer (KernelClient in production; tests stub it). */
    interface Invoker { KernelClient.Reply invoke(String capability, Object input, long timeoutMs) throws Exception; }

    static volatile Invoker invoker = KernelClient::invoke;
    static volatile Supplier<LocalDateTime> clock = LocalDateTime::now;
    static volatile OutputStream bus;
    static volatile Path stateFile = stateFileDefault();
    static volatile String solver = "agent.troubleshoot", subject = "troubleshooter";
    static volatile long solverTimeoutMs = 900_000;
    static volatile int maxMessages = 4, triesPerDay = 2, keepDays = 7, aliveSeconds = 60, waitRepeats = 3, restartMinutes = 10;
    static volatile Path logsDir = logsDirDefault();
    static volatile List<Rule> rules = List.of();
    static volatile int sweepMinutes = 15, firstSweepSeconds = 120, stuckMinutes = 60, remindHours = 12, blockedRepeats = 3;
    static final Map<String, LocalDateTime> restarted = new HashMap<>();
    static final Map<String, LocalDateTime> running = new HashMap<>();       // workflowId → first seen RUNNING
    static final Pattern BLOCKED = Pattern.compile("^\\[(\\d{4}-\\d\\d-\\d\\d)[^\\]]*\\].*\\[SECURITY\\] Blocked (\\S+) from=(\\S+): (.+)$");
    static final Pattern PLUGIN_STOPPED = Pattern.compile("is down|stopped unexpectedly|did not start within");
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,80}");

    /** A runbook rule: when match is found, do action; say is the text, $1 = the first group found. */
    record Rule(String id, Pattern match, String action, String say) {
        String text(Matcher m) {
            String g = "";
            for (int k = 1; k <= m.groupCount() && g.isEmpty(); k++) if (m.group(k) != null) g = m.group(k);
            return say.replace("$1", g);
        }
    }
    static final BlockingQueue<Integer> queue = new LinkedBlockingQueue<>();
    static State state;

    /** One incident; public fields so it is stored as JSON as it is. */
    public static class Incident {
        public int id;
        public String signature, source, title, kind, status, opened, updated, error = "", outcome = "", answer = "";
        public String rule = "";                                            // the runbook rule that answered it, if any
        public String seen = "";                                            // when it last happened (updated: any step)
        public int count = 1, messages = 0;
        public Map<String, Integer> tries = new TreeMap<>();               // day → tries that day
        public List<String> steps = new ArrayList<>();                      // "HH:MM text"
        @JsonIgnore public boolean open() { return !Set.of("resolvido", "precisa de você", "proposta", "informado").contains(status); }
    }

    /** A rule the owner taught (system.triage.learn): this signature → tell them say, or stay quiet. */
    public static class Learned {
        public String signature, action, say, from;
    }

    public static class State {
        public int next = 1;
        public String level = "normal";
        public List<Incident> incidents = new ArrayList<>();
        public List<Learned> learned = new ArrayList<>();
        public Set<String> reminded = new TreeSet<>();                      // approvals already reminded
    }

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("triage"));
        rules = runbook(KernelEvent.MAPPER.readTree(Path.of("runbook.json").toFile()));
        load();
        Log.rawInfo("[TRIAGE] Starting. " + state.incidents.size() + " incident(s), level " + state.level + ", "
                + rules.size() + " runbook rule(s), state " + stateFile + ", logs " + logsDir);
        Thread.ofVirtual().start(TriagePlugin::work);
        LocalDateTime started = clock.get();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, TriagePlugin::handle, out -> {
            bus = out;
            catchUp(started.minusMinutes(10), clock.get());       // the kernel repeats an error after 10 min
            var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
            timer.scheduleWithFixedDelay(() -> publish(ALIVE, Map.of("seconds", aliveSeconds)), 0, aliveSeconds, TimeUnit.SECONDS);
            timer.scheduleWithFixedDelay(TriagePlugin::sweepSafe, firstSweepSeconds, sweepMinutes * 60L, TimeUnit.SECONDS);
        });
    }

    static Path stateFileDefault() {
        String env = System.getenv("MK8_TRIAGE_FILE");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("data/triage.json");
    }

    static Path logsDirDefault() {
        String env = System.getenv("MK8_LOGS_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("logs");
    }

    static List<Rule> runbook(JsonNode book) {
        List<Rule> list = new ArrayList<>();
        for (JsonNode r : book.path("rules"))
            list.add(new Rule(r.path("id").asText(), Pattern.compile(r.path("match").asText(), Pattern.CASE_INSENSITIVE),
                    r.path("action").asText("record"), r.path("say").asText("")));
        return List.copyOf(list);
    }

    static void configure(JsonNode cfg) {
        maxMessages  = cfg.path("maxMessages").asInt(maxMessages);
        triesPerDay  = cfg.path("triesPerDay").asInt(triesPerDay);
        keepDays     = cfg.path("keepDays").asInt(keepDays);
        aliveSeconds = Math.max(5, cfg.path("aliveSeconds").asInt(aliveSeconds));
        waitRepeats  = cfg.path("waitRepeats").asInt(waitRepeats);
        restartMinutes = cfg.path("restartMinutes").asInt(restartMinutes);
        JsonNode h = cfg.path("health");
        sweepMinutes      = Math.max(1, h.path("sweepMinutes").asInt(sweepMinutes));
        firstSweepSeconds = h.path("firstSweepSeconds").asInt(firstSweepSeconds);
        stuckMinutes      = h.path("stuckMinutes").asInt(stuckMinutes);
        remindHours       = h.path("remindHours").asInt(remindHours);
        blockedRepeats    = h.path("blockedRepeats").asInt(blockedRepeats);
        JsonNode s = cfg.path("solver");
        if (s.has("capability"))     solver = s.get("capability").asText();
        if (s.has("subject"))        subject = s.get("subject").asText();
        if (s.has("timeoutSeconds")) solverTimeoutMs = s.get("timeoutSeconds").asLong() * 1000;
    }

    // ── Bus → incidents ───────────────────────────────────────────────────────

    static void handle(String json, OutputStream out) throws Exception {
        if (out != null) bus = out;
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        JsonNode p = ev.payload() == null ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(ev.payload());
        switch (ev.type()) {
            case "system.error"       -> systemError(p.path("source").asText("?"), p.path("message").asText(""));
            case "workflow.dag.error" -> workflowError(p);
            case "capability.system.triage.incidents" -> reply(ev, () -> incidents(input(p)), out);
            case "capability.system.triage.level"     -> reply(ev, () -> level(input(p)), out);
            case "capability.system.logs.tail"        -> reply(ev, () -> logsTail(input(p)), out);
            case "capability.system.triage.learn"     -> reply(ev, () -> learn(input(p)), out);
            case "capability.system.triage.resolve"   -> reply(ev, () -> resolve(input(p), ev.source()), out);
            case "capability.system.health"           -> Thread.ofVirtual().start(() -> {
                try { reply(ev, TriagePlugin::health, out); } catch (Exception e) { Log.rawInfo("[TRIAGE] health reply failed: " + e.getMessage()); }
            });
            case "capability.system.triage.restart"   -> Thread.ofVirtual().start(() -> {
                try { reply(ev, () -> restart(input(p)), out); } catch (Exception e) { Log.rawInfo("[TRIAGE] restart reply failed: " + e.getMessage()); }
            });
            default -> { }
        }
    }

    /** A problem the kernel reported as unresolved. Routine failures arrive richer as workflow.dag.error. */
    static synchronized void systemError(String source, String message) throws Exception {
        if (message.isBlank() || source.equalsIgnoreCase(SOURCE_ID)) return;    // its own: the channel shows it raw
        if (source.equalsIgnoreCase("workflow") && message.startsWith("routine ")) {
            String routine = message.substring(8).split("\\s+", 2)[0];
            if (message.contains(" suspended")) {
                Incident i = openBySource("rotina " + routine);
                if (i != null) { step(i, "suspensa após falhas seguidas"); say(i, "progress", "⏸️ #" + i.id + " A rotina " + routine + " foi suspensa (falhas seguidas)."); save(); }
            }
            return;                                                              // the failure itself: workflowError
        }
        String tail = PLUGIN_STOPPED.matcher(message).find() ? String.join("\n", tail(source, 30)) : "";
        String text = mask(message) + (tail.isEmpty() ? "" : "\n" + tail);
        Matcher m = null;
        Rule rule = null;
        Learned taught = taught(source, message);
        if (taught != null) {
            rule = new Rule("aprendido do " + taught.from, Pattern.compile("^"), "avisar".equals(taught.action) ? "owner" : "record", taught.say);
            (m = rule.match().matcher(text)).find();
        }
        else for (Rule r : rules) if ((m = r.match().matcher(text)).find()) { rule = r; break; }
        Incident i = incident("aviso", source, message, source + ": " + mask(message));
        i.error = abbreviate(text, 3000);
        if (rule != null) i.rule = rule.id();
        switch (rule == null ? "solve" : rule.action()) {
            case "owner" -> {
                if (!"precisa de você".equals(i.status)) {                       // new, or back after it was fixed
                    i.status = "precisa de você"; i.outcome = "needs_owner";
                    String say = rule.text(m);
                    i.answer = say;
                    step(i, "runbook " + rule.id() + ": " + abbreviate(say, 160));
                    say(i, "owner", "⚠️ #" + i.id + " Precisa de você: " + say + " (" + source + ")");
                }
            }
            case "wait" -> {
                if (i.count == 1) { i.status = "informado"; step(i, "runbook " + rule.id() + ": passageiro; aviso se repetir"); }
                if (i.count == waitRepeats) {
                    step(i, "repetiu " + i.count + " vezes");
                    say(i, "notice", "⚠️ #" + i.id + " " + source + ": " + rule.text(m) + " (repetiu " + i.count + " vezes hoje)");
                }
            }
            case "record" -> { if (i.count == 1) { i.status = "informado"; step(i, "runbook " + rule.id() + ": só registrado"); } }
            default -> enqueue(i, "🔧 #" + i.id + " " + source + ": " + abbreviate(mask(message), 200) + ". Estou cuidando.");
        }
        save();
    }

    static final Pattern ERROR_LINE = Pattern.compile("^\\[(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)[.\\d]*\\] \\[ERROR\\] \\[([^\\]]+)\\] (.+)$");

    /**
     * The errors logged while the triage was not yet connected (at boot plugins start together,
     * and the kernel reports the same error only once in a while): read back from system.log.
     * One already counted at or after its time (a restart of the triage) is skipped.
     */
    static void catchUp(LocalDateTime from, LocalDateTime to) {
        int n = 0;
        LocalDateTime boot = null;
        for (String line : lastLines(logsDir.resolve("system.log"))) {
            Matcher b = BOOT_LINE.matcher(line);
            if (b.matches()) {
                LocalDateTime t = LocalDateTime.parse(b.group(1).replace(' ', 'T'));
                if (!t.isBefore(from) && t.isBefore(to)) boot = t;
                continue;
            }
            Matcher m = ERROR_LINE.matcher(line);
            if (!m.matches()) continue;
            LocalDateTime t = LocalDateTime.parse(m.group(1).replace(' ', 'T'));
            if (t.isBefore(from) || !t.isBefore(to) || counted(m.group(2), m.group(3), t)) continue;
            try { systemError(m.group(2), m.group(3)); n++; } catch (Exception e) { Log.rawInfo("[TRIAGE] catch-up: " + e.getMessage()); }
        }
        if (n > 0) Log.rawInfo("[TRIAGE] caught up " + n + " error(s) logged before it connected");
        if (boot != null) bootFixed(boot);
    }

    /** A start-up problem (source boot) of an earlier start that this start did not log again is gone. */
    static synchronized void bootFixed(LocalDateTime boot) {
        for (Incident i : state.incidents)
            if ("boot".equals(i.source) && "precisa de você".equals(i.status) && LocalDateTime.parse(i.updated).isBefore(boot.withNano(0))) {
                i.status = "resolvido"; i.outcome = "resolved";
                step(i, "resolvido: não apareceu na partida de " + boot.toLocalTime().withNano(0));
                say(i, "closed", "✅ #" + i.id + " Resolvido: " + i.title.replaceFirst("^boot: ", "") + " — não aparece mais nesta partida.");
            }
        save();
    }

    static final Pattern BOOT_LINE = Pattern.compile("^\\[(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)[.\\d]*\\] \\[INFO\\] \\[boot\\] \\S+ starting$");

    static synchronized boolean counted(String source, String message, LocalDateTime at) {
        String sig = signature(source, message);
        return state.incidents.stream().anyMatch(i -> i.signature.equals(sig) && !LocalDateTime.parse(i.updated).isBefore(at.withNano(0)));
    }

    /** A routine run, or a DAG no agent will hear about, failed. */
    static synchronized void workflowError(JsonNode p) throws Exception {
        String routine = p.path("routine").asText("");
        if (routine.isEmpty() && !p.path("originAgent").asText("").isEmpty()) return;   // its agent handles it
        String source = routine.isEmpty() ? "workflow " + p.path("workflowId").asText("?") : "rotina " + routine;
        String errors = mask(p.path("errors").isObject() && !p.path("errors").isEmpty() ? p.path("errors").toString() : p.path("summary").asText(""));
        Incident i = incident("falha", source, errors, (routine.isEmpty() ? "O workflow " : "A rotina ") + label(source) + " falhou");
        i.error = errors;
        enqueue(i, "🔧 #" + i.id + " " + i.title + ": " + abbreviate(errors, 200) + ". Estou cuidando.");
        save();
    }

    /**
     * Hands an incident to the troubleshooter — unless it is already on it, or today's tries are
     * spent (then the owner is told once, and later repetitions only count).
     */
    static void enqueue(Incident i, String opening) {
        if (Set.of("tentando", "na fila").contains(i.status)) return;                     // already on it
        String day = clock.get().toLocalDate().toString();
        if (i.tries.getOrDefault(day, 0) >= triesPerDay) {
            if ("precisa de você".equals(i.status)) return;                               // told already
            i.status = "precisa de você";
            step(i, "falhou de novo; tentativas de hoje esgotadas");
            say(i, "owner", "⚠️ #" + i.id + " " + i.title + " de novo. Já tentei " + triesPerDay + " vezes hoje; pergunte \"como está o #" + i.id + "?\".");
            return;
        }
        if (i.count == 1 || !i.open()) say(i, "open", opening);
        i.status = "na fila";
        queue.add(i.id);
    }

    // ── The troubleshooter, one incident at a time ────────────────────────────

    static void work() {
        while (true) {
            try { solve(queue.take()); }
            catch (InterruptedException e) { return; }
            catch (Exception e) { Log.rawInfo("[TRIAGE] solve failed: " + e.getMessage()); }
        }
    }

    static void solve(int id) throws Exception {
        Incident i;
        synchronized (TriagePlugin.class) {
            i = find(id);
            if (i == null || !"na fila".equals(i.status)) return;
            String day = clock.get().toLocalDate().toString();
            i.tries.merge(day, 1, Integer::sum);
            i.status = "tentando";
            step(i, "com o troubleshooter");
            save();
        }
        var auth = invoker.invoke("budget.authorize", Map.of("subject", subject, "spend", Map.of("incident", 1)), 30_000);
        if (auth == null || !auth.ok() || !result(auth).path("allowed").asBoolean(false)) {
            close(i, "needs_owner", "o limite diário do troubleshooter acabou (" + reason(auth) + "); amanhã ele tenta de novo se repetir.");
            return;
        }
        Map<String, Object> in = new LinkedHashMap<>();
        boolean failure = "falha".equals(i.kind);
        in.put("kind", failure ? "failure" : "incident");
        in.put("goal", failure ? i.title.replace(" falhou", "") + " deve rodar sem erro" : i.source + " deve funcionar sem erro");
        in.put("tried", i.source.startsWith("rotina ") ? "routine " + label(i.source) + " (see system.workflow.routine.list)"
                : failure ? i.source : "nothing yet (the system reported it; see system.logs.tail for " + i.source + ")");
        in.put("error", i.error);
        in.put("source", i.source);
        in.put("incident", "#" + i.id);
        in.put("progress", "detalhado".equals(state.level));
        var r = invoker.invoke(solver, in, solverTimeoutMs);
        if (r == null) { close(i, "needs_owner", "o troubleshooter não respondeu a tempo."); return; }
        if (!r.ok()) { close(i, "needs_owner", "o troubleshooter falhou: " + reason(r)); return; }
        String text = result(r).asText("").strip();
        String first = text.lines().findFirst().orElse("");
        String outcome = first.startsWith("OUTCOME:") ? first.substring(8).strip() : "needs_owner";
        String body = first.startsWith("OUTCOME:") ? text.substring(first.length()).strip() : text;
        close(i, outcome, body.isEmpty() ? "(sem detalhes)" : body);
    }

    static synchronized void close(Incident i, String outcome, String text) throws Exception {
        i.outcome = outcome;
        i.answer = text;
        if ("aviso".equals(i.kind) && !"resolved".equals(outcome))
            text += " (Para eu responder direto da próxima vez, diga \"aprenda o #" + i.id + "\".)";
        switch (outcome) {
            case "resolved" -> { i.status = "resolvido";       say(i, "closed", "✅ #" + i.id + " Resolvido: " + text); }
            case "proposal" -> { i.status = "proposta";        say(i, "owner",  "💡 #" + i.id + " Proposta: " + text); }
            default         -> { i.status = "precisa de você"; say(i, "owner",  "⚠️ #" + i.id + " Precisa de você: " + text); }
        }
        step(i, i.status + ": " + abbreviate(text, 160));
        save();
    }

    // ── Incidents ─────────────────────────────────────────────────────────────

    /**
     * The incident with this signature — open, or closed within the last day (the same problem
     * again reopens it, so its tries per day still count) — counted once more; or a new one.
     */
    static Incident incident(String kind, String source, String message, String title) {
        return incident(kind, source, message, title, signature(source, message));
    }

    /** With its own signature, for problems told apart by an id (a workflow, an approval). */
    static Incident incident(String kind, String source, String message, String title, String sig) {
        for (Incident i : state.incidents)
            if (i.signature.equals(sig) && (i.open() || recent(i))) {
                i.count++;
                i.seen = i.updated = now();
                return i;
            }
        Incident i = new Incident();
        i.id = state.next++;
        i.signature = sig; i.source = source; i.kind = kind; i.title = title;
        i.status = "aberto"; i.opened = i.seen = i.updated = now();
        state.incidents.add(i);
        step(i, "aberto: " + abbreviate(message, 160));
        Log.rawInfo("[TRIAGE] #" + i.id + " opened: " + abbreviate(title, 120));
        return i;
    }

    /** A problem repeating within a day is the same incident; after that it is news again. */
    static boolean recent(Incident i) { return LocalDateTime.parse(i.updated).isAfter(clock.get().minusDays(1)); }

    static Incident openBySource(String source) {
        for (int k = state.incidents.size() - 1; k >= 0; k--)
            if (state.incidents.get(k).source.equalsIgnoreCase(source) && state.incidents.get(k).open()) return state.incidents.get(k);
        return null;
    }

    static Incident find(int id) { return state.incidents.stream().filter(i -> i.id == id).findFirst().orElse(null); }

    /** Source + message without what changes between repetitions (numbers, ids, times). */
    static String signature(String source, String message) {
        return (source + "|" + message).toLowerCase(Locale.ROOT)
                .replaceAll("[0-9a-f]{8}-[0-9a-f-]{27,}", "#")
                .replaceAll("\\d+", "#").replaceAll("\\s+", " ").strip();
    }

    static void step(Incident i, String text) {
        i.steps.add(clock.get().toLocalTime().withSecond(0).withNano(0) + " " + text);
        i.updated = now();
    }

    /**
     * A note to the owner, if their level wants it and the incident still may speak. Kinds: open,
     * notice, progress, closed (resolved) — normal and detalhado; owner (needs them / proposal) — always.
     */
    static void say(Incident i, String kind, String text) {
        boolean needsOwner = kind.equals("owner");
        if ("mínimo".equals(state.level) && !needsOwner) return;
        if ("progress".equals(kind) && !"detalhado".equals(state.level) && !text.startsWith("⏸️")) return;
        boolean closing = needsOwner || kind.equals("closed");
        if (!closing && i.messages >= maxMessages) return;
        i.messages++;
        publish("owner.notify", Map.of("text", abbreviate(text, 600), "icon", ""));
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    /** {id} → one incident with its steps; {open:true} → the open ones; {} → the last keepDays. */
    static synchronized Object incidents(JsonNode in) {
        String id = in.path("id").asText("").replace("#", "").strip();
        if (!id.isEmpty()) {
            Incident i = id.matches("\\d+") ? find(Integer.parseInt(id)) : null;
            if (i == null) throw new IllegalArgumentException("no incident #" + id);
            return i;
        }
        boolean onlyOpen = in.path("open").asBoolean(false);
        String source = sameName(in.path("source").asText(""));
        LocalDateTime since = in.path("since").asText("").isBlank() ? null : LocalDateTime.parse(in.path("since").asText().strip());
        List<Map<String, Object>> list = new ArrayList<>();
        for (int k = state.incidents.size() - 1; k >= 0; k--) {
            Incident i = state.incidents.get(k);
            if (onlyOpen && !i.open() && !"precisa de você".equals(i.status) && !"proposta".equals(i.status)) continue;
            if (!source.isEmpty() && !source.equals(sameName(i.source))) continue;
            if (since != null && !LocalDateTime.parse(i.updated).isAfter(since)) continue;
            list.add(Map.of("id", "#" + i.id, "title", i.title, "status", i.status, "count", i.count, "source", i.source,
                    "rule", i.rule == null ? "" : i.rule, "opened", i.opened,
                    "seen", i.seen == null || i.seen.isBlank() ? i.opened : i.seen, "updated", i.updated, "last", i.steps.isEmpty() ? "" : i.steps.getLast()));
        }
        return Map.of("level", state.level, "incidents", list);
    }

    /**
     * A plugin's name as its incidents carry it, whatever the spelling: the kernel says "tool-datetime",
     * a plugin's own log "TOOL-DATETIME" or "ToolDatetime" — compared lower-case, letters and digits only.
     */
    static String sameName(String source) { return source == null ? "" : source.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    static synchronized Object level(JsonNode in) throws Exception {
        String l = in.path("level").asText("").strip().toLowerCase(Locale.ROOT).replace("minimo", "mínimo");
        if (!l.isEmpty()) {
            if (!LEVELS.contains(l)) throw new IllegalArgumentException("level must be detalhado, normal or mínimo");
            state.level = l;
            save();
            Log.rawInfo("[TRIAGE] level " + l);
        }
        return Map.of("level", state.level);
    }

    /** {source, lines?} → the last lines (≤ 200) of logs/<source>.log, or of system.log for that source; masked. */
    static Object logsTail(JsonNode in) {
        String source = in.path("source").asText("").strip();
        if (!NAME.matcher(source).matches()) throw new IllegalArgumentException("source must be a plugin id, e.g. tool-weather");
        int lines = Math.clamp(in.path("lines").asInt(50), 1, 200);
        List<String> out = tail(source, lines);
        if (out.isEmpty()) throw new IllegalArgumentException("no log for " + source);
        return Map.of("source", source, "lines", out);
    }

    /** The end of a plugin's log, masked — its own file, else its lines in system.log. Empty if none. */
    static List<String> tail(String source, int lines) {
        if (!NAME.matcher(source).matches()) return List.of();
        Path own = ownLog(source);
        List<String> all = own != null ? lastLines(own) : lastLines(logsDir.resolve("system.log")).stream()
                .filter(l -> l.toLowerCase(Locale.ROOT).contains("[" + source.toLowerCase(Locale.ROOT) + "]")).toList();
        return all.subList(Math.max(0, all.size() - lines), all.size()).stream().map(TriagePlugin::mask).toList();
    }

    /** logs/<source>.log, any case (the kernel and Boot name the files by id or by launch name: mcp → MCP.log). */
    static Path ownLog(String source) {
        try (var files = Files.list(logsDir)) {
            return files.filter(f -> f.getFileName().toString().equalsIgnoreCase(source + ".log") && Files.isRegularFile(f))
                    .findFirst().orElse(null);
        } catch (Exception e) { return null; }
    }

    /** The lines in the last 256 KB of a file (logs only grow). */
    static List<String> lastLines(Path file) {
        if (!Files.isRegularFile(file)) return List.of();
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            long start = Math.max(0, f.length() - 262_144);
            byte[] b = new byte[(int) (f.length() - start)];
            f.seek(start);
            f.readFully(b);
            List<String> l = new ArrayList<>(new String(b, StandardCharsets.UTF_8).lines().toList());
            if (start > 0 && !l.isEmpty()) l.removeFirst();                      // a cut line
            return l;
        } catch (Exception e) { return List.of(); }
    }

    static final List<String[]> MASKS = List.of(
            new String[] {"(?i)(bot)\\d{6,}:[A-Za-z0-9_-]{20,}", "$1***"},                     // Telegram bot token
            new String[] {"\\d{6,}:[A-Za-z0-9_-]{30,}", "***"},
            new String[] {"\\b(sk|pk|rk|ghp|gho|xox[abp])[-_][A-Za-z0-9_-]{12,}", "***"},       // API keys
            new String[] {"(?<![A-Za-z0-9_/.-])(?=[A-Za-z0-9_-]*[A-Z])(?=[A-Za-z0-9_-]*[a-z])(?=[A-Za-z0-9_-]*\\d)[A-Za-z0-9_-]{24,}", "***"},  // any other long key
            new String[] {"(?i)\\b(bearer)\\s+[A-Za-z0-9._~+/=-]{8,}", "$1 ***"},
            new String[] {"(?i)([A-Za-z_]*(?:key|token|secret|password|passwd|authorization)[\"']?\\s*[=:]\\s*[\"']?)[^\\s\"',;}]+", "$1***"},
            new String[] {"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}", "***@***"},      // e-mail
            new String[] {"(?<![\\d.:-])-?\\d{7,}(?![\\d.:])", "#id"});                          // chat and account ids

    /** The files with the installation's variables: a plugin gets only its own, and a log may show another's. */
    static List<Path> envFiles = List.of(Workspace.PROJECT_ROOT.resolve(".env"), Workspace.PROJECT_ROOT.resolve("../../.env"));

    /** Every variable this machine's Kiwi has: this process's own and those of the .env files. */
    static Map<String, String> knownVariables() {
        Map<String, String> all = new HashMap<>(System.getenv());
        for (Path f : envFiles) {
            if (!Files.isRegularFile(f)) continue;
            try {
                for (String l : Files.readAllLines(f)) {
                    int eq = l.indexOf('=');
                    if (eq <= 0 || l.strip().startsWith("#")) continue;
                    String v = l.substring(eq + 1).strip();
                    if (v.length() >= 2 && (v.startsWith("\"") || v.startsWith("'")) && v.charAt(v.length() - 1) == v.charAt(0)) v = v.substring(1, v.length() - 1);
                    all.putIfAbsent(f + ":" + l.substring(0, eq).strip(), v);      // both the file's value and the process's are masked
                }
            } catch (Exception e) { System.err.println("[TRIAGE] cannot read " + f + ", its secrets are masked only by format: " + e.getMessage()); }
        }
        return all;
    }

    /** A line with secrets, e-mails and long ids replaced (values of secret-named variables too). */
    static String mask(String line) {
        String s = line;
        for (var e : knownVariables().entrySet())
            if (e.getValue().length() >= 8 && e.getKey().substring(e.getKey().lastIndexOf(':') + 1).toUpperCase(Locale.ROOT).matches(".*(KEY|TOKEN|SECRET|PASSWORD).*"))
                s = s.replace(e.getValue(), "***");
        for (String[] m : MASKS) s = s.replaceAll(m[0], m[1]);
        return s;
    }

    /** {plugin} → the kernel restarts it; at most once per plugin every restartMinutes. */
    static Object restart(JsonNode in) throws Exception {
        // Plugin ids are lower case; a log names its plugin in upper case (TELEGRAM = telegram).
        String plugin = in.path("plugin").asText("").strip().toLowerCase(java.util.Locale.ROOT);
        if (!NAME.matcher(plugin).matches()) throw new IllegalArgumentException("plugin must be a plugin id, e.g. tool-weather");
        synchronized (TriagePlugin.class) {
            LocalDateTime last = restarted.get(plugin);
            if (last != null && last.isAfter(clock.get().minusMinutes(restartMinutes)))
                throw new IllegalArgumentException(plugin + " was restarted at " + last.toLocalTime().withNano(0) + "; wait " + restartMinutes + " minutes");
            restarted.put(plugin, clock.get());
        }
        var r = invoker.invoke("system.plugin.restart", Map.of("id", plugin), 60_000);
        String result = r == null ? "no answer" : r.ok() ? result(r).asText(r.payload()) : reason(r);
        synchronized (TriagePlugin.class) {
            Incident i = openBySource(plugin);
            if (i != null) { step(i, "reiniciado: " + result); save(); }
        }
        Log.rawInfo("[TRIAGE] restart " + plugin + ": " + result);
        if (!result.startsWith("Restarted")) throw new IllegalArgumentException(result);
        return Map.of("plugin", plugin, "result", result);
    }

    // ── Learned rules ─────────────────────────────────────────────────────────

    static Learned taught(String source, String message) {
        String sig = signature(source, message);
        return state.learned.stream().filter(l -> l.signature.equals(sig)).findFirst().orElse(null);
    }

    /**
     * {id, action}: avisar — the same problem again is answered at once with this incident's
     * answer; ignorar — counted, nothing said; esquecer — back to the runbook and the troubleshooter.
     * Only system problems (not routines: those are fixed one by one).
     */
    static synchronized Object learn(JsonNode in) throws Exception {
        String id = in.path("id").asText("").replace("#", "").strip();
        Incident i = id.matches("\\d+") ? find(Integer.parseInt(id)) : null;
        if (i == null) throw new IllegalArgumentException("no incident #" + id);
        if (!"aviso".equals(i.kind)) throw new IllegalArgumentException("#" + i.id + " is a routine or workflow failure: those are fixed, not learned");
        String action = in.path("action").asText("avisar").strip().toLowerCase(Locale.ROOT);
        if (!Set.of("avisar", "ignorar", "esquecer").contains(action)) throw new IllegalArgumentException("action must be avisar, ignorar or esquecer");
        if ("avisar".equals(action) && i.answer.isBlank()) throw new IllegalArgumentException("#" + i.id + " has no answer yet to repeat");
        state.learned.removeIf(l -> l.signature.equals(i.signature));
        if (!"esquecer".equals(action)) {
            Learned l = new Learned();
            l.signature = i.signature; l.action = action; l.say = i.answer; l.from = "#" + i.id;
            state.learned.add(l);
        }
        step(i, "aprendido: " + action);
        save();
        Log.rawInfo("[TRIAGE] learned from #" + i.id + ": " + action);
        return Map.of("incident", "#" + i.id, "action", action, "learned", state.learned.size());
    }

    /**
     * {id, note?} → closes an incident that is resolved: the owner said so, or a check outside the
     * triage's own run confirmed it. One the triage is still working on closes when its run ends.
     * No note to the owner: whoever closed it tells them.
     */
    static synchronized Object resolve(JsonNode in, String by) throws Exception {
        String id = in.path("id").asText("").replace("#", "").strip();
        Incident i = id.matches("\\d+") ? find(Integer.parseInt(id)) : null;
        if (i == null) throw new IllegalArgumentException("no incident #" + id);
        if ("resolvido".equals(i.status)) return Map.of("incident", "#" + i.id, "status", i.status, "note", "already resolved");
        if (Set.of("tentando", "na fila").contains(i.status))
            return Map.of("incident", "#" + i.id, "status", i.status, "note", "the triage is working on it: it closes when that run ends");
        String note = in.path("note").asText("").strip();
        i.status = "resolvido"; i.outcome = "resolved";
        if (!note.isEmpty()) i.answer = note;
        step(i, "resolvido" + (by == null || by.isBlank() ? "" : " por " + by) + (note.isEmpty() ? "" : ": " + abbreviate(note, 160)));
        save();
        Log.rawInfo("[TRIAGE] #" + i.id + " resolved by " + by);
        return Map.of("incident", "#" + i.id, "status", i.status);
    }

    // ── Health and the sweep ──────────────────────────────────────────────────

    /** One capability's result as JSON (some answer a JSON text), or null if it did not answer. */
    static JsonNode call(String capability, Object input) {
        try {
            var r = invoker.invoke(capability, input, 30_000);
            if (r == null || !r.ok()) return null;
            JsonNode n = result(r);
            String t = n.isTextual() ? n.asText().strip() : "";
            return t.startsWith("[") || t.startsWith("{") ? KernelEvent.MAPPER.readTree(t) : n;
        } catch (Exception e) { return null; }
    }

    /** {} → everything the owner may ask about "how is the system?", read-only. */
    static Map<String, Object> health() {
        LocalDateTime now = clock.get();
        Map<String, Object> h = new LinkedHashMap<>();

        JsonNode plugins = call("system.plugin.list", Map.of());
        if (plugins == null) h.put("plugins", "unavailable");
        else {
            List<String> down = new ArrayList<>();
            int up = 0;
            for (JsonNode p : plugins.findParents("pluginId"))
                if (p.path("alive").asBoolean(true)) up++; else down.add(p.path("pluginId").asText());
            h.put("plugins", Map.of("up", up, "down", down));
        }

        JsonNode wfs = call("system.workflow.status", Map.of());
        if (wfs == null) h.put("workflows", "unavailable");
        else {
            Set<String> now_running = new HashSet<>();
            List<String> stuck = new ArrayList<>();
            int done = 0, error = 0;
            for (JsonNode w : wfs.findParents("workflowId")) {
                String st = w.path("status").asText(""), wid = w.path("workflowId").asText();
                if ("RUNNING".equals(st)) {
                    now_running.add(wid);
                    synchronized (running) {
                        LocalDateTime first = running.computeIfAbsent(wid, k -> now);
                        if (!first.isAfter(now.minusMinutes(stuckMinutes))) stuck.add(wid);
                    }
                }
                else if ("DONE".equals(st)) done++;
                else if ("ERROR".equals(st)) error++;
            }
            synchronized (running) { running.keySet().retainAll(now_running); }
            h.put("workflows", Map.of("running", now_running.size(), "stuck", stuck, "done", done, "error", error));
        }

        JsonNode aps = call("budget.approval.list", Map.of("status", "pending"));
        if (aps == null) h.put("approvals", "unavailable");
        else {
            List<Map<String, String>> pending = new ArrayList<>();
            for (JsonNode a : aps.findParents("expiresAt"))
                if ("pending".equals(a.path("status").asText()))
                    pending.add(Map.of("id", a.path("id").asText(), "summary", abbreviate(a.path("summary").asText(""), 160),
                            "subject", a.path("subject").asText(""), "expiresAt", a.path("expiresAt").asText("")));
            h.put("approvals", Map.of("pending", pending));
        }

        JsonNode budget = call("budget.status", Map.of());
        if (budget == null) h.put("budget", "unavailable");
        else {
            List<String> spent = new ArrayList<>();
            budget.path("subjects").fields().forEachRemaining(e -> e.getValue().path("daily").fields().forEachRemaining(d -> {
                int used = e.getValue().path("usedToday").path(d.getKey()).asInt(0);
                if (d.getValue().asInt(Integer.MAX_VALUE) <= used) spent.add(e.getKey() + " " + d.getKey() + " " + used + "/" + d.getValue().asInt());
            }));
            h.put("budget", Map.of("usedUp", spent));
        }

        h.put("security", Map.of("blockedToday", blockedToday(now)));

        String today = now.toLocalDate().toString();
        List<Map<String, Object>> open = new ArrayList<>();
        int todayCount = 0, resolvedToday = 0;
        synchronized (TriagePlugin.class) {
            for (Incident i : state.incidents) {
                boolean isToday = i.updated.startsWith(today);
                if (isToday) todayCount++;
                if (isToday && "resolvido".equals(i.status)) resolvedToday++;
                if (i.open() || "precisa de você".equals(i.status) || "proposta".equals(i.status))
                    open.add(Map.of("id", "#" + i.id, "title", i.title, "status", i.status));
            }
            h.put("incidents", Map.of("today", todayCount, "resolvedToday", resolvedToday, "open", open, "learned", state.learned.size()));
            h.put("level", state.level);
        }
        return h;
    }

    /** "[SECURITY] Blocked cap from=caller: why" lines of today in the kernel's log, grouped. */
    static List<Map<String, Object>> blockedToday(LocalDateTime now) {
        Path kernel = ownLog("kernel");
        if (kernel == null) return List.of();
        String today = now.toLocalDate().toString();
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (String line : lastLines(kernel)) {
            Matcher m = BLOCKED.matcher(line);
            if (!m.matches() || !m.group(1).equals(today)) continue;
            var g = groups.computeIfAbsent(m.group(2) + "|" + m.group(3), k -> new LinkedHashMap<>(Map.of(
                    "capability", m.group(2), "caller", m.group(3), "reason", mask(m.group(4)), "count", 0)));
            g.put("count", (int) g.get("count") + 1);
        }
        return List.copyOf(groups.values());
    }

    static void sweepSafe() {
        try { sweep(); } catch (Exception e) { Log.rawInfo("[TRIAGE] sweep failed: " + e.getMessage()); }
    }

    /** Acts on what health() finds; each problem once (incidents dedup by signature, approvals by id). */
    @SuppressWarnings("unchecked")
    static void sweep() throws Exception {
        Map<String, Object> h = health();
        LocalDateTime now = clock.get();
        synchronized (TriagePlugin.class) {
            if (h.get("plugins") instanceof Map<?, ?> p)
                for (String id : (List<String>) p.get("down"))
                    if (openBySource(id) == null && state.incidents.stream().noneMatch(i -> i.source.equals(id) && recent(i)))
                        systemError(id, "is down: found not running by the health check");

            if (h.get("workflows") instanceof Map<?, ?> w)
                for (String wid : (List<String>) w.get("stuck")) {
                    Incident i = incident("aviso", "workflow " + wid, "running for more than " + stuckMinutes + " minutes",
                            "O workflow " + wid + " está rodando há mais de " + stuckMinutes + " min", "stuck|" + wid);
                    if (i.count == 1) {
                        i.error = "workflow " + wid + " still RUNNING after " + stuckMinutes + " minutes (see system.workflow.status)";
                        enqueue(i, "🔧 #" + i.id + " " + i.title + ". Estou cuidando.");
                    }
                }

            if (h.get("approvals") instanceof Map<?, ?> a) {
                Set<String> pendingIds = new HashSet<>();
                for (Map<String, String> ap : (List<Map<String, String>>) a.get("pending")) {
                    pendingIds.add(ap.get("id"));
                    LocalDateTime expires;
                    try { expires = java.time.OffsetDateTime.parse(ap.get("expiresAt")).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime(); }
                    catch (Exception e) { try { expires = LocalDateTime.parse(ap.get("expiresAt").replace("Z", "")); } catch (Exception e2) { continue; } }
                    if (expires.isAfter(now.plusHours(remindHours)) || !state.reminded.add(ap.get("id"))) continue;
                    Incident i = incident("aviso", "aprovação", "approval " + ap.get("id") + " expiring", "Aprovação pendente vencendo: " + ap.get("summary"), "approval|" + ap.get("id"));
                    i.status = "precisa de você";
                    step(i, "lembrete: vence " + expires.toLocalTime().withSecond(0).withNano(0));
                    say(i, "owner", "🔔 #" + i.id + " Uma aprovação vence às " + expires.toLocalTime().withSecond(0).withNano(0)
                            + (expires.toLocalDate().equals(now.toLocalDate()) ? "" : " de " + expires.toLocalDate())
                            + ": " + ap.get("summary") + " (" + ap.get("subject") + "). Diga \"aprovo\" ou \"não aprovo\".");
                }
                state.reminded.retainAll(pendingIds);
            }

            if (h.get("budget") instanceof Map<?, ?> b)
                for (String spent : (List<String>) b.get("usedUp")) {
                    String who = spent.split(" ")[0];
                    Incident i = incident("aviso", "orçamento", "used up " + spent.replaceAll("\\d+/", "#/"), "O orçamento de hoje de " + who + " acabou (" + spent + ")");
                    if (i.count == 1) {
                        i.status = "informado";
                        step(i, "limite diário atingido; renova amanhã");
                        say(i, "progress", "📊 #" + i.id + " " + i.title + "; renova amanhã.");
                    }
                }

            if (h.get("security") instanceof Map<?, ?> s)
                for (Map<String, Object> g : (List<Map<String, Object>>) s.get("blockedToday")) {
                    if ((int) g.get("count") < blockedRepeats) continue;
                    String what = g.get("caller") + " → " + g.get("capability");
                    Incident i = incident("aviso", "segurança", "blocked " + what, "O kernel bloqueou " + what);
                    if (i.count == 1) {
                        i.status = "informado";
                        i.error = "blocked " + g.get("count") + "x today: " + g.get("reason");
                        step(i, "bloqueado " + g.get("count") + " vezes hoje: " + g.get("reason"));
                        say(i, "notice", "🛡️ #" + i.id + " O kernel bloqueou " + g.get("capability") + " pedido por " + g.get("caller") + " "
                                + g.get("count") + " vezes hoje (" + abbreviate(String.valueOf(g.get("reason")), 160) + "). Não contornei; "
                                + "se não reconhece, pode ser configuração — pergunte \"como está o #" + i.id + "?\".");
                    }
                }
            save();
        }
    }

    // ── State ─────────────────────────────────────────────────────────────────

    static synchronized void load() {
        try {
            state = Files.exists(stateFile) ? KernelEvent.MAPPER.readValue(stateFile.toFile(), State.class) : new State();
        } catch (Exception e) {
            Log.rawInfo("[TRIAGE] state unreadable, starting empty: " + e.getMessage());
            state = new State();
        }
        LocalDateTime cut = clock.get().minusDays(keepDays);
        state.incidents.removeIf(i -> LocalDateTime.parse(i.updated).isBefore(cut));
        for (Incident i : state.incidents)                                 // interrupted by a restart
            if (Set.of("tentando", "na fila").contains(i.status)) { i.status = "precisa de você"; step(i, "interrompido por um reinício"); }
    }

    static synchronized void save() {
        try {
            Files.createDirectories(stateFile.toAbsolutePath().getParent());
            Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), state);
            Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Log.rawInfo("[TRIAGE] state not saved: " + e.getMessage());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static String now() { return clock.get().withNano(0).toString(); }

    static String label(String source) { return source.replaceFirst("^(rotina|workflow) ", ""); }

    static String abbreviate(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    static JsonNode input(JsonNode p) { return p.has("input") ? p.get("input") : p; }

    static JsonNode result(KernelClient.Reply r) throws Exception { return KernelEvent.MAPPER.readTree(r.payload()).path("result"); }

    static String reason(KernelClient.Reply r) {
        if (r == null) return "sem resposta";
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(r.payload());
            return p.path("reason").asText(p.path("result").path("reason").asText(r.payload()));
        } catch (Exception e) { return r.payload(); }
    }

    static void publish(String type, Object payload) {
        OutputStream out = bus;
        if (out == null) return;
        try { PluginBase.publishSafe(KernelEvent.of(type, KernelEvent.MAPPER.writeValueAsString(payload), SOURCE_ID), out); }
        catch (Exception ignored) { }
    }

    interface Answer { Object get() throws Exception; }

    static void reply(KernelEvent origin, Answer answer, OutputStream out) throws Exception {
        String type = "capability.result";
        Object payload;
        try {
            payload = Map.of("result", answer.get());
        } catch (IllegalArgumentException e) { payload = Map.of("reason", e.getMessage()); type = "capability.error"; }
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }
}
