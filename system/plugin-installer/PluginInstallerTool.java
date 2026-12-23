///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../../../kernel/Jbang.java
//SOURCES ../../../../kernel/ProcessTree.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../../../helpers/Plugins.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * PluginInstallerTool — installs generated Kiwi plugins, transactionally.
 *
 * Capability: tool.plugin.install
 *   1. Validates name (^[a-z0-9][a-z0-9-]{1,48}$), javaFilePath (must stay inside workspace/),
 *      plugin.json (required fields + launch block) and javaCode (JBang header).
 *   2. Writes the plugin into a staging directory next to its destination
 *      (tools/_staging-<name>-<ts>/ — same depth, so relative //SOURCES resolve; the kernel scan
 *      ignores directories starting with "_").
 *   3. Builds it there with `jbang build`.
 *   4. type=tool → smoke gate on a REAL, isolated kernel (own socket, own catalog):
 *        minimal (always): the plugin starts and its capability shows up live;
 *        full (smokeTest given): the capability is invoked and must answer a valid result.
 *      skipSmokeTest=true + skipReason dispenses the gate.
 *   5. Promotes: an existing plugin is stopped (system.plugin.stop) and moved aside to
 *      _backup-<name>-<ts>/, the staging directory takes its place; any failure moves the
 *      backup back (rollback). Failure in steps 1–4 never touches the installed plugin.
 *   6. Deletes the workspace source file (javaFilePath) only after success, then publishes
 *      system.catalog.refresh → the kernel re-scans; on-demand plugins spawn on first use.
 *
 * Regression suite (D4): a tool keeps the cases it has passed in its own regression.json
 * ({"cases":[{"capability","input","contains"?:[...],"timeoutSec"?}]}) — "matches"? is a regex the answer must contain a match of;
 * "error": true makes the case expect a capability.error (contains/matches then check its reason) — the
 * way a tool that needs a vault secret is tested on the isolated kernel, which has none: every passing smokeTest is
 * added. Replacing an installed tool runs ALL its old cases plus the new smokeTest on the isolated
 * kernel, and the new plugin.json must still declare every old capability; a tool with no case to
 * run cannot be replaced (give a smokeTest with an input), and its suite can never be skipped.
 *
 * bundlePath (any capability): a folder in workspace/ holding a whole plugin (plugin.json, every source
 *   file, README.md, regression.json…), e.g. a package tool.registry.fetch downloaded from mk8.tools.
 *   Type and name come from its plugin.json, its regression cases join the gate, and the files are
 *   installed as they are (no repairs). The folder is removed once installed or proposed.
 *
 * Capability: tool.plugin.propose — the same input, for an installed plugin: stages, builds and
 *   runs the gates, then keeps the change as a proposal (data/proposals/<id>/: request.json, a
 *   unified diff.txt, meta.json with the installed version's hash) — nothing is installed.
 * Capability: tool.plugin.apply {proposalId} — installs a proposal: refused if the installed version
 *   changed since; the gates run again; the replaced version is kept in the proposal (previous/) and
 *   the hash of what it installed in meta.json (appliedHash).
 * Capability: tool.plugin.rollback {proposalId} — puts back the version an applied proposal replaced
 *   (previous/, checked against the installedHash it was copied with): refused unless the proposal is
 *   applied and the plugin is still exactly what it installed (appliedHash). No gates: those are the
 *   bytes that ran before. Code only — data/ is not touched.
 * Capability: tool.plugin.proposals {status?} — read-only: the proposals, newest first, with their
 *   status (proposed, applied, rolled_back, failed), dates and a one-line summary of the change.
 *
 * A change made by the generator (not a published bundle) to an installed plugin keeps the files the
 * new version does not write (README.md, an agent's mind.md…), except Java sources (the new version
 * brings its code; the build gate catches a missing one). Replacing an installed agent so, it must
 * keep every capability and may not see more than before (seeInternalTools, toolTags).
 *
 * Capability: tool.plugin.remove {id, purgeData?} — stops an installed plugin (system.plugin.stop), takes its
 *   folder away (moved aside, then deleted) and refreshes the catalog: its capabilities vanish at once.
 *   Secrets stay in the vault and data/<id>.json · data/<id>/ stay unless purgeData. A plugin marked
 *   "core": true in its plugin.json (and the installer itself) is never removed.
 * Capability: tool.plugin.check {id | bundlePath} — the install gates without installing: builds the
 *   plugin and runs its regression suite on an isolated kernel. Used before publishing a plugin.
 * Every install checks the plugin's "requires" ({platform, plugins, capabilities}) — and, when it declares
 * secrets, secret.get — against this application first. A persistent plugin installed or replaced
 * is started at once (system.plugin.restart), not at the next start.
 *
 * NOT sandboxed to workspace/ — writes into the Kiwi project tree.
 * Marked internal:true — only visible to agents with seeInternalTools:true.
 */
public class PluginInstallerTool {

    static final Path KIWI_ROOT = Workspace.PROJECT_ROOT;
    static final Path MK8_ROOT  = Workspace.MK8_ROOT;

    static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{1,48}$");

    static final int  SMOKE_TIMEOUT_SEC  = 25;      // plugin start + register (+ invoke)
    static final long SMOKE_KERNEL_MS    = 60_000;  // isolated kernel start (first run may compile it)

    /** One install request (the capability input, normalized). */
    record Request(String type, String name, String pluginJson, String javaCode, String javaFilePath,
                   String personaMd, boolean overwrite, JsonNode smokeTest, boolean skipSmokeTest,
                   String skipReason, String bundlePath, Path bundleDir) {
        Request(String type, String name, String pluginJson, String javaCode, String javaFilePath,
                String personaMd, boolean overwrite, JsonNode smokeTest, boolean skipSmokeTest, String skipReason) {
            this(type, name, pluginJson, javaCode, javaFilePath, personaMd, overwrite, smokeTest, skipSmokeTest,
                 skipReason, "", null);
        }
        /** The same request, allowed to replace the installed plugin. */
        Request overwriting() {
            return new Request(type, name, pluginJson, javaCode, javaFilePath, personaMd, true, smokeTest, skipSmokeTest,
                    skipReason, bundlePath, bundleDir);
        }
    }

    public static void main(String[] args) throws Exception {
        log("Starting. Kiwi root: " + KIWI_ROOT, null);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, PluginInstallerTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);

        String type = event.type();
        if (!CAP_INSTALL.equals(type) && !CAP_PROPOSE.equals(type) && !CAP_APPLY.equals(type)
                && !CAP_REMOVE.equals(type) && !CAP_CHECK.equals(type)
                && !CAP_ROLLBACK.equals(type) && !CAP_PROPOSALS.equals(type)) return;

        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode input   = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            if (CAP_REMOVE.equals(type)) {
                String result = remove(KIWI_ROOT, input.path("id").asText("").trim(), input.path("purgeData").asBoolean(false), out);
                reply(event, "capability.result", Map.of("result", result), out);
                refreshCatalog(Map.of("removed", input.path("id").asText("")), out);
                log("removed: " + result, out);
                return;
            }
            if (CAP_CHECK.equals(type)) {
                String result = check(KIWI_ROOT, MK8_ROOT, input, out);
                reply(event, "capability.result", Map.of("result", result), out);
                log("checked: " + result, out);
                return;
            }
            if (CAP_PROPOSALS.equals(type)) {
                reply(event, "capability.result", Map.of("result", proposals(KIWI_ROOT, input.path("status").asText("").trim())), out);
                return;
            }
            if (CAP_ROLLBACK.equals(type)) {
                String proposalId = input.path("proposalId").asText("").trim();
                String result = rollback(KIWI_ROOT, proposalId, out);
                reply(event, "capability.result", Map.of("result", result), out);
                refreshCatalog(Map.of("proposalId", proposalId), out);
                startIfPersistent(proposalPluginId(KIWI_ROOT, proposalId), out);
                log("rolled back: " + result, out);
                return;
            }
            if (CAP_APPLY.equals(type)) {
                String proposalId = input.path("proposalId").asText("").trim();
                String result = apply(KIWI_ROOT, MK8_ROOT, proposalId, out);
                reply(event, "capability.result", Map.of("result", result), out);
                refreshCatalog(Map.of("proposalId", proposalId), out);
                startIfPersistent(proposalPluginId(KIWI_ROOT, proposalId), out);
                log("applied: " + result, out);
                return;
            }
            Request  req     = requestOf(input);
            String   id      = pluginIdOf(req);
            if (CAP_PROPOSE.equals(type)) {
                String result = propose(KIWI_ROOT, MK8_ROOT, req, out);
                reply(event, "capability.result", Map.of("result", result), out);
                log("proposed: " + result, out);
                return;
            }
            String result = install(KIWI_ROOT, MK8_ROOT, req, out);

            PluginBase.publish(
                KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                    "plugin-installer", event.correlationId(), event.sessionId()),
                out);
            // Kernel-owned event: PluginInterceptor re-scans, then announces system.catalog.ready,
            // on which agents and observers rebuild their view of the catalog.
            refreshCatalog(Map.of("name", id, "type", req.type()), out);
            startIfPersistent(id, out);
            log("installed: " + result, out);

        } catch (Exception e) {
            PluginBase.publish(
                KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))),
                    "plugin-installer", event.correlationId(), event.sessionId()),
                out);
            log("ERROR: " + e.getMessage(), out);
        }
    }

    static final String CAP_INSTALL = "capability.tool.plugin.install";
    static final String CAP_PROPOSE = "capability.tool.plugin.propose";
    static final String CAP_APPLY   = "capability.tool.plugin.apply";
    static final String CAP_REMOVE  = "capability.tool.plugin.remove";
    static final String CAP_CHECK   = "capability.tool.plugin.check";
    static final String CAP_ROLLBACK  = "capability.tool.plugin.rollback";
    static final String CAP_PROPOSALS = "capability.tool.plugin.proposals";

    /** Kernel-owned event: PluginInterceptor re-scans, then announces system.catalog.ready. */
    static void refreshCatalog(Map<String, ?> why, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.of("system.catalog.refresh", KernelEvent.MAPPER.writeValueAsString(why), "plugin-installer"), out);
    }

    /** The id the request installs: its name, or the id in its bundle's plugin.json. */
    static String pluginIdOf(Request req) {
        if (!req.name().isBlank() || req.bundlePath().isBlank()) return req.name();
        try {
            return KernelEvent.MAPPER.readTree(SafePath.resolveWithin(Workspace.ROOT, req.bundlePath()).resolve("plugin.json").toFile())
                    .path("id").asText("");
        } catch (Exception e) { return ""; }
    }

    static String proposalPluginId(Path kiwiRoot, String proposalId) {
        try {
            JsonNode req = KernelEvent.MAPPER.readTree(proposalsDir(kiwiRoot).resolve(proposalId).resolve("request.json").toFile());
            String name = req.path("name").asText("");
            return name.isBlank() ? KernelEvent.MAPPER.readTree(req.path("pluginJson").asText("{}")).path("id").asText("") : name;
        } catch (Exception e) { return ""; }
    }

    /**
     * A persistent plugin (a channel, a watcher) does not wait for its first call: once installed
     * or replaced it is started now through the kernel (system.plugin.restart starts a plugin that is
     * not running). The catalog refresh runs in the background, so a few tries.
     */
    static void startIfPersistent(String id, OutputStream out) {
        if (out == null || id == null || id.isBlank()) return;
        Plugins.Local p = Plugins.find(KIWI_ROOT, id);
        if (p == null || !"persistent".equals(p.manifest().path("lifecycle").path("mode").asText(""))) return;
        Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 10; i++) {
                try {
                    Thread.sleep(1000);
                    KernelClient.Reply r = KernelClient.invoke("system.plugin.restart", Map.of("id", id), 10_000);
                    String said = r == null ? "" : r.payload();
                    if (said.contains("Restarted")) { log("started " + id, out); return; }
                } catch (Exception ignored) { }
            }
            log("could not start " + id + " now; it starts at the next start", out);
        });
    }

    // ── Remove ────────────────────────────────────────────────────────────────

    /**
     * Removes an installed plugin: stop, move its folder aside ("_" folders are not scanned), delete it.
     * Secrets stay in the vault; its data (data/<id>.json, data/<id>/) only goes with purgeData.
     */
    static String remove(Path kiwiRoot, String id, boolean purgeData, OutputStream out) throws Exception {
        if (!NAME.matcher(id).matches()) throw new IllegalArgumentException("invalid id '" + id + "'");
        Plugins.Local p = Plugins.find(kiwiRoot, id);
        if (p == null) throw new IllegalArgumentException("no installed plugin has the id '" + id + "'");
        if (p.core() || "plugin-installer".equals(id))
            throw new IllegalArgumentException(id + " is part of the application core (\"core\": true) and cannot be removed");
        killPlugin(p.dir(), out);
        Path aside = p.dir().resolveSibling("_removed-" + id + "-" + System.currentTimeMillis());
        for (int attempt = 0; ; attempt++) {               // the stopped process may still hold its folder for a moment
            try { move(p.dir(), aside); break; }
            catch (IOException e) {
                if (attempt >= 20) throw new IllegalStateException("could not remove " + relative(kiwiRoot, p.dir()) + ": " + e.getMessage());
                Thread.sleep(500);
            }
        }
        deleteDirectory(aside);                            // anything left is a "_" folder: invisible to the scan
        List<String> purged = new ArrayList<>();
        if (purgeData)
            for (Path d : List.of(kiwiRoot.resolve("data").resolve(id + ".json"), kiwiRoot.resolve("data").resolve(id)))
                if (Files.exists(d)) { deleteDirectory(d); purged.add(relative(kiwiRoot, d)); }
        List<String> secrets = new ArrayList<>();
        p.manifest().path("secrets").forEach(sc -> secrets.add(sc.path("key").asText()));
        return "removed " + id + " " + p.version() + " (" + relative(kiwiRoot, p.dir()) + ") — its capabilities are gone after the catalog refresh"
                + (purged.isEmpty() ? (purgeData ? "; it had no data" : "; its data in data/ was kept") : "; data deleted: " + String.join(", ", purged))
                + (secrets.isEmpty() ? "" : "; its secrets stay in the vault: " + String.join(", ", secrets));
    }

    // ── Check ─────────────────────────────────────────────────────────────────

    /**
     * The gates of an install, without installing: the installed plugin {@code id}, or a folder in
     * workspace/ ({@code bundlePath}, staged next to its destination so relative //SOURCES resolve).
     * Builds it and runs its regression suite on an isolated kernel; throws when anything fails.
     */
    static String check(Path kiwiRoot, Path mk8Root, JsonNode input, OutputStream out) throws Exception {
        String id = input.path("id").asText("").trim(), bundlePath = input.path("bundlePath").asText("").trim();
        Path dir, staging = null;
        if (!bundlePath.isBlank()) {
            Path workspace = kiwiRoot.equals(KIWI_ROOT) ? Workspace.ROOT : kiwiRoot.resolve("workspace").normalize();
            Bundle b = bundleOf(workspace, requestOf(input));
            staging = resolveDestination(kiwiRoot, b.request().type(), b.request().name())
                    .resolveSibling("_check-" + b.request().name() + "-" + System.currentTimeMillis());
            Files.createDirectories(staging);
            copyBundle(b.dir(), staging);
            dir = staging;
        } else {
            Plugins.Local p = Plugins.find(kiwiRoot, id);
            if (p == null) throw new IllegalArgumentException("give the id of an installed plugin or a bundlePath; '" + id + "' is not installed");
            dir = p.dir();
        }
        try {
            JsonNode pj = parseAndValidatePluginJson(Files.readString(dir.resolve("plugin.json")));
            String type = pj.path("type").asText("");
            if ("agent".equals(type)) {
                if (!Files.isRegularFile(dir.resolve("persona.md"))) throw new IllegalArgumentException("agent without persona.md");
                return "check passed: " + pj.path("id").asText() + " " + pj.path("version").asText() + " — an agent (persona.md present), nothing to build";
            }
            String javaFile = pj.path("launch").path("command").path(1).asText("");
            prebuild(dir, javaFile, out);
            List<Case> suite = loadSuite(dir);
            return "check passed: " + pj.path("id").asText() + " " + pj.path("version").asText() + " — build OK — "
                    + smokeGate(mk8Root, dir, pj, null, suite, suite.size(), out);
        } finally {
            if (staging != null) deleteDirectory(staging);
        }
    }

    // ── Requires ──────────────────────────────────────────────────────────────

    /** The capabilities live in this kernel; null when unknown (then they are not checked). Tests replace it. */
    static java.util.function.Supplier<Set<String>> liveCapabilities = () -> {
        try {
            KernelClient.Reply r = KernelClient.invoke("system.capability.list", Map.of(), 5_000);
            if (r == null || !r.ok()) return null;
            Set<String> names = new HashSet<>();
            for (JsonNode c : KernelEvent.MAPPER.readTree(KernelEvent.MAPPER.readTree(r.payload()).path("result").asText("[]")))
                names.add(c.path("capability").asText(c.path("name").asText()));
            return names;
        } catch (Exception e) { return null; }
    };

    /**
     * Refuses a plugin this application cannot run: it needs a newer MK8 platform (requires.platform),
     * a plugin it requires is not installed, or a capability it requires is not offered. Declaring
     * secrets implies requiring secret.get (a vault).
     */
    static void requireAvailable(Path kiwiRoot, Path mk8Root, JsonNode pj) {
        List<String> missing = new ArrayList<>();
        String gap = Plugins.platformGap(pj.path("requires"), Plugins.platformVersion(mk8Root));
        if (gap != null) missing.add(gap);
        for (JsonNode n : pj.path("requires").path("plugins"))
            if (Plugins.find(kiwiRoot, n.asText()) == null) missing.add("the plugin " + n.asText());
        Set<String> caps = new LinkedHashSet<>();
        pj.path("requires").path("capabilities").forEach(n -> caps.add(n.asText()));
        if (pj.path("secrets").size() > 0) caps.add("secret.get");
        if (!caps.isEmpty()) {
            Set<String> live = liveCapabilities.get();
            if (live != null) for (String c : caps) if (!live.contains(c)) missing.add("the capability " + c);
        }
        if (!missing.isEmpty())
            throw new IllegalStateException(pj.path("id").asText() + " needs " + String.join(", ", missing)
                    + ", which this application does not have — install that first, or this plugin cannot run here");
    }

    static void reply(KernelEvent event, String type, Map<String, ?> body, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(body),
                "plugin-installer", event.correlationId(), event.sessionId()), out);
    }

    static Request requestOf(JsonNode input) throws Exception {
        return new Request(
                    input.path("type").asText("").trim(),
                    input.path("name").asText("").trim(),
                    input.path("pluginJson").asText("").trim(),
                    input.path("javaCode").asText("").trim(),
                    input.path("javaFilePath").asText("").trim(),
                    input.path("personaMd").asText("").trim(),
                    input.path("overwrite").asBoolean(false),
                    smokeTestOf(input.get("smokeTest")),
                    input.path("skipSmokeTest").asBoolean(false),
                    input.path("skipReason").asText("").trim(),
                    input.path("bundlePath").asText("").trim(),
                    null);      // bundleDir is set only internally (a proposal's own copy), never from input
    }

    /** smokeTest arrives as an object or — from LLM tool calls — as a JSON string. */
    static JsonNode smokeTestOf(JsonNode node) throws Exception {
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) return node.asText().isBlank() ? null : KernelEvent.MAPPER.readTree(node.asText());
        return node;
    }

    // ── Install pipeline ──────────────────────────────────────────────────────

    /** A built, gate-checked staging copy, not installed yet. */
    record Staged(Path staging, Path destDir, String smoke, Path srcFile, String stamp, String javaCode, boolean bundle) {}

    /**
     * Installs {@code req} under {@code kiwiRoot}. Steps that can fail (validation, build, smoke and
     * regression gate) run on a staging copy; the installed plugin is replaced only once they passed.
     * {@code out} may be null (tests): then no stop request is published for a replaced plugin.
     */
    static String install(Path kiwiRoot, Path mk8Root, Request req, OutputStream out) throws Exception {
        Staged st = stage(kiwiRoot, mk8Root, req, out);
        try {
            // 5 — Promote atomically, with rollback
            promote(st.staging(), st.destDir(), "_backup-" + st.stamp(), out);
        } catch (Exception e) {
            deleteDirectory(st.staging());
            throw e;
        }
        // 6 — Only now is the handed-over source no longer needed
        deleteSource(st.srcFile());
        return "installed " + relative(kiwiRoot, st.destDir()) + " — " + st.smoke() + " — available after catalog refresh";
    }

    /** Steps 1–4: validate, stage, build, gates. The caller promotes or discards the staging copy. */
    static Staged stage(Path kiwiRoot, Path mk8Root, Request req, OutputStream out) throws Exception {
        // 1 — Validate everything before touching the disk
        // The real Kiwi uses the shared workspace (MK8_WORKSPACE_DIR may move it); a test tree its own.
        Path   workspace = kiwiRoot.equals(KIWI_ROOT) ? Workspace.ROOT : kiwiRoot.resolve("workspace").normalize();
        Bundle bundle    = bundleOf(workspace, req);
        if (bundle != null) req = bundle.request();

        if (req.type().isBlank())       throw new IllegalArgumentException("'type' is required");
        if (!NAME.matcher(req.name()).matches())
            throw new IllegalArgumentException("invalid name '" + req.name() + "' — use ^[a-z0-9][a-z0-9-]{1,48}$");
        if (req.pluginJson().isBlank()) throw new IllegalArgumentException("'pluginJson' is required");
        if (req.skipSmokeTest() && req.skipReason().isBlank())
            throw new IllegalArgumentException("skipSmokeTest requires a skipReason");

        Path   srcFile   = bundle != null && req.bundleDir() == null ? bundle.dir() : null;
        String javaCode  = req.javaCode();
        if (!req.javaFilePath().isBlank()) {   // code handed over as a workspace file (preserves newlines)
            srcFile = SafePath.resolveWithin(workspace, req.javaFilePath());
            if (!Files.isRegularFile(srcFile))
                throw new IllegalArgumentException("javaFilePath not found: workspace/" + req.javaFilePath());
            javaCode = Files.readString(srcFile);
        }

        JsonNode pjNode   = parseAndValidatePluginJson(req.pluginJson());
        requireAvailable(kiwiRoot, mk8Root, pjNode);
        validateAccounts(kiwiRoot, pjNode);
        String   javaFile = null;
        if (bundle != null) {
            javaFile = bundle.javaFile();          // a published bundle is taken as is: no LLM-output repairs
        } else if (!"agent".equals(req.type())) {
            if (javaCode.isBlank())
                throw new IllegalArgumentException("javaCode is required for type=" + req.type());
            javaCode = restoreNewlines(javaCode);
            javaCode = restoreQuotes(javaCode);
            javaCode = fixUnbalancedBraces(javaCode);
            javaCode = fixMissingImports(javaCode);
            javaCode = fixNonStaticFields(javaCode);
            javaCode = fixEventScoping(javaCode);
            if (!javaCode.startsWith("///usr/bin/env jbang"))
                throw new IllegalArgumentException("javaCode must start with JBang header (///usr/bin/env jbang)");
            javaFile = extractClassName(javaCode) + ".java";
        }

        Path destDir = resolveDestination(kiwiRoot, req.type(), req.name());
        boolean replacing = Files.exists(destDir);
        if (replacing && !req.overwrite())
            throw new IllegalStateException("Directory already exists: " + relative(kiwiRoot, destDir)
                + " — it is installed and was not replaced. Replacing it needs overwrite:true in the original"
                + " request; do not retry with overwrite on your own: report that the plugin already exists");

        // Regression suite: an installed tool's cases must keep passing, and no capability may vanish
        boolean tool = "tool".equals(req.type());
        List<Case> old = replacing && tool ? loadSuite(destDir) : List.of();
        if (replacing && tool) requireCapabilitiesKept(destDir, pjNode);
        boolean agentChange = replacing && "agent".equals(req.type()) && bundle == null;   // a published bundle is the author's
        if (agentChange) { requireCapabilitiesKept(destDir, pjNode); requireNoWiderAccess(destDir, pjNode); }
        List<Case> suite = merge(old, caseOf(req.smokeTest()));
        if (bundle != null) for (Case c : bundle.cases()) suite = merge(suite, c);   // the bundle's own regression.json
        if (replacing && tool && req.skipSmokeTest() && !old.isEmpty())
            throw new IllegalStateException("the regression suite of an installed tool cannot be skipped ("
                + old.size() + " case(s) in " + relative(kiwiRoot, destDir) + "/" + SUITE_FILE + ")");
        if (replacing && tool && !req.skipSmokeTest() && suite.isEmpty())
            throw new IllegalArgumentException("replacing " + relative(kiwiRoot, destDir) + " needs a regression case and it has"
                + " none: give a smokeTest with an input (it becomes the tool's first case)");

        // 2 — Stage next to the destination (same depth → relative //SOURCES keep resolving)
        String stamp   = req.name() + "-" + System.currentTimeMillis();
        Path   staging = destDir.resolveSibling("_staging-" + stamp);
        Files.createDirectories(staging);
        try {
            int fileCount = bundle != null ? copyBundle(bundle.dir(), staging) : 0;
            fileCount = Math.max(fileCount, writeFiles(staging, pjNode, javaFile, bundle != null ? "" : javaCode,
                                                        bundle != null ? "" : req.personaMd()));
            if (replacing && bundle == null) fileCount += keepUnwritten(destDir, staging);
            log("staged " + fileCount + " file(s) in " + relative(kiwiRoot, staging), out);
            String runs = Plugins.runProblem(pjNode, Plugins.sources(staging));   // what runs is what is installed
            if (runs != null) throw new SecurityException("the plugin would run code outside its files — " + runs);

            // 3 — Build (agents use the shared Agent.java — nothing to build)
            if (javaFile != null) prebuild(staging, javaFile, out);

            // 4 — Smoke and regression gate (tools only)
            String smoke = !tool               ? "smoke gate: not applicable to type=" + req.type()
                         : req.skipSmokeTest() ? "smoke gate: skipped (" + req.skipReason() + ")"
                         : smokeGate(mk8Root, staging, pjNode, req.smokeTest(), suite, old.size(), out);
            if (tool && !suite.isEmpty()) writeSuite(staging, suite);
            return new Staged(staging, destDir, smoke, srcFile, stamp, javaCode, bundle != null);
        } catch (Exception e) {
            deleteDirectory(staging);
            throw e;
        }
    }

    // ── Regression suite ──────────────────────────────────────────────────────

    static final String SUITE_FILE = "regression.json";

    /**
     * One regression case: invoke capability with input; the answer must be a usable result containing
     * each string and, when given, matching the regular expression {@code matches} (found anywhere).
     */
    record Case(String capability, JsonNode input, List<String> contains, String matches, int timeoutSec, boolean error) {
        ObjectNode toJson() {
            ObjectNode n = KernelEvent.MAPPER.createObjectNode();
            n.put("capability", capability);
            n.set("input", input);
            if (error) n.put("error", true);
            if (!contains.isEmpty()) contains.forEach(n.putArray("contains")::add);
            if (matches != null) n.put("matches", matches);
            if (timeoutSec != SMOKE_TIMEOUT_SEC) n.put("timeoutSec", timeoutSec);
            return n;
        }
        String label() { return capability + " " + truncate(input.toString(), 120); }
    }

    /** A smokeTest with an input becomes a case; without input it only checks start-and-register. */
    static Case caseOf(JsonNode t) {
        if (t == null || !t.has("input") || t.path("capability").asText("").isBlank()) return null;
        List<String> contains = new ArrayList<>();
        for (JsonNode c : t.path("contains")) if (!c.asText("").isEmpty()) contains.add(c.asText());
        String matches = t.path("matches").asText("");
        if (!matches.isEmpty()) java.util.regex.Pattern.compile(matches);      // a bad pattern fails here, clearly
        return new Case(t.path("capability").asText(), t.get("input"), List.copyOf(contains),
                matches.isEmpty() ? null : matches, t.path("timeoutSec").asInt(SMOKE_TIMEOUT_SEC),
                t.path("error").asBoolean(false));
    }

    static List<Case> loadSuite(Path dir) throws Exception {
        Path f = dir.resolve(SUITE_FILE);
        if (!Files.isRegularFile(f)) return List.of();
        List<Case> cases = new ArrayList<>();
        for (JsonNode c : KernelEvent.MAPPER.readTree(Files.readString(f)).path("cases")) {
            Case k = caseOf(c);
            if (k != null) cases.add(k);
        }
        return cases;
    }

    static void writeSuite(Path dir, List<Case> suite) throws Exception {
        ObjectNode root = KernelEvent.MAPPER.createObjectNode();
        suite.forEach(c -> root.withArray("cases").add(c.toJson()));
        Files.writeString(dir.resolve(SUITE_FILE), KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
    }

    /** The old cases, then the new one unless it repeats an old case (same capability and input). */
    static List<Case> merge(List<Case> old, Case fresh) {
        List<Case> all = new ArrayList<>(old);
        if (fresh != null && old.stream().noneMatch(c -> c.capability().equals(fresh.capability()) && c.input().equals(fresh.input())))
            all.add(fresh);
        return all;
    }

    /** A replacement must still declare every capability the installed version declares. */
    static void requireCapabilitiesKept(Path destDir, JsonNode newPj) throws Exception {
        Path f = destDir.resolve("plugin.json");
        if (!Files.isRegularFile(f)) return;
        Set<String> now = new HashSet<>();
        for (JsonNode c : newPj.path("capabilities")) now.add(c.path("name").asText());
        List<String> gone = new ArrayList<>();
        for (JsonNode c : KernelEvent.MAPPER.readTree(Files.readString(f)).path("capabilities"))
            if (!now.contains(c.path("name").asText())) gone.add(c.path("name").asText());
        if (!gone.isEmpty())
            throw new IllegalArgumentException("the new version drops capabilities the installed one provides: " + gone
                    + " — a modification must keep every existing capability");
    }

    /**
     * The installed plugin's files the new version does not write (README.md, an agent's mind.md and
     * workspace.md…) are kept — except Java sources and the regression suite, which the new version owns.
     */
    static int keepUnwritten(Path destDir, Path staging) throws Exception {
        int kept = 0;
        for (String rel : files(destDir).keySet()) {
            if (rel.endsWith(".java") || rel.equals(SUITE_FILE)) continue;
            Path to = staging.resolve(rel);
            if (Files.exists(to)) continue;
            Files.createDirectories(to.getParent());
            Files.copy(destDir.resolve(rel), to);
            kept++;
        }
        return kept;
    }

    /** A change to an installed agent may not let it see more than it does: internal tools or more tags. */
    static void requireNoWiderAccess(Path destDir, JsonNode newPj) throws Exception {
        Path f = destDir.resolve("plugin.json");
        if (!Files.isRegularFile(f)) return;
        JsonNode was = KernelEvent.MAPPER.readTree(Files.readString(f)).path("agent"), now = newPj.path("agent");
        if (!was.path("seeInternalTools").asBoolean(false) && now.path("seeInternalTools").asBoolean(false))
            throw new IllegalArgumentException("the change would let the agent see internal tools (seeInternalTools) — not allowed in a change");
        Set<String> oldTags = new HashSet<>(), newTags = new HashSet<>();
        was.path("toolTags").forEach(t -> oldTags.add(t.asText()));
        now.path("toolTags").forEach(t -> newTags.add(t.asText()));
        boolean oldAll = oldTags.isEmpty() || oldTags.contains("*"), newAll = newTags.isEmpty() || newTags.contains("*");
        if (!oldAll && (newAll || !oldTags.containsAll(newTags)))
            throw new IllegalArgumentException("the change would widen the agent's tools (toolTags " + oldTags + " → "
                    + (newAll ? "all" : newTags) + ") — not allowed in a change");
    }

    // ── Proposals (D4: change an installed plugin only after review) ──────────

    static final Pattern PROPOSAL_ID = Pattern.compile("^p-[a-z0-9][a-z0-9-]{1,48}-\\d{10,}$");

    static Path proposalsDir(Path kiwiRoot) { return kiwiRoot.resolve("data").resolve("proposals"); }

    /** Stages and gate-checks a change to an installed plugin and keeps it, with its diff, as a proposal. */
    static String propose(Path kiwiRoot, Path mk8Root, Request req, OutputStream out) throws Exception {
        Path workspace = kiwiRoot.equals(KIWI_ROOT) ? Workspace.ROOT : kiwiRoot.resolve("workspace").normalize();
        Bundle bundle  = bundleOf(workspace, req);
        Request given  = req;                          // stage() reads the bundle itself
        if (bundle != null) req = bundle.request();
        if (!NAME.matcher(req.name()).matches())
            throw new IllegalArgumentException("invalid name '" + req.name() + "' — use ^[a-z0-9][a-z0-9-]{1,48}$");
        Path destDir = resolveDestination(kiwiRoot, req.type(), req.name());
        if (!Files.isDirectory(destDir))
            throw new IllegalArgumentException("nothing installed at " + relative(kiwiRoot, destDir)
                    + " — a proposal changes an existing plugin; a new one is installed with tool.plugin.install");
        String installedHash = hashDir(destDir);
        Staged st = stage(kiwiRoot, mk8Root, given.overwriting(), out);
        String id = "p-" + req.name() + "-" + System.currentTimeMillis();
        Path dir = proposalsDir(kiwiRoot).resolve(id);
        String diff;
        try {
            diff = diffDirs(destDir, st.staging());
            if (diff.isBlank()) throw new IllegalArgumentException("the proposal changes nothing in " + relative(kiwiRoot, destDir));
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("diff.txt"), diff);
            if (st.bundle()) copyDir(st.staging(), dir.resolve("bundle"));   // apply installs exactly these files
            ObjectNode r = KernelEvent.MAPPER.createObjectNode();
            r.put("type", req.type()).put("name", req.name()).put("pluginJson", req.pluginJson())
             .put("javaCode", st.javaCode()).put("personaMd", req.personaMd());
            if (req.smokeTest() != null) r.set("smokeTest", req.smokeTest());
            if (req.skipSmokeTest()) r.put("skipSmokeTest", true).put("skipReason", req.skipReason());
            if (st.bundle()) r.put("bundle", true);
            Files.writeString(dir.resolve("request.json"), KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(r));
            ObjectNode meta = KernelEvent.MAPPER.createObjectNode();
            meta.put("id", id).put("type", req.type()).put("name", req.name()).put("target", relative(kiwiRoot, destDir))
                .put("installedHash", installedHash).put("status", "proposed")
                .put("createdAt", java.time.Instant.now().toString()).put("gate", st.smoke());
            writeMeta(dir, meta);
        } finally {
            deleteDirectory(st.staging());
        }
        deleteSource(st.srcFile());
        return "proposal " + id + " for " + relative(kiwiRoot, destDir) + " — " + st.smoke() + " — " + diffStat(diff)
                + " — review data/proposals/" + id + "/diff.txt; nothing is installed until tool.plugin.apply"
                + " {\"proposalId\": \"" + id + "\"} runs — only when the owner says \"aplique a proposta " + id + "\" (their message is the approval)";
    }

    /** Installs a proposal: only over the version it was made against; the gates run again. */
    static String apply(Path kiwiRoot, Path mk8Root, String id, OutputStream out) throws Exception {
        if (!PROPOSAL_ID.matcher(id).matches()) throw new IllegalArgumentException("invalid proposalId '" + id + "'");
        Path dir = proposalsDir(kiwiRoot).resolve(id);
        if (!Files.isRegularFile(dir.resolve("meta.json"))) throw new IllegalArgumentException("no proposal " + id);
        ObjectNode meta = (ObjectNode) KernelEvent.MAPPER.readTree(Files.readString(dir.resolve("meta.json")));
        if (!"proposed".equals(meta.path("status").asText()))
            throw new IllegalStateException("proposal " + id + " is already " + meta.path("status").asText());
        JsonNode stored = KernelEvent.MAPPER.readTree(Files.readString(dir.resolve("request.json")));
        Request req = requestOf(stored);
        req = new Request(req.type(), req.name(), req.pluginJson(), req.javaCode(), "", req.personaMd(), true,
                req.smokeTest(), req.skipSmokeTest(), req.skipReason(), "",
                stored.path("bundle").asBoolean(false) ? dir.resolve("bundle") : null);
        Path destDir = resolveDestination(kiwiRoot, req.type(), req.name());
        if (!Files.isDirectory(destDir) || !hashDir(destDir).equals(meta.path("installedHash").asText()))
            throw new IllegalStateException("the installed " + relative(kiwiRoot, destDir) + " changed since proposal " + id
                    + " was made — it was not applied; make a new proposal against the current version");
        Path previous = dir.resolve("previous");
        deleteDirectory(previous);
        copyDir(destDir, previous);
        try {
            String r = install(kiwiRoot, mk8Root, req, out);
            meta.put("status", "applied").put("appliedAt", java.time.Instant.now().toString())
                .put("appliedHash", hashDir(destDir));
            writeMeta(dir, meta);
            return "applied " + id + ": " + r + " — the replaced version is kept in data/proposals/" + id + "/previous/"
                    + "; to go back to it the owner says \"reverta a proposta " + id + "\" (tool.plugin.rollback)";
        } catch (Exception e) {
            deleteDirectory(previous);
            meta.put("status", "failed").put("reason", String.valueOf(e.getMessage()));
            writeMeta(dir, meta);
            throw new IllegalStateException("proposal " + id + " was not applied, the installed version is unchanged: " + e.getMessage(), e);
        }
    }

    /**
     * Puts back the version an applied proposal replaced: only while the plugin is exactly what the
     * proposal installed, and only from a previous/ that is still the version it was copied from.
     */
    static String rollback(Path kiwiRoot, String id, OutputStream out) throws Exception {
        if (!PROPOSAL_ID.matcher(id).matches()) throw new IllegalArgumentException("invalid proposalId '" + id + "'");
        Path dir = proposalsDir(kiwiRoot).resolve(id);
        if (!Files.isRegularFile(dir.resolve("meta.json"))) throw new IllegalArgumentException("no proposal " + id);
        ObjectNode meta = (ObjectNode) KernelEvent.MAPPER.readTree(Files.readString(dir.resolve("meta.json")));
        String status = meta.path("status").asText();
        if (!"applied".equals(status))
            throw new IllegalStateException("proposal " + id + " is " + status + " — only an applied proposal can be rolled back");
        Path previous = dir.resolve("previous");
        String appliedHash = meta.path("appliedHash").asText("");
        if (appliedHash.isBlank() || !Files.isDirectory(previous))
            throw new IllegalStateException("proposal " + id + " was applied before rollback existed: its previous version is in data/proposals/"
                    + id + "/previous/ and is not put back automatically — make a new proposal to change the plugin");
        if (!hashDir(previous).equals(meta.path("installedHash").asText()))
            throw new IllegalStateException("data/proposals/" + id + "/previous/ is not the version it was copied from — not rolled back");
        Path destDir = resolveDestination(kiwiRoot, meta.path("type").asText(), meta.path("name").asText());
        if (!Files.isDirectory(destDir) || !hashDir(destDir).equals(appliedHash))
            throw new IllegalStateException("the installed " + relative(kiwiRoot, destDir) + " changed since proposal " + id
                    + " was applied — not rolled back, so that later change is not lost");
        String stamp = meta.path("name").asText() + "-" + System.currentTimeMillis();
        Path staging = destDir.resolveSibling("_rollback-" + stamp);
        try {
            copyDir(previous, staging);
            promote(staging, destDir, "_backup-" + stamp, out);
        } finally {
            deleteDirectory(staging);
        }
        meta.put("status", "rolled_back").put("rolledBackAt", java.time.Instant.now().toString());
        writeMeta(dir, meta);
        return "rolled back " + id + ": " + relative(kiwiRoot, destDir) + " is again the version it replaced (its data in data/ was not touched)";
    }

    /** The proposals, newest first; status filters them (proposed, applied, rolled_back, failed). */
    static List<Map<String, Object>> proposals(Path kiwiRoot, String status) throws Exception {
        List<Map<String, Object>> all = new ArrayList<>();
        Path root = proposalsDir(kiwiRoot);
        if (!Files.isDirectory(root)) return all;
        try (var dirs = Files.list(root)) {
            for (Path d : dirs.filter(p -> Files.isRegularFile(p.resolve("meta.json"))).toList()) {
                JsonNode m = KernelEvent.MAPPER.readTree(Files.readString(d.resolve("meta.json")));
                if (!status.isBlank() && !status.equals(m.path("status").asText())) continue;
                Map<String, Object> p = new LinkedHashMap<>();
                for (String f : List.of("id", "type", "name", "target", "status", "createdAt", "appliedAt", "rolledBackAt", "gate", "reason"))
                    if (!m.path(f).asText("").isBlank()) p.put(f, m.path(f).asText());
                Path diff = d.resolve("diff.txt");
                if (Files.isRegularFile(diff)) p.put("change", diffStat(Files.readString(diff)));
                Path installed = kiwiRoot.resolve(m.path("target").asText("-")).normalize().resolve("plugin.json");
                if (Files.isRegularFile(installed)) {                  // the names its incidents and logs carry
                    JsonNode pj = KernelEvent.MAPPER.readTree(Files.readString(installed));
                    if (!pj.path("id").asText("").isBlank()) p.put("plugin", pj.path("id").asText());
                    if (!pj.path("launch").path("name").asText("").isBlank()) p.put("logName", pj.path("launch").path("name").asText());
                    List<String> caps = new ArrayList<>();                 // the kernel names one that never came up by its capability
                    pj.path("capabilities").forEach(c -> { if (!c.path("name").asText("").isBlank()) caps.add(c.path("name").asText()); });
                    if (!caps.isEmpty()) p.put("capabilities", caps);
                }
                all.add(p);
            }
        }
        all.sort(Comparator.comparing((Map<String, Object> p) -> String.valueOf(p.getOrDefault("createdAt", ""))).reversed());
        return all;
    }

    static void writeMeta(Path dir, JsonNode meta) throws Exception {
        Files.writeString(dir.resolve("meta.json"), KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(meta));
    }

    /** The plugin's files (relative path → content), skipping hidden and "_" entries. */
    static SortedMap<String, String> files(Path dir) throws Exception {
        SortedMap<String, String> m = new TreeMap<>();
        if (!Files.isDirectory(dir)) return m;
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                String rel = dir.relativize(f).toString().replace('\\', '/');
                if (Arrays.stream(rel.split("/")).anyMatch(part -> part.startsWith(".") || part.startsWith("_"))) continue;
                m.put(rel, Files.size(f) > 512_000 ? "<binary or large file, " + Files.size(f) + " bytes>" : Files.readString(f));
            }
        }
        return m;
    }

    static String hashDir(Path dir) throws Exception {
        var md = java.security.MessageDigest.getInstance("SHA-256");
        for (var e : files(dir).entrySet()) {
            md.update(e.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(e.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update((byte) 0);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static void copyDir(Path from, Path to) throws Exception {
        try (var walk = Files.walk(from)) {
            for (Path f : walk.toList()) {
                Path t = to.resolve(from.relativize(f).toString());
                if (Files.isDirectory(f)) Files.createDirectories(t);
                else Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** A unified diff of every file that differs between the installed and the new version. */
    static String diffDirs(Path installed, Path proposed) throws Exception {
        var a = files(installed);
        var b = files(proposed);
        StringBuilder out = new StringBuilder();
        for (String name : new TreeSet<>(union(a.keySet(), b.keySet()))) {
            String x = a.getOrDefault(name, null), y = b.getOrDefault(name, null);
            if (Objects.equals(x, y)) continue;
            if (name.endsWith(".json")) { x = prettyJson(x); y = prettyJson(y); }   // formatting is not a change
            if (Objects.equals(x, y)) continue;
            out.append("--- a/").append(x == null ? "/dev/null" : name).append('\n')
               .append("+++ b/").append(y == null ? "/dev/null" : name).append('\n')
               .append(unifiedDiff(lines(x), lines(y), 3));
        }
        return out.toString();
    }

    static String prettyJson(String s) {
        if (s == null) return null;
        try { return KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(KernelEvent.MAPPER.readTree(s)); }
        catch (Exception e) { return s; }
    }

    static Set<String> union(Set<String> a, Set<String> b) { Set<String> u = new HashSet<>(a); u.addAll(b); return u; }

    static List<String> lines(String s) { return s == null ? List.of() : List.of(s.split("\r?\n", -1)); }

    /** Line diff (LCS) printed as unified hunks with {@code ctx} lines of context. */
    static String unifiedDiff(List<String> a, List<String> b, int ctx) {
        int n = a.size(), m = b.size();
        if ((long) n * m > 4_000_000L) return "@@ files too large to diff (" + n + " → " + m + " lines) @@\n";
        int[][] l = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--)
            for (int j = m - 1; j >= 0; j--)
                l[i][j] = a.get(i).equals(b.get(j)) ? l[i + 1][j + 1] + 1 : Math.max(l[i + 1][j], l[i][j + 1]);
        List<String> ops = new ArrayList<>();                       // " x", "-x", "+x"
        int i = 0, j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && a.get(i).equals(b.get(j))) { ops.add(" " + a.get(i)); i++; j++; }
            else if (i < n && (j == m || l[i + 1][j] >= l[i][j + 1])) ops.add("-" + a.get(i++));   // removals first
            else ops.add("+" + b.get(j++));
        }
        StringBuilder out = new StringBuilder();
        int k = 0;
        while (k < ops.size()) {
            if (ops.get(k).startsWith(" ")) { k++; continue; }
            int start = Math.max(0, k - ctx), end = k;
            while (end < ops.size()) {                              // extend while changes are within 2*ctx
                int next = end;
                while (next < ops.size() && ops.get(next).startsWith(" ")) next++;
                if (next >= ops.size() || next - end > 2 * ctx) break;
                end = next;
                while (end < ops.size() && !ops.get(end).startsWith(" ")) end++;
            }
            int stop = Math.min(ops.size(), end + ctx);
            int aLine = 1, bLine = 1;
            for (int q = 0; q < start; q++) { if (!ops.get(q).startsWith("+")) aLine++; if (!ops.get(q).startsWith("-")) bLine++; }
            int aCount = 0, bCount = 0;
            for (int q = start; q < stop; q++) { if (!ops.get(q).startsWith("+")) aCount++; if (!ops.get(q).startsWith("-")) bCount++; }
            out.append("@@ -").append(aLine).append(',').append(aCount).append(" +").append(bLine).append(',').append(bCount).append(" @@\n");
            for (int q = start; q < stop; q++) out.append(ops.get(q)).append('\n');
            k = stop;
        }
        return out.toString();
    }

    static String diffStat(String diff) {
        int files = 0, plus = 0, minus = 0;
        for (String line : diff.split("\n")) {
            if (line.startsWith("+++ ")) files++;
            else if (line.startsWith("+")) plus++;
            else if (line.startsWith("-") && !line.startsWith("--- ")) minus++;
        }
        return "diff: " + files + " file(s), +" + plus + " -" + minus + " lines";
    }

    // ── Bundles (a published plugin: a folder with plugin.json and every file it needs) ──────

    static final int  BUNDLE_MAX_FILES = 200;
    static final long BUNDLE_MAX_BYTES = 20L * 1024 * 1024;
    static final Pattern BUNDLE_REFUSED = Pattern.compile("(?i).*\\.(class|jar|db|sqlite|key|env|exe|dll|so|dylib|bat|cmd|ps1|sh)$");

    /** A bundle folder, checked, and the request it stands for (type and name come from its plugin.json). */
    record Bundle(Path dir, Request request, String javaFile, List<Case> cases) {}

    /**
     * bundlePath (a folder in workspace/, e.g. one tool.registry.fetch prepared) installs a whole
     * plugin folder instead of single artifacts. Its plugin.json says the type and the name (= id);
     * its regression.json cases join the gate. Hidden, "_", linked or binary files are refused.
     */
    static Bundle bundleOf(Path workspace, Request req) throws Exception {
        if (req.bundleDir() == null && req.bundlePath().isBlank()) return null;
        Path dir;
        if (req.bundleDir() != null) dir = req.bundleDir();
        else {
            if (!req.pluginJson().isBlank() || !req.javaCode().isBlank() || !req.javaFilePath().isBlank() || !req.personaMd().isBlank())
                throw new IllegalArgumentException("bundlePath carries the whole plugin: do not also give pluginJson, javaCode, javaFilePath or personaMd");
            dir = SafePath.resolveWithin(workspace, req.bundlePath());
        }
        if (!Files.isRegularFile(dir.resolve("plugin.json")))
            throw new IllegalArgumentException("bundlePath has no plugin.json: workspace/" + req.bundlePath());
        int count = 0; long bytes = 0;
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.toList()) {
                if (f.equals(dir)) continue;
                String rel = dir.relativize(f).toString().replace('\\', '/');
                if (Files.isSymbolicLink(f) || Arrays.stream(rel.split("/")).anyMatch(x -> x.startsWith(".") || x.startsWith("_")))
                    throw new SecurityException("bundle refused: hidden, '_' or linked entry " + rel);
                if (!Files.isRegularFile(f)) continue;
                if (BUNDLE_REFUSED.matcher(rel).matches()) throw new SecurityException("bundle refused: binary or script file " + rel);
                count++; bytes += Files.size(f);
            }
        }
        if (count > BUNDLE_MAX_FILES || bytes > BUNDLE_MAX_BYTES)
            throw new IllegalArgumentException("bundle too large: " + count + " files, " + bytes + " bytes");
        String   pjText = Files.readString(dir.resolve("plugin.json"));
        JsonNode pj     = parseAndValidatePluginJson(pjText);
        String   type   = pj.path("type").asText(""), id = pj.path("id").asText("");
        if (!req.type().isBlank() && !req.type().equals(type))
            throw new IllegalArgumentException("type '" + req.type() + "' given, the bundle's plugin.json says '" + type + "'");
        if (!req.name().isBlank() && !req.name().equals(id))
            throw new IllegalArgumentException("name '" + req.name() + "' given, the bundle's plugin.json id is '" + id + "'");
        String javaFile = null;
        if ("agent".equals(type)) {
            if (!Files.isRegularFile(dir.resolve("persona.md"))) throw new IllegalArgumentException("agent bundle without persona.md");
        } else {
            javaFile = pj.path("launch").path("command").path(1).asText("");
            if (!Files.isRegularFile(dir.resolve(javaFile)))
                throw new IllegalArgumentException("the bundle lacks " + javaFile + " (its launch.command)");
        }
        Request r = new Request(type, id, pjText, "", "", "", req.overwrite(), req.smokeTest(), req.skipSmokeTest(),
                req.skipReason(), req.bundlePath(), req.bundleDir());
        return new Bundle(dir, r, javaFile, loadSuite(dir));
    }

    /** Copies a checked bundle into the staging folder; returns the number of files. */
    static int copyBundle(Path bundle, Path staging) throws Exception {
        int n = 0;
        try (var walk = Files.walk(bundle)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                Path t = staging.resolve(bundle.relativize(f).toString()).normalize();
                if (!t.startsWith(staging)) throw new SecurityException("bundle entry escapes: " + f);
                Files.createDirectories(t.getParent());
                Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
        }
        return n;
    }

    /** The handed-over source (a workspace file or bundle folder) once it is installed or proposed. */
    static void deleteSource(Path src) throws Exception {
        if (src == null) return;
        if (Files.isDirectory(src)) deleteDirectory(src); else Files.deleteIfExists(src);
    }

    static int writeFiles(Path dir, JsonNode pjNode, String javaFile, String javaCode, String personaMd) throws Exception {
        int count = 1;
        Files.writeString(dir.resolve("plugin.json"),
            KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(pjNode));
        if (javaFile != null && !javaCode.isBlank()) { Files.writeString(dir.resolve(javaFile), javaCode); count++; }
        if (!personaMd.isBlank())                    { Files.writeString(dir.resolve("persona.md"), personaMd); count++; }
        return count;
    }

    /** Replaces {@code destDir} by {@code staging}; the previous version is restored on any failure. */
    static void promote(Path staging, Path destDir, String backupName, OutputStream out) throws Exception {
        Path backup = null;
        if (Files.exists(destDir)) {
            killPlugin(destDir, out);
            backup = destDir.resolveSibling(backupName);
            move(destDir, backup);
        }
        try {
            move(staging, destDir);
        } catch (Exception e) {
            if (backup != null && !Files.exists(destDir)) move(backup, destDir);   // rollback
            throw new IllegalStateException("could not replace " + destDir.getFileName()
                    + " (previous version kept): " + e.getMessage(), e);
        }
        if (backup != null) deleteDirectory(backup);
        log("promoted → " + destDir.getFileName(), out);
    }

    static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    // ── Validation ────────────────────────────────────────────────────────────

    static JsonNode parseAndValidatePluginJson(String pluginJson) throws Exception {
        JsonNode node;
        try {
            node = KernelEvent.MAPPER.readTree(pluginJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("plugin.json is not valid JSON: " + e.getMessage());
        }
        for (String req : List.of("id", "type", "version")) {
            if (!node.has(req) || node.get(req).asText().isBlank())
                throw new IllegalArgumentException("plugin.json missing required field: " + req);
        }
        // lifecycle is optional — inject default if absent
        if (!node.has("lifecycle") || node.get("lifecycle").isNull()) {
            ((ObjectNode) node).set("lifecycle",
                KernelEvent.MAPPER.createObjectNode().put("mode", "persistent"));
        }
        if (!node.has("launch") || !node.get("launch").has("command"))
            throw new IllegalArgumentException("plugin.json missing 'launch.command'");
        validateLaunchCommand(node.get("launch").get("command"), node.get("type").asText(""));
        validateCacheScope(node);
        return node;
    }

    /**
     * An idempotent capability's answer is reused for anyone who asks the same thing (kernel
     * idempotency cache). A plugin that declares secrets may answer from a person's account, so
     * each of its idempotent capabilities must say who may share the answer: "cacheScope":
     * "session" (only the same conversation) or "global" (public data, safe to share).
     */
    static void validateCacheScope(JsonNode node) {
        if (!node.path("secrets").isArray() || node.path("secrets").isEmpty()) return;
        for (JsonNode cap : node.path("capabilities")) {
            String scope = cap.path("cacheScope").asText("").toLowerCase(java.util.Locale.ROOT);
            if (cap.path("idempotent").asBoolean(false) && !scope.equals("session") && !scope.equals("global"))
                throw new IllegalArgumentException("capability " + cap.path("name").asText("?")
                        + " is idempotent and the plugin declares secrets: set \"cacheScope\" to \"session\""
                        + " (answer depends on the person's account) or \"global\" (public data)");
        }
    }

    /**
     * A key is one account for every plugin that declares it (docs/kiwi/family-f5-plano.md): the
     * vault stores a "pessoal" key as each person's own and a "casa" key once. A new plugin that
     * declares an installed plugin's key with a different "account" list is refused — otherwise one
     * of them would read the wrong person's (or the house's) key. Replacing a plugin is judged
     * against the others only.
     */
    static void validateAccounts(Path kiwiRoot, JsonNode node) {
        String self = node.path("id").asText("");
        Map<String, List<String>> mine = new LinkedHashMap<>();
        for (JsonNode s : node.path("secrets")) mine.put(s.path("key").asText(""), accountOf(s.path("account")));
        if (mine.isEmpty()) return;
        for (String dir : List.of("system", "tools")) {
            Path d = kiwiRoot.resolve(dir);
            if (!Files.isDirectory(d)) continue;
            try (var list = Files.list(d)) {
                for (Path m : list.map(x -> x.resolve("plugin.json")).filter(Files::isRegularFile).sorted().toList()) {
                    JsonNode other;
                    try { other = KernelEvent.MAPPER.readTree(Files.readString(m)); } catch (Exception e) { continue; }
                    String id = other.path("id").asText("");
                    if (id.equals(self)) continue;
                    for (JsonNode s : other.path("secrets")) {
                        List<String> want = mine.get(s.path("key").asText(""));
                        List<String> theirs = accountOf(s.path("account"));
                        if (want != null && !want.equals(theirs))
                            throw new IllegalArgumentException("secret " + s.path("key").asText() + " is declared with \"account\" "
                                    + want + " but the installed " + id + " declares it " + theirs
                                    + ": a key is one account for every plugin — use the same list (or another key name)");
                    }
                }
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        }
    }

    /** A manifest's account list as the vault reads it: lower case, known values, default ["casa"]. */
    static List<String> accountOf(JsonNode n) {
        List<String> out = new ArrayList<>();
        for (JsonNode a : n) {
            String v = a.asText("").strip().toLowerCase(java.util.Locale.ROOT);
            if ((v.equals("pessoal") || v.equals("casa")) && !out.contains(v)) out.add(v);
        }
        return out.isEmpty() ? List.of("casa") : out;
    }

    static void validateLaunchCommand(JsonNode cmdNode, String pluginType) {
        if (cmdNode == null || !cmdNode.isArray() || cmdNode.size() < 2)
            throw new IllegalArgumentException("launch.command must be an array like [\"jbang\", \"File.java\"]");
        String exe = cmdNode.get(0).asText("");
        if (!"jbang".equals(exe) && !"java".equals(exe))
            throw new SecurityException("launch.command executable must be 'jbang' or 'java', got '" + exe + "'");
        String target = cmdNode.get(1).asText("");
        if (target.isBlank() || target.startsWith("-") || target.contains("://") || !target.endsWith(".java"))
            throw new SecurityException("launch.command target must be a local .java file: " + target);
        if ("agent".equals(pluginType)) {
            if (!target.endsWith("/Agent.java") && !"Agent.java".equals(target) && !target.endsWith("\\Agent.java"))
                throw new SecurityException("agent launch.command must target Agent.java: " + target);
        } else {
            if (target.contains("/") || target.contains("\\") || target.contains(".."))
                throw new SecurityException("launch.command script must reside in plugin directory: " + target);
            SafePath.requireSafeId(target);
        }
        for (int i = 2; i < cmdNode.size(); i++) {
            String arg = cmdNode.get(i).asText("");
            if (arg.indexOf('\0') >= 0 || arg.contains("\n") || arg.contains("\r")
                    || "--code".equals(arg) || "-c".equals(arg))
                throw new SecurityException("disallowed launch.command argument: " + arg);
        }
    }

    static String extractClassName(String javaCode) {
        Matcher m = Pattern.compile("public\\s+class\\s+(\\w+)").matcher(javaCode);
        if (m.find()) return m.group(1);
        throw new IllegalArgumentException("Cannot find 'public class <Name>' in javaCode");
    }

    // ── Directory routing ─────────────────────────────────────────────────────

    static Path resolveDestination(Path kiwiRoot, String type, String name) {
        return switch (type) {
            case "tool"   -> kiwiRoot.resolve("tools").resolve(name);
            case "agent"  -> kiwiRoot.resolve("agents").resolve(name);
            case "system" -> kiwiRoot.resolve("system").resolve(name);
            default       -> throw new IllegalArgumentException("Unknown plugin type: " + type);
        };
    }

    // ── Pre-build ─────────────────────────────────────────────────────────────

    static void prebuild(Path dir, String javaFile, OutputStream out) throws Exception {
        log("pre-building " + javaFile + "...", out);
        Process p = new ProcessBuilder(Jbang.cmd("jbang", "build", javaFile))
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .start();
        String buildOut = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();
        if (exit != 0)
            throw new RuntimeException("jbang build failed (exit=" + exit + "): " + truncate(buildOut.trim(), 3000));
        log("build OK", out);
    }

    // ── Smoke gate ────────────────────────────────────────────────────────────

    /**
     * Starts a real kernel on a private socket, launches the staged plugin against it (env
     * MK8_SOCKET is inherited) and checks — through public capabilities only — that its
     * capability goes live; then it invokes every case of the suite (the installed version's
     * regression cases first, then the new smokeTest) and validates each answer.
     */
    static String smokeGate(Path mk8Root, Path staging, JsonNode pjNode, JsonNode smokeTest,
                            List<Case> cases, int oldCases, OutputStream out) throws Exception {
        String capName = smokeTest != null && !smokeTest.path("capability").asText("").isBlank()
                ? smokeTest.path("capability").asText()
                : !cases.isEmpty() ? cases.get(0).capability()
                : pjNode.path("capabilities").path(0).path("name").asText("");
        if (capName.isBlank()) return "smoke gate: skipped (no capability declared)";
        int timeoutSec = smokeTest != null ? smokeTest.path("timeoutSec").asInt(SMOKE_TIMEOUT_SEC) : SMOKE_TIMEOUT_SEC;

        Path logs   = Files.createTempDirectory("mk8-smoke-");
        Path socket = logs.resolve("k.sock");
        Process kernel = null, plugin = null;
        try {
            log("smoke: starting isolated kernel on " + socket, out);
            kernel = new ProcessBuilder(Jbang.cmd("jbang", mk8Root.resolve("kernel/Kernel.java").toString(),
                            "--socket=" + socket, "--scan=" + staging, "--log-level=WARN", "CapabilityInterceptor"))
                    .directory(mk8Root.resolve("kernel").toFile())
                    .redirectErrorStream(true).redirectOutput(logs.resolve("kernel.log").toFile())
                    .start();
            if (!KernelSocket.awaitAlive(socket, SMOKE_KERNEL_MS))
                throw new IllegalStateException("isolated kernel did not start\n" + tail(logs.resolve("kernel.log")));

            var pb = new ProcessBuilder(Jbang.cmd(toArray(pjNode.path("launch").path("command"))))
                    .directory(staging.toFile())
                    .redirectErrorStream(true).redirectOutput(logs.resolve("plugin.log").toFile());
            cleanSmokeEnv(pb.environment(), socket.toString());
            plugin = pb.start();

            long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
            while (!isLive(socket, capName)) {
                if (!plugin.isAlive())
                    throw new IllegalStateException("plugin exited (code " + plugin.exitValue() + ") before registering "
                            + capName + "\n" + tail(logs.resolve("plugin.log")));
                if (System.currentTimeMillis() > deadline)
                    throw new IllegalStateException(capName + " did not register within " + timeoutSec + "s\n"
                            + tail(logs.resolve("plugin.log")));
                Thread.sleep(500);
            }
            if (cases.isEmpty())
                return "smoke gate: passed (starts and registers " + capName + ")";

            String last = "";
            for (int i = 0; i < cases.size(); i++) {
                Case c = cases.get(i);
                String which = i < oldCases ? "regression case " + (i + 1) + "/" + oldCases : "new case";
                try {
                    KernelClient.Reply r = KernelClient.invoke(socket, c.capability(), c.input(), c.timeoutSec() * 1000L);
                    if (r == null) throw new IllegalStateException("no answer within " + c.timeoutSec() + "s");
                    if (c.error()) {                       // a case that expects a refusal (e.g. a secret not set)
                        if (r.ok()) throw new IllegalStateException("expected capability.error, answered: " + truncate(r.payload(), 300));
                    } else {
                        if (!r.ok()) throw new IllegalStateException("answered capability.error: " + r.payload());
                        validateSmokePayload(r.payload());
                    }
                    for (String must : c.contains())
                        if (!r.payload().contains(must))
                            throw new IllegalStateException("answer lacks \"" + must + "\": " + truncate(r.payload(), 300));
                    if (c.matches() != null && !java.util.regex.Pattern.compile(c.matches()).matcher(r.payload()).find())
                        throw new IllegalStateException("answer does not match /" + c.matches() + "/: " + truncate(r.payload(), 300));
                    // Expected-error cases run in an isolated kernel without vault secrets; do not echo
                    // their simulated refusal text ("secret ... is not set") into the success summary,
                    // where an orchestrator LLM could mistake it for a missing secret in production.
                    last = c.error()
                            ? c.capability() + " refused as expected in isolated check"
                            : c.capability() + " answered " + truncate(r.payload(), 200);
                } catch (Exception e) {
                    throw new IllegalStateException(which + " (" + c.label() + "): " + e.getMessage(), e);
                }
            }
            return "smoke gate: passed (" + (oldCases > 0 ? oldCases + " regression case(s) and " : "")
                    + (cases.size() - oldCases) + " new — " + last + ")";
        } catch (Exception e) {
            throw new IllegalStateException("smoke gate failed: " + e.getMessage(), e);
        } finally {
            var procs = new ArrayList<ProcessHandle>();
            if (plugin != null) procs.add(plugin.toHandle());
            if (kernel != null) procs.add(kernel.toHandle());
            ProcessTree.stopAll(procs, 3_000);   // frees the staging dir before it is moved (Windows)
            deleteDirectory(logs);
        }
    }

    static final Set<String> SMOKE_BASE_ENV = Set.of(
            "PATH", "Path", "HOME", "USERPROFILE", "HOMEPATH", "HOMEDRIVE", "TEMP", "TMP",
            "SystemRoot", "ComSpec", "WINDIR", "OS", "PATHEXT", "SYSTEMDRIVE",
            "JAVA_HOME", "JBANG_HOME", "JBANG_DIR", "APPDATA", "LOCALAPPDATA",
            "XDG_RUNTIME_DIR", "LANG", "LC_ALL", "USER", "USERNAME", "SHELL"
    );

    static void cleanSmokeEnv(Map<String, String> env, String socketPath) {
        Map<String, String> clean = new LinkedHashMap<>();
        for (var e : env.entrySet()) {
            String k = e.getKey();
            if (SMOKE_BASE_ENV.contains(k) || k.equals("MK8_WORKSPACE_DIR") || k.equals("MK8_LOGS_DIR")) {
                clean.put(k, e.getValue());
            }
        }
        clean.put("MK8_SOCKET", socketPath);
        env.clear();
        env.putAll(clean);
    }

    /** true when the isolated kernel lists {@code capName} as live. */
    static boolean isLive(Path socket, String capName) throws Exception {
        KernelClient.Reply r = KernelClient.invoke(socket, "system.capability.list", Map.of(), 5_000);
        if (r == null || !r.ok()) return false;
        JsonNode list = KernelEvent.MAPPER.readTree(KernelEvent.MAPPER.readTree(r.payload()).path("result").asText("[]"));
        for (JsonNode c : list)
            if (capName.equals(c.path("capability").asText()) && c.path("live").asBoolean()) return true;
        return false;
    }

    /** A usable answer: valid JSON, no "error" field, a result that is not empty/null/{}. */
    static void validateSmokePayload(String payload) throws Exception {
        if (payload == null || payload.isBlank()) throw new IllegalStateException("empty smoke test payload");
        JsonNode node = KernelEvent.MAPPER.readTree(payload);
        if (node.has("error") && !node.get("error").asText("").isBlank())
            throw new IllegalStateException("payload contains error: " + node.get("error"));
        JsonNode res  = node.has("result") ? node.get("result") : node;
        String   text = res.isTextual() ? res.asText().trim() : res.toString().trim();
        if (text.isBlank() || "null".equalsIgnoreCase(text) || "{}".equals(text))
            throw new IllegalStateException("smoke test returned an empty result: " + payload);
    }

    static String tail(Path log) {
        try { return "--- output ---\n" + truncate(new String(Files.readAllBytes(log)), 1500); }
        catch (Exception e) { return ""; }
    }

    static String truncate(String s, int max) {
        return s.length() <= max ? s : "…" + s.substring(s.length() - max);
    }

    // ── Code formatting ───────────────────────────────────────────────────────

    /**
     * LLMs collapse newlines to spaces when embedding Java code in JSON strings.
     * This restores line breaks for JBang header directives (//DEPS, //SOURCES, etc.)
     * so that jbang can parse them. Java code inside the class compiles fine on one line.
     */
    /**
     * LLMs sometimes replace Java double-quote string delimiters with backticks
     * to avoid JSON escaping complexity when embedding code in a JSON string.
     * Backtick is not a valid Java string delimiter — replace any backtick-delimited
     * strings (and lone trailing backticks that replaced closing quotes) with ".
     */
    static String restoreQuotes(String code) {
        if (code == null || !code.contains("`")) return code;
        // Replace backtick-delimited template-literal-style strings: `content` → "content"
        code = code.replaceAll("`([^`\n]*)`", "\"$1\"");
        // Replace any remaining lone backticks (e.g., trailing backtick replacing closing ")
        return code.replace("`", "\"");
    }

    static String restoreNewlines(String code) {
        if (code == null) return code;
        // Always fix: JBang directives must have a space after the // prefix.
        // LLMs sometimes omit the space: //SOURCES../../ instead of //SOURCES ../../
        code = code.replaceAll("//(JAVA|DEPS|SOURCES|CP|GAV|FILES)(?![ \n])", "//$1 ");

        if (code.contains("\n")) return code; // already formatted — keep as-is

        // LLMs collapse newlines to spaces when embedding code in JSON strings.
        // Only fix the JBang header — that's the part jbang parses line-by-line.
        return code
            // Each JBang directive must be on its own line.
            // Negative lookbehind for '/' excludes the shebang triple-slash.
            .replaceAll("(?<![/]) *//(?=JAVA |DEPS |SOURCES |CP |GAV |FILES )", "\n//")
            // After the last //SOURCES .java filename, the Java source starts.
            .replaceAll("(?<=\\.java) *(?=import )", "\n");
    }

    /** Counts unbalanced braces outside string literals and appends missing closing braces. */
    static String fixUnbalancedBraces(String code) {
        if (code == null) return code;
        int depth = 0;
        boolean inString = false;
        boolean escape   = false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (escape)          { escape = false; continue; }
            if (c == '\\' && inString) { escape = true; continue; }
            if (c == '"')        { inString = !inString; continue; }
            if (!inString) {
                if (c == '{') depth++;
                else if (c == '}') depth--;
            }
        }
        if (depth > 0) {
            StringBuilder sb = new StringBuilder(code.trim());
            for (int i = 0; i < depth; i++) sb.append("\n}");
            return sb.toString();
        }
        return code;
    }

    /** Injects missing imports for common Java types that LLMs frequently forget. */
    static String fixMissingImports(String code) {
        if (code == null) return code;
        record Rule(String trigger, String importLine) {}
        var rules = List.of(
            new Rule("Map.",              "import java.util.Map;"),
            new Rule("List.",             "import java.util.List;"),
            new Rule("ArrayList",         "import java.util.ArrayList;"),
            new Rule("HashMap",           "import java.util.HashMap;"),
            new Rule("AtomicLong",        "import java.util.concurrent.atomic.AtomicLong;"),
            new Rule("AtomicInteger",     "import java.util.concurrent.atomic.AtomicInteger;"),
            new Rule("Instant.",          "import java.time.Instant;"),
            new Rule("LocalDateTime",     "import java.time.LocalDateTime;"),
            new Rule("Duration.",         "import java.time.Duration;"),
            new Rule("Collections.",      "import java.util.Collections;"),
            new Rule("Optional",          "import java.util.Optional;")
        );
        for (var rule : rules) {
            if (code.contains(rule.trigger()) && !code.contains(rule.importLine())) {
                code = injectImport(code, rule.importLine());
            }
        }
        return code;
    }

    /** Kiwi plugins use only static methods — class-level fields must be static.
     *  Converts: private Type field = ... → private static final Type field = ... */
    static String fixNonStaticFields(String code) {
        if (code == null) return code;
        return code.replaceAll(
            "private (?!static )([A-Z][\\w<>, \\[\\]]*) ([a-z]\\w+) =",
            "private static final $1 $2 =");
    }

    /** LLMs sometimes declare `KernelEvent event = ...` inside the try block, making it
     *  out of scope in the catch block. Move it before the try if it's the first statement. */
    static String fixEventScoping(String code) {
        if (code == null || !code.contains("KernelEvent event = KernelEvent.MAPPER.readValue")) return code;
        return code.replaceAll(
            "([ \\t]*)try \\{(\\r?\\n)([ \\t]+)(KernelEvent event = KernelEvent\\.MAPPER\\.readValue\\(json, KernelEvent\\.class\\);)",
            "$1$4$2$1try {");
    }

    static String injectImport(String code, String importLine) {
        // Insert after the last existing import statement
        int lastImport = code.lastIndexOf("\nimport ");
        if (lastImport >= 0) {
            int end = code.indexOf('\n', lastImport + 1);
            if (end < 0) end = code.length();
            return code.substring(0, end) + "\n" + importLine + code.substring(end);
        }
        // No existing imports — insert before 'public class'
        int classIdx = code.indexOf("public class ");
        if (classIdx >= 0) return code.substring(0, classIdx) + importLine + "\n" + code.substring(classIdx);
        return importLine + "\n" + code;
    }

    // ── Overwrite helpers ─────────────────────────────────────────────────────

    /**
     * Asks the kernel to stop the plugin being replaced (system.plugin.stop). The kernel owns
     * every plugin's lifecycle: it stops the process tree on any OS and suppresses the
     * auto-restart that a plain kill would trigger.
     */
    static void killPlugin(Path destDir, OutputStream out) throws Exception {
        Path pjPath = destDir.resolve("plugin.json");
        if (out == null || !Files.exists(pjPath)) return;
        String pluginId = KernelEvent.MAPPER.readTree(pjPath.toFile()).path("id").asText("");
        if (pluginId.isBlank()) return;
        PluginBase.publish(KernelEvent.of("system.plugin.stop",
                KernelEvent.MAPPER.writeValueAsString(Map.of("pluginId", pluginId)), "plugin-installer"), out);
        Thread.sleep(1500); // grace for the process to exit before its directory is replaced
        log("requested stop of " + pluginId, out);
    }

    static void deleteDirectory(Path dir) throws Exception {
        for (int attempt = 0; attempt < 6 && Files.exists(dir); attempt++) {
            if (attempt > 0) Thread.sleep(150); // Windows may hold the killed child's CWD handle briefly
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static String relative(Path root, Path p) {
        try { return root.relativize(p).toString(); }
        catch (Exception e) { return p.toString(); }
    }

    static String[] toArray(JsonNode arr) {
        if (arr == null || !arr.isArray()) return new String[0];
        String[] r = new String[arr.size()];
        for (int i = 0; i < arr.size(); i++) r[i] = arr.get(i).asText();
        return r;
    }

    static void log(String msg, OutputStream out) {
        System.out.println("[PLUGIN-INSTALLER] " + msg);
    }
}
