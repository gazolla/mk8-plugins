///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.xerial:sqlite-jdbc:3.46.1.3
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES WorkflowStore.java
//SOURCES PlanReader.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * WorkflowEngine — executes multi-task DAGs with parallel layers, data binding, and
 * failure policies. Ported from MK7 (system/workflow-engine + system/workflow-gateway),
 * merged into a single MK8 plugin.
 *
 * Self-contained — depends only on the kernel's shared contracts (capability routing,
 * blackboard, chat.response). It does NOT touch agent/ or kernel/: agents discover
 * system.workflow.submit automatically via SkillLoader (it is a non-internal system
 * capability), the kernel's CapabilityInterceptor routes task invokes/results by
 * correlationId, and the final DAG result is delivered straight to the user as a
 * chat.response (the console already renders it). No shared-runtime change required.
 *
 * Durability: every workflow and task state change is written to SQLite (WorkflowStore,
 * data/workflows.db) before the matching invoke is published. On start-up (PluginBase
 * onConnected) RUNNING workflows are resumed: DONE tasks keep their outputs (re-written to
 * the blackboard), an interrupted AWAITING task is re-dispatched only if its capability is
 * idempotent (system.capability.list) or the DAG declared onFailure retryTask — otherwise it
 * FAILS with "interrupted by workflow engine restart" (never sends the same e-mail twice).
 * A provider that falls mid-call answers "outcome": "unknown" (the kernel says so): the work may
 * have been done, so retryTask repeats it only if the capability is idempotent.
 * Answers whose correlationId is not the task's active one (late answers) are ignored.
 *
 * A new plan (submit, routine.save) is read by PlanReader: corrected when only one reading is left,
 * else sent back to its author with everything that is wrong. Stored plans are read as they are.
 *
 * Events consumed via subscription: capability.system.workflow.submit/status/cancel, workflow.cancel
 * Events received via kernel pendingRoutes: capability.result, capability.error (targeted)
 * Events published: capability.invoke, chat.response, workflow.dag.task.{start,done,failed},
 *                   workflow.dag.{result,partial,error,cancelled}, blackboard.write, blackboard.purge
 *
 * Routines (Fase 15): system.workflow.routine.save/list/run/delete keep named DAGs that the
 * engine itself runs on a schedule ("at" HH:MM daily, "everyHours", or "onceAt" — one run at a
 * date and time, e.g. a reminder; deleted once it ran DONE) — no LLM per run. A run
 * goes through the same gate as a submit, as the routine's owner (its budget, allow-list and
 * standing agreements; never an approvalId), and its outcome is kept on the routine. A run is
 * announced with "routine" and "owner" and an empty originAgent, so it wakes no agent; it never
 * counts as a repeated pattern. maxFailures failed runs in a row suspend the routine.
 *
 * Concurrency model: each WorkflowState is synchronized independently.
 * Tasks within a workflow are settled inside synchronized(wf) using a fixed-point loop.
 * Tasks across different workflows run concurrently without contention.
 */
public class WorkflowEngine {

    static final String SOURCE_ID = "workflow";

    // ── Domain model ──────────────────────────────────────────────────────────

    enum TaskStatus { PENDING, AWAITING, DONE, FAILED, SKIPPED }

    static class TaskState {
        final String id;
        final String capability;
        final JsonNode inputTemplate;
        final List<String> dependsOn;
        final String onFailureAction;     // "fail" | "retryTask" | "skipTask"
        final int    maxAttempts;         // total dispatch attempts (initial + retries)
        final String onDependencyFailure; // "fail" | "skip" | "skipWithNull"

        volatile TaskStatus status = TaskStatus.PENDING;
        String output;       // raw capability.result payload
        int    retryCount = 0;
        String activeCorrId; // correlationId of the invoke this task is waiting for

        TaskState(String id, String capability, JsonNode inputTemplate,
                  List<String> dependsOn, JsonNode onFailureNode, String onDepFail) {
            this.id            = id;
            this.capability    = capability;
            this.inputTemplate = inputTemplate;
            this.dependsOn     = dependsOn != null ? dependsOn : List.of();

            if (onFailureNode != null && onFailureNode.has("action")) {
                this.onFailureAction = onFailureNode.get("action").asText("fail");
                this.maxAttempts     = onFailureNode.has("maxAttempts")
                        ? onFailureNode.get("maxAttempts").asInt(1) : 1;
            } else {
                this.onFailureAction = "fail";
                this.maxAttempts     = 1;
            }
            this.onDependencyFailure = (onDepFail != null && !onDepFail.isBlank()) ? onDepFail : "fail";
        }
    }

    static class WorkflowState {
        final String workflowId;
        final String correlationId;
        final String sessionId;
        final String originAgent;   // plugin that submitted the DAG (source of the submit invoke)
        final SequencedMap<String, TaskState> tasks;
        final Map<String, String> corrToTask = new ConcurrentHashMap<>(); // taskCorrId → taskId
        volatile boolean cancelled = false;

        WorkflowState(String workflowId, String correlationId, String sessionId, String originAgent,
                      SequencedMap<String, TaskState> tasks) {
            this.workflowId    = workflowId;
            this.correlationId = correlationId;
            this.sessionId     = sessionId;
            this.originAgent   = originAgent;
            this.tasks         = tasks;
        }

        boolean isTerminal() {
            return tasks.values().stream().allMatch(t ->
                    t.status == TaskStatus.DONE
                    || t.status == TaskStatus.FAILED
                    || t.status == TaskStatus.SKIPPED);
        }
        boolean hasFailures() { return tasks.values().stream().anyMatch(t -> t.status == TaskStatus.FAILED); }
        boolean hasSkipped()  { return tasks.values().stream().anyMatch(t -> t.status == TaskStatus.SKIPPED); }
    }

    // ── Global state ──────────────────────────────────────────────────────────

    static final Map<String, WorkflowState> workflows      = new ConcurrentHashMap<>();
    static final Map<String, String>        corrToWf       = new ConcurrentHashMap<>(); // taskCorrId → workflowId
    static volatile WorkflowStore           store;                                      // durable state
    static final Pattern                    BINDING        = PlanReader.BINDING;
    static final long                       RETENTION_MS   = 7L * 24 * 3600 * 1000;      // finished workflows kept
    static final String                     INTERRUPTED    = "interrupted by workflow engine restart";
    static final long                       LOCK_WAIT_MS   = 10_000;   // a restart may overlap the old process' exit
    static final int                        STATUS_OUTPUT_MAX = 2000;  // per task, in system.workflow.status
    static final String                     BUDGET_CAP     = "budget.authorize";
    static final int                        PATTERN_MIN_COUNT = 3;     // system.workflow.patterns default
    // Admits a DAG: every capability has a provider, and the budget lets the submitter run it
    // (and spends it); null = allowed, otherwise the reason. Tests replace it; see admit.
    interface Gate { String check(String subject, JsonNode dag, String approvalId); }
    static volatile Gate authorize = WorkflowEngine::admit;
    // Single writer per resource: workflowId → the resources it writes, for every RUNNING workflow.
    static final Map<String, Set<String>> held = new ConcurrentHashMap<>();
    static final Set<String> RESOURCE_FIELDS = Set.of("path", "file", "filename", "target", "dest");
    // Whether a plugin id is an agent (kernel catalog). Agents tell the user themselves through
    // their eventTriggers; for any other submitter the engine answers the chat directly.
    static volatile Predicate<String>       isAgent        = WorkflowEngine::catalogListsAgent;
    // "no provider for …" when a DAG names a capability the catalog lacks; null otherwise or when unknown.
    static volatile Function<JsonNode, String> providers   = WorkflowEngine::unprovidedNow;
    // The catalog a new plan is checked against (PlanReader); null = unknown: names and inputs are not
    // checked and broken JSON is not repaired. main() connects it to the kernel.
    static volatile Supplier<JsonNode> planCatalog = () -> null;
    /** Which capabilities may be repeated when nobody knows if they ran; replaced in tests. */
    static volatile Supplier<Predicate<String>> idempotent = WorkflowEngine::idempotentCapabilities;

    // ── Routines ──
    static final String ROUTINE_PREFIX = "routine:";              // correlationId of a routine run
    static final Pattern ROUTINE_NAME  = Pattern.compile("^[a-z0-9][a-z0-9-]{1,60}$");
    static final int ROUTINE_SUMMARY_MAX = 1000;
    static volatile Supplier<LocalDateTime> clock = LocalDateTime::now;
    static volatile int routineTickSeconds = 60, maxFailures = 3;
    static volatile Set<String> routineManagers = Set.of();       // may run/delete anyone's routine
    static volatile OutputStream schedulerOut;                    // the current connection
    static final java.util.concurrent.atomic.AtomicBoolean schedulerStarted = new java.util.concurrent.atomic.AtomicBoolean();

    // ── Entry point ───────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        log("Starting (persistent)...");
        store = WorkflowStore.open(dbPath(), LOCK_WAIT_MS);   // refuses if another engine owns the db
        JsonNode cfg = KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("routines");
        routineTickSeconds = Math.max(5, cfg.path("tickSeconds").asInt(60));
        maxFailures        = Math.max(1, cfg.path("maxFailures").asInt(3));
        Set<String> managers = new HashSet<>();
        cfg.path("managers").forEach(m -> managers.add(m.asText()));
        routineManagers = Set.copyOf(managers);
        planCatalog = WorkflowEngine::catalogNow;
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, WorkflowEngine::handle,
                out -> { recover(out, idempotentCapabilities()); startScheduler(out); });
    }

    /** MK8_WORKFLOW_DB, else <Kiwi project>/data/workflows.db. */
    static Path dbPath() {
        String env = System.getenv("MK8_WORKFLOW_DB");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("data/workflows.db");
    }

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        switch (event.type()) {
            case "capability.system.workflow.submit" -> handleSubmit(event, out);
            case "capability.system.workflow.status" -> handleStatus(event, out);
            case "capability.system.workflow.cancel" -> handleCancelCapability(event, out);
            case "capability.system.workflow.patterns" -> handlePatterns(event, out);
            case "capability.system.workflow.routine.save"   -> handleRoutineSave(event, out);
            case "capability.system.workflow.routine.list"   -> handleRoutineList(event, out);
            case "capability.system.workflow.routine.run"    -> handleRoutineRun(event, out);
            case "capability.system.workflow.routine.delete" -> handleRoutineDelete(event, out);
            case "workflow.cancel"                    -> handleCancel(event, out);
            case "capability.result"                  -> handleTaskResult(event, out, false);
            case "capability.error"                   -> handleTaskResult(event, out, true);
            default -> { /* ignored (incl. capability.bid.request — PluginBase auto-handles) */ }
        }
    }

    // ── system.workflow.submit (absorbed gateway) ─────────────────────────────

    static void handleSubmit(KernelEvent event, OutputStream out) throws Exception {
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            // The agent's CapabilityRouter wraps args as {name, input:{dag}}; tolerate both
            // that and a flat {dag}. The LLM may also pass the DAG itself as a JSON string.
            JsonNode input = payload.has("input") ? payload.get("input") : payload;
            String approvalId = input.hasNonNull("approvalId") ? input.get("approvalId").asText() : null;
            JsonNode given = input.has("dag") ? input.get("dag") : input;
            var plan = new PlanReader(planCatalog.get()).read(given);
            String notRun = notRun(plan, approvalId != null, given, "system.workflow.submit");
            if (notRun != null) {
                log("plan not started from=" + event.source() + ": " + notRun);
                replyError(event, notRun, out);
                return;
            }
            JsonNode dag = plan.dag();
            if (!plan.repairs().isEmpty()) log("plan repaired from=" + event.source() + ": " + String.join("; ", plan.repairs()));
            GATE_SESSION.set(event.sessionId());
            String denied;
            try { denied = authorize.check(event.source(), dag, approvalId); } finally { GATE_SESSION.remove(); }
            if (denied != null) {
                log("dag refused from=" + event.source() + ": " + denied);
                replyError(event, denied.startsWith("no provider") ? denied : "budget: " + denied, out);
                return;
            }

            String wfId      = UUID.randomUUID().toString();
            String wfCorrId  = UUID.randomUUID().toString();
            String sessionId = event.sessionId();
            int    taskCount = dag.get("tasks").size();

            // Track active_workflow so system.workflow.status (and any UI) can find it.
            if (sessionId != null && !sessionId.isBlank()) {
                String bb = KernelEvent.MAPPER.writeValueAsString(Map.of(
                        "key", "active_workflow", "scope", "session", "scopeId", sessionId,
                        "value", wfId, "ttl", 1800, "tags", List.of("workflow")));
                PluginBase.publishSafe(KernelEvent.of("blackboard.write", bb, SOURCE_ID), out);
            }

            // Immediate confirmation back to the caller (routed by correlationId).
            String busy = conflict(resources(dag)).orElse(null);
            String confirmation = busy == null
                    ? "Background workflow started (id: " + wfId + ") with " + taskCount
                      + " task(s). I'll report the result here when it finishes."
                    : "Background workflow queued (id: " + wfId + ") with " + taskCount + " task(s): " + busy
                      + "; it starts when that one finishes, and I'll report the result here.";
            if (!plan.repairs().isEmpty()) confirmation += " The plan was repaired first: " + String.join("; ", plan.repairs()) + ".";
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", confirmation)),
                    SOURCE_ID, event.correlationId(), sessionId), out);

            // The kernel delivers the invoke with the caller as source.
            startWorkflow(dag, wfId, wfCorrId, sessionId, event.source(), out);

        } catch (Exception e) {
            replyError(event, "workflow submit failed: " + e.getMessage(), out);
        }
    }

    /**
     * What to do with a refused plan: a slip is corrected where it was made, not handed over as a failure.
     * A plan a model wrote comes as text and is sent again by name ({@code cap}); one that comes as an object was
     * made by a program — an agent's background delegation — and its model knows only the call it made.
     */
    static String again(JsonNode given, String cap) {
        return (given.isTextual() ? " yourself, now: call " + cap + " again with the whole plan corrected. No tool failed and no colleague is needed for this;"
                : " yourself, now: make the same call again, with its fields corrected. The work has not begun, so do not tell anyone it is under way;")
                + " only if a second try is refused is it a problem to hand over.";
    }

    /** Why a plan does not run as read — for the model that wrote it, with all it needs to answer; null = it runs. */
    static String notRun(PlanReader.Result plan, boolean approved, JsonNode given, String cap) {
        if (plan.status() == PlanReader.Status.REFUSED) {
            StringBuilder s = new StringBuilder("Nothing was started: the plan has " + (plan.problems().size() == 1 ? "a mistake" : "mistakes") + " its author can correct. ");
            int n = 0;
            for (String p : plan.problems()) s.append(++n).append(") ").append(p).append(". ");
            return s + "Correct " + (n == 1 ? "it" : "all of them") + again(given, cap);
        }
        String repairs = String.join("; ", plan.repairs());
        if (approved && !repairs.isEmpty())
            return "Nothing was started: the approved plan needs a correction (" + repairs + "), and an approved plan is not changed. "
                    + "Ask for the approval of the corrected plan: " + plan.dag();
        if (plan.status() == PlanReader.Status.SUGGEST)
            return "Nothing was started: the plan needed a correction (" + repairs + ") that its author must confirm. "
                    + "Compare it with what you meant: if it is right, call " + cap + " now with exactly this plan, else with yours corrected"
                    + " (no colleague is needed for this): " + plan.dag();
        return null;
    }

    static void startWorkflow(JsonNode dag, String workflowId, String correlationId,
                              String sessionId, String originAgent, OutputStream out) throws Exception {
        log("dag received workflowId=" + workflowId + " tasks=" + dag.get("tasks").size()
                + " from=" + originAgent);
        SequencedMap<String, TaskState> tasks = parseTasks(dag);

        var cycle = detectCycle(tasks);
        if (cycle.isPresent()) {
            store.createWorkflow(workflowId, correlationId, sessionId, originAgent, "ERROR", dag.toString(), List.of());
            log("cycle detected workflowId=" + workflowId + " nodes=" + cycle.get());
            var wf = new WorkflowState(workflowId, correlationId, sessionId, originAgent, tasks);
            String summary = "❌ Workflow " + workflowId + " rejected: cycle detected among tasks " + cycle.get();
            var result = outcome(wf, "ERROR", summary);
            result.put("reason", "cycle detected");
            result.put("cycle",  cycle.get());
            announce(wf, "workflow.dag.error", result, out);
            return;
        }

        Set<String> res = resources(dag);
        var busy = conflict(res);
        store.createWorkflow(workflowId, correlationId, sessionId, originAgent, busy.isPresent() ? "WAITING" : "RUNNING",
                dag.toString(), List.copyOf(tasks.keySet()));
        if (busy.isPresent()) {                       // started by startWaiting() when the resource is free
            log("workflow " + workflowId + " WAITING: " + busy.get());
            return;
        }
        run(new WorkflowState(workflowId, correlationId, sessionId, originAgent, tasks), res, out);
    }

    static void run(WorkflowState wf, Set<String> res, OutputStream out) throws Exception {
        held.put(wf.workflowId, res);
        workflows.put(wf.workflowId, wf);
        synchronized (wf) { advance(wf, out); }
    }

    // ── Resource leases (single writer per resource) ──────────────────────────

    /**
     * What a DAG writes: its explicit "resources" plus every task input field named path, file,
     * filename, target or dest — normalized (slashes, case, a leading ./ or workspace/), so two
     * spellings of one file are one resource. A DAG that writes nothing holds nothing.
     */
    static Set<String> resources(JsonNode dag) {
        Set<String> res = new TreeSet<>();
        dag.path("resources").forEach(r -> { if (r.isTextual()) res.add(normalizeResource(r.asText())); });
        for (JsonNode t : dag.path("tasks"))
            t.path("input").fields().forEachRemaining(f -> {
                if (RESOURCE_FIELDS.contains(f.getKey().toLowerCase(Locale.ROOT)) && f.getValue().isTextual()
                        && !f.getValue().asText().isBlank() && !f.getValue().asText().contains("{{"))
                    res.add(normalizeResource(f.getValue().asText()));
            });
        res.remove("");
        return res;
    }

    static String normalizeResource(String r) {
        String s = r.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (s.startsWith("./")) s = s.substring(2);
        if (s.startsWith("workspace/")) s = s.substring("workspace/".length());
        return s;
    }

    /** "resource X is held by workflow Y" when a RUNNING workflow writes one of {@code wanted}. */
    static Optional<String> conflict(Set<String> wanted) {
        for (var e : held.entrySet())
            for (String r : wanted)
                if (e.getValue().contains(r)) return Optional.of("resource " + r + " is held by workflow " + e.getKey());
        return Optional.empty();
    }

    /** Starts every WAITING workflow (oldest first) whose resources are free now. */
    static synchronized void startWaiting(OutputStream out) {
        try {
            for (var row : store.waiting()) {
                JsonNode dag = KernelEvent.MAPPER.readTree(row.dagJson());
                Set<String> res = resources(dag);
                if (conflict(res).isPresent()) continue;
                store.setWorkflowStatus(row.workflowId(), "RUNNING");
                log("workflow " + row.workflowId() + " resources free → RUNNING");
                run(new WorkflowState(row.workflowId(), row.correlationId(), row.sessionId(), row.originAgent(),
                        parseTasks(dag)), res, out);
            }
        } catch (Exception e) {
            Log.rawError("[WORKFLOW] starting waiting workflows failed: " + e.getMessage());
        }
    }

    /** Builds the task states of a DAG (also used to rebuild a workflow after a restart). */
    static SequencedMap<String, TaskState> parseTasks(JsonNode dag) {
        SequencedMap<String, TaskState> tasks = new LinkedHashMap<>();
        for (var t : dag.get("tasks")) {
            var id         = t.get("id").asText();
            var capability = t.get("capability").asText();
            var input      = t.has("input") ? t.get("input") : KernelEvent.MAPPER.createObjectNode();

            var deps = new ArrayList<String>();
            if (t.has("dependsOn")) t.get("dependsOn").forEach(d -> deps.add(d.asText()));

            var onFailure = t.has("onFailure")           ? t.get("onFailure")                  : null;
            var onDepFail = t.has("onDependencyFailure") ? t.get("onDependencyFailure").asText(): "fail";

            tasks.put(id, new TaskState(id, capability, input, deps, onFailure, onDepFail));
        }
        return tasks;
    }

    // ── Recovery (after a restart) ────────────────────────────────────────────

    /**
     * Resumes every RUNNING workflow from the store. {@code idempotent} tells which capabilities
     * may safely be invoked again for a task that was in flight when the engine stopped.
     */
    static void recover(OutputStream out, Predicate<String> idempotent) {
        try {
            int pruned = store.pruneFinished(RETENTION_MS);
            if (pruned > 0) log("pruned " + pruned + " finished workflow(s) older than 7 days");
            for (var row : store.running()) {
                var wf = new WorkflowState(row.workflowId(), row.correlationId(), row.sessionId(), row.originAgent(),
                        parseTasks(KernelEvent.MAPPER.readTree(row.dagJson())));
                synchronized (wf) {
                    for (TaskState t : wf.tasks.values()) {
                        var saved = row.tasks().get(t.id);
                        if (saved == null) continue;
                        t.status     = TaskStatus.valueOf(saved.status());
                        t.output     = saved.output();
                        t.retryCount = saved.retryCount();
                        if (t.status == TaskStatus.DONE && t.output != null) writeTaskOutput(wf, t.id, t.output, out);
                        if (t.status != TaskStatus.AWAITING) continue;
                        if (idempotent.test(t.capability) || "retryTask".equals(t.onFailureAction)) {
                            t.status = TaskStatus.PENDING;   // re-dispatched by advance() below
                            log("recover: task " + t.id + " re-dispatched workflowId=" + wf.workflowId);
                        } else {
                            t.status = TaskStatus.FAILED;
                            t.output = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", INTERRUPTED));
                            log("recover: task " + t.id + " FAILED (" + INTERRUPTED + ") workflowId=" + wf.workflowId);
                            PluginBase.publishSafe(KernelEvent.of("workflow.dag.task.failed",
                                    taskEvent(wf.workflowId, t.id), SOURCE_ID), out);
                        }
                        persist(wf, t);
                    }
                    workflows.put(wf.workflowId, wf);
                    held.put(wf.workflowId, resources(KernelEvent.MAPPER.readTree(row.dagJson())));
                    log("recover: resumed workflowId=" + wf.workflowId);
                    advance(wf, out);
                }
            }
            startWaiting(out);
        } catch (Exception e) {
            Log.rawError("[WORKFLOW] recovery failed: " + e.getMessage());
        }
    }

    /** Capabilities the kernel catalog marks idempotent; empty (nothing re-run) when unknown. */
    static Predicate<String> idempotentCapabilities() {
        try {
            Set<String> names = new HashSet<>();
            catalog().forEach(c -> { if (c.path("idempotent").asBoolean(false)) names.add(c.path("capability").asText()); });
            return names::contains;
        } catch (Exception e) {
            log("catalog unavailable (" + e.getMessage() + ") — interrupted tasks will not be re-run");
            return cap -> false;
        }
    }

    /** True when the kernel catalog lists {@code pluginId} as an agent; false when unknown. */
    static boolean catalogListsAgent(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) return false;
        try {
            for (JsonNode c : catalog())
                if (pluginId.equals(c.path("provider").asText()) && "agent".equals(c.path("type").asText())) return true;
        } catch (Exception e) {
            log("catalog unavailable (" + e.getMessage() + ") — answering the chat directly");
        }
        return false;
    }

    /**
     * Budget gate for every DAG, whoever submits it. When the catalog lists budget.authorize, the
     * engine asks it to spend one workflow and the DAG's task count for the submitter, and to check
     * the DAG's capabilities against the submitter's allow-list; the budget's policies decide (a
     * submitter without a policy is unlimited). No budget plugin → nothing to enforce. A budget
     * that cannot be asked refuses (fail closed): an agent's limits never lapse silently.
     */
    /** The conversation of the DAG being admitted (its session; null: none), for the budget's per-person count. */
    static final ThreadLocal<String> GATE_SESSION = new ThreadLocal<>();

    static String authorizeByBudget(String subject, JsonNode dag, String approvalId) {
        try {
            boolean present = false;
            for (JsonNode c : catalog()) present |= BUDGET_CAP.equals(c.path("capability").asText());
            if (!present) return null;
            Set<String> caps = new TreeSet<>();
            dag.get("tasks").forEach(t -> caps.add(t.path("capability").asText()));
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("subject", subject == null ? "" : subject);
            ask.put("spend", Map.of("workflow", 1, "tasks", dag.get("tasks").size()));
            ask.put("capabilities", caps);
            ask.put("dag", dag);                                    // an approval covers this exact DAG
            if (approvalId != null) ask.put("approvalId", approvalId);
            var reply = KernelClient.invoke(BUDGET_CAP, ask, 30_000, GATE_SESSION.get());   // in the DAG's conversation: the kernel says whose
            if (reply == null) return "the budget did not answer";
            if (!reply.ok()) return "budget error " + reply.payload();
            JsonNode r = KernelEvent.MAPPER.readTree(reply.payload()).path("result");
            return r.path("allowed").asBoolean(false) ? null : r.path("reason").asText("denied");
        } catch (Exception e) {
            return "budget unavailable (" + e.getMessage() + ")";
        }
    }

    /** The submit gate: no provider for a capability refuses the DAG before the budget spends anything. */
    static String admit(String subject, JsonNode dag, String approvalId) {
        String missing = providers.apply(dag);
        return missing != null ? missing : authorizeByBudget(subject, dag, approvalId);
    }

    /** {@link #unprovided} against the live catalog; null when the catalog cannot be asked. */
    static String unprovidedNow(JsonNode dag) {
        try {
            Set<String> known = new HashSet<>();
            catalog().forEach(c -> known.add(c.path("capability").asText()));
            return unprovided(dag, known);
        } catch (Exception e) {
            log("catalog unavailable (" + e.getMessage() + ") — capabilities not checked");
            return null;
        }
    }

    /** "no provider for X, Y" when a task names a capability the catalog does not list; else null. */
    static String unprovided(JsonNode dag, Set<String> known) {
        Set<String> missing = new TreeSet<>();
        dag.get("tasks").forEach(t -> { String c = t.path("capability").asText(); if (!known.contains(c)) missing.add(c); });
        return missing.isEmpty() ? null : "no provider for " + String.join(", ", missing)
                + " (not in the catalog: it does not exist or its creation has not finished)";
    }

    /** The kernel catalog (system.capability.list) — the contract, never other plugins' files. */
    static JsonNode catalog() throws Exception {
        var reply = KernelClient.invoke("system.capability.list", Map.of(), 10_000);
        if (reply == null || !reply.ok()) throw new IllegalStateException("no catalog answer");
        return KernelEvent.MAPPER.readTree(KernelEvent.MAPPER.readTree(reply.payload()).path("result").asText("[]"));
    }

    /** {@link #catalog}, or null when the kernel does not answer. */
    static JsonNode catalogNow() {
        try {
            return catalog();
        } catch (Exception e) {
            log("catalog unavailable (" + e.getMessage() + ") — the plan's names and inputs are not checked");
            return null;
        }
    }

    /** Writes a task's current state to the store. */
    static void persist(WorkflowState wf, TaskState t) {
        try {
            store.saveTask(wf.workflowId, t.id, t.status.name(), t.output, t.retryCount, t.activeCorrId);
        } catch (Exception e) {
            Log.rawError("[WORKFLOW] persist failed task=" + t.id + ": " + e.getMessage());
        }
    }

    static Optional<List<String>> detectCycle(SequencedMap<String, TaskState> tasks) {
        SequencedMap<String, Integer>      inDeg      = new LinkedHashMap<>();
        SequencedMap<String, List<String>> dependents = new LinkedHashMap<>();

        for (var t : tasks.values()) {
            inDeg.putIfAbsent(t.id, 0);
            dependents.putIfAbsent(t.id, new ArrayList<>());
            for (var dep : t.dependsOn) {
                inDeg.merge(t.id, 1, Integer::sum);
                dependents.computeIfAbsent(dep, k -> new ArrayList<>()).add(t.id);
            }
        }

        Queue<String> queue = new LinkedList<>();
        inDeg.forEach((id, deg) -> { if (deg == 0) queue.add(id); });

        var processed = new ArrayList<String>();
        while (!queue.isEmpty()) {
            var id = queue.poll();
            processed.add(id);
            for (var dep : dependents.getOrDefault(id, List.of())) {
                if (inDeg.merge(dep, -1, Integer::sum) == 0) queue.add(dep);
            }
        }

        if (processed.size() == tasks.size()) return Optional.empty();
        var cycle = new ArrayList<>(tasks.keySet());
        cycle.removeAll(processed);
        return Optional.of(cycle);
    }

    // ── workflow.cancel ───────────────────────────────────────────────────────

    static void handleCancel(KernelEvent event, OutputStream out) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(event.payload());
        cancel(p.path("workflowId").asText(""), event.source(), out);
    }

    /** system.workflow.cancel — the same cancel as the workflow.cancel event, answered to the caller. */
    static void handleCancelCapability(KernelEvent event, OutputStream out) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(event.payload());
        if (p.has("input")) p = p.get("input");
        String workflowId = p.path("workflowId").asText("");
        if (!cancel(workflowId, event.source(), out)) {
            replyError(event, "no running workflow with id " + workflowId + " (or caller not authorized)", out);
            return;
        }
        PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", "Workflow " + workflowId + " cancelled.")),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
    }

    static boolean cancel(String workflowId, OutputStream out) throws Exception {
        return cancel(workflowId, null, out);
    }

    /** Cancels a running workflow when {@code caller} owns it (or is a manager). */
    static boolean cancel(String workflowId, String caller, OutputStream out) throws Exception {
        WorkflowState wf = workflows.get(workflowId);
        if (wf != null && caller != null && wf.originAgent != null
                && !caller.equals(wf.originAgent) && !routineManagers.contains(caller)) {
            log("cancel refused for workflowId=" + workflowId + " caller=" + caller + " owner=" + wf.originAgent);
            return false;
        }
        wf = workflows.remove(workflowId);
        if (wf == null) {                                   // a queued one never started: just drop it
            if (!store.status(workflowId).map("WAITING"::equals).orElse(false)) return false;
            store.setWorkflowStatus(workflowId, "CANCELLED");
            log("cancelled waiting workflowId=" + workflowId);
            return true;
        }
        held.remove(workflowId);

        synchronized (wf) {
            wf.cancelled = true;
            wf.corrToTask.keySet().forEach(corrToWf::remove);
            for (TaskState t : wf.tasks.values()) {
                if (t.status == TaskStatus.PENDING || t.status == TaskStatus.AWAITING) {
                    t.status = TaskStatus.SKIPPED;
                    persist(wf, t);
                }
            }
        }
        store.setWorkflowStatus(workflowId, "CANCELLED");
        log("cancelled workflowId=" + workflowId);

        String payload = KernelEvent.MAPPER.writeValueAsString(Map.of(
                "workflowId",    workflowId,
                "correlationId", wf.correlationId != null ? wf.correlationId : "",
                "reason",        "cancelled"));
        PluginBase.publish(KernelEvent.withCorrelation(
                "workflow.dag.cancelled", payload, SOURCE_ID, wf.correlationId, wf.sessionId), out);
        purgeBlackboard(wf, out);
        startWaiting(out);
        return true;
    }

    // ── capability.result / capability.error (task outcomes) ──────────────────

    static void handleTaskResult(KernelEvent event, OutputStream out, boolean isError) throws Exception {
        String corrId = event.correlationId();
        if (corrId == null) return;

        String workflowId = corrToWf.remove(corrId);
        if (workflowId == null) {
            log("ignoring answer for unknown corrId=" + corrId + " (late, or from before a restart)");
            return;
        }

        WorkflowState wf = workflows.get(workflowId);
        if (wf == null || wf.cancelled) return;

        // Asked before taking the lock: the catalog is a call to the kernel.
        boolean unknown = isError && outcomeUnknown(event.payload());
        Predicate<String> repeatable = unknown ? idempotent.get() : cap -> true;

        synchronized (wf) {
            String taskId = wf.corrToTask.remove(corrId);
            if (taskId == null) return;

            TaskState task = wf.tasks.get(taskId);
            if (task == null || task.status != TaskStatus.AWAITING) return;
            if (!corrId.equals(task.activeCorrId)) {
                log("ignoring late answer for task " + taskId + " corrId=" + corrId);
                return;
            }

            if (!isError) {
                task.status = TaskStatus.DONE;
                task.output = event.payload();
                persist(wf, task);
                log("task " + taskId + " DONE workflowId=" + workflowId);
                PluginBase.publishSafe(KernelEvent.of("workflow.dag.task.done",
                        taskEvent(workflowId, taskId), SOURCE_ID), out);
                writeTaskOutput(wf, taskId, task.output, out);
                advance(wf, out);
            } else {
                boolean repeat = repeatable.test(task.capability);
                if (!repeat) log("task " + taskId + " not repeated: its outcome is unknown and "
                        + task.capability + " is not idempotent");
                if (repeat && "retryTask".equals(task.onFailureAction) && task.retryCount < task.maxAttempts - 1) {
                    task.retryCount++;
                    log("task " + taskId + " retry=" + task.retryCount + "/" + (task.maxAttempts - 1)
                            + " workflowId=" + workflowId);
                    dispatchTask(wf, task, out);
                    return; // AWAITING again — do not advance
                }

                if ("skipTask".equals(task.onFailureAction)
                        || ("retryTask".equals(task.onFailureAction) && task.retryCount >= task.maxAttempts - 1)) {
                    task.status = TaskStatus.SKIPPED;
                    log("task " + taskId + " SKIPPED workflowId=" + workflowId);
                } else {
                    task.status = TaskStatus.FAILED;
                    task.output = event.payload();   // keeps the reason for workflow.dag.error "errors"
                    log("task " + taskId + " FAILED workflowId=" + workflowId);
                }
                persist(wf, task);
                PluginBase.publishSafe(KernelEvent.of("workflow.dag.task.failed",
                        taskEvent(workflowId, taskId), SOURCE_ID), out);
                advance(wf, out);
            }
        }
    }

    /** The kernel's mark for a provider that left before answering. */
    static boolean outcomeUnknown(String payload) {
        try { return "unknown".equals(KernelEvent.MAPPER.readTree(payload).path("outcome").asText()); }
        catch (Exception e) { return false; }
    }

    // ── Core advance: settle blocked tasks, dispatch ready, finalize ──────────

    static void advance(WorkflowState wf, OutputStream out) throws Exception {
        if (wf.cancelled) return;

        boolean anyChange;
        do {
            anyChange = false;
            for (TaskState task : wf.tasks.values()) {
                if (task.status != TaskStatus.PENDING) continue;

                boolean waiting   = false;
                boolean hasBadDep = false;
                for (String depId : task.dependsOn) {
                    TaskState dep = wf.tasks.get(depId);
                    if (dep == null) continue;
                    switch (dep.status) {
                        case PENDING, AWAITING -> waiting = true;
                        case FAILED, SKIPPED   -> hasBadDep = true;
                        default -> {} // DONE — ok
                    }
                    if (waiting) break;
                }
                if (waiting) continue;

                anyChange = true;

                if (hasBadDep) {
                    switch (task.onDependencyFailure) {
                        case "skip" -> {
                            task.status = TaskStatus.SKIPPED;
                            persist(wf, task);
                            log("task " + task.id + " SKIPPED (dep failed, onDepFail=skip)");
                            PluginBase.publishSafe(KernelEvent.of("workflow.dag.task.failed",
                                    taskEvent(wf.workflowId, task.id), SOURCE_ID), out);
                        }
                        case "skipWithNull" -> dispatchTask(wf, task, out);
                        default -> { // "fail"
                            task.status = TaskStatus.FAILED;
                            persist(wf, task);
                            log("task " + task.id + " FAILED (dep failed, onDepFail=fail)");
                            PluginBase.publishSafe(KernelEvent.of("workflow.dag.task.failed",
                                    taskEvent(wf.workflowId, task.id), SOURCE_ID), out);
                        }
                    }
                } else {
                    dispatchTask(wf, task, out);
                }
            }
        } while (anyChange);

        if (wf.isTerminal()) finalizeWorkflow(wf, out);
    }

    // ── Task dispatch ─────────────────────────────────────────────────────────

    static void dispatchTask(WorkflowState wf, TaskState task, OutputStream out) throws Exception {
        String taskCorrId = UUID.randomUUID().toString();
        task.status       = TaskStatus.AWAITING;
        task.activeCorrId = taskCorrId;
        persist(wf, task); // written before the invoke goes out, so a restart knows it was in flight
        wf.corrToTask.put(taskCorrId, task.id);
        corrToWf.put(taskCorrId, wf.workflowId);

        JsonNode resolvedInput = resolveBindings(wf, task.inputTemplate);

        // Canonical MK8 invoke shape is NESTED: {name, input:{...}} — matches CapabilityRouter
        // (the agent) and the CREATE_PLUGIN.md tool template, which read payload.path("input").
        ObjectNode invoke = KernelEvent.MAPPER.createObjectNode();
        invoke.put("name", task.capability);
        invoke.set("input", resolvedInput != null ? resolvedInput : KernelEvent.MAPPER.createObjectNode());
        invoke.put("workflowId", wf.workflowId);
        // The task runs for the DAG's submitter: providers that act per agent (e.g. its own scratch) use it.
        if (wf.originAgent != null) invoke.put("onBehalfOf", wf.originAgent);
        if (wf.sessionId != null) invoke.put("sessionId", wf.sessionId);

        log("dispatch task=" + task.id + " cap=" + task.capability + " corrId=" + taskCorrId);

        PluginBase.publish(KernelEvent.withCorrelation("capability.invoke",
                KernelEvent.MAPPER.writeValueAsString(invoke), SOURCE_ID, taskCorrId, wf.sessionId), out);

        PluginBase.publishSafe(KernelEvent.withSession("workflow.dag.task.start",      // the session: the dashboard
                KernelEvent.MAPPER.writeValueAsString(Map.of(                           // ties the case to its status line
                        "workflowId", wf.workflowId,
                        "taskId",     task.id,
                        "capability", task.capability)), SOURCE_ID, wf.sessionId), out);
    }

    // ── Data binding — walk JsonNode tree ─────────────────────────────────────

    static JsonNode resolveBindings(WorkflowState wf, JsonNode node) {
        return switch (node) {
            case TextNode tn   -> resolveTextBindings(wf, tn);
            case ObjectNode on -> resolveObjectBindings(wf, on);
            case ArrayNode an  -> resolveArrayBindings(wf, an);
            default            -> node;
        };
    }

    private static JsonNode resolveTextBindings(WorkflowState wf, TextNode tn) {
        var text = tn.asText();
        if (!text.contains("{{")) return tn;
        // {{now}}: when the task is dispatched (local, to the minute) — lets a routine date what it records.
        text = text.replace("{{now}}", clock.get().withSecond(0).withNano(0).toString());
        var m  = BINDING.matcher(text);
        var sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(resolveField(wf, m.group(1), m.group(2))));
        }
        m.appendTail(sb);
        return KernelEvent.MAPPER.getNodeFactory().textNode(sb.toString());
    }

    private static ObjectNode resolveObjectBindings(WorkflowState wf, ObjectNode on) {
        var result = KernelEvent.MAPPER.createObjectNode();
        on.fields().forEachRemaining(e -> result.set(e.getKey(), resolveBindings(wf, e.getValue())));
        return result;
    }

    private static ArrayNode resolveArrayBindings(WorkflowState wf, ArrayNode an) {
        var result = KernelEvent.MAPPER.createArrayNode();
        an.forEach(e -> result.add(resolveBindings(wf, e)));
        return result;
    }

    /**
     * Resolves a {{depId.output.field}} binding to its string value.
     * Capability results are wrapped as { "result": "<text>" }; we try the field directly,
     * then look inside the "result" JSON string, then fall back to the "result" text itself.
     */
    static String resolveField(WorkflowState wf, String depId, String field) {
        var dep = wf.tasks.get(depId);
        if (dep == null || dep.output == null) return "null";
        try {
            var output = KernelEvent.MAPPER.readTree(dep.output);
            var val = output.get(field);
            if (val != null) return nodeToString(val);

            if (output.has("result")) {
                var resultText = output.get("result").asText();
                try {
                    var parsed = KernelEvent.MAPPER.readTree(resultText);
                    val = parsed.get(field);
                    if (val != null) return nodeToString(val);
                } catch (Exception ignored) {}
                if ("result".equals(field)) return resultText;
            }
        } catch (Exception ignored) {}
        return "null";
    }

    static String nodeToString(JsonNode val) { return val.isTextual() ? val.asText() : val.toString(); }

    // ── Finalization ──────────────────────────────────────────────────────────

    static void finalizeWorkflow(WorkflowState wf, OutputStream out) throws Exception {
        workflows.remove(wf.workflowId);

        SequencedMap<String, Object> outputs = new LinkedHashMap<>();
        for (var t : wf.tasks.values()) {
            if (t.status == TaskStatus.DONE && t.output != null) {
                try { outputs.put(t.id, KernelEvent.MAPPER.readTree(t.output)); }
                catch (Exception e) { outputs.put(t.id, t.output); }
            }
        }

        List<String> failed  = wf.tasks.values().stream()
                .filter(t -> t.status == TaskStatus.FAILED).map(t -> t.id).toList();
        List<String> skipped = wf.tasks.values().stream()
                .filter(t -> t.status == TaskStatus.SKIPPED).map(t -> t.id).toList();

        String resultType = wf.hasFailures() ? "workflow.dag.error"
                          : wf.hasSkipped()  ? "workflow.dag.partial" : "workflow.dag.result";
        String status     = wf.hasFailures() ? "ERROR" : wf.hasSkipped() ? "PARTIAL" : "DONE";
        var resultMap = outcome(wf, status, renderSummary(wf, resultType, outputs, failed, skipped));
        if (wf.hasFailures()) {
            resultMap.put("failedTasks", failed);
            resultMap.put("errors", taskErrors(wf));
        }
        if (!outputs.isEmpty()) resultMap.put("outputs", outputs);
        if (!skipped.isEmpty()) resultMap.put("skipped", skipped);

        store.setWorkflowStatus(wf.workflowId, wf.hasFailures() ? "ERROR" : "DONE");
        log("workflow " + wf.workflowId + " → " + resultType);

        held.remove(wf.workflowId);
        routineEnded(wf, status, (String) resultMap.get("summary"));
        announce(wf, resultType, resultMap, out);
        purgeBlackboard(wf, out);
        startWaiting(out);
    }

    /** Common fields of every workflow.dag.{result,partial,error} payload (see plugin.json "eventSchemas"). */
    static SequencedMap<String, Object> outcome(WorkflowState wf, String status, String summary) {
        SequencedMap<String, Object> m = new LinkedHashMap<>();
        m.put("workflowId",    wf.workflowId);
        m.put("sessionId",     wf.sessionId != null ? wf.sessionId : "");
        m.put("correlationId", wf.correlationId != null ? wf.correlationId : "");
        String routine = routineOf(wf.correlationId);
        m.put("originAgent",   routine == null && wf.originAgent != null ? wf.originAgent : "");
        if (routine != null) { m.put("routine", routine); m.put("owner", wf.originAgent); }
        m.put("status",        status);
        m.put("summary",       summary);
        return m;
    }

    /**
     * Publishes the outcome. When an agent submitted the DAG, that agent tells the user (its
     * eventTriggers react to originAgent); otherwise — a script, a UI — the engine answers the chat.
     */
    static void announce(WorkflowState wf, String type, Map<String, Object> payload, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, wf.correlationId, wf.sessionId), out);
        if (routineOf(wf.correlationId) == null && !isAgent.test(wf.originAgent))
            publishChat(wf.sessionId, (String) payload.get("summary"), out);
    }

    /** taskId → failure reason, for failed tasks that recorded one. */
    static Map<String, String> taskErrors(WorkflowState wf) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (var t : wf.tasks.values()) {
            if (t.status != TaskStatus.FAILED || t.output == null) continue;
            try { errors.put(t.id, KernelEvent.MAPPER.readTree(t.output).path("reason").asText(t.output)); }
            catch (Exception e) { errors.put(t.id, t.output); }
        }
        return errors;
    }

    /** Human-readable summary delivered to the chat (console renders chat.response). */
    static String renderSummary(WorkflowState wf, String resultType, Map<String, Object> outputs,
                                List<String> failed, List<String> skipped) {
        StringBuilder s = new StringBuilder();
        switch (resultType) {
            case "workflow.dag.error"   -> s.append("❌ Workflow ").append(wf.workflowId)
                    .append(" failed. Failed tasks: ").append(failed);
            case "workflow.dag.partial" -> s.append("⚠️ Workflow ").append(wf.workflowId)
                    .append(" finished with skipped tasks: ").append(skipped);
            default                     -> s.append("✅ Workflow ").append(wf.workflowId)
                    .append(" completed.");
        }
        if (!outputs.isEmpty()) {
            s.append("\n\nResults:");
            outputs.forEach((taskId, payload) -> s.append("\n• ").append(taskId).append(": ")
                    .append(extractResult(payload)));
        }
        return s.toString();
    }

    /** Best-effort readable value: unwrap {result:"..."} (and nested JSON) to a short string. */
    static String extractResult(Object payload) {
        try {
            JsonNode node = (payload instanceof JsonNode jn) ? jn
                    : KernelEvent.MAPPER.valueToTree(payload);
            if (node.has("result")) {
                String r = node.get("result").asText();
                try { return KernelEvent.MAPPER.readTree(r).toString(); } catch (Exception ignored) { return r; }
            }
            return node.toString();
        } catch (Exception e) {
            return String.valueOf(payload);
        }
    }

    // ── status ────────────────────────────────────────────────────────────────

    static void handleStatus(KernelEvent event, OutputStream out) throws Exception {
        JsonNode input = KernelEvent.MAPPER.readTree(event.payload());
        if (input.has("input")) input = input.get("input");
        String wfId = input.has("workflowId") ? input.get("workflowId").asText(null) : null;
        Object status = wfId != null ? store.find(wfId).<Object>map(WorkflowEngine::describe).orElse("UNKNOWN")
                                     : store.statuses();
        String result = KernelEvent.MAPPER.writeValueAsString(status);
        PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
    }

    /**
     * A stored workflow as status answers it: its status, who submitted it, and each task's
     * status and output (cut to STATUS_OUTPUT_MAX chars). It is how a caller that missed the
     * workflow.dag.* event — an on-demand agent that was not running — still learns the outcome.
     */
    static Map<String, Object> describe(WorkflowStore.WorkflowRow row) {
        Map<String, Object> tasks = new LinkedHashMap<>();
        row.tasks().forEach((id, t) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", t.status());
            if (t.output() != null)
                m.put("output", t.output().length() > STATUS_OUTPUT_MAX ? t.output().substring(0, STATUS_OUTPUT_MAX) + "…" : t.output());
            tasks.put(id, m);
        });
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("workflowId", row.workflowId());
        d.put("status", row.status());
        d.put("originAgent", row.originAgent() != null ? row.originAgent() : "");
        d.put("tasks", tasks);
        return d;
    }

    // ── patterns ──────────────────────────────────────────────────────────────

    static void handlePatterns(KernelEvent event, OutputStream out) throws Exception {
        JsonNode input = KernelEvent.MAPPER.readTree(event.payload());
        if (input.has("input")) input = input.get("input");
        String origin = input.path("originAgent").asText("").strip();
        int minCount = Math.max(2, input.path("minCount").asInt(PATTERN_MIN_COUNT));
        String result = KernelEvent.MAPPER.writeValueAsString(patterns(store.done(), origin, minCount));
        PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                SOURCE_ID, event.correlationId(), event.sessionId()), out);
    }

    /**
     * Sequences of capabilities that finished DONE at least {@code minCount} times among the
     * retained workflows (7 days), most repeated first. A sequence is the DAG's task capabilities
     * in order; one-task DAGs are not a pattern (the capability already exists). Each pattern
     * carries the latest DAG as an example — what a reusable capability would replace.
     */
    static List<Map<String, Object>> patterns(List<WorkflowStore.WorkflowRow> done, String origin, int minCount) {
        Map<String, List<WorkflowStore.WorkflowRow>> bySignature = new LinkedHashMap<>();
        for (var row : done) {
            if (!origin.isEmpty() && !origin.equals(row.originAgent())) continue;
            if (routineOf(row.correlationId()) != null) continue;      // already a routine
            try {
                List<String> caps = new ArrayList<>();
                KernelEvent.MAPPER.readTree(row.dagJson()).path("tasks").forEach(t -> caps.add(t.path("capability").asText()));
                if (caps.size() < 2) continue;
                bySignature.computeIfAbsent(String.join(" -> ", caps), k -> new ArrayList<>()).add(row);
            } catch (Exception ignored) { /* unreadable DAG: not a pattern */ }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        bySignature.forEach((signature, rows) -> {
            if (rows.size() < minCount) return;
            var latest = rows.get(rows.size() - 1);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("signature", signature);
            p.put("count", rows.size());
            p.put("submitters", rows.stream().map(r -> r.originAgent() == null ? "" : r.originAgent()).distinct().toList());
            p.put("workflowIds", rows.stream().map(WorkflowStore.WorkflowRow::workflowId).toList());
            try { p.put("exampleDag", KernelEvent.MAPPER.readTree(latest.dagJson())); } catch (Exception ignored) {}
            out.add(p);
        });
        out.sort(Comparator.comparingInt((Map<String, Object> p) -> (int) p.get("count")).reversed());
        return out;
    }

    // ── Routines ──────────────────────────────────────────────────────────────

    static void handleRoutineSave(KernelEvent event, OutputStream out) throws Exception {
        JsonNode in = inputOf(event);
        String name = in.path("name").asText("").strip(), at = in.path("at").asText("").strip();
        String onceAt = in.path("onceAt").asText("").strip();
        int every = in.path("everyHours").asInt(0);
        int schedules = (at.isEmpty() ? 0 : 1) + (every == 0 ? 0 : 1) + (onceAt.isEmpty() ? 0 : 1);
        String bad = !ROUTINE_NAME.matcher(name).matches() ? "name must be lowercase letters, digits and '-' (2-61 chars)"
                : schedules != 1 ? "give exactly one schedule: at (HH:MM, daily), everyHours (1-168) or onceAt (YYYY-MM-DDTHH:MM, once)"
                : every != 0 && (every < 1 || every > 168) ? "everyHours must be 1-168"
                : !at.isEmpty() && !at.matches("\\d{2}:\\d{2}") ? "at must be HH:MM" : null;
        if (bad == null && !at.isEmpty()) try { LocalTime.parse(at); } catch (Exception e) { bad = "at must be HH:MM"; }
        if (bad == null && !onceAt.isEmpty()) try {
            LocalDateTime when = LocalDateTime.parse(onceAt);
            if (when.isBefore(clock.get().minusMinutes(1))) bad = "onceAt " + onceAt + " is in the past";
            else onceAt = when.withSecond(0).withNano(0).toString();
        } catch (Exception e) { bad = "onceAt must be YYYY-MM-DDTHH:MM (local time)"; }
        var plan = new PlanReader(planCatalog.get()).read(in.path("dag"));
        JsonNode dag = plan.dag();
        if (bad == null) bad = notRun(plan, false, in.path("dag"), "system.workflow.routine.save");
        if (bad == null) bad = providers.apply(dag);
        var old = bad == null ? store.routine(name) : Optional.<WorkflowStore.Routine>empty();
        if (old.isPresent() && !old.get().owner().equals(event.source()) && !routineManagers.contains(event.source()))
            bad = "routine " + name + " belongs to " + old.get().owner() + "; choose another name";
        if (bad == null && old.isPresent() && !personMay(event, old.get()))
            bad = "routine " + name + " is someone else's; choose another name";
        if (bad != null) { replyError(event, "routine: " + bad, out); return; }
        // A manager fixing someone's routine keeps its owner: the runs stay under the owner's budget.
        String owner = old.map(WorkflowStore.Routine::owner).orElse(event.source());
        // onceAt shares the "at" column: a full date-time there means "once" (no schema change).
        // It runs in the conversation it was saved in (a replaced one keeps its own): the kernel then
        // knows, at every run, whose it is — her files, her notes, her budget (generic: no person here).
        String session = old.map(WorkflowStore.Routine::sessionId).orElse(event.sessionId());
        String person = old.map(WorkflowStore.Routine::person).orElse(personOf(event));
        store.saveRoutine(name, owner, dag.toString(), !onceAt.isEmpty() ? onceAt : at.isEmpty() ? null : at, every,
                clock.get().withNano(0).toString(), session, person);
        var saved = store.routine(name).orElseThrow();
        log("routine " + name + " saved by " + event.source() + (owner.equals(event.source()) ? "" : " for " + owner)
                + " (" + schedule(saved) + ")");
        Map<String, Object> told = new LinkedHashMap<>(Map.of("saved", name, "schedule", schedule(saved), "nextRun", String.valueOf(nextRun(saved))));
        if (!plan.repairs().isEmpty()) told.put("repaired", plan.repairs());
        replyResult(event, told, out);
    }

    static void handleRoutineList(KernelEvent event, OutputStream out) throws Exception {
        String owner = inputOf(event).path("owner").asText("").strip();
        List<Map<String, Object>> list = new ArrayList<>();
        for (var r : store.routines()) {
            if (!owner.isEmpty() && !owner.equals(r.owner())) continue;
            if (!personMay(event, r)) continue;                          // someone else's: not even its name
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r.name());
            m.put("owner", r.owner());
            m.put("schedule", schedule(r));
            LocalDateTime next = nextRun(r);
            m.put("nextRun", r.suspended() ? "suspended" : next == null ? "never (ran once)" : next.toString());
            m.put("lastRun", r.lastRun() == null ? "" : r.lastRun());
            m.put("lastStatus", r.lastStatus() == null ? "" : r.lastStatus());
            m.put("lastWorkflowId", r.lastWorkflow() == null ? "" : r.lastWorkflow());
            m.put("lastSummary", r.lastSummary() == null ? "" : r.lastSummary());
            m.put("failures", r.failures());
            m.put("suspended", r.suspended());
            m.put("dag", KernelEvent.MAPPER.readTree(r.dagJson()));
            list.add(m);
        }
        replyResult(event, list, out);
    }

    static void handleRoutineRun(KernelEvent event, OutputStream out) throws Exception {
        var r = permitted(event, out);
        if (r == null) return;
        if (running(r)) { replyError(event, "routine: " + r.name() + " is still running (" + r.lastWorkflow() + ")", out); return; }
        String refused = runRoutine(r, out);
        if (refused != null) replyError(event, refused.startsWith("no provider") ? refused : "budget: " + refused, out);
        else replyResult(event, Map.of("started", r.name(), "workflowId", store.routine(r.name()).orElseThrow().lastWorkflow()), out);
    }

    static void handleRoutineDelete(KernelEvent event, OutputStream out) throws Exception {
        var r = permitted(event, out);
        if (r == null) return;
        store.deleteRoutine(r.name());
        log("routine " + r.name() + " deleted by " + event.source());
        replyResult(event, Map.of("deleted", r.name()), out);
    }

    /** The routine named in the input, when the caller owns it or is a manager; else replies the error. */
    static WorkflowStore.Routine permitted(KernelEvent event, OutputStream out) throws Exception {
        String name = inputOf(event).path("name").asText("").strip();
        var r = store.routine(name);
        if (r.isEmpty()) { replyError(event, "routine: no routine named '" + name + "'", out); return null; }
        if (!personMay(event, r.get())) { replyError(event, "routine: no routine named '" + name + "'", out); return null; }
        if (!r.get().owner().equals(event.source()) && !routineManagers.contains(event.source())) {
            replyError(event, "routine: " + name + " belongs to " + r.get().owner(), out);
            return null;
        }
        return r.get();
    }

    /**
     * The person the kernel stamped on the request ("principal".id; null: no stamp, "" for a
     * conversation of nobody the access policy knows).
     */
    static String personOf(KernelEvent event) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(event.payload() == null ? "{}" : event.payload()).get("principal");
            return p == null || !p.isObject() ? null : p.path("id").asText("");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether the request may see or touch routine {@code r}: with no stamp, or for a routine of
     * nobody, as before; else only its own person, or one who takes care of the house ("guarded").
     */
    static boolean personMay(KernelEvent event, WorkflowStore.Routine r) {
        String me = personOf(event);
        if (me == null || r.person() == null || r.person().equals(me)) return true;
        try {
            return KernelEvent.MAPPER.readTree(event.payload()).path("principal").path("guarded").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    /** Starts one run as the routine's owner; the refusal reason when the gate refused it, else null. */
    static String runRoutine(WorkflowStore.Routine r, OutputStream out) throws Exception {
        String now = clock.get().withNano(0).toString();
        JsonNode dag = KernelEvent.MAPPER.readTree(r.dagJson());
        GATE_SESSION.set(r.sessionId());
        String denied;
        try { denied = authorize.check(r.owner(), dag, null); } finally { GATE_SESSION.remove(); }
        if (denied != null) {
            store.routineStarted(r.name(), now, "REFUSED", null, denied);
            store.routineEnded(r.name(), "REFUSED", denied, false, maxFailures);
            log("routine " + r.name() + " refused: " + denied);
            return denied;
        }
        String wfId = UUID.randomUUID().toString();
        store.routineStarted(r.name(), now, "RUNNING", wfId, "");
        log("routine " + r.name() + " → workflow " + wfId);
        startWorkflow(dag, wfId, ROUTINE_PREFIX + r.name() + ":" + UUID.randomUUID(), r.sessionId(), r.owner(), out);
        return null;
    }

    /** Runs every routine that is due, not suspended and not still running; returns their names. */
    static List<String> runDue(OutputStream out) throws Exception {
        List<String> started = new ArrayList<>();
        LocalDateTime now = clock.get();
        for (var r : store.routines()) {
            LocalDateTime next = nextRun(r);
            if (r.suspended() || next == null || running(r) || now.isBefore(next)) continue;
            runRoutine(r, out);
            started.add(r.name());
        }
        return started;
    }

    /** One scheduler per process; it always publishes on the current connection. */
    static void startScheduler(OutputStream out) {
        schedulerOut = out;
        if (!schedulerStarted.compareAndSet(false, true)) return;
        Thread.ofVirtual().start(() -> {
            while (true) {
                try {
                    Thread.sleep(routineTickSeconds * 1000L);
                    runDue(schedulerOut);
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    Log.rawError("[WORKFLOW] routine scheduler: " + e.getMessage());
                }
            }
        });
    }

    /** A routine that runs once, at a date and time (its "at" holds a full date-time). */
    static boolean once(WorkflowStore.Routine r) { return r.at() != null && r.at().contains("T"); }

    /**
     * Next run: daily at HH:MM after the last run (or creation), everyHours after the last run (first:
     * at once), or onceAt while it has not run since that time — null when a once routine already ran.
     */
    static LocalDateTime nextRun(WorkflowStore.Routine r) {
        if (once(r)) {
            LocalDateTime when = LocalDateTime.parse(r.at());
            return r.lastRun() == null || LocalDateTime.parse(r.lastRun()).isBefore(when) ? when : null;
        }
        LocalDateTime base = LocalDateTime.parse(r.lastRun() != null ? r.lastRun() : r.createdAt());
        if (r.everyHours() > 0) return r.lastRun() == null ? base : base.plusHours(r.everyHours());
        LocalDateTime next = base.toLocalDate().atTime(LocalTime.parse(r.at()));
        return next.isAfter(base) ? next : next.plusDays(1);
    }

    static String schedule(WorkflowStore.Routine r) {
        return r.everyHours() > 0 ? "every " + r.everyHours() + "h" : once(r) ? "once at " + r.at() : "daily at " + r.at();
    }

    /** Whether the routine's last run is still RUNNING or queued. */
    static boolean running(WorkflowStore.Routine r) throws Exception {
        if (!"RUNNING".equals(r.lastStatus()) || r.lastWorkflow() == null) return false;
        String st = store.status(r.lastWorkflow()).orElse("");
        return st.equals("RUNNING") || st.equals("WAITING");
    }

    /** The routine a workflow ran for (its correlationId), or null. */
    static String routineOf(String correlationId) {
        if (correlationId == null || !correlationId.startsWith(ROUTINE_PREFIX)) return null;
        String rest = correlationId.substring(ROUTINE_PREFIX.length());
        int colon = rest.indexOf(':');
        return colon < 0 ? rest : rest.substring(0, colon);
    }

    static void routineEnded(WorkflowState wf, String status, String summary) {
        String name = routineOf(wf.correlationId);
        if (name == null) return;
        try {
            String s = summary == null ? "" : summary.length() > ROUTINE_SUMMARY_MAX ? summary.substring(0, ROUTINE_SUMMARY_MAX) + "…" : summary;
            store.routineEnded(name, status, s, !"ERROR".equals(status), maxFailures);
            if ("DONE".equals(status) && store.routine(name).map(WorkflowEngine::once).orElse(false)) {
                store.deleteRoutine(name);                    // a reminder that did its job; a failed one stays to be seen
                log("routine " + name + " ran once and was deleted");
            }
            // ERROR = the owner must know (system.error): nobody is waiting on a routine's result.
            if ("ERROR".equals(status)) Log.rawError("[WORKFLOW] routine " + name + " failed: " + taskErrors(wf));
            if (store.routine(name).map(WorkflowStore.Routine::suspended).orElse(false))
                Log.rawError("[WORKFLOW] routine " + name + " suspended after " + maxFailures + " failed runs — save it again to resume");
        } catch (Exception e) {
            Log.rawError("[WORKFLOW] routine " + name + " outcome not saved: " + e.getMessage());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** The invoke's input (the agent wraps it as {name, input}; tolerate a flat payload). */
    static JsonNode inputOf(KernelEvent event) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(event.payload());
        return p.has("input") ? p.get("input") : p;
    }

    static void replyResult(KernelEvent origin, Object result, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", KernelEvent.MAPPER.writeValueAsString(result))),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }

    static void publishChat(String sessionId, String text, OutputStream out) {
        if (sessionId == null || sessionId.isBlank()) return;
        try {
            String payload = KernelEvent.MAPPER.writeValueAsString(Map.of("response", text));
            PluginBase.publish(KernelEvent.withSession("chat.response", payload, SOURCE_ID, sessionId), out);
        } catch (Exception ignored) {}
    }

    static void replyError(KernelEvent origin, String reason, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                KernelEvent.MAPPER.writeValueAsString(Map.of("reason", reason)),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }

    static void writeTaskOutput(WorkflowState wf, String taskId, String output, OutputStream out) {
        try {
            String key     = "workflow." + wf.workflowId + ".output." + taskId;
            String payload = KernelEvent.MAPPER.writeValueAsString(Map.of(
                    "key",     key,
                    "scope",   "workflow",
                    "scopeId", wf.workflowId,
                    "value",   KernelEvent.MAPPER.readTree(output),
                    "ttl",     3600,
                    "tags",    List.of("workflow", wf.workflowId, taskId)));
            PluginBase.publishSafe(KernelEvent.of("blackboard.write", payload, SOURCE_ID), out);
        } catch (Exception ignored) {}
    }

    static void purgeBlackboard(WorkflowState wf, OutputStream out) {
        try {
            String payload = KernelEvent.MAPPER.writeValueAsString(
                    Map.of("scope", "workflow", "scopeId", wf.workflowId));
            PluginBase.publishSafe(KernelEvent.of("blackboard.purge", payload, SOURCE_ID), out);
        } catch (Exception ignored) {}
    }

    static String taskEvent(String workflowId, String taskId) throws Exception {
        return KernelEvent.MAPPER.writeValueAsString(Map.of("workflowId", workflowId, "taskId", taskId));
    }

    static void log(String msg) { Log.rawInfo("[WORKFLOW] " + msg); }
}
