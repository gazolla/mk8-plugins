///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/KernelClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.function.Supplier;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HeartbeatPlugin — periodic attention for a long-running goal, without a resident agent.
 *
 * Every intervalSeconds (plugin.json "heartbeat"; MK8_HEARTBEAT_SECONDS overrides) one tick:
 *   1. context.status            — no active goal ⇒ nothing happens (zero cycles, zero LLM cost);
 *                                  a goal whose next cycle (nextCycle) is not reached yet waits.
 *                                  When a goal names no newer time than its last cycle, its cycles
 *                                  stay fallbackSeconds apart (as before Fase 10). With several
 *                                  goals (status.goals) the most overdue due one gets the cycle,
 *                                  and its Pasta goes in the target input ("pasta");
 *   2. budget.authorize          — spend one "cycle" for the target's subject; denied ⇒ no cycle;
 *   3. invoke the target         — e.g. agent.steward {action:"cycle"}: an on-demand agent is
 *                                  started by the kernel like for any capability call.
 * A new cycle never starts while the previous one is still running.
 *
 * It only uses capability contracts (no other plugin's files), and the target is configuration,
 * so the heartbeat knows nothing about the steward.
 */
public class HeartbeatPlugin {

    static final String SOURCE_ID = "heartbeat";

    /** Calls one capability and waits for its answer (KernelClient in production; tests stub it). */
    interface Invoker { KernelClient.Reply invoke(String capability, Object input, long timeoutMs) throws Exception; }

    static volatile Invoker invoker = KernelClient::invoke;
    static volatile String  targetCapability = "agent.steward";
    static volatile JsonNode targetInput     = KernelEvent.MAPPER.createObjectNode().put("action", "cycle");
    static volatile String  subject          = "steward";
    static volatile long    targetTimeoutMs  = 900_000;
    static final AtomicBoolean inFlight      = new AtomicBoolean();
    static volatile Supplier<LocalDateTime> clock = LocalDateTime::now;   // the owner's local time
    static volatile long    fallbackSeconds  = 3600;
    // Last cycle started per goal (its Pasta; "" for a goal without one) — memory only.
    static final Map<String, LocalDateTime> lastStarted = new java.util.concurrent.ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        JsonNode cfg = KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("heartbeat");
        configure(cfg);
        long interval = intervalSeconds(cfg);
        long initial  = Math.min(interval, cfg.path("initialDelaySeconds").asLong(120));
        Log.rawInfo("[HEARTBEAT] Starting. Every " + interval + "s → " + targetCapability + " " + targetInput
                + " (first tick in " + initial + "s)");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, (json, out) -> { },
                out -> Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())
                        .scheduleWithFixedDelay(HeartbeatPlugin::tickSafe, initial, interval, TimeUnit.SECONDS));
    }

    static long intervalSeconds(JsonNode cfg) {
        String env = System.getenv("MK8_HEARTBEAT_SECONDS");
        if (env != null && !env.isBlank()) return Math.max(10, Long.parseLong(env.strip()));
        return Math.max(10, cfg.path("intervalSeconds").asLong(3600));
    }

    static void configure(JsonNode cfg) {
        JsonNode t = cfg.path("target");
        if (t.has("capability"))     targetCapability = t.get("capability").asText();
        if (t.has("input"))          targetInput      = t.get("input");
        if (t.has("subject"))        subject          = t.get("subject").asText();
        if (t.has("timeoutSeconds")) targetTimeoutMs  = t.get("timeoutSeconds").asLong() * 1000;
        if (cfg.has("fallbackSeconds")) fallbackSeconds = cfg.get("fallbackSeconds").asLong();
    }

    static void tickSafe() {
        try { tick(); } catch (Exception e) { Log.rawError("[HEARTBEAT] tick failed: " + e.getMessage()); }
    }

    /** One tick; returns what happened (busy, no-goal, denied, started) — for logs and tests. */
    static String tick() throws Exception {
        if (inFlight.get()) return log("busy", "previous cycle still running — skipped");

        var status = invoker.invoke("context.status", Map.of(), 30_000);
        if (status == null || !status.ok()) return log("no-goal", "context.status unavailable — skipped");
        JsonNode st = result(status);
        JsonNode goals = st.has("goals") ? st.get("goals") : KernelEvent.MAPPER.createArrayNode().add(st.path("goal"));
        String pasta = null, wait = null;
        LocalDateTime best = null;
        for (JsonNode g : goals) {
            if (!g.path("active").asBoolean(false)) continue;
            String p = g.path("pasta").asText(""), next = g.path("nextCycle").asText(null);
            String why = notDue(p, next);
            if (why != null) { wait = (p.isEmpty() ? "" : p + ": ") + why; continue; }
            LocalDateTime due = dueSince(p, next);
            if (best == null || due.isBefore(best)) { best = due; pasta = p; }
        }
        if (pasta == null) return wait == null ? log("no-goal", "no active goal — skipped") : log("waiting", wait);

        var auth = invoker.invoke("budget.authorize", Map.of("subject", subject, "spend", Map.of("cycle", 1)), 30_000);
        if (auth == null || !auth.ok()) return log("denied", "budget unavailable — no cycle (fail closed)");
        JsonNode a = result(auth);
        if (!a.path("allowed").asBoolean(false)) return log("denied", "budget: " + a.path("reason").asText());

        if (!inFlight.compareAndSet(false, true)) return log("busy", "previous cycle still running — skipped");
        lastStarted.put(pasta, clock.get());
        JsonNode input = pasta.isEmpty() ? targetInput
                : ((com.fasterxml.jackson.databind.node.ObjectNode) targetInput.deepCopy()).put("pasta", pasta);
        Thread.ofVirtual().start(() -> {
            try {
                var r = invoker.invoke(targetCapability, input, targetTimeoutMs);
                String what = r == null ? "no answer (timeout)" : r.type() + " " + abbreviate(r.payload());
                Log.rawInfo("[HEARTBEAT] cycle finished: " + what);
            } catch (Exception e) {
                Log.rawError("[HEARTBEAT] cycle failed: " + e.getMessage());
            } finally {
                inFlight.set(false);
            }
        });
        return log("started", "cycle started → " + targetCapability + (pasta.isEmpty() ? "" : " for " + pasta)
                + " (remaining " + a.path("remaining") + ")");
    }

    /**
     * Why this tick must wait, or null when a cycle is due. The goal's next cycle in the future ⇒
     * wait. A time newer than the last cycle ⇒ due once reached. No time, or none newer than the
     * last cycle (the agent did not set one) ⇒ cycles stay fallbackSeconds apart.
     */
    static String notDue(String pasta, String nextCycle) {
        LocalDateTime now = clock.get(), next = parse(nextCycle), last = lastStarted.get(pasta);
        if (next != null && now.isBefore(next)) return "next cycle at " + next + " — skipped";
        boolean fresh = next != null && (last == null || next.isAfter(last));
        if (!fresh && last != null && now.isBefore(last.plusSeconds(fallbackSeconds)))
            return "no new next cycle set — next at " + last.plusSeconds(fallbackSeconds).withNano(0) + " — skipped";
        return null;
    }

    /** Since when a due goal has been waiting: its next cycle, else when its fallback spacing ended (never run: first). */
    static LocalDateTime dueSince(String pasta, String nextCycle) {
        LocalDateTime next = parse(nextCycle), last = lastStarted.get(pasta);
        if (next != null && (last == null || next.isAfter(last))) return next;
        return last == null ? LocalDateTime.MIN : last.plusSeconds(fallbackSeconds);
    }

    static LocalDateTime parse(String t) {
        try { return t == null ? null : LocalDateTime.parse(t); } catch (Exception e) { return null; }
    }

    static JsonNode result(KernelClient.Reply r) throws Exception {
        return KernelEvent.MAPPER.readTree(r.payload()).path("result");
    }

    static String log(String outcome, String msg) {
        Log.rawInfo("[HEARTBEAT] " + msg);
        return outcome;
    }

    static String abbreviate(String s) { return s.length() > 300 ? s.substring(0, 300) + "…" : s; }
}
