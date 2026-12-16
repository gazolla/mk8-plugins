///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

/**
 * DashboardPlugin — MK8 / Kiwi real-time monitoring dashboard.
 * Refactored to an instance-based model with asset caching and export endpoint.
 * Open http://localhost:8080 — 5 tabs: Overview, Traces, Logs, Blackboard, Diagnostics.
 *
 * Access (generic, docs/kiwi/family-f2-plano.md §6): once the plugin that offers access.policy has
 * published one, what is said in a conversation that is not the primary principal's (another
 * person's, or nobody's) is shown as metadata only — type, source, session, capability name —
 * never its text. An invoke the kernel re-routed with its "principal" stamp is counted once.
 */
public class DashboardPlugin {

    private static final String SOCKET   = KernelEvent.DEFAULT_SOCKET;
    private static final String ID       = "dashboard";   // this plugin's own id (plugin.json)
    // Port 8080 by default; MK8_DASHBOARD_PORT overrides it (e.g. when another app already uses 8080).
    private static final int    PORT     = Optional.ofNullable(System.getenv("MK8_DASHBOARD_PORT"))
                                                   .filter(s -> s.matches("\\d+")).map(Integer::parseInt).orElse(8080);
    // Loopback by default — set MK8_DASHBOARD_HOST=0.0.0.0 to expose on the network (auto-enables bearer/cookie token).
    private static final String HOST     = Optional.ofNullable(System.getenv("MK8_DASHBOARD_HOST"))
                                                   .filter(h -> !h.isBlank()).orElse("127.0.0.1");
    private static final String CORS_ORIGIN = Optional.ofNullable(System.getenv("MK8_DASHBOARD_CORS"))
                                                      .map(String::strip).orElse("");
    private static final String AUTH_MODE   = Optional.ofNullable(System.getenv("MK8_DASHBOARD_AUTH"))
                                                      .map(String::strip).orElse("");
    private static final String AUTH_COOKIE = "mk8_dash";
    /** The project's logs/ — Boot and the kernel pass it (MK8_LOGS_DIR); the plugin's own dir is not it. */
    private static final Path   DEFAULT_LOGS_DIR = Optional.ofNullable(System.getenv("MK8_LOGS_DIR"))
                                                   .filter(d -> !d.isBlank()).map(Path::of).orElse(Path.of("logs"));
    /** The kernel's LogInterceptor consumes every log.* event and writes it here: the Logs tab tails it. */
    private static final Path   SYSTEM_LOG = DEFAULT_LOGS_DIR.resolve("system.log");
    private static final java.util.regex.Pattern LOG_LINE =
            java.util.regex.Pattern.compile("^\\[([^\\]]+)\\] \\[(\\w+)\\] \\[([^\\]]+)\\] ?(.*)$");
    private static final long   START_TS = System.currentTimeMillis();

    final Path    logsDir;
    final String  bindHost;
    final int     bindPort;
    final String  corsOrigin;
    final boolean authRequired;
    final String  authToken;

    public DashboardPlugin() {
        this(DEFAULT_LOGS_DIR, HOST, PORT, CORS_ORIGIN, computeAuthRequired(HOST, AUTH_MODE));
        loadResources();
    }

    DashboardPlugin(Path logsDir, String bindHost, int bindPort, String corsOrigin, boolean authRequired) {
        this.logsDir = logsDir != null ? logsDir : DEFAULT_LOGS_DIR;
        this.bindHost = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost;
        this.bindPort = bindPort;
        this.corsOrigin = corsOrigin == null ? "" : corsOrigin.strip();
        this.authRequired = authRequired;
        this.authToken = authRequired ? randomToken() : null;
    }

    static boolean computeAuthRequired(String host, String mode) {
        if ("required".equalsIgnoreCase(mode) || "true".equalsIgnoreCase(mode)) return true;
        if ("none".equalsIgnoreCase(mode) || "off".equalsIgnoreCase(mode)) return false;
        return !isLoopbackHost(host);
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.strip().toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1") || h.equals("[::1]");
    }

    private static String randomToken() {
        byte[] b = new byte[24];
        new java.security.SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    // ── Asset Cache ───────────────────────────────────────────────────────────
    private byte[] htmlBytes = new byte[0];
    private byte[] cssBytes  = new byte[0];

    // ── Metrics (Instance Fields) ─────────────────────────────────────────────
    private final AtomicLong totalEvents = new AtomicLong();
    private final AtomicLong errorCount  = new AtomicLong();
    private final AtomicReference<String> lastActivity =
            new AtomicReference<>("Waiting for events...");
    private final ConcurrentLinkedDeque<Long> eventTimes    = new ConcurrentLinkedDeque<>();
    private final List<Long>                  latencySamples = Collections.synchronizedList(new ArrayList<>());
    private final ConcurrentHashMap<String, Long> promptTimes = new ConcurrentHashMap<>();

    // ── Agent & mission state (Instance Fields) ───────────────────────────────
    private final ConcurrentHashMap<String, ObjectNode> agentCards    = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ObjectNode> missionStates = new ConcurrentHashMap<>();

    // ── Workflow DAGs (Instance Fields) ───────────────────────────────────────
    private final ConcurrentHashMap<String, ObjectNode> dagStates = new ConcurrentHashMap<>();

    // ── Capabilities (Instance Fields) ────────────────────────────────────────
    private final ConcurrentHashMap<String, ObjectNode> capStates = new ConcurrentHashMap<>();

    // ── Plugin registry (Instance Fields) ─────────────────────────────────────
    private final ConcurrentHashMap<String, ObjectNode> pluginStates = new ConcurrentHashMap<>();

    // ── Blackboard cache (Instance Fields) ────────────────────────────────────
    private final ConcurrentHashMap<String, ObjectNode> bbCache = new ConcurrentHashMap<>();

    // ── Trace spans (Instance Fields) ─────────────────────────────────────────
    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<ObjectNode>> traceSpans =
            new ConcurrentHashMap<>();
    private final Deque<String> recentTraces = new ArrayDeque<>();

    // ── Live logs (Instance Fields) ───────────────────────────────────────────
    private final Deque<ObjectNode> logEntries     = new ArrayDeque<>();
    private final Deque<ObjectNode> liveEventLog   = new ArrayDeque<>();

    // ── Blackboard pending queries (Instance Fields) ──────────────────────────
    private final ConcurrentHashMap<String, CompletableFuture<String>> pendingBbQueries =
            new ConcurrentHashMap<>();

    // ── SSE clients (Instance Fields) ─────────────────────────────────────────
    private final CopyOnWriteArrayList<PrintWriter> sseClients    = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<PrintWriter> logSseClients = new CopyOnWriteArrayList<>();

    // ── Kernel output stream (Instance Field) ─────────────────────────────────
    private volatile OutputStream kernelOut = null;

    // ─────────────────────────────────────────────────────────────────────────
    // Resource Loader
    // ─────────────────────────────────────────────────────────────────────────

    private void loadResources() {
        try {
            htmlBytes = readResourceFile("dashboard.html");
            cssBytes  = readResourceFile("dashboard.css");
            System.out.println("[DASHBOARD] Resources loaded into memory: html=" + htmlBytes.length + " bytes, css=" + cssBytes.length + " bytes");
        } catch (Exception e) {
            System.err.println("[DASHBOARD] ERROR loading assets: " + e.getMessage());
            e.printStackTrace();
            htmlBytes = ("<html><body><h1>Dashboard Asset Error: " + e.getMessage() + "</h1></body></html>").getBytes(StandardCharsets.UTF_8);
            cssBytes = "".getBytes(StandardCharsets.UTF_8);
        }
    }

    private byte[] readResourceFile(String filename) throws IOException {
        Path file = Path.of(filename);
        if (!Files.exists(file)) {
            // Fallback for execution from project root
            file = Path.of("system/dashboard").resolve(filename);
        }
        if (!Files.exists(file)) {
            throw new FileNotFoundException("Required asset not found: " + filename);
        }
        return Files.readAllBytes(file);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Main Entry Point
    // ─────────────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        new DashboardPlugin().start();
    }

    public void start() throws Exception {
        System.out.println("[DASHBOARD] Starting HTTP server on port " + PORT);
        startHttpServer();
        startMetricsBroadcast();
        Thread.ofVirtual().name("system-log-tail").start(this::tailSystemLog);

        // PluginBase.run owns the UDS connection + event loop, registers capabilities, and
        // dispatches each frame to handle() on its own virtual thread (replaces the MK7
        // connectAndRun + manual executor).
        // Once registered, ask the kernel what exists (onConnected hook).
        PluginBase.run("plugin.json", SOCKET, this::handle, out -> { kernelOut = out; requestCatalog(); });
    }

    /** Called by PluginBase for every inbound frame (already on a virtual thread). */
    void handle(String json, OutputStream out) throws Exception {
        kernelOut = out; // captured so HTTP handlers can publish (e.g. blackboard.query)
        try { processEvent(KernelEvent.MAPPER.readValue(json, KernelEvent.class)); }
        catch (Exception ignored) {}
    }

    // ─────────────────────────────────────────────────────────────────────────
    // KernelEvent processing
    // ─────────────────────────────────────────────────────────────────────────

    private void processEvent(KernelEvent ev) throws Exception {
        if (repeated(ev)) return;                                          // the kernel's stamped copy of one invoke
        if ("access.policy".equals(ev.type())) heard(ev);
        ev = shown(ev);
        totalEvents.incrementAndGet();
        eventTimes.addLast(System.currentTimeMillis());

        if (ev.traceId() != null) recordSpan(ev);

        String t = ev.type();
        switch (t) {
            case "plugin.register"      -> onPluginRegister(ev);
            case "plugin.ready"         -> onPluginReady(ev);
            case "capability.register"  -> onCapRegister(ev);
            case "capability.invoke"    -> onCapInvoke(ev);
            case "capability.result"    -> onCapResult(ev);
            case "capability.error"     -> onCapError(ev);
            case "agent.spawn"          -> onAgentSpawn(ev);
            case "agent.ready"          -> onAgentReady(ev);
            case "agent.busy"           -> onAgentBusy(ev);
            case "agent.idle"           -> onAgentIdle(ev);
            case "chat.prompt"          -> onChatPrompt(ev);
            case "chat.response"        -> { onChatResponse(ev); if (isBusy(ev.source())) onAgentIdle(ev); }
            // A chat turn is a mission too, though only capability missions publish agent.busy.
            case "chat.thinking"        -> { if (agentCards.containsKey(ev.source()) && !isBusy(ev.source())) onAgentBusy(ev); onCaseStatus(ev); }
            case "workflow.dag"         -> onWorkflowDag(ev);
            case "workflow.dag.result"  -> onWorkflowDone(ev, "DONE");
            case "workflow.dag.error"   -> { onWorkflowDone(ev, "ERROR"); errorCount.incrementAndGet(); }
            case "workflow.dag.cancelled" -> onWorkflowDone(ev, "CANCELLED");
            case "workflow.dag.task.start" -> onWorkflowTask(ev, "RUNNING");
            case "workflow.dag.task.done"  -> onWorkflowTask(ev, "DONE");
            case "workflow.dag.task.failed"-> { onWorkflowTask(ev, "FAILED"); errorCount.incrementAndGet(); }
            case "blackboard.query.result"  -> onBbQueryResult(ev);
            case "system.catalog.ready"     -> requestCatalog();
            case "kernel.error"             -> { errorCount.incrementAndGet(); lastActivity.set("Kernel error"); }
            default -> {
                if (t.startsWith("blackboard.updated.")) onBbUpdated(ev);
            }
        }

        if (!t.startsWith("log.") && !t.startsWith("blackboard.updated.") && !t.startsWith("capability.bid.")) {
            addToLiveLog(ev);
            broadcastParticle(ev.source(), "kernel", eventColor(t), t);
        }
    }

    // ── Plugin ────────────────────────────────────────────────────────────────

    private void onPluginRegister(KernelEvent ev) {
        try {
            JsonNode p  = KernelEvent.MAPPER.readTree(ev.payload());
            String id   = p.has("id")   ? p.get("id").asText()   : (ev.source() != null ? ev.source() : "?");
            if (!id.equals(owner(id))) return;   // a helper connection, not a plugin
            String type = p.has("type") ? p.get("type").asText() : "system";
            ObjectNode ps = KernelEvent.MAPPER.createObjectNode();
            ps.put("id", id).put("type", type).put("status", "registered")
              .put("lastTs", System.currentTimeMillis()).put("eventCount", 0L);
            pluginStates.put(id, ps);
            broadcastMsg("pluginUpdate", ps);
            // Auto-create agent card for agent-type plugins (e.g. assistant, researcher)
            if ("agent".equals(type)) {
                ObjectNode card = agentCards.computeIfAbsent(id, this::initAgentCard);
                if (p.has("llm") && p.get("llm").has("model"))
                    card.put("model", p.get("llm").get("model").asText());
                broadcastMsg("agentUpdate", card);
            }
            lastActivity.set("Plugin registered: " + id);
        } catch (Exception ignored) {}
    }

    private void onPluginReady(KernelEvent ev) {
        try {
            String id = ev.source() != null ? ev.source() : "?";
            ObjectNode ps = pluginStates.computeIfAbsent(id, k -> {
                ObjectNode n = KernelEvent.MAPPER.createObjectNode();
                n.put("id", k).put("type", "system").put("eventCount", 0L);
                return n;
            });
            ps.put("status", "ready").put("lastTs", System.currentTimeMillis());
            pluginStates.put(id, ps);
            broadcastMsg("pluginUpdate", ps);
        } catch (Exception ignored) {}
    }

    // ── Capability ────────────────────────────────────────────────────────────

    // ── Access: whose text may be shown ───────────────────────────────────────

    /** Who offers access.policy (only that plugin's policy is believed; two: neither). */
    final Set<String> policyProviders = ConcurrentHashMap.newKeySet();
    /** The session prefixes of the primary principal (null: no policy heard — everything shown, as before). */
    volatile List<String> primarySessions = null;
    /** Correlation ids of recent invokes: the kernel's stamped copy of one is not a second call. */
    final Set<String> recentInvokes = Collections.synchronizedSet(Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 500; }
    }));

    boolean repeated(KernelEvent ev) {
        if (!"capability.invoke".equals(ev.type()) || ev.correlationId() == null) return false;
        return !recentInvokes.add(ev.correlationId() + "|" + ev.source());
    }

    void heard(KernelEvent ev) {
        if (policyProviders.size() != 1 || !policyProviders.contains(owner(ev.source()))) return;
        try {
            List<String> mine = new ArrayList<>();
            for (JsonNode pr : KernelEvent.MAPPER.readTree(ev.payload()).path("principals"))
                if (pr.path("primary").asBoolean(false)) pr.path("sessions").forEach(x -> mine.add(x.asText()));
            primarySessions = List.copyOf(mine);
        } catch (Exception ignored) {}
    }

    /** Whether an event's text belongs to someone other than the primary principal. */
    boolean privateText(KernelEvent ev) {
        List<String> mine = primarySessions;
        String s = ev.sessionId();
        if (mine == null || s == null || s.isBlank()) return false;
        for (String p : mine) if (s.equals(p) || s.startsWith(p + "-")) return false;
        return true;
    }

    static final List<String> METADATA = List.of("name", "capabilityName", "workflowId", "taskId", "capability", "agentId", "model", "pluginId");

    /** The event as the dashboard may keep it: someone else's text becomes metadata only. */
    KernelEvent shown(KernelEvent ev) {
        if (!privateText(ev)) return ev;
        ObjectNode meta = KernelEvent.MAPPER.createObjectNode().put("private", true);
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload() == null ? "{}" : ev.payload());
            for (String f : METADATA) if (p.path(f).isTextual()) meta.put(f, p.path(f).asText());
        } catch (Exception ignored) {}
        return new KernelEvent(ev.id(), ev.type(), meta.toString(), ev.timestamp(), ev.source(), ev.correlationId(),
                ev.sessionId(), ev.workflowId(), ev.replyTo(), ev.traceId(), ev.spanId());
    }

    private void onCapRegister(KernelEvent ev) {
        try {
            JsonNode p    = KernelEvent.MAPPER.readTree(ev.payload());
            String name   = p.path("name").asText();
            String plugin = p.path("pluginId").asText(ev.source() != null ? ev.source() : "?");
            if ("access.policy".equals(name)) policyProviders.add(owner(plugin));
            ObjectNode cap = KernelEvent.MAPPER.createObjectNode();
            cap.put("name", name).put("provider", plugin).put("invocations", 0L).put("lastInvokedTs", 0L);
            if (p.has("tags")) cap.set("tags", p.get("tags"));
            capStates.put(name, cap);
            broadcastMsg("capUpdate", cap);
        } catch (Exception ignored) {}
    }

    private void onCapInvoke(KernelEvent ev) {
        try {
            JsonNode p    = KernelEvent.MAPPER.readTree(ev.payload());
            String name   = p.path("capabilityName").asText(p.path("name").asText("?"));
            long ts       = System.currentTimeMillis();
            lastActivity.set("Capability: " + name);

            ObjectNode cap = capStates.computeIfAbsent(name, k -> {
                ObjectNode n = KernelEvent.MAPPER.createObjectNode();
                n.put("name", k).put("provider", ev.source() != null ? ev.source() : "?")
                 .put("invocations", 0L).put("lastInvokedTs", 0L);
                return n;
            });
            cap.put("invocations", cap.path("invocations").asLong() + 1)
               .put("lastInvokedTs", ts)
               .put("invokedBy", ev.source() != null ? owner(ev.source()) : "?")
               .put("lastSession", ev.sessionId() != null ? ev.sessionId().substring(0, Math.min(8, ev.sessionId().length())) : "");
            broadcastMsg("capUpdate", cap);

            // Track tool calls on the active mission for this session
            if (ev.sessionId() != null) {
                ObjectNode ms = missionStates.get(ev.sessionId());
                if (ms != null) {
                    ms.put("toolCalls", ms.path("toolCalls").asInt() + 1)
                      .put("lastTool", name).put("lastTs", ts);
                    // Also update the agent card
                    String agentId = ms.path("agentId").asText("");
                    if (!agentId.isEmpty()) {
                        ObjectNode card = agentCards.get(agentId);
                        if (card != null) {
                            card.put("toolCalls", ms.path("toolCalls").asInt()).put("lastTool", name);
                            broadcastMsg("agentUpdate", card);
                        }
                    }
                    broadcastMsg("missionUpdate", ms);
                }
            }
            broadcastParticle(ev.source(), "kernel", "#22d3ee", name);
        } catch (Exception ignored) {}
    }

    private void onCapResult(KernelEvent ev) {
        if (ev.correlationId() != null) {
            var f = pendingBbQueries.remove(ev.correlationId());
            if (f != null) f.complete(ev.payload());
        }
        // Return particle: capability result flows kernel → invoking agent
        if (ev.source() != null) broadcastParticle("kernel", ev.source(), "#10b981", "result");
        trackPlugin(ev);
    }

    private void onCapError(KernelEvent ev) {
        errorCount.incrementAndGet();
        if (ev.correlationId() != null) {
            var f = pendingBbQueries.remove(ev.correlationId());
            if (f != null) f.complete("[]");
        }
    }

    // ── Agent ─────────────────────────────────────────────────────────────────

    private ObjectNode initAgentCard(String id) {
        ObjectNode n = KernelEvent.MAPPER.createObjectNode();
        n.put("id", id).put("status", "IDLE").put("toolCalls", 0).put("spawnedAt", System.currentTimeMillis());
        return n;
    }

    private void onAgentSpawn(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            String id = p.path("agentId").asText(ev.source() != null ? ev.source() : "agent-?");
            ObjectNode card = initAgentCard(id);
            card.put("status", "SPAWNING");
            agentCards.put(id, card);
            broadcastMsg("agentUpdate", card);
            lastActivity.set("Spawning agent: " + id);
        } catch (Exception ignored) {}
    }

    private void onAgentReady(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            String id  = p.has("agentId") ? p.get("agentId").asText()
                       : (ev.source() != null ? ev.source() : "?");
            ObjectNode card = agentCards.computeIfAbsent(id, this::initAgentCard);
            card.put("status", "IDLE").put("lastTs", System.currentTimeMillis());
            if (p.hasNonNull("model")) card.put("model", p.get("model").asText());
            agentCards.put(id, card);
            broadcastMsg("agentUpdate", card);
            lastActivity.set("Agent ready: " + id);
        } catch (Exception ignored) {}
    }

    private void onAgentBusy(KernelEvent ev) {
        try {
            JsonNode p     = KernelEvent.MAPPER.readTree(ev.payload());
            String agentId = p.path("agentId").asText(ev.source() != null ? ev.source() : "?");
            long ts        = System.currentTimeMillis();

            ObjectNode card = agentCards.computeIfAbsent(agentId, this::initAgentCard);
            card.put("status", "BUSY").put("lastTs", ts).put("toolCalls", 0);
            String sessId = ev.sessionId() != null ? ev.sessionId() : agentId + "-" + ts;
            card.put("currentSession", sessId);
            agentCards.put(agentId, card);
            broadcastMsg("agentUpdate", card);

            // Open a mission record keyed by sessionId
            ObjectNode ms = KernelEvent.MAPPER.createObjectNode();
            ms.put("id", sessId).put("agentId", agentId).put("state", "RUNNING")
              .put("startTs", ts).put("toolCalls", 0).put("lastTs", ts);
            missionStates.put(sessId, ms);
            broadcastMsg("missionUpdate", ms);
            lastActivity.set("Mission started: " + agentId);
        } catch (Exception ignored) {}
    }

    private boolean isBusy(String agentId) {
        ObjectNode card = agentId != null ? agentCards.get(agentId) : null;
        return card != null && "BUSY".equals(card.path("status").asText());
    }

    private void onAgentIdle(KernelEvent ev) {
        try {
            JsonNode p     = KernelEvent.MAPPER.readTree(ev.payload());
            String agentId = p.path("agentId").asText(ev.source() != null ? ev.source() : "?");
            long ts        = System.currentTimeMillis();

            ObjectNode card = agentCards.computeIfAbsent(agentId, this::initAgentCard);
            String sessId  = card.path("currentSession").asText("");
            card.put("status", "IDLE").put("lastTs", ts);
            agentCards.put(agentId, card);
            broadcastMsg("agentUpdate", card);

            if (!sessId.isEmpty()) {
                ObjectNode ms = missionStates.remove(sessId);
                if (ms != null) {
                    ms.put("state", "DONE").put("endTs", ts);
                    broadcastMsg("missionUpdate", ms);
                }
            }
            lastActivity.set("Agent idle: " + agentId);
        } catch (Exception ignored) {}
    }

    // ── Chat ──────────────────────────────────────────────────────────────────

    private void onChatPrompt(KernelEvent ev) {
        if (ev.sessionId() != null) promptTimes.put(ev.sessionId(), System.currentTimeMillis());
        lastActivity.set("Prompt: " + trunc(ev.payload(), 70));
        broadcastParticle("console", "kernel", "#6366f1", "chat.prompt");
    }

    private void onChatResponse(KernelEvent ev) {
        if (ev.sessionId() != null) {
            Long t0 = promptTimes.remove(ev.sessionId());
            if (t0 != null) {
                long ms = System.currentTimeMillis() - t0;
                synchronized (latencySamples) {
                    latencySamples.add(ms);
                    if (latencySamples.size() > 10) latencySamples.remove(0);
                }
            }
        }
        lastActivity.set("Response sent");
    }

    // ── Workflow ──────────────────────────────────────────────────────────────

    private void onWorkflowDag(KernelEvent ev) {
        try {
            JsonNode p  = KernelEvent.MAPPER.readTree(ev.payload());
            String wfId = p.path("workflowId").asText(
                          ev.workflowId() != null ? ev.workflowId()
                        : ev.correlationId() != null ? ev.correlationId()
                        : UUID.randomUUID().toString().substring(0, 8));

            ObjectNode dag = KernelEvent.MAPPER.createObjectNode();
            dag.put("workflowId", wfId).put("status", "RUNNING").put("startTs", System.currentTimeMillis());
            if (ev.sessionId() != null) dag.put("sessionId", ev.sessionId());

            // Deep-copy tasks as mutable ObjectNodes with initial state = PENDING
            ArrayNode tasksArr = KernelEvent.MAPPER.createArrayNode();
            if (p.has("tasks")) {
                for (JsonNode t : p.get("tasks")) {
                    ObjectNode task = t.deepCopy();
                    if (!task.has("state")) task.put("state", "PENDING");
                    tasksArr.add(task);
                }
            }
            dag.set("tasks", tasksArr);
            dagStates.put(wfId, dag);
            broadcastMsg("dagUpdate", dag);
            lastActivity.set("Workflow started: " + wfId.substring(0, Math.min(12, wfId.length())));
        } catch (Exception ignored) {}
    }

    /**
     * Who holds a running case and since when: the owner's status line of a conversation ("🔄 creator →
     * agent.code.review") is shown on the running workflow of that conversation — the team's board.
     */
    private void onCaseStatus(KernelEvent ev) {
        try {
            if (ev.sessionId() == null) return;
            String status = KernelEvent.MAPPER.readTree(ev.payload()).path("status").asText("");
            if (!status.startsWith("🔄")) return;
            for (ObjectNode dag : dagStates.values()) {
                if (!"RUNNING".equals(dag.path("status").asText()) || !ev.sessionId().equals(dag.path("sessionId").asText())) continue;
                dag.put("holder", status.substring("🔄".length()).strip()).put("holderTs", System.currentTimeMillis());
                broadcastMsg("dagUpdate", dag);
            }
        } catch (Exception ignored) {}
    }

    private void onWorkflowTask(KernelEvent ev, String taskStatus) {
        try {
            JsonNode p    = KernelEvent.MAPPER.readTree(ev.payload());
            String wfId   = p.path("workflowId").asText(ev.workflowId() != null ? ev.workflowId() : "");
            String taskId = p.path("taskId").asText("");
            String capName = p.path("capability").asText("");

            ObjectNode dag = dagStates.get(wfId);
            if (dag == null) {                       // MK8's engine announces a DAG by its first task
                if (wfId.isEmpty() || !"RUNNING".equals(taskStatus)) return;
                long now = System.currentTimeMillis();
                dag = KernelEvent.MAPPER.createObjectNode();
                dag.put("workflowId", wfId).put("status", "RUNNING").put("startTs", now);
                dag.putArray("tasks");
                dagStates.put(wfId, dag);
                lastActivity.set("Workflow started: " + wfId.substring(0, Math.min(12, wfId.length())));
            }
            if (ev.sessionId() != null && !dag.has("sessionId")) dag.put("sessionId", ev.sessionId());
            final ObjectNode d = dag;
            boolean known = false;
            for (JsonNode t : d.path("tasks")) known |= taskId.equals(t.path("id").asText());
            if (!known && !taskId.isEmpty()) ((ArrayNode) d.get("tasks")).addObject().put("id", taskId).put("state", "PENDING");

            if (dag.has("tasks")) {
                for (JsonNode task : dag.get("tasks")) {
                    if (task instanceof ObjectNode ot && taskId.equals(ot.path("id").asText())) {
                        ot.put("state", taskStatus);
                        if (!capName.isEmpty()) ot.put("capability", capName);
                    }
                }
            }
            dag.put("lastTs", System.currentTimeMillis());
            broadcastMsg("dagUpdate", dag);
        } catch (Exception ignored) {}
    }

    private static final int MAX_FINISHED_DAGS = 10;

    private void onWorkflowDone(KernelEvent ev, String finalStatus) {
        try {
            String wfId = ev.workflowId() != null ? ev.workflowId()
                        : KernelEvent.MAPPER.readTree(ev.payload()).path("workflowId").asText("");
            ObjectNode dag = dagStates.get(wfId);
            if (dag != null) {
                long now = System.currentTimeMillis();
                dag.put("status", finalStatus).put("endTs", now).put("lastTs", now);
                broadcastMsg("dagUpdate", dag);
                pruneFinishedDags();
            }
            lastActivity.set("Workflow " + finalStatus.toLowerCase() + ": " + wfId);
        } catch (Exception ignored) {}
    }

    private void pruneFinishedDags() {
        List<Map.Entry<String, ObjectNode>> finished = dagStates.entrySet().stream()
                .filter(e -> !"RUNNING".equals(e.getValue().path("status").asText()))
                .sorted(Comparator.comparingLong(e -> e.getValue().path("endTs").asLong(0)))
                .toList();
        int excess = finished.size() - MAX_FINISHED_DAGS;
        for (int i = 0; i < excess; i++) {
            dagStates.remove(finished.get(i).getKey());
        }
    }

    // ── Blackboard ────────────────────────────────────────────────────────────

    /** The kernel consumes blackboard.write; its blackboard.updated.* tells the page to query again. */
    private void onBbUpdated(KernelEvent ev) {
        lastActivity.set("Blackboard: " + ev.type().substring("blackboard.updated.".length()));
        broadcastMsg("bbChanged", KernelEvent.MAPPER.createObjectNode());
    }

    private void onBbQueryResult(KernelEvent ev) {
        String corrId = ev.correlationId();
        if (corrId != null) {
            var f = pendingBbQueries.remove(corrId);
            if (f != null) f.complete(ev.payload());
        }
    }

    // ── Logs ──────────────────────────────────────────────────────────────────

    /**
     * Follows logs/system.log: its last lines first (the tab is not empty on open), then each new
     * line as it is written. A line that is not "[ts] [LEVEL] [source] msg" continues the previous one.
     */
    private void tailSystemLog() {
        long pos = 0;
        String lastSource = "?";
        boolean first = true;
        while (true) {
            try {
                if (Files.exists(SYSTEM_LOG)) {
                    long size = Files.size(SYSTEM_LOG);
                    if (size < pos) pos = 0;                                   // rotated or truncated
                    if (first) pos = Math.max(0, size - 256 * 1024);            // backlog: the tail only
                    if (size > pos) {
                        byte[] chunk;
                        try (var ch = java.nio.channels.FileChannel.open(SYSTEM_LOG, StandardOpenOption.READ)) {
                            var buf = java.nio.ByteBuffer.allocate((int) Math.min(size - pos, 4 * 1024 * 1024));
                            ch.read(buf, pos);
                            chunk = Arrays.copyOf(buf.array(), buf.position());
                        }
                        int lastNl = -1;
                        for (int i = chunk.length - 1; i >= 0; i--) if (chunk[i] == '\n') { lastNl = i; break; }
                        if (lastNl >= 0) {                                      // whole lines only
                            String[] lines = new String(chunk, 0, lastNl + 1, StandardCharsets.UTF_8).split("\\R");
                            int from = first && pos > 0 ? 1 : 0;                // the first backlog line may be cut
                            for (int i = from; i < lines.length; i++) {
                                if (lines[i].isBlank()) continue;
                                var m = LOG_LINE.matcher(lines[i]);
                                if (m.matches()) {
                                    lastSource = m.group(3);
                                    publishLog(m.group(2), lastSource, m.group(4), logTime(m.group(1)), !first);
                                } else publishLog("INFO", lastSource, lines[i], System.currentTimeMillis(), !first);
                            }
                            pos += lastNl + 1;
                        }
                    }
                    first = false;
                }
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** "2026-12-02 02:03:16.312" (local time, as the LogInterceptor writes it) → epoch ms; now if unreadable. */
    static long logTime(String ts) {
        try {
            return java.time.LocalDateTime.parse(ts.replace(' ', 'T'))
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception e) { return System.currentTimeMillis(); }
    }

    private void publishLog(String level, String source, String text, long ts, boolean live) {
        try {
            ObjectNode entry = KernelEvent.MAPPER.createObjectNode();
            entry.put("level", level.toUpperCase()).put("source", source).put("message", trunc(text, 500))
                 .put("ts", ts);
            synchronized (logEntries) {
                logEntries.addLast(entry);
                if (logEntries.size() > 500) logEntries.removeFirst();
            }
            if (!live) return;                                          // the backlog reaches a page on connect
            String line = "data: " + KernelEvent.MAPPER.writeValueAsString(entry) + "\n\n";
            List<PrintWriter> dead = new ArrayList<>();
            for (PrintWriter w : logSseClients) {
                synchronized (w) { w.print(line); w.flush(); if (w.checkError()) dead.add(w); }
            }
            logSseClients.removeAll(dead);
        } catch (Exception ignored) {}
    }

    // ── Trace ─────────────────────────────────────────────────────────────────

    private void recordSpan(KernelEvent ev) {
        try {
            String tid = ev.traceId();
            ConcurrentLinkedDeque<ObjectNode> spans = traceSpans.computeIfAbsent(tid, k -> new ConcurrentLinkedDeque<>());
            ObjectNode span = KernelEvent.MAPPER.createObjectNode();
            span.put("spanId", ev.spanId() != null ? ev.spanId() : "")
                .put("traceId", tid).put("type", ev.type())
                .put("source", ev.source() != null ? ev.source() : "?")
                .put("payload", trunc(ev.payload() != null ? ev.payload() : "", 1024))
                .put("ts", System.currentTimeMillis());
            spans.addLast(span);
            if (spans.size() > 100) spans.pollFirst();
            synchronized (recentTraces) {
                recentTraces.remove(tid);
                recentTraces.addFirst(tid);
                while (recentTraces.size() > 50) recentTraces.pollLast();
            }
        } catch (Exception ignored) {}
    }

    // ── Plugin activity ───────────────────────────────────────────────────────

    private void trackPlugin(KernelEvent ev) {
        String src = owner(ev.source());
        if (src == null || src.isBlank()) return;
        ObjectNode ps = pluginStates.computeIfAbsent(src, k -> {
            ObjectNode n = KernelEvent.MAPPER.createObjectNode();
            n.put("id", k).put("type", "system").put("status", "active").put("eventCount", 0L);
            return n;
        });
        ps.put("lastTs", System.currentTimeMillis())
          .put("lastEvent", ev.type())
          .put("eventCount", ps.path("eventCount").asLong() + 1);
    }

    // ── Live event log ────────────────────────────────────────────────────────

    private void addToLiveLog(KernelEvent ev) {
        ObjectNode entry = KernelEvent.MAPPER.createObjectNode();
        entry.put("type", ev.type())
             .put("source", ev.source() != null ? ev.source() : "")
             .put("payload", trunc(ev.payload() != null ? ev.payload() : "", 2048))
             .put("session", ev.sessionId() != null ? ev.sessionId().substring(0, Math.min(8, ev.sessionId().length())) : "")
             .put("ts", System.currentTimeMillis());
        synchronized (liveEventLog) {
            liveEventLog.addLast(entry);
            if (liveEventLog.size() > 100) liveEventLog.removeFirst();
        }
        broadcastMsg("eventLog", entry);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HTTP Server & Handlers
    // ─────────────────────────────────────────────────────────────────────────

    HttpServer startHttpServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindHost, bindPort), 32);
        int actualPort = server.getAddress().getPort();
        server.createContext("/",              ex -> { if (allowRequest(ex, true, actualPort)) serveIndex(ex); });
        server.createContext("/events",        ex -> { if (allowRequest(ex, false, actualPort)) serveSSE(ex); });
        server.createContext("/log-events",    ex -> { if (allowRequest(ex, false, actualPort)) serveLogSSE(ex); });
        server.createContext("/api/state",     ex -> { if (allowRequest(ex, false, actualPort)) serveState(ex); });
        server.createContext("/api/blackboard",ex -> { if (allowRequest(ex, false, actualPort)) serveBlackboard(ex); });
        server.createContext("/api/logs",      ex -> { if (allowRequest(ex, false, actualPort)) serveLogs(ex); });
        server.createContext("/api/trace",     ex -> { if (allowRequest(ex, false, actualPort)) serveTrace(ex); });
        server.createContext("/api/export",    ex -> { if (allowRequest(ex, false, actualPort)) serveExport(ex); });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("[DASHBOARD] HTTP ready → http://" + bindHost + ":" + actualPort);
        if (authRequired) {
            System.out.println("[DASHBOARD] Auth required — open with token: http://"
                    + (isLoopbackHost(bindHost) ? bindHost : "<host>") + ":" + actualPort + "/?token=" + authToken);
        }
        return server;
    }

    static boolean isValidHostHeader(String hostHeader, String bindHost, int actualPort) {
        if (!isLoopbackHost(bindHost)) return hostHeader != null && !hostHeader.isBlank();
        if (hostHeader == null || hostHeader.isBlank()) return false;
        String h = hostHeader.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            if (close < 0) return false;
            String addr = h.substring(0, close + 1);
            return isLoopbackHost(addr);
        }
        int colon = h.lastIndexOf(':');
        String hostname = colon > 0 ? h.substring(0, colon) : h;
        return isLoopbackHost(hostname);
    }

    private boolean isAllowedOrigin(String origin, String hostHeader) {
        if (origin == null || origin.isBlank()) return true;
        if (!corsOrigin.isBlank() && origin.equals(corsOrigin)) return true;
        try {
            java.net.URI u = java.net.URI.create(origin);
            String oh = u.getHost();
            if (oh == null) return false;
            int op = u.getPort();
            String authority = op > 0 ? oh + ":" + op : oh;
            if (hostHeader != null && authority.equalsIgnoreCase(hostHeader.strip())) return true;
            if (isLoopbackHost(bindHost) && isLoopbackHost(oh)) {
                String expectedHost = hostHeader == null ? bindHost : hostHeader.strip();
                int expectedColon = expectedHost.lastIndexOf(':');
                int expectedPort = expectedColon > 0 ? Integer.parseInt(expectedHost.substring(expectedColon + 1)) : -1;
                return op < 0 || expectedPort < 0 || op == expectedPort;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean allowRequest(HttpExchange ex, boolean isIndex, int actualPort) throws IOException {
        applySecurityHeaders(ex);
        String hostHeader = ex.getRequestHeaders().getFirst("Host");
        if (!isValidHostHeader(hostHeader, bindHost, actualPort)) {
            ex.sendResponseHeaders(403, -1);
            ex.close();
            return false;
        }
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (!isAllowedOrigin(origin, hostHeader)) {
            ex.sendResponseHeaders(403, -1);
            ex.close();
            return false;
        }
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return false;
        }
        if (authRequired) {
            String token = extractAuthToken(ex);
            if (token == null || !constantTimeEquals(authToken, token)) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return false;
            }
            String q = ex.getRequestURI().getRawQuery();
            if (isIndex && q != null && q.contains("token=")) {
                ex.getResponseHeaders().add("Set-Cookie",
                        AUTH_COOKIE + "=" + authToken + "; HttpOnly; SameSite=Strict; Path=/");
            }
        }
        return true;
    }

    private void applySecurityHeaders(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Vary", "Origin");
        if (!corsOrigin.isBlank()) {
            h.set("Access-Control-Allow-Origin", corsOrigin);
            h.set("Access-Control-Allow-Headers", "Authorization, Content-Type");
        }
    }

    private static String extractAuthToken(HttpExchange ex) {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).strip();
        }
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String p = part.strip();
                if (p.startsWith(AUTH_COOKIE + "=")) return p.substring(AUTH_COOKIE.length() + 1).strip();
            }
        }
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) {
            for (String param : q.split("&")) {
                if (param.startsWith("token=")) {
                    return java.net.URLDecoder.decode(param.substring(6), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return java.security.MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private void serveIndex(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) { ex.sendResponseHeaders(405, -1); return; }
        
        String path = ex.getRequestURI().getPath();
        if (path.equals("/dashboard.css")) {
            ex.getResponseHeaders().set("Content-Type", "text/css; charset=utf-8");
            ex.sendResponseHeaders(200, cssBytes.length);
            try (var out = ex.getResponseBody()) { out.write(cssBytes); }
        } else {
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, htmlBytes.length);
            try (var out = ex.getResponseBody()) { out.write(htmlBytes); }
        }
    }

    private void serveSSE(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type",  "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        var pw = new PrintWriter(new OutputStreamWriter(ex.getResponseBody(), StandardCharsets.UTF_8));
        sseClients.add(pw);
        try {
            // Send initial state snapshot
            synchronized (pw) {
                pw.print("data: " + KernelEvent.MAPPER.writeValueAsString(buildSnapshot()) + "\n\n");
                pw.flush();
            }
            while (true) {
                Thread.sleep(15_000);
                synchronized (pw) { pw.print(": ping\n\n"); pw.flush(); if (pw.checkError()) break; }
            }
        } catch (InterruptedException ignored) {}
        sseClients.remove(pw);
    }

    private void serveLogSSE(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type",  "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        var pw = new PrintWriter(new OutputStreamWriter(ex.getResponseBody(), StandardCharsets.UTF_8));
        logSseClients.add(pw);
        // Send buffered log entries
        synchronized (pw) {
            synchronized (logEntries) {
                for (ObjectNode e : logEntries) {
                    try { pw.print("data: " + KernelEvent.MAPPER.writeValueAsString(e) + "\n\n"); } catch (Exception ignored) {}
                }
            }
            pw.flush();
        }
        try {
            while (true) {
                Thread.sleep(20_000);
                synchronized (pw) { pw.print(": ping\n\n"); pw.flush(); if (pw.checkError()) break; }
            }
        } catch (InterruptedException ignored) {}
        logSseClients.remove(pw);
    }

    private void serveState(HttpExchange ex) throws IOException {
        try { sendJson(ex, KernelEvent.MAPPER.writeValueAsString(buildSnapshot())); }
        catch (Exception e) { sendJson(ex, "{}"); }
    }

    private void serveBlackboard(HttpExchange ex) throws IOException {
        // Try live query if kernel is up
        if (kernelOut != null) {
            try {
                String corrId = UUID.randomUUID().toString();
                var future = new CompletableFuture<String>();
                pendingBbQueries.put(corrId, future);
                String qPayload = "{}";                                     // no filter: every scope
                KernelEvent qEv = KernelEvent.withCorrelation("blackboard.query", qPayload, "dashboard", corrId, null);
                synchronized (kernelOut) { KernelEvent.writeFrame(kernelOut, KernelEvent.MAPPER.writeValueAsString(qEv)); }
                String result = future.get(4, TimeUnit.SECONDS);
                if (result != null) {                                       // {"entries":[...]} → the page's rows
                    bbCache.clear();
                    for (JsonNode e : KernelEvent.MAPPER.readTree(result).path("entries")) {
                        ObjectNode row = KernelEvent.MAPPER.createObjectNode();
                        String scope = e.path("scope").asText("global"), scopeId = e.path("scopeId").asText("");
                        String key = e.path("key").asText("?");
                        row.put("compositeKey", scope + ":" + scopeId + ":" + key).put("key", key)
                           .put("scope", scope).put("scopeId", scopeId).put("value", e.path("value").asText(""))
                           .put("author", e.path("author").asText("")).put("version", e.path("version").asLong(0))
                           .put("updatedTs", e.path("updatedAt").asLong(0));
                        if (e.has("tags")) row.set("tags", e.get("tags"));
                        bbCache.put(row.path("compositeKey").asText(), row);
                    }
                }
                sendJson(ex, buildBbJson());
                return;
            } catch (Exception ignored) {}
        }
        sendJson(ex, buildBbJson());
    }

    private void serveLogs(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String[] parts = path.split("/");
        if (parts.length >= 4) {
            String pluginName = parts[3];
            serveLogFile(ex, pluginName);
        } else {
            // Return list of available log files
            try {
                ArrayNode list = KernelEvent.MAPPER.createArrayNode();
                if (Files.exists(logsDir)) {
                    try (var stream = Files.list(logsDir)) {
                        stream.filter(p -> p.toString().endsWith(".log"))
                              .map(p -> p.getFileName().toString())
                              .sorted()
                              .forEach(list::add);
                    }
                }
                sendJson(ex, KernelEvent.MAPPER.writeValueAsString(list));
            } catch (Exception e) { sendJson(ex, "[]"); }
        }
    }

    static Path resolveLogFileSafe(Path dir, String name) throws IOException {
        SafePath.requireSafeId(name);
        Path logPath = SafePath.resolveWithin(dir, name);
        if (!Files.exists(logPath) && !name.endsWith(".log")) {
            logPath = SafePath.resolveWithin(dir, name + ".log");
        }
        return logPath;
    }

    private void serveLogFile(HttpExchange ex, String name) throws IOException {
        try {
            Path logPath = resolveLogFileSafe(logsDir, name);
            if (!Files.isRegularFile(logPath)) { sendJson(ex, "[]"); return; }
            List<String> lines = Files.readAllLines(logPath, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - 500);
            ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
            for (int i = start; i < lines.size(); i++) arr.add(lines.get(i));
            sendJson(ex, KernelEvent.MAPPER.writeValueAsString(arr));
        } catch (IllegalArgumentException | SecurityException e) {
            byte[] body = formatErrorJson("invalid log name").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(400, body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
        } catch (Exception e) { sendJson(ex, "[]"); }
    }

    private void serveTrace(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String[] parts = path.split("/");
        try {
            if (parts.length >= 4) {
                String traceId = parts[3];
                var spans = traceSpans.get(traceId);
                if (spans == null) { sendJson(ex, "[]"); return; }
                ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
                spans.forEach(arr::add);
                sendJson(ex, KernelEvent.MAPPER.writeValueAsString(arr));
            } else {
                // List recent traces
                ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
                synchronized (recentTraces) {
                    for (String tid : recentTraces) {
                        ObjectNode t = KernelEvent.MAPPER.createObjectNode();
                        t.put("traceId", tid);
                        var spans = traceSpans.get(tid);
                        t.put("spanCount", spans != null ? spans.size() : 0);
                        if (spans != null && !spans.isEmpty()) {
                            t.put("firstTs", spans.peekFirst().path("ts").asLong());
                            t.put("lastTs",  spans.peekLast().path("ts").asLong());
                        }
                        arr.add(t);
                    }
                }
                sendJson(ex, KernelEvent.MAPPER.writeValueAsString(arr));
            }
        } catch (Exception e) { sendJson(ex, "[]"); }
    }

    private void serveExport(HttpExchange ex) throws IOException {
        try {
            ObjectNode data = KernelEvent.MAPPER.createObjectNode();
            data.put("timestamp", System.currentTimeMillis());
            data.set("metrics", buildSnapshot());
            
            ArrayNode bbArr = KernelEvent.MAPPER.createArrayNode();
            bbCache.values().forEach(bbArr::add);
            data.set("blackboard", bbArr);

            ArrayNode logArr = KernelEvent.MAPPER.createArrayNode();
            synchronized (logEntries) { logEntries.forEach(logArr::add); }
            data.set("logs", logArr);

            ObjectNode trNode = KernelEvent.MAPPER.createObjectNode();
            traceSpans.forEach((tid, list) -> {
                ArrayNode spansArr = KernelEvent.MAPPER.createArrayNode();
                list.forEach(spansArr::add);
                trNode.set(tid, spansArr);
            });
            data.set("traces", trNode);

            sendJson(ex, KernelEvent.MAPPER.writeValueAsString(data));
        } catch (Exception e) {
            sendJson(ex, formatErrorJson(e.getMessage()));
        }
    }

    static String formatErrorJson(String message) {
        try {
            return KernelEvent.MAPPER.writeValueAsString(Map.of("error", message == null ? "error" : message));
        } catch (Exception ex) {
            return "{\"error\":\"internal error\"}";
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Metrics broadcast
    // ─────────────────────────────────────────────────────────────────────────

    private void startMetricsBroadcast() {
        Thread.ofVirtual().start(() -> {
            while (true) {
                try {
                    Thread.sleep(1_000);
                    pruneEventTimes();
                    ObjectNode stats = KernelEvent.MAPPER.createObjectNode();
                    stats.put("kind", "stats");
                    stats.put("uptime",      System.currentTimeMillis() - START_TS);
                    stats.put("totalEvents", totalEvents.get());
                    stats.put("errorCount",  errorCount.get());
                    stats.put("activeAgents",   agentCards.values().stream().filter(c -> !"IDLE".equals(c.path("status").asText())).count());
                    stats.put("loadedPlugins",  pluginStates.size());
                    stats.put("activeMissions", missionStates.size());
                    stats.put("lastActivity",   lastActivity.get());
                    // Events/sec window
                    long now = System.currentTimeMillis();
                    int[] buckets = new int[60];
                    for (Long ts : eventTimes) { int age = (int)((now - ts) / 1000); if (age < 60) buckets[age]++; }
                    ArrayNode eps = KernelEvent.MAPPER.createArrayNode();
                    for (int i = 59; i >= 0; i--) eps.add(buckets[i]);
                    stats.set("eventsPerSec", eps);
                    // Latency
                    synchronized (latencySamples) {
                        stats.put("avgLatency", (long) latencySamples.stream().mapToLong(Long::longValue).average().orElse(0));
                        ArrayNode latArr = KernelEvent.MAPPER.createArrayNode();
                        latencySamples.forEach(latArr::add);
                        stats.set("latencySamples", latArr);
                    }
                    broadcast(KernelEvent.MAPPER.writeValueAsString(stats));
                } catch (Exception ignored) {}
            }
        });
    }

    private void pruneEventTimes() {
        long cut = System.currentTimeMillis() - 61_000;
        while (!eventTimes.isEmpty() && eventTimes.peekFirst() < cut) eventTimes.pollFirst();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Snapshot & helpers
    // ─────────────────────────────────────────────────────────────────────────

    private ObjectNode buildSnapshot() {
        ObjectNode s = KernelEvent.MAPPER.createObjectNode();
        s.put("kind", "snapshot");
        s.put("uptime",       System.currentTimeMillis() - START_TS);
        s.put("totalEvents",  totalEvents.get());
        s.put("errorCount",   errorCount.get());
        s.put("loadedPlugins",pluginStates.size());
        s.put("activeAgents", agentCards.values().stream().filter(c -> !"IDLE".equals(c.path("status").asText())).count());
        s.put("activeMissions", missionStates.size());
        s.put("lastActivity", lastActivity.get());
        
        synchronized (latencySamples) {
            s.put("avgLatency", (long) latencySamples.stream().mapToLong(Long::longValue).average().orElse(0));
            ArrayNode latArr = KernelEvent.MAPPER.createArrayNode();
            latencySamples.forEach(latArr::add);
            s.set("latencySamples", latArr);
        }

        ArrayNode agents = KernelEvent.MAPPER.createArrayNode(); agentCards.values().forEach(agents::add);
        s.set("agents", agents);
        ArrayNode missions = KernelEvent.MAPPER.createArrayNode(); missionStates.values().forEach(missions::add);
        s.set("missions", missions);
        ArrayNode dags = KernelEvent.MAPPER.createArrayNode(); dagStates.values().forEach(dags::add);
        s.set("dags", dags);
        ArrayNode caps = KernelEvent.MAPPER.createArrayNode(); capStates.values().forEach(caps::add);
        s.set("capabilities", caps);
        ArrayNode plugins = KernelEvent.MAPPER.createArrayNode(); pluginStates.values().forEach(plugins::add);
        s.set("plugins", plugins);
        // Live event log
        ArrayNode evLog = KernelEvent.MAPPER.createArrayNode();
        synchronized (liveEventLog) { liveEventLog.forEach(evLog::add); }
        s.set("eventLog", evLog);
        return s;
    }

    private String buildBbJson() {
        try {
            ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
            bbCache.values().forEach(arr::add);
            return KernelEvent.MAPPER.writeValueAsString(arr);
        } catch (Exception e) { return "[]"; }
    }

    private void broadcastMsg(String kind, ObjectNode data) {
        try {
            ObjectNode msg = KernelEvent.MAPPER.createObjectNode();
            msg.put("kind", kind);
            msg.set("data", data);
            broadcast(KernelEvent.MAPPER.writeValueAsString(msg));
        } catch (Exception ignored) {}
    }

    /** Separator of a plugin's short-lived helper connection (KernelClient: "<pluginId>.client-<suffix>"). */
    static final String CLIENT_SEP = ".client-";

    /** The plugin a connection belongs to: a helper connection counts as its owning plugin, not a node of its own. */
    static String owner(String id) {
        if (id == null) return null;
        int i = id.lastIndexOf(CLIENT_SEP);
        return i > 0 ? id.substring(0, i) : id;
    }

    private void broadcastParticle(String src, String dst, String color, String label) {
        try {
            ObjectNode msg = KernelEvent.MAPPER.createObjectNode();
            msg.put("kind", "particle")
               .put("src",   src   != null ? owner(src) : "?")
               .put("dst",   dst   != null ? owner(dst) : "kernel")
               .put("color", color != null ? color : "#94a3b8")
               .put("label", trunc(label != null ? label : "", 25));
            broadcast(KernelEvent.MAPPER.writeValueAsString(msg));
        } catch (Exception ignored) {}
    }

    private void broadcast(String data) {
        String line = "data: " + data + "\n\n";
        List<PrintWriter> dead = new ArrayList<>();
        for (PrintWriter w : sseClients) {
            synchronized (w) { w.print(line); w.flush(); if (w.checkError()) dead.add(w); }
        }
        sseClients.removeAll(dead);
    }

    private void sendJson(HttpExchange ex, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        try (var out = ex.getResponseBody()) { out.write(body); }
    }

    private String eventColor(String type) {
        if (type.startsWith("chat."))        return "#6366f1";
        if (type.startsWith("capability.") || type.startsWith("tool.")) return "#22d3ee";
        if (type.startsWith("agent."))       return "#a78bfa";
        if (type.startsWith("workflow."))    return "#f59e0b";
        if (type.startsWith("blackboard.")) return "#fb923c";
        if (type.contains("error"))          return "#ef4444";
        return "#94a3b8";
    }

    private String trunc(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /**
     * Pre-populates plugin and agent cards from the kernel catalog (system.capability.list)
     * instead of reading other plugins' plugin.json files. Requested once connected
     * (PluginBase onConnected hook), and again on every system.catalog.ready.
     */
    private void requestCatalog() {
        OutputStream out = kernelOut;
        if (out == null) return;
        String corrId = UUID.randomUUID().toString();
        var future = new CompletableFuture<String>();
        pendingBbQueries.put(corrId, future);
        future.orTimeout(10, TimeUnit.SECONDS)
              .whenComplete((payload, err) -> {
                  pendingBbQueries.remove(corrId);
                  if (payload != null) applyCatalog(payload);
              });
        PluginBase.publishSafe(KernelEvent.withCorrelation("capability.invoke",
                "{\"name\":\"system.capability.list\"}", ID, corrId, null), out);
    }

    private void applyCatalog(String payload) {
        try {
            JsonNode p    = KernelEvent.MAPPER.readTree(payload);
            JsonNode list = KernelEvent.MAPPER.readTree(p.path("result").asText("[]"));
            for (JsonNode cap : list) {
                String id   = cap.path("provider").asText("");
                String type = cap.path("type").asText("");
                if (id.isEmpty() || type.isEmpty()) continue;
                ObjectNode ps = KernelEvent.MAPPER.createObjectNode();
                ps.put("id", id).put("type", type).put("status", "registered")
                  .put("lastTs", System.currentTimeMillis()).put("eventCount", 0L);
                if (pluginStates.putIfAbsent(id, ps) == null) broadcastMsg("pluginUpdate", ps);
                if ("agent".equals(type) && !agentCards.containsKey(id))
                    broadcastMsg("agentUpdate", agentCards.computeIfAbsent(id, this::initAgentCard));
            }
        } catch (Exception ignored) {}
    }
}
