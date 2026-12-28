///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/JsonFile.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * FileSystemTool — file operations for Kiwi agents.
 *
 * Trigger event: capability.tool.filesystem.op
 * Input:  {"name": "tool.filesystem.op", "input": {"op": "read|write|ls|exists", "path": "...", "content": "..."}}
 * Result: {"result": <string or list>}
 *
 * Access model — one path, one place, for every op:
 *   - a RELATIVE path is the workspace ("equipe/notas.md"; a leading "workspace/" is the same);
 *     read, write, append, ls, exists, delete and touch all see the same file.
 *   - "mk8/…" is the MK8 repository, READ-ONLY (kernel/ source, docs/, every project, an agent's
 *     skill files): e.g. mk8/kernel/interceptors/plugin/PluginConfig.java. An absolute path inside
 *     the repository reads too. Runtime state is excluded: mind/, data/ (except data/proposals/),
 *     logs/, scratch/, .git and .env files.
 *   - "app/…" is this application's own folder, READ-ONLY, whatever the application is named
 *     (app/agents/writer/templates/…), with the same exclusions.
 *   - writes, appends, touches and deletes happen only in the workspace (traversal blocked).
 *
 * Workspace per agent: a caller listed in this plugin's {@code workspace.isolated} (e.g. the
 * steward) never writes the owner's workspace. Its writes, appends, touches and deletes land in
 * its own scratch, {@code scratch/<agent>/}; its reads see that scratch over the owner's workspace
 * (an append to an owner file first copies it into the scratch). The caller is the invoke's
 * {@code onBehalfOf} (set by the workflow engine for a DAG task: the DAG's submitter) or else its
 * source. Scratch writes are not announced (no delivery to interfaces).
 *
 * tool.workspace.promote {path, agent?, target?, overwrite?} is the deliberate merge: it copies a
 * scratch file into the owner's workspace, removes it from the scratch and announces it. An
 * isolated agent may promote only its own files and only from a DAG (the budget keeps this
 * capability off its allow-list, so the owner approves that DAG); anyone else names the agent.
 *
 * Areas (docs/kiwi/family-f2-plano.md §3): a request the kernel stamped with a "principal" works in
 * that principal's areas — a relative path in her home, "<area>:path" in another of her areas (the
 * primary principal's home is the workspace itself, any other area areas/<area>/); an isolated
 * agent's scratch for an area that is not that home is scratch/<agent>/@<area>/. In a shared area
 * (one that is not her home) a write must carry the version it read. A read of the repository
 * never reaches into a workspace or area that is not hers. No stamp: exactly as before.
 */
public class FileSystemTool {

    static Path WORKSPACE          = Workspace.ROOT;
    static final Path PROJECT_ROOT = Workspace.PROJECT_ROOT;   // this application's folder (app/) — scratch root
    static final Path MK8_ROOT     = Workspace.MK8_ROOT;        // repo root — read scope spans all of MK8

    static final String CAP_OP      = "capability.tool.filesystem.op";
    static final String CAP_PROMOTE = "capability.tool.workspace.promote";
    static final java.util.regex.Pattern AGENT_ID = Workspace.AGENT_ID;

    /** Root of the per-agent scratches (scratch/<agent>/); MK8_SCRATCH_DIR overrides. */
    static Path SCRATCH = Workspace.SCRATCH_ROOT;
    /** Agents whose writes go to their scratch (this plugin's workspace.isolated). */
    static Set<String> ISOLATED = Set.of();
    /** Root of the areas' folders (areas/<area>/). */
    static Path AREAS = Workspace.AREAS_ROOT;

    /** The area of the request being handled: its folder, name ("" with no stamp), and whether it is home. */
    record Place(Path root, String area, boolean home, boolean legacy, java.util.List<Path> mine) {}
    static final ThreadLocal<Place> PLACE = new ThreadLocal<>();

    /** Where the request works, and the path within it. */
    static String place(JsonNode payload, String pathStr) {
        if (Workspace.principal(payload) == null || isRepo(pathStr) || isAbsolute(pathStr)) {
            PLACE.set(Workspace.principal(payload) == null ? null : placeOf(payload, Workspace.locate(payload, "")));
            return pathStr;
        }
        Workspace.Where w = Workspace.locate(payload, pathStr);
        PLACE.set(placeOf(payload, w));
        return w.path();
    }

    static Place placeOf(JsonNode payload, Workspace.Where w) {
        JsonNode who = Workspace.principal(payload);
        boolean legacy = who.path("primary").asBoolean(false) && w.area().equals(who.path("home").asText(""));
        java.util.List<Path> mine = new java.util.ArrayList<>();
        for (JsonNode a : who.path("areas")) {
            String n = a.asText();
            if (!Workspace.AREA.matcher(n).matches()) continue;
            mine.add(who.path("primary").asBoolean(false) && n.equals(who.path("home").asText("")) ? WORKSPACE : AREAS.resolve(n).normalize());
        }
        return new Place(legacy ? WORKSPACE : AREAS.resolve(w.area()).normalize(), w.area(), w.home(), legacy, mine);
    }

    /** The folder relative paths resolve in: the request's area, else the workspace. */
    static Path base() {
        Place p = PLACE.get();
        return p == null ? WORKSPACE : p.root();
    }

    static boolean isAbsolute(String pathStr) {
        String t = pathStr == null ? "" : pathStr.strip();
        try { return !t.isEmpty() && Path.of(t).isAbsolute(); } catch (Exception e) { return false; }
    }



    public static void main(String[] args) throws Exception {
        Files.createDirectories(WORKSPACE);
        ISOLATED = isolatedFrom(PluginConfig.load("plugin.json").raw());
        System.out.println("[TOOL-FILESYSTEM] Starting. Workspace: " + WORKSPACE + " — isolated agents " + ISOLATED + " write to " + SCRATCH);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, FileSystemTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);

        if (!CAP_OP.equals(event.type()) && !CAP_PROMOTE.equals(event.type())) return;

        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode input   = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            String op        = input.has("op")   ? input.get("op").asText()   : "";
            String pathStr   = place(payload, input.has("path") ? input.get("path").asText() : "");
            String caller    = Workspace.caller(payload, event);
            Place here = PLACE.get();
            if (here != null && !here.home() && op.equals("write") && input.path("version").asText("").isBlank())
                throw new IllegalStateException("'" + here.area() + "' is shared: read the file withVersion first and "
                        + "write with that version (a new file: version \"new\"), so nobody's change is lost");

            if (CAP_PROMOTE.equals(event.type())) {
                Path promoted = promote(caller, payload.has("workflowId"), input);
                reply(event, "capability.result", Map.of("result", "promoted to " + label() + base().relativize(promoted)
                        .toString().replace('\\', '/')), out);
                Workspace.announce(promoted, event, "tool-filesystem", out);
                log("promote " + promoted + " for " + caller, out);
                return;
            }
            if (op.equals("read") && input.path("withVersion").asBoolean(false)) {   // for a safe edit (C2)
                Path target = isolated(caller) ? visibleTo(caller, pathStr) : resolveReadable(pathStr);
                reply(event, "capability.result", Map.of("result", readPath(target, pathStr),
                        "version", Workspace.version(target)), out);
                log("op=read path=" + pathStr + " withVersion", out);
                return;
            }
            boolean details  = input.path("details").asBoolean(false);
            if (isolated(caller)) {
                String r = isolatedOp(caller, op, pathStr, input.path("content").asText(""), input.path("version").asText(""), details);
                reply(event, "capability.result", Map.of("result", r), out);
                log("op=" + op + " path=" + pathStr + " scratch=" + caller, out);
                return;
            }

            String resultValue = switch (op) {
                case "read"   -> opRead(pathStr);
                case "write"  -> opWrite(pathStr, input.has("content") ? input.get("content").asText() : "",
                        input.path("version").asText(""));
                case "append" -> opAppend(pathStr, input.has("content") ? input.get("content").asText() : "");
                case "ls"     -> details ? opLsDetailed(pathStr) : opLs(pathStr);
                case "exists" -> opExists(pathStr);
                case "delete" -> opDelete(pathStr);
                case "touch"  -> opTouch(pathStr);
                case "pending" -> KernelEvent.MAPPER.writeValueAsString(pendingHere());
                default       -> throw new IllegalArgumentException("Unknown op: " + op);
            };

            String result = KernelEvent.MAPPER.writeValueAsString(Map.of("result", resultValue));
            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.result", result, "tool-filesystem",
                            event.correlationId(), event.sessionId()),
                    out);
            // Produced files are announced on the bus; interfaces decide whether to deliver them.
            if (op.equals("write") || op.equals("append") || op.equals("touch"))
                Workspace.announce(resolve(pathStr), event, "tool-filesystem", out);
            log("op=" + op + " path=" + pathStr, out);

        } catch (Exception e) {
            String errPayload = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage())));
            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.error", errPayload, "tool-filesystem",
                            event.correlationId(), event.sessionId()),
                    out);
            log("ERROR: " + e.getMessage(), out);
        } finally {
            PLACE.remove();
        }
    }

    static void reply(KernelEvent event, String type, Map<String, ?> body, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(body),
                "tool-filesystem", event.correlationId(), event.sessionId()), out);
    }

    // ── Workspace per agent ───────────────────────────────────────────────────

    static Set<String> isolatedFrom(JsonNode cfg) { return Workspace.isolatedAgents(cfg); }

    static boolean isolated(String caller) { return caller != null && ISOLATED.contains(caller); }

    static Path scratchOf(String agent) {
        if (agent == null || !AGENT_ID.matcher(agent).matches()) throw new IllegalArgumentException("invalid agent id: " + agent);
        Place p = PLACE.get();
        Path mine = SCRATCH.resolve(agent).normalize();
        return p == null || p.legacy() ? mine : mine.resolve("@" + p.area()).normalize();
    }

    /** How the request's area is named in a reply: workspace/ or <area>:. */
    static String label() {
        Place p = PLACE.get();
        return p == null || p.legacy() ? "workspace/" : p.area() + ":";
    }

    /** The workspace-relative form of a path ("workspace/" prefix and leading slashes dropped). */
    static String rel(String pathStr) {
        if (pathStr == null) return "";
        String r = pathStr.replace('\\', '/').strip();
        while (r.startsWith("./")) r = r.substring(2);
        if (r.startsWith("workspace/")) r = r.substring("workspace/".length());
        else if (r.equals("workspace")) r = "";
        while (r.startsWith("/")) r = r.substring(1);
        return r;
    }

    static Path within(Path root, String rel) {
        try {
            return SafePath.resolveWithin(root, rel);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * An op by an isolated agent: writes go to its scratch, reads see the scratch over the owner's
     * workspace. A path outside the workspace (e.g. kernel/…) is still readable as for anyone.
     */
    static String isolatedOp(String agent, String op, String pathStr, String content, String version) throws IOException {
        return isolatedOp(agent, op, pathStr, content, version, false);
    }

    static String isolatedOp(String agent, String op, String pathStr, String content, String version, boolean details) throws IOException {
        Path mine = scratchOf(agent);
        if (isRepo(pathStr) && !op.equals("read") && !op.equals("exists") && !op.equals("ls")) throw readOnly(pathStr);
        String r = rel(pathStr);
        boolean workspacePath = !isRepo(pathStr) && !Path.of(pathStr.strip().isEmpty() ? "." : pathStr.strip()).isAbsolute();
        Path own = within(mine, r), owners = within(base(), r);
        String where = " in your scratch (scratch/" + agent + "); the owner's workspace is unchanged until a "
                + "tool.workspace.promote DAG is approved";
        switch (op) {
            case "write" -> {
                if (r.isEmpty()) throw new IllegalArgumentException("Path is required");
                synchronized (Workspace.lockOf(own)) {             // the version is of the file it read: its own, else the owner's
                    checkVersion(Files.exists(own) ? own : owners, version, pathStr);
                    JsonFile.Checked file = JsonFile.check(r, content);
                    Workspace.writeAtomic(own, file.text());
                    return "written " + file.text().length() + " chars to " + r + " (version " + Workspace.version(own) + ")" + where + told(file);
                }
            }
            case "append" -> {
                synchronized (Workspace.lockOf(own)) {
                    if (!Files.exists(own)) {
                        if (!Files.isRegularFile(owners)) throw notFound(pathStr);
                        Files.createDirectories(own.getParent());
                        Files.copy(owners, own);                        // copy-on-write
                    }
                    Files.writeString(own, content, java.nio.file.StandardOpenOption.APPEND);
                }
                return "appended " + content.length() + " chars to " + r + where;
            }
            case "touch" -> {
                if (!Files.exists(own)) throw new IOException("File not found in your scratch: " + rel(pathStr));
                Files.setLastModifiedTime(own, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
                return "touched " + r + where;
            }
            case "delete" -> {
                if (!Files.isRegularFile(own))
                    throw new IOException(Files.exists(owners) ? "Not in your scratch: " + pathStr
                            + " is the owner's file; you cannot delete it" : notFound(pathStr).getMessage());
                Files.delete(own);
                return "deleted " + r + " from your scratch";
            }
            case "read", "exists" -> {
                Path found = Files.exists(own) ? own : null;
                if (found == null && workspacePath) found = owners;
                if (found == null) {                                      // repo-wide read, as for anyone
                    return op.equals("read") ? opRead(pathStr) : opExists(pathStr);
                }
                return op.equals("read") ? readPath(found, pathStr) : String.valueOf(Files.exists(found));
            }
            case "ls" -> {
                if (!workspacePath && !Files.isDirectory(own)) return details ? opLsDetailed(pathStr) : opLs(pathStr);
                if (details) return lsDetails(List.of(own, owners), pathStr);
                Set<String> entries = new TreeSet<>();
                for (Path dir : List.of(own, owners))
                    if (Files.isDirectory(dir)) try (var st = Files.list(dir)) {
                        st.forEach(p -> entries.add(p.getFileName() + (Files.isDirectory(p) ? "/" : "")));
                    }
                if (entries.isEmpty() && !Files.isDirectory(own) && !Files.isDirectory(owners))
                    throw new IOException("Not a directory: " + pathStr);
                return KernelEvent.MAPPER.writeValueAsString(entries);
            }
            case "pending" -> { return KernelEvent.MAPPER.writeValueAsString(pending().getOrDefault(agent, List.of())); }
            default -> throw new IllegalArgumentException("Unknown op: " + op);
        }
    }

    /** The file an isolated agent's read sees: its scratch copy, else the owner's workspace file, else the repo. */
    static Path visibleTo(String agent, String pathStr) throws IOException {
        if (isRepo(pathStr)) return resolveReadable(pathStr);
        Path own = within(scratchOf(agent), rel(pathStr));
        return Files.exists(own) ? own : resolveReadable(pathStr);
    }

    /**
     * Copies scratch/<agent>/<path> to workspace/<target or path> and removes the scratch copy.
     * An isolated caller promotes only its own files and only from a DAG; others name the agent.
     */
    static Path promote(String caller, boolean fromDag, JsonNode input) throws IOException {
        String agent;
        if (isolated(caller)) {
            if (!fromDag) throw new SecurityException("promoting to the owner's workspace needs the owner's approval: "
                    + "ask budget_approval_request for a DAG with this tool.workspace.promote task, then submit it");
            agent = caller;
        } else {
            agent = input.path("agent").asText("");
            if (agent.isBlank()) throw new IllegalArgumentException("agent is required: whose scratch to promote from");
        }
        String r = rel(input.path("path").asText(""));
        if (r.isEmpty()) throw new IllegalArgumentException("path is required");
        Path from = within(scratchOf(agent), r);
        if (!Files.isRegularFile(from)) throw new IOException("Not in scratch/" + agent + ": " + r);
        String t = rel(input.path("target").asText(r));
        Path to = within(base(), t.isEmpty() ? r : t);
        if (Files.exists(to) && !input.path("overwrite").asBoolean(false))
            throw new IOException(label() + base().relativize(to).toString().replace('\\', '/')
                    + " already exists: promote under another target name (overwriting needs overwrite=true)");
        synchronized (Workspace.lockOf(to)) {
            Workspace.copyAtomic(from, to);                         // a reader never sees half the promoted file
        }
        Files.delete(from);
        return to;
    }

    /** pending(), as the request's area sees it: only its own scratch folders. */
    static Map<String, List<String>> pendingHere() throws IOException {
        Place p = PLACE.get();
        if (p == null) return pending();
        Map<String, List<String>> out = new TreeMap<>();
        pending().forEach((agent, files) -> {
            List<String> l = files.stream().filter(f -> p.legacy() ? !f.startsWith("@") : f.startsWith("@" + p.area() + "/"))
                    .map(f -> p.legacy() ? f : f.substring(p.area().length() + 2)).toList();
            if (!l.isEmpty()) out.put(agent, l);
        });
        return out;
    }

    /** What each agent has in its scratch, waiting to be promoted (relative paths). */
    static Map<String, List<String>> pending() throws IOException {
        Map<String, List<String>> out = new TreeMap<>();
        if (!Files.isDirectory(SCRATCH)) return out;
        try (var agents = Files.list(SCRATCH)) {
            for (Path a : agents.filter(Files::isDirectory).toList()) try (var files = Files.walk(a)) {
                List<String> l = files.filter(Files::isRegularFile).map(f -> a.relativize(f).toString().replace('\\', '/')).sorted().toList();
                if (!l.isEmpty()) out.put(a.getFileName().toString(), l);
            }
        }
        return out;
    }

    // ── Operations ────────────────────────────────────────────────────────────

    static String opRead(String pathStr) throws IOException {
        return readPath(resolveReadable(pathStr), pathStr);
    }

    static String readPath(Path target, String pathStr) throws IOException {
        if (!Files.exists(target)) throw notFound(pathStr);
        String fname = target.getFileName().toString().toLowerCase();
        if (isBinaryExtension(fname)) {
            long size = Files.size(target);
            return "[Binary File: " + target.getFileName().toString() + ", Size: " + size + " bytes]";
        }
        return Files.readString(target);
    }

    static String opWrite(String pathStr, String content) throws IOException { return opWrite(pathStr, content, ""); }

    /**
     * Writes the whole file. With {@code version} (from a read withVersion), the write happens only
     * if the file is still that version — compared and written under the file's lock, as one step —
     * so two editors never lose each other's changes in silence. Without it: last write wins, as before.
     */
    static String opWrite(String pathStr, String content, String version) throws IOException {
        Path target = resolve(pathStr);
        String fname = target.getFileName().toString().toLowerCase();
        if (isBinaryExtension(fname) && isUrl(content)) {
            throw new IllegalArgumentException(
                    "Cannot write a URL string to '" + pathStr + "'. " +
                    "To download binary files (images, PDFs), use tool.browser.fetch with op:download.");
        }
        synchronized (Workspace.lockOf(target)) {
            checkVersion(target, version, pathStr);
            JsonFile.Checked file = JsonFile.check(fname, content);
            Workspace.writeAtomic(target, file.text());
            return "written " + file.text().length() + " chars to " + pathStr + " (version " + Workspace.version(target) + ")" + told(file);
        }
    }

    private static String told(JsonFile.Checked file) { return file.note().isEmpty() ? "" : ". " + file.note(); }

    /** Refuses a write made from an old read; a blank version means "not asked". Call under the file's lock. */
    static void checkVersion(Path file, String version, String pathStr) throws IOException {
        if (version == null || version.isBlank()) return;
        String now = Workspace.version(file);
        if (!now.equals(version.strip()))
            throw new IllegalStateException(pathStr + " changed since you read it (version " + version.strip() + ", now " + now
                    + "): read it again with withVersion=true, keep the other changes, and write with the version you get");
    }

    static boolean isBinaryExtension(String filename) {
        return filename.endsWith(".jpg") || filename.endsWith(".jpeg") || filename.endsWith(".png")
            || filename.endsWith(".gif") || filename.endsWith(".webp") || filename.endsWith(".pdf")
            || filename.endsWith(".zip") || filename.endsWith(".mp4") || filename.endsWith(".mp3")
            || filename.endsWith(".bin");
    }

    static boolean isUrl(String content) {
        String s = content == null ? "" : content.strip();
        return (s.startsWith("http://") || s.startsWith("https://"))
                && !s.contains("\n") && s.length() < 2048;
    }

    static String opAppend(String pathStr, String content) throws IOException {
        Path target = resolve(pathStr);
        Files.createDirectories(target.getParent());          // a missing file is created, like any append
        synchronized (Workspace.lockOf(target)) {             // appends never interleave
            Files.writeString(target, content, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
        return "appended " + content.length() + " chars to " + pathStr;
    }

    static String opLs(String pathStr) throws IOException {
        Path target = lsTarget(pathStr);
        try (var st = Files.list(target)) {
            List<String> entries = st.map(p -> p.getFileName().toString() + (Files.isDirectory(p) ? "/" : ""))
                    .sorted()
                    .collect(Collectors.toList());
            return KernelEvent.MAPPER.writeValueAsString(entries);
        }
    }

    static String opLsDetailed(String pathStr) throws IOException {
        return lsDetails(List.of(lsTarget(pathStr)), pathStr);
    }

    static Path lsTarget(String pathStr) throws IOException {
        Path target = (pathStr.isBlank() || ".".equals(pathStr) || "/".equals(pathStr))
                ? base() : resolveReadable(pathStr);
        if (!Files.isDirectory(target)) throw new IOException("Not a directory: " + pathStr);
        return target;
    }

    record LsEntry(String path, long sizeKB, String updatedAt) {}

    static final int LS_DETAILS_LIMIT = 80;

    /** Lists regular files (up to depth 2, excluding dot/underscore internal entries), newest first. */
    static String lsDetails(List<Path> roots, String pathStr) throws IOException {
        Map<String, LsEntry> byRel = new LinkedHashMap<>();
        boolean anyDir = false;
        ZoneId zone = ZoneId.systemDefault();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            anyDir = true;
            try (var walk = Files.walk(root, 2)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    Path relPath = root.relativize(p);
                    if (isHiddenOrInternal(relPath)) continue;
                    String rel = relPath.toString().replace('\\', '/');
                    if (byRel.containsKey(rel)) continue;
                    long kb = (Files.size(p) + 1023) / 1024;
                    String updated = LocalDateTime.ofInstant(Files.getLastModifiedTime(p).toInstant(), zone)
                            .truncatedTo(ChronoUnit.SECONDS).toString();
                    byRel.put(rel, new LsEntry(rel, kb, updated));
                }
            }
        }
        if (!anyDir) throw new IOException("Not a directory: " + pathStr);
        List<LsEntry> out = byRel.values().stream()
                .sorted(Comparator.comparing(LsEntry::updatedAt).reversed().thenComparing(LsEntry::path))
                .limit(LS_DETAILS_LIMIT)
                .toList();
        return KernelEvent.MAPPER.writeValueAsString(out);
    }

    static boolean isHiddenOrInternal(Path rel) {
        for (Path seg : rel) {
            String n = seg.toString();
            if (n.startsWith(".") || n.startsWith("_")) return true;
        }
        return false;
    }

    static String opExists(String pathStr) throws IOException {
        return String.valueOf(Files.exists(resolveReadable(pathStr)));
    }

    static String opDelete(String pathStr) throws IOException {
        Path target = resolve(pathStr);
        if (!Files.exists(target)) throw notFound(pathStr);
        if (Files.isDirectory(target)) throw new IOException("Cannot delete directory: " + pathStr);
        Files.delete(target);
        return "deleted " + pathStr;
    }

    /**
     * Touches a workspace file — updates its last-modified time to now.
     * Like write/append, a touch publishes workspace.file.updated; an interface such as
     * Telegram delivers the announced files to the user when the request is answered.
     */
    static String opTouch(String pathStr) throws IOException {
        Path target = resolve(pathStr);
        if (!Files.exists(target)) throw notFound(pathStr);
        Files.setLastModifiedTime(target,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
        return "touched " + pathStr;
    }

    // ── Path safety ───────────────────────────────────────────────────────────

    /**
     * The read-only prefixes: "mk8/…" reads the MK8 repository, "app/…" this application's own folder
     * (whatever it is named: its agents' skill files, templates, plugins); anything else relative is the workspace.
     */
    static final String REPO = "mk8/", APP = "app/";

    static boolean isRepo(String pathStr) {
        String n = pathStr == null ? "" : pathStr.replace('\\', '/').strip();
        return n.equals("mk8") || n.startsWith(REPO) || isApp(n);
    }

    static boolean isApp(String pathStr) {
        String n = pathStr == null ? "" : pathStr.replace('\\', '/').strip();
        return n.equals("app") || n.startsWith(APP);
    }

    /** Not found — saying where it looked, so the caller can fix the path. */
    static IOException notFound(String pathStr) {
        if (isApp(pathStr)) return new IOException("File not found in this application's folder: " + pathStr);
        if (isRepo(pathStr)) return new IOException("File not found in the repository: " + pathStr);
        return new IOException("File not found in the workspace: " + rel(pathStr)
                + " (a repository file is read with the mk8/ prefix, e.g. mk8/kernel/KernelEvent.java)");
    }

    static SecurityException readOnly(String pathStr) {
        return new SecurityException(pathStr + (isApp(pathStr) ? " is in this application's folder (app/)" : " is in the repository (mk8/)") + ", which is read-only: "
                + "write in the workspace with a relative path");
    }

    /**
     * Resolves a path for READ-ONLY operations (read, exists, ls):
     *   - "mk8/…"         → the MK8 repository (private runtime state excluded).
     *   - "app/…"         → this application's folder, the same exclusions (mind/, data/, logs/…).
     *   - absolute path    → allowed iff it stays inside MK8_ROOT.
     *   - relative path    → the workspace, exactly as for a write.
     * Traversal outside MK8_ROOT is strictly blocked.
     */
    static Path resolveReadable(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) throw new IllegalArgumentException("Path is required");
        try {
            Path mk8Real = SafePath.toRealOrNormalized(MK8_ROOT);
            if (isApp(pathStr)) {
                String r = pathStr.replace('\\', '/').strip();
                r = r.equals("app") ? "" : r.substring(APP.length());
                return requireNotPrivate(SafePath.resolveWithin(SafePath.toRealOrNormalized(PROJECT_ROOT), r), pathStr);
            }
            if (isRepo(pathStr)) {
                String r = pathStr.replace('\\', '/').strip();
                r = r.equals("mk8") ? "" : r.substring(REPO.length());
                return requireNotPrivate(SafePath.resolveWithin(mk8Real, r), pathStr);
            }
            Path p = Path.of(pathStr.strip());
            if (p.isAbsolute()) {
                Path n = SafePath.toRealOrNormalized(p);
                if (n.startsWith(mk8Real)) return requireNotPrivate(n, pathStr);
                throw new SecurityException("Read blocked outside MK8 root: " + pathStr);
            }
            return resolve(pathStr);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Runtime state inside the repository is not readable through this tool, whoever asks: the
     * identity files (mind/ — owned by context.*), data/ (sessions, budget, approvals, MCP server
     * config), logs/, the agents' scratches, .git and .env files. data/proposals/ stays readable:
     * the assistant and the steward show the owner a proposal's diff.
     */
    static Path requireNotPrivate(Path abs, String pathStr) {
        Path base;
        try {
            base = SafePath.toRealOrNormalized(MK8_ROOT);
        } catch (IOException e) {
            base = MK8_ROOT;
        }
        Place here = PLACE.get();
        if (here != null) {                                                // a principal reads only her own areas
            boolean other = false, hers = false;
            for (Path r : List.of(WORKSPACE, AREAS)) if (abs.startsWith(real(r))) other = true;
            for (Path r : here.mine()) if (abs.startsWith(real(r))) hers = true;
            if (other && !hers) throw new SecurityException("Read blocked: " + pathStr + " is not in one of your areas");
        }
        Path rel = base.relativize(abs);
        for (int i = 0; i < rel.getNameCount(); i++) {
            String s = rel.getName(i).toString().toLowerCase(Locale.ROOT);
            boolean proposals = s.equals("data") && i + 1 < rel.getNameCount()
                    && rel.getName(i + 1).toString().equalsIgnoreCase("proposals");
            if ((s.equals("data") && !proposals) || s.equals("mind") || s.equals("logs") || s.equals("scratch")
                    || s.equals(".git") || s.startsWith(".env"))
                throw new SecurityException("Read blocked: " + pathStr + " is private runtime state ("
                        + s + "/); identity files are read through context.*");
        }
        return abs;
    }

    static Path real(Path p) {
        try { return SafePath.toRealOrNormalized(p); } catch (IOException e) { return p.toAbsolutePath().normalize(); }
    }

    /** Resolves a path strictly within the request's area (the workspace with no stamp) — every op on a relative path. */
    static Path resolve(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) throw new IllegalArgumentException("Path is required");
        if (isRepo(pathStr)) throw readOnly(pathStr);
        try {
            return SafePath.resolveWithin(base(), rel(pathStr));      // "workspace/" prefix and leading slashes dropped
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static void log(String msg, OutputStream out) {
        System.out.println("[TOOL-FILESYSTEM] " + msg);
    }
}
