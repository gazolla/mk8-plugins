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
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.*;

/**
 * BudgetPlugin — daily limits and capability allow-lists per subject (a plugin id, e.g. the
 * steward). It does not know who its subjects are: policies live in plugin.json ("budget.policies"),
 * and a subject without a policy is unlimited.
 *
 *   budget.authorize {subject, spend:{resource:n}, capabilities?:[...]}
 *       → {allowed:true, remaining:{...}}   — and the spend is recorded, atomically
 *       → {allowed:false, reason}           — nothing is recorded
 *   budget.status {subject?}                → today's usage, limits and allowed capabilities
 *
 * The owner in the loop (steps outside a subject's allow-list, e.g. irreversible ones):
 *   budget.approval.request {dag, summary}  → the caller asks; the owner is told (owner.notify)
 *   budget.approval.list {subject?, status?}
 *   budget.approval.decide {approvalId, decision: grant|deny}   — only "approvals.grantors"
 *   authorize {…, dag, approvalId}          → a capability outside the allow-list passes only
 *       with a granted, unexpired, unused approval of that exact DAG (canonical hash), once
 * Pending requests expire after pendingHours, unused grants after grantedHours.
 *
 * Standing agreements ("combinado"): budget.approval.request {summary, standing:[{capability,
 * pins}], until} with no DAG. Once granted, until that date the subject may run DAGs whose tasks
 * with those capabilities match the pins (each pinned input field equal, or starting with the
 * prefix when the pin ends in "*"), with no approval per DAG. It runs nothing by itself. Never
 * for approvals.neverStanding (creating or changing capabilities) nor tasks with overwrite.
 * budget.approval.revoke {approvalId} (grantors only) ends one at once.
 *
 * Callers that gate an action (the workflow engine before a DAG, the heartbeat before a cycle)
 * call authorize themselves, so the limit holds whatever an LLM decides. Usage is kept per local
 * day in data/budget.json (MK8_BUDGET_FILE) and survives restarts.
 */
public class BudgetPlugin {

    static final String SOURCE_ID = "budget";
    static final Object LOCK = new Object();

    record Policy(Map<String, Integer> daily, List<String> capabilities, boolean additiveOnly) {
        boolean allows(String capability) {
            if (capabilities == null) return true;                     // no list → any capability
            for (String p : capabilities)
                if (p.endsWith("*") ? capability.startsWith(p.substring(0, p.length() - 1)) : p.equals(capability))
                    return true;
            return false;
        }
    }

    // Set from plugin.json at start; tests set them directly.
    static volatile Map<String, Policy> policies = Map.of();
    static volatile Policy defaultPolicy = null;
    static volatile Path stateFile = stateFileDefault();
    static volatile java.util.function.Supplier<LocalDate> today = LocalDate::now;
    static volatile java.util.function.Supplier<java.time.Instant> now = java.time.Instant::now;
    static volatile Path approvalsFile = stateFile.resolveSibling("approvals.json");
    static volatile Set<String> grantors = Set.of();
    static volatile int pendingHours = 48, grantedHours = 24, keepDays = 7;
    // Capabilities whose task creates a plugin: only a DAG with one may carry grants.
    static volatile Set<String> creators = Set.of("agent.create");
    // Capabilities a standing agreement may never cover: each use is approved on its own.
    static volatile Set<String> neverStanding = Set.of("agent.create", "tool.plugin.propose", "tool.plugin.apply", "tool.plugin.rollback");
    static volatile int maxStandingDays = 180;
    // Names the kernel catalog lists now (a grant must name a capability that does not exist yet).
    static volatile java.util.function.Supplier<Set<String>> catalogNames = BudgetPlugin::catalogFromKernel;
    // capability → its inputSchema, from the same catalog (tests replace it).
    static volatile java.util.function.Supplier<Map<String, JsonNode>> catalogSchemas = BudgetPlugin::schemasFromKernel;

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("budget"));
        Log.rawInfo("[BUDGET] Starting. Policies for " + policies.keySet() + ", state " + stateFile);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, BudgetPlugin::handle);
    }

    static Path stateFileDefault() {
        String env = System.getenv("MK8_BUDGET_FILE");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("data/budget.json");
    }

    static Policy parsePolicy(JsonNode n) {
        Map<String, Integer> daily = new HashMap<>();
        n.path("daily").fields().forEachRemaining(d -> daily.put(d.getKey(), d.getValue().asInt()));
        List<String> caps = null;
        if (n.has("capabilities") && !n.get("capabilities").isNull()) {
            caps = new ArrayList<>();
            for (JsonNode c : n.get("capabilities")) caps.add(c.asText());
        }
        return new Policy(Map.copyOf(daily), caps == null ? null : List.copyOf(caps),
                n.path("additiveOnly").asBoolean(false));
    }

    static void configure(JsonNode cfg) {
        Map<String, Policy> p = new HashMap<>();
        cfg.path("policies").fields().forEachRemaining(e -> p.put(e.getKey(), parsePolicy(e.getValue())));
        policies = Map.copyOf(p);
        defaultPolicy = cfg.hasNonNull("defaultPolicy") ? parsePolicy(cfg.get("defaultPolicy")) : null;
        JsonNode a = cfg.path("approvals");
        Set<String> g = new HashSet<>();
        a.path("grantors").forEach(v -> g.add(v.asText()));
        grantors = Set.copyOf(g);
        pendingHours = a.path("pendingHours").asInt(48);
        grantedHours = a.path("grantedHours").asInt(24);
        keepDays     = a.path("keepDays").asInt(7);
        if (a.has("creators")) {
            Set<String> c = new HashSet<>();
            a.path("creators").forEach(v -> c.add(v.asText()));
            creators = Set.copyOf(c);
        }
        if (a.has("neverStanding")) {
            Set<String> n = new HashSet<>();
            a.path("neverStanding").forEach(v -> n.add(v.asText()));
            neverStanding = Set.copyOf(n);
        }
        maxStandingDays = a.path("maxStandingDays").asInt(180);
    }

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        try {
            Object result = switch (event.type()) {
                case "capability.budget.authorize" -> authorize(withPerson(input(event), event));
                case "capability.budget.status"    -> status(input(event).path("subject").asText(null));
                case "capability.budget.approval.request" -> requestApproval(event.source(), input(event), out);
                case "capability.budget.approval.list"    -> listApprovals(input(event));
                case "capability.budget.approval.decide"  -> decideApproval(event.source(), input(event), out);
                case "capability.budget.approval.revoke"  -> revokeApproval(event.source(), input(event), out);
                case "capability.owner.inform"            -> inform(informer(event), input(event), noticeTo(event), out);
                default -> null;
            };
            if (result != null) reply("capability.result", event, Map.of("result", result), out);
        } catch (IllegalArgumentException e) {
            reply("capability.error", event, Map.of("reason", e.getMessage()), out);
        }
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Policy policyFor(String subject) {
        return policies.getOrDefault(subject, defaultPolicy);
    }

    /**
     * Per person (docs/kiwi/family-f2-plano.md §4.7): a request the kernel stamped with a "principal"
     * who is not the primary one is counted, against the subject's daily limits, under
     * "<subject>@<person>" — each person has the agent's quota; the primary keeps the subject's own
     * counter, as before; and "<subject>@casa" adds up everybody's. No stamp: as before.
     */
    static JsonNode withPerson(JsonNode in, KernelEvent e) throws Exception {
        if (!in.isObject()) return in;
        ObjectNode copy = ((ObjectNode) in).deepCopy();
        copy.remove("person");                                          // only the kernel says who: never the caller
        JsonNode who = KernelEvent.MAPPER.readTree(e.payload() == null ? "{}" : e.payload()).path("principal");
        if (who.isObject())
            copy.put("person", who.has("id") && !who.path("primary").asBoolean(false) ? who.path("id").asText() : "");
        return copy;
    }

    static final String HOUSE = "casa";

    static Map<String, Object> authorize(JsonNode in) throws Exception {
        String subject = in.path("subject").asText("").strip();
        if (subject.isEmpty()) throw new IllegalArgumentException("subject is required");
        String person = in.path("person").asText("");
        String counter = person.isEmpty() || !person.matches("[a-z0-9][a-z0-9-]*") ? subject : subject + "@" + person;
        String owned = awaitingOther(subject, in.path("dag"));
        if (owned != null) return deny(subject, owned);
        Policy policy = policyFor(subject);
        if (policy == null) return Map.of("allowed", true, "unlimited", true);

        String overwrite = policy.additiveOnly() ? overwriting(in.path("dag")) : null;
        if (overwrite != null) return deny(subject, overwrite);

        synchronized (LOCK) {
            ObjectNode current = loadApprovals();
            Set<String> learned = learned(current, subject);
            List<JsonNode> agreements = standing(current, subject);
            String outside = null;
            for (JsonNode c : in.path("capabilities"))
                if (!policy.allows(c.asText()) && !learned.contains(c.asText())
                        && !coveredByStanding(c.asText(), in.path("dag"), agreements)) { outside = c.asText(); break; }

            // A capability outside the allow-list passes only with the owner's approval of this
            // exact DAG: granted, unexpired, unused, same subject and same canonical hash.
            ObjectNode approval = null;
            if (outside != null) {
                String approvalId = in.path("approvalId").asText("");
                if (approvalId.isEmpty())
                    return deny(subject, "capability " + outside + " is not allowed for " + subject
                            + " without the owner's approval (allowed: " + policy.capabilities() + (learned.isEmpty() ? "" : " + created " + learned)
                            + "); ask with budget.approval.request");
                ObjectNode approvals = loadApprovals();
                approval = find(approvals, approvalId);
                String why = approval == null ? "unknown approval " + approvalId
                        : !subject.equals(approval.path("subject").asText()) ? "approval " + approvalId + " is not for " + subject
                        : !"granted".equals(approval.path("status").asText()) ? "approval " + approvalId + " is " + approval.path("status").asText()
                        : !approval.path("dagHash").asText().equals(dagHash(in.path("dag"))) ? "the DAG differs from the one approved in " + approvalId
                        : null;
                if (why != null) return deny(subject, why);
            }
            ObjectNode state = load();
            ObjectNode used = usedBy(state, counter);
            Map<String, Integer> remaining = new LinkedHashMap<>();
            var spend = in.path("spend").fields();
            List<Map.Entry<String, JsonNode>> items = new ArrayList<>();
            spend.forEachRemaining(items::add);
            for (var item : items) {
                Integer limit = policy.daily().get(item.getKey());
                if (limit == null) continue;                            // resource not limited
                int after;
                try {
                    after = Math.addExact(used.path(item.getKey()).asInt(0), Math.max(0, item.getValue().asInt(0)));
                } catch (ArithmeticException ae) {
                    return deny(subject, "spend overflow on " + item.getKey());
                }
                if (after > limit)
                    return deny(subject, "daily " + item.getKey() + " limit reached for " + counter + " ("
                            + used.path(item.getKey()).asInt(0) + "/" + limit + " used today, "
                            + item.getValue().asInt() + " more requested)");
                remaining.put(item.getKey(), limit - after);
            }
            for (var item : items)
                used.put(item.getKey(), Math.addExact(used.path(item.getKey()).asInt(0), Math.max(0, item.getValue().asInt(0))));
            if (in.has("person")) {                                     // stamped: the house's total too
                ObjectNode house = usedBy(state, subject + "@" + HOUSE);
                for (var item : items)
                    house.put(item.getKey(), house.path(item.getKey()).asInt(0) + Math.max(0, item.getValue().asInt(0)));
            }
            save(state);
            if (approval != null) {                                     // one approval, one execution
                ObjectNode approvals = loadApprovals();
                ObjectNode a = find(approvals, approval.path("id").asText());
                a.put("status", "used");
                a.put("usedAt", now.get().toString());
                // A creation approved with grants: the subject may use the new capability on its own.
                var have = approvals.withObject("/learned").withArray(subject);
                for (JsonNode g : a.path("grants"))
                    if (!learned.contains(g.asText())) have.add(g.asText());
                saveApprovals(approvals);
            }
            Log.rawInfo("[BUDGET] " + subject + " spent " + items.stream().map(i -> i.getKey() + "=" + i.getValue()).toList()
                    + " remaining " + remaining + (approval != null ? " with approval " + approval.path("id").asText() : ""));
            return Map.of("allowed", true, "remaining", remaining);
        }
    }

    // ── Approvals (owner in the loop for steps outside the allow-list) ────────

    /**
     * budget.approval.request {dag, summary} — the caller asks the owner to approve one DAG it may
     * not run on its own. The owner is told through owner.notify (Telegram, console); the same
     * pending DAG asked twice returns the existing request.
     */
    static Map<String, Object> requestApproval(String caller, JsonNode in, OutputStream out) throws Exception {
        if (grantors.contains(caller))
            throw new IllegalArgumentException(caller + " is an approval grantor and does not request approvals for itself — submit the workflow directly when the owner asked in conversation");
        if (in.hasNonNull("standing") && !in.hasNonNull("dag")) return requestStanding(caller, in, out);
        JsonNode dag = in.path("dag");
        if (dag.isTextual()) dag = KernelEvent.MAPPER.readTree(dag.asText());
        if (!dag.path("tasks").isArray() || dag.path("tasks").isEmpty()) throw new IllegalArgumentException("dag with tasks is required");
        String summary = in.path("summary").asText("").strip();
        if (summary.isEmpty()) throw new IllegalArgumentException("summary is required: what will be done, in the owner's language");
        Policy policy = policyFor(caller);
        String overwrite = policy != null && policy.additiveOnly() ? overwriting(dag) : null;
        if (overwrite != null) throw new IllegalArgumentException(overwrite);
        List<String> grants = grants(dag, in.path("grants"));
        String hash = dagHash(dag);
        synchronized (LOCK) {
            ObjectNode approvals = loadApprovals();
            for (JsonNode a : approvals.path("approvals"))
                if (caller.equals(a.path("subject").asText()) && hash.equals(a.path("dagHash").asText())
                        && Set.of("pending", "granted").contains(a.path("status").asText()))
                    return view(a);
            ObjectNode a = ((com.fasterxml.jackson.databind.node.ArrayNode) approvals.get("approvals")).addObject();
            a.put("id", UUID.randomUUID().toString().substring(0, 8));
            a.put("subject", caller);
            a.put("summary", summary);
            a.put("dagHash", hash);
            a.set("dag", dag);
            if (!grants.isEmpty()) a.set("grants", KernelEvent.MAPPER.valueToTree(grants));
            a.put("status", "pending");
            a.put("createdAt", now.get().toString());
            a.put("expiresAt", now.get().plusSeconds(pendingHours * 3600L).toString());
            saveApprovals(approvals);
            Log.rawInfo("[BUDGET] approval " + a.path("id").asText() + " requested by " + caller + ": " + summary);
            publish("owner.notify", Map.of("text", caller + " pede sua aprovação (" + a.path("id").asText() + "): " + summary
                    + (grants.isEmpty() ? "" : " Depois poderá usar sozinho: " + String.join(", ", grants) + ".")
                    + " — responda aprovando ou negando."), out);
            publish("approval.requested", view(a), out);
            return view(a);
        }
    }

    /**
     * A standing agreement: what the subject may do on its own until a date, pinned to inputs.
     * Stored as an approval without a DAG (its hash is over the agreement, so the same request is
     * deduplicated); granted, it expires at the end of "until" instead of after grantedHours.
     */
    static Map<String, Object> requestStanding(String caller, JsonNode in, OutputStream out) throws Exception {
        String summary = in.path("summary").asText("").strip();
        if (summary.isEmpty()) throw new IllegalArgumentException("summary is required: what, for whom, until when, in the owner's language");
        JsonNode standing = in.get("standing");
        if (standing.isTextual()) standing = KernelEvent.MAPPER.readTree(standing.asText());
        if (!standing.isArray() || standing.isEmpty()) throw new IllegalArgumentException("standing: a list of {capability, pins}");
        var items = KernelEvent.MAPPER.createArrayNode();
        for (JsonNode g : standing) {
            String cap = g.path("capability").asText("").strip();
            if (cap.isEmpty()) throw new IllegalArgumentException("each standing item needs a capability");
            if (neverStanding.contains(cap) || creators.contains(cap))
                throw new IllegalArgumentException(cap + " is never covered by a standing agreement: ask for each use");
            JsonNode pins = g.path("pins");
            if (pins.isTextual()) pins = KernelEvent.MAPPER.readTree(pins.asText());
            if (!pins.isObject() || pins.isEmpty())
                throw new IllegalArgumentException(cap + " needs pins: the input fields it is limited to (e.g. {\"target\": \"viagem-2027/*\"})");
            ObjectNode item = items.addObject();
            item.put("capability", cap);
            ObjectNode p = item.putObject("pins");
            pins.fields().forEachRemaining(f -> p.put(f.getKey(), f.getValue().asText()));
        }
        LocalDate until;
        try { until = LocalDate.parse(in.path("until").asText("").strip()); }
        catch (Exception e) { throw new IllegalArgumentException("until is required: the last day, AAAA-MM-DD"); }
        if (until.isBefore(today.get())) throw new IllegalArgumentException("until " + until + " is already past");
        if (until.isAfter(today.get().plusDays(maxStandingDays)))
            throw new IllegalArgumentException("until " + until + " is more than " + maxStandingDays + " days away");
        ObjectNode agreement = KernelEvent.MAPPER.createObjectNode();
        agreement.set("standing", items);
        agreement.put("until", until.toString());
        String hash = dagHash(agreement);
        synchronized (LOCK) {
            ObjectNode approvals = loadApprovals();
            for (JsonNode a : approvals.path("approvals"))
                if (caller.equals(a.path("subject").asText()) && hash.equals(a.path("dagHash").asText())
                        && Set.of("pending", "granted").contains(a.path("status").asText()))
                    return view(a);
            ObjectNode a = ((com.fasterxml.jackson.databind.node.ArrayNode) approvals.get("approvals")).addObject();
            a.put("id", UUID.randomUUID().toString().substring(0, 8));
            a.put("subject", caller);
            a.put("summary", summary);
            a.put("dagHash", hash);
            a.set("standing", items);
            a.put("until", until.toString());
            a.put("status", "pending");
            a.put("createdAt", now.get().toString());
            a.put("expiresAt", now.get().plusSeconds(pendingHours * 3600L).toString());
            saveApprovals(approvals);
            Log.rawInfo("[BUDGET] standing agreement " + a.path("id").asText() + " requested by " + caller + ": " + summary);
            publish("owner.notify", Map.of("text", caller + " propõe um combinado (" + a.path("id").asText() + "), válido até "
                    + until + ": " + summary + " — responda aprovando ou negando; depois, \"cancele o combinado\" o encerra."), out);
            publish("approval.requested", view(a), out);
            return view(a);
        }
    }

    /** The subject's granted, unexpired standing agreements. */
    static List<JsonNode> standing(ObjectNode approvals, String subject) {
        List<JsonNode> list = new ArrayList<>();
        for (JsonNode a : approvals.path("approvals"))
            if (a.has("standing") && subject.equals(a.path("subject").asText()) && "granted".equals(a.path("status").asText()))
                list.add(a);
        return list;
    }

    /**
     * Whether every task of the DAG that uses capability matches the pins of one agreement item
     * (and none replaces anything: overwrite). No DAG, or no such task, is not covered.
     */
    static boolean coveredByStanding(String capability, JsonNode dag, List<JsonNode> agreements) throws Exception {
        if (agreements.isEmpty() || dag == null || dag.isMissingNode() || dag.isNull()) return false;
        if (dag.isTextual()) dag = KernelEvent.MAPPER.readTree(dag.asText());
        boolean any = false;
        for (JsonNode t : dag.path("tasks")) {
            if (!capability.equals(t.path("capability").asText())) continue;
            any = true;
            String ov = t.path("input").path("overwrite").asText("false");
            if (ov.equalsIgnoreCase("true") || ov.contains("{{")) return false;
            boolean ok = false;
            for (JsonNode a : agreements)
                for (JsonNode item : a.path("standing"))
                    ok |= capability.equals(item.path("capability").asText()) && pinsMatch(item.path("pins"), t.path("input"));
            if (!ok) return false;
        }
        return any;
    }

    /** Each pinned field equal to the task's input, or a prefix when the pin ends in "*" (no "..", no template binding). */
    static boolean pinsMatch(JsonNode pins, JsonNode input) {
        var it = pins.fields();
        while (it.hasNext()) {
            var p = it.next();
            String want = p.getValue().asText(), got = input.path(p.getKey()).asText("").replace('\\', '/');
            if (got.contains("{{")) return false;
            boolean match = want.endsWith("*")
                    ? got.startsWith(want.substring(0, want.length() - 1)) && !got.contains("..")
                    : got.equals(want);
            if (!match) return false;
        }
        return true;
    }

    /** budget.approval.revoke {approvalId} — ends a standing agreement (or a grant not used yet). Grantors only. */
    static Map<String, Object> revokeApproval(String caller, JsonNode in, OutputStream out) throws Exception {
        if (!grantors.contains(caller))
            throw new IllegalArgumentException("only " + grantors + " can revoke approvals, not " + caller);
        String id = in.path("approvalId").asText("").strip();
        synchronized (LOCK) {
            ObjectNode approvals = loadApprovals();
            ObjectNode a = find(approvals, id);
            if (a == null) throw new IllegalArgumentException("unknown approval " + id);
            if (!Set.of("pending", "granted").contains(a.path("status").asText()))
                throw new IllegalArgumentException("approval " + id + " is already " + a.path("status").asText());
            a.put("status", "revoked");
            a.put("decidedAt", now.get().toString());
            saveApprovals(approvals);
            Log.rawInfo("[BUDGET] approval " + id + " revoked by " + caller);
            Map<String, Object> v = view(a);
            publish("approval.decided", v, out);
            return v;
        }
    }

    /** budget.approval.list {subject?, status?} — requests, newest first (expired ones marked). */
    static List<Map<String, Object>> listApprovals(JsonNode in) throws Exception {
        String subject = in.path("subject").asText(""), status = in.path("status").asText("");
        synchronized (LOCK) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (JsonNode a : loadApprovals().path("approvals"))
                if ((subject.isEmpty() || subject.equals(a.path("subject").asText()))
                        && (status.isEmpty() || status.equals(a.path("status").asText())))
                    list.add(0, view(a));
            return list;
        }
    }

    /**
     * budget.approval.decide {approvalId, decision: grant|deny, note?} — the owner's answer. Only
     * "approvals.grantors" (the assistant, relaying what the owner said) may decide; the agent
     * that asked can never approve itself.
     */
    static Map<String, Object> decideApproval(String caller, JsonNode in, OutputStream out) throws Exception {
        if (!grantors.contains(caller))
            throw new IllegalArgumentException("only " + grantors + " can decide approvals, not " + caller);
        String id = in.path("approvalId").asText("").strip();
        String decision = in.path("decision").asText("").strip().toLowerCase(Locale.ROOT);
        if (!Set.of("grant", "deny").contains(decision)) throw new IllegalArgumentException("decision must be grant or deny");
        synchronized (LOCK) {
            ObjectNode approvals = loadApprovals();
            ObjectNode a = find(approvals, id);
            if (a == null) throw new IllegalArgumentException("unknown approval " + id);
            if (!"pending".equals(a.path("status").asText()))
                throw new IllegalArgumentException("approval " + id + " is already " + a.path("status").asText());
            a.put("status", decision.equals("grant") ? "granted" : "denied");
            a.put("decidedAt", now.get().toString());
            if (in.hasNonNull("note")) a.put("note", in.get("note").asText());
            if (decision.equals("grant")) a.put("expiresAt", a.has("until")
                    ? LocalDate.parse(a.get("until").asText()).plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toString()
                    : now.get().plusSeconds(grantedHours * 3600L).toString());
            saveApprovals(approvals);
            Log.rawInfo("[BUDGET] approval " + id + " " + a.path("status").asText() + " by " + caller);
            Map<String, Object> v = view(a);
            publish("approval.decided", v, out);
            return v;
        }
    }

    static Map<String, Object> view(JsonNode a) {
        Map<String, Object> v = new LinkedHashMap<>();
        for (String f : List.of("id", "subject", "status", "summary", "createdAt", "expiresAt", "decidedAt", "note", "until"))
            if (a.hasNonNull(f)) v.put(f, a.get(f).asText());
        v.put("approvalId", a.path("id").asText());
        if (a.has("grants")) v.put("grants", a.get("grants"));
        if (a.has("standing")) v.put("standing", a.get("standing"));
        else v.put("dag", a.path("dag"));
        return v;
    }

    /**
     * grants — capabilities the subject may use on its own once this approval is used: the ones
     * the approved DAG creates. Only a DAG with a creator task may carry them, and each must be a
     * tool.* or agent.* name the catalog does not list yet (a grant never widens access to an
     * existing capability). An unreadable catalog refuses the grants (fail closed).
     */
    static List<String> grants(JsonNode dag, JsonNode requested) {
        List<String> grants = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (requested.isArray()) requested.forEach(g -> names.add(g.asText("")));
        else names.addAll(List.of(requested.asText("").split(",")));       // "a, b" from an LLM tool call
        for (String g : names) { String n = g.strip(); if (!n.isEmpty() && !grants.contains(n)) grants.add(n); }
        if (grants.isEmpty()) return grants;
        boolean creates = false;
        for (JsonNode t : dag.path("tasks")) creates |= creators.contains(t.path("capability").asText());
        if (!creates) throw new IllegalArgumentException("grants are only for a DAG that creates a capability (" + creators + ")");
        Set<String> existing;
        try { existing = catalogNames.get(); }
        catch (Exception e) { throw new IllegalArgumentException("cannot check grants against the catalog: " + e.getMessage()); }
        for (String g : grants) {
            if (!g.matches("(tool|agent)\\.[a-z0-9][a-z0-9._-]*"))
                throw new IllegalArgumentException("grant " + g + " must be a tool.* or agent.* capability name");
            if (existing.contains(g))
                throw new IllegalArgumentException("grant " + g + " already exists: a grant is only for the new capability the DAG creates");
        }
        return grants;
    }

    /**
     * A DAG another subject asked approval for (pending or granted) is that subject's to run, once:
     * whoever relays the owner's answer (the assistant, unlimited) must not run it too.
     */
    static String awaitingOther(String subject, JsonNode dag) throws Exception {
        if (dag == null || dag.isMissingNode() || dag.isNull()) return null;
        String hash = dagHash(dag);
        synchronized (LOCK) {
            for (JsonNode a : loadApprovals().path("approvals"))
                if (hash.equals(a.path("dagHash").asText()) && !subject.equals(a.path("subject").asText())
                        && Set.of("pending", "granted").contains(a.path("status").asText()))
                    return "this DAG is approval " + a.path("id").asText() + " of " + a.path("subject").asText()
                            + " (" + a.path("status").asText() + "): only " + a.path("subject").asText() + " runs it";
        }
        return null;
    }

    /** Additive only: a task that would replace an installed plugin (overwrite: true). */
    static String overwriting(JsonNode dag) throws Exception {
        if (dag != null && dag.isTextual()) dag = KernelEvent.MAPPER.readTree(dag.asText());
        if (dag == null) return null;
        for (JsonNode t : dag.path("tasks")) {
            String ov = t.path("input").path("overwrite").asText("false");
            if (ov.equalsIgnoreCase("true") || ov.contains("{{"))
                return "task " + t.path("id").asText() + " would replace an existing plugin (overwrite): creation is additive only";
        }
        return null;
    }

    /** Capabilities a subject gained from used creation approvals. */
    static Set<String> learned(ObjectNode approvals, String subject) {
        Set<String> s = new LinkedHashSet<>();
        approvals.path("learned").path(subject).forEach(c -> s.add(c.asText()));
        return s;
    }

    static Set<String> catalogFromKernel() {
        return new HashSet<>(schemasFromKernel().keySet());
    }

    /** capability → inputSchema of every capability in the kernel catalog; throws when it cannot be asked. */
    static Map<String, JsonNode> schemasFromKernel() {
        try {
            var reply = KernelClient.invoke("system.capability.list", Map.of(), 10_000);
            if (reply == null || !reply.ok()) throw new IllegalStateException("no catalog answer");
            Map<String, JsonNode> schemas = new HashMap<>();
            KernelEvent.MAPPER.readTree(KernelEvent.MAPPER.readTree(reply.payload()).path("result").asText("[]"))
                    .forEach(c -> schemas.put(c.path("capability").asText(), c.path("inputSchema")));
            return schemas;
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException(e.getMessage(), e); }
    }

    /**
     * What to put in a DAG task's input for each allowed capability: field → description
     * (required fields marked "*", descriptions cut at 100 chars). An agent that sees these
     * capabilities only by name (they are not its tools) can still write a valid task.
     * Empty when the catalog cannot be asked.
     */
    static Map<String, Object> inputs(List<String> caps) {
        Map<String, JsonNode> schemas;
        try { schemas = catalogSchemas.get(); } catch (RuntimeException e) { return Map.of(); }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String c : caps) {
            JsonNode schema = schemas.get(c);
            if (schema == null || !schema.path("properties").isObject()) continue;
            Set<String> required = new HashSet<>();
            schema.path("required").forEach(f -> required.add(f.asText()));
            Map<String, String> fields = new LinkedHashMap<>();
            schema.path("properties").fields().forEachRemaining(f -> {
                String d = f.getValue().path("description").asText(f.getValue().path("type").asText(""));
                fields.put(f.getKey() + (required.contains(f.getKey()) ? "*" : ""), d.length() > 100 ? d.substring(0, 100) + "…" : d);
            });
            if (!fields.isEmpty()) out.put(c, fields);
        }
        return out;
    }

    static ObjectNode find(ObjectNode approvals, String id) {
        for (JsonNode a : approvals.path("approvals")) if (id.equals(a.path("id").asText())) return (ObjectNode) a;
        return null;
    }

    /** SHA-256 of the DAG with sorted keys: the same DAG always hashes the same, whatever its formatting. */
    static String dagHash(JsonNode dag) throws Exception {
        if (dag == null || dag.isMissingNode() || dag.isNull()) return "";
        if (dag.isTextual()) dag = KernelEvent.MAPPER.readTree(dag.asText());
        var sorted = KernelEvent.MAPPER.copy().configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        String canonical = sorted.writeValueAsString(sorted.treeToValue(dag, Object.class));
        byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(h);
    }

    /** Approvals file, with stale requests marked expired and decided ones older than keepDays dropped. */
    static ObjectNode loadApprovals() throws Exception {
        ObjectNode root;
        if (Files.exists(approvalsFile)) root = (ObjectNode) KernelEvent.MAPPER.readTree(approvalsFile.toFile());
        else { root = KernelEvent.MAPPER.createObjectNode(); root.putArray("approvals"); }
        var t = now.get();
        var keep = KernelEvent.MAPPER.createArrayNode();
        for (JsonNode n : root.path("approvals")) {
            ObjectNode a = (ObjectNode) n;
            String st = a.path("status").asText();
            if (Set.of("pending", "granted").contains(st) && java.time.Instant.parse(a.path("expiresAt").asText()).isBefore(t))
                a.put("status", "expired");
            boolean old = !Set.of("pending", "granted").contains(a.path("status").asText())
                    && java.time.Instant.parse(a.path("createdAt").asText()).isBefore(t.minusSeconds(keepDays * 86400L));
            if (!old) keep.add(a);
        }
        root.set("approvals", keep);
        return root;
    }

    static void saveApprovals(ObjectNode root) throws Exception {
        Files.createDirectories(approvalsFile.toAbsolutePath().getParent());
        Path tmp = approvalsFile.resolveSibling(approvalsFile.getFileName() + ".tmp");
        Files.writeString(tmp, root.toPrettyString());
        Files.move(tmp, approvalsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static void publish(String type, Object payload, OutputStream out) throws Exception {
        if (out == null) return;
        PluginBase.publish(KernelEvent.of(type, KernelEvent.MAPPER.writeValueAsString(payload), SOURCE_ID), out);
    }

    static Map<String, Object> status(String subject) throws Exception {
        synchronized (LOCK) {
            ObjectNode state = load();
            ObjectNode approvals = loadApprovals();
            Map<String, Object> subjects = new LinkedHashMap<>();
            for (var e : new TreeMap<>(policies).entrySet()) {
                if (subject != null && !subject.isBlank() && !subject.equals(e.getKey())) continue;
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("daily", e.getValue().daily());
                s.put("usedToday", state.path("used").path(e.getKey()));
                Set<String> learned = learned(approvals, e.getKey());
                if (e.getValue().capabilities() == null) s.put("capabilities", "any");
                else {
                    List<String> caps = new ArrayList<>(e.getValue().capabilities());
                    learned.forEach(c -> { if (!caps.contains(c)) caps.add(c); });
                    s.put("capabilities", caps);
                    Map<String, Object> inputs = inputs(caps);
                    if (!inputs.isEmpty()) s.put("inputs", inputs);
                }
                if (!learned.isEmpty()) {
                    // Learned when the creation ran, not when it succeeded: only what the catalog
                    // lists exists; the rest failed or has not finished (never put it in a DAG).
                    Set<String> missing = new LinkedHashSet<>();
                    try { Set<String> known = catalogNames.get(); learned.forEach(c -> { if (!known.contains(c)) missing.add(c); }); }
                    catch (RuntimeException ex) { /* no catalog: report them all as created */ }
                    Set<String> created = new LinkedHashSet<>(learned);
                    created.removeAll(missing);
                    if (!created.isEmpty()) s.put("created", created);
                    if (!missing.isEmpty()) s.put("notCreated", missing);
                }
                List<Map<String, Object>> agreements = new ArrayList<>();
                for (JsonNode a : standing(approvals, e.getKey()))
                    agreements.add(Map.of("approvalId", a.path("id").asText(), "until", a.path("until").asText(),
                            "summary", a.path("summary").asText(), "standing", a.path("standing")));
                if (!agreements.isEmpty()) s.put("standing", agreements);
                subjects.put(e.getKey(), s);
            }
            return Map.of("date", state.path("date").asText(), "subjects", subjects,
                    "note", "subjects not listed are unlimited");
        }
    }

    static final int INFORM_MAX_CHARS = 500;
    static final String WORKFLOW_ID = "workflow";

    /**
     * A short note from an agent to the owner (owner.notify, shown in every owner conversation).
     * Each note spends one "notify" from the caller's daily budget (DRY: the same counting as
     * authorize), so an agent with a policy can only say a few things a day.
     */
    static Map<String, Object> inform(String caller, JsonNode in, OutputStream out) throws Exception {
        return inform(caller, in, null, out);
    }

    /**
     * Whose conversations a note goes to: with the kernel's "principal" stamp, a principal who does
     * not get the owner's notices (her own reminder, her own watch) gets it alone; else null — the
     * owner's, as before. Generic: docs/kiwi/family-f2-plano.md §2.
     */
    static String noticeTo(KernelEvent e) throws Exception {
        JsonNode who = KernelEvent.MAPPER.readTree(e.payload() == null ? "{}" : e.payload()).path("principal");
        return who.isObject() && who.has("id") && !who.path("notices").asBoolean(false) ? who.path("id").asText() : null;
    }

    static Map<String, Object> inform(String caller, JsonNode in, String to, OutputStream out) throws Exception {
        String text = in.path("text").asText("").strip();
        if (text.isEmpty()) throw new IllegalArgumentException("text is required");
        if (text.length() > INFORM_MAX_CHARS)
            throw new IllegalArgumentException("text too long (" + text.length() + " chars, max " + INFORM_MAX_CHARS
                    + "): say only what the owner must know");
        Map<String, Object> ok = authorize(KernelEvent.MAPPER.valueToTree(Map.of("subject", caller, "spend", Map.of("notify", 1))));
        if (!Boolean.TRUE.equals(ok.get("allowed"))) return Map.of("sent", false, "reason", ok.get("reason"));
        publish("owner.notify", to == null ? Map.of("text", "📌 " + caller + ": " + text)
                : Map.of("text", "📌 " + caller + ": " + text, "to", to), out);
        Log.rawInfo("[BUDGET] " + caller + " informed the owner (" + text.length() + " chars)");
        return Map.of("sent", true);
    }

    /**
     * Who a note is from: its sender, or — for a task the workflow engine runs (a routine, e.g. a
     * reminder) — the agent it runs for (onBehalfOf), so the note is signed and counted as that agent's.
     */
    static String informer(KernelEvent e) throws Exception {
        String by = KernelEvent.MAPPER.readTree(e.payload()).path("onBehalfOf").asText("");
        return WORKFLOW_ID.equals(e.source()) && !by.isBlank() ? by : e.source();
    }

    static Map<String, Object> deny(String subject, String reason) {
        Log.rawInfo("[BUDGET] denied " + subject + ": " + reason);
        return Map.of("allowed", false, "reason", reason);
    }

    // ── State (one file, reset each local day) ────────────────────────────────

    static ObjectNode load() throws Exception {
        String day = today.get().toString();
        if (Files.exists(stateFile)) {
            JsonNode s = KernelEvent.MAPPER.readTree(stateFile.toFile());
            if (s instanceof ObjectNode o && day.equals(o.path("date").asText())) return o;
        }
        ObjectNode fresh = KernelEvent.MAPPER.createObjectNode();
        fresh.put("date", day);
        fresh.putObject("used");
        return fresh;
    }

    static ObjectNode usedBy(ObjectNode state, String subject) {
        ObjectNode used = (ObjectNode) state.get("used");
        return used.has(subject) ? (ObjectNode) used.get(subject) : used.putObject(subject);
    }

    static void save(ObjectNode state) throws Exception {
        Files.createDirectories(stateFile.toAbsolutePath().getParent());
        Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
        Files.writeString(tmp, state.toPrettyString());
        Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static JsonNode input(KernelEvent e) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(e.payload());
        return p.has("input") ? p.get("input") : p;
    }

    static void reply(String type, KernelEvent origin, Object payload, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }
}
