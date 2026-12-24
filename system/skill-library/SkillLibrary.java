///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/Words.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * SkillLibrary — keeps the skills, picks the one that fits a task, and delivers it. No LLM.
 *
 * A skill is a procedure one agent follows for one kind of request, with the only tools it may use:
 *
 *   agent: researcher
 *   theme: preço de produto em outra moeda        # the general need, never one request's values
 *   allow:
 *     - capability: tool.browser.fetch
 *       pins: { url: "https://loja.exemplo/*" }     # optional: ties an input field to a value or a prefix
 *     - capability: tool.compute
 *   steps:
 *     - Abra a página do produto e copie preço e moeda.
 *   cases: []                                     # optional: kept for the trial, not implemented yet
 *
 * Each version is a file that never changes, data/skills/<id>/v<n>.yaml (the id comes from the theme),
 * and data/skills/index.json holds the state and sha256 of each. A file that no longer matches its
 * sha256 is not delivered: the skill is suspended and the triage hears of it.
 *
 * Delivered only when the kernel marked the request (scopeGuard: SkillScopeInterceptor), so an agent
 * never has a skill the kernel is not holding it to. No mark: the lessons alone, as without skills.
 *
 * The owner adds one written by hand, on this computer, from this folder:
 *   jbang SkillLibrary.java --add my-skill.yaml
 */
public class SkillLibrary {

    static final String SOURCE_ID = "skill-library";
    static final YAMLMapper YAML = new YAMLMapper();
    static final Set<String> FIELDS = Set.of("agent", "theme", "allow", "steps", "cases");
    static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    static volatile Path dir = Workspace.PROJECT_ROOT.resolve("data").resolve("skills");
    static int minThemeWords, maxChars;
    static List<String> allowOnly, neverAllow;
    static String lessonsFrom;
    static JsonNode lessonsInput;
    static long lessonsTimeoutMs;
    static PluginConfig config;

    record Skill(String id, int version, String sha256, String theme, JsonNode text) {}

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        configure(config.raw().path("skills"));
        if (args.length > 0) {
            if (args.length != 2 || !args[0].equals("--add")) {
                System.err.println("usage: jbang SkillLibrary.java --add <skill.yaml>");
                System.exit(2);
            }
            try {
                Skill s = add(Files.readAllBytes(Path.of(args[1])));
                System.out.println("✓ " + s.id() + " v" + s.version() + " is active for " + s.text().path("agent").asText()
                        + " (sha256 " + s.sha256() + ")");
            } catch (IllegalArgumentException | NoSuchFileException e) {
                System.err.println("✗ not added: " + (e instanceof NoSuchFileException ? "there is no file " : "") + e.getMessage());
                System.exit(1);
            }
            return;
        }
        KernelEvent.initLogging();
        Log.rawInfo("[SKILL-LIBRARY] Starting. " + dir);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, (json, out) -> {
            Log.configure(SOURCE_ID, out);
            ToolKit.dispatch(json, out, config, Map.of(
                    "capability.skill.load",  (in, event, o) -> load(event.source(), ToolKit.reqStr(in, "about"),
                            ToolKit.CURRENT_PAYLOAD.get().path("scopeGuard").asBoolean(false), lessons(in, event.sessionId()), o),
                    "capability.skill.list",  (in, event, o) -> Map.of("skills", list(in.path("status").asText(""))),
                    "capability.skill.block", (in, event, o) -> block(ToolKit.reqStr(in, "id"), ToolKit.reqStr(in, "reason"), o)));
        });
    }

    /** What the plugin.json says; a limit missing or invalid stops the library, and it says which. */
    static void configure(JsonNode c) {
        minThemeWords    = positive(c, "minThemeWords");
        maxChars         = positive(c, "maxChars");
        allowOnly        = prefixes(c, "allowOnly");
        neverAllow       = prefixes(c, "neverAllow");
        lessonsFrom      = c.path("lessons").path("capability").asText("");       // empty: no lessons
        lessonsInput     = c.path("lessons").path("input");
        lessonsTimeoutMs = lessonsFrom.isEmpty() ? 0 : positive(c.path("lessons"), "timeoutMs");
    }

    static int positive(JsonNode c, String name) {
        if (!c.path(name).isInt() || c.path(name).asInt() <= 0)
            throw new IllegalArgumentException("plugin.json: skills … " + name + " must be a positive whole number");
        return c.path(name).asInt();
    }

    static List<String> prefixes(JsonNode c, String name) {
        List<String> l = new ArrayList<>();
        c.path(name).forEach(v -> { if (!v.asText("").isBlank()) l.add(v.asText()); });
        if (l.isEmpty()) throw new IllegalArgumentException("plugin.json: skills." + name + " needs at least one capability prefix");
        return List.copyOf(l);
    }

    // ── Delivery ──────────────────────────────────────────────────────────────

    /** {content: the procedure and the lessons, skill: what the kernel will hold the agent to (when there is one)}. */
    static Map<String, Object> load(String agent, String about, boolean guarded, String lessons, OutputStream out) throws Exception {
        Skill s = guarded ? choose(agent, about, out) : null;
        if (s == null) return Map.of("content", lessons);
        Log.rawInfo("[SKILL-LIBRARY] " + s.id() + " v" + s.version() + " → " + agent);
        String rest = String.join("\n", lessons.lines().filter(l -> !aboutTheme(l, s.theme())).toList()).strip();
        return Map.of("content", procedure(s) + (rest.isEmpty() ? "" : "\n\nLessons:\n" + rest),
                "skill", Map.of("id", s.id(), "version", s.version(), "sha256", s.sha256(), "allow", s.text().path("allow")));
    }

    /** The agent's active skill with most theme words in the task, at least minThemeWords; none on a tie. */
    static Skill choose(String agent, String about, OutputStream out) throws Exception {
        Set<String> task = Words.of(about);
        Skill best = null;
        long most = minThemeWords - 1;
        for (Skill s : active(agent, out)) {
            long n = Words.of(s.theme()).stream().filter(w -> Words.matches(w, task)).count();
            if (n > most) { best = s; most = n; }
            else if (n == most) best = null;
        }
        return best;
    }

    static String procedure(Skill s) {
        StringBuilder b = new StringBuilder("A procedure the owner approved for this kind of request (").append(s.theme()).append("):\n");
        int n = 0;
        for (JsonNode step : s.text().path("steps")) b.append(++n).append(". ").append(step.asText().strip()).append('\n');
        b.append("In this task only these tools work:");
        for (JsonNode a : s.text().path("allow")) {
            b.append("\n- ").append(a.path("capability").asText());
            if (!a.path("pins").isEmpty()) b.append(" with ").append(a.path("pins"));
        }
        return b.append("\nAny other call is refused. If they are not enough, answer with what you have and say what is missing.").toString();
    }

    /** A lesson line ("- <theme>: …") on the skill's own theme: the skill replaces it. */
    static boolean aboutTheme(String line, String theme) {
        int colon = line.indexOf(':');
        return line.startsWith("- ") && colon > 0 && Words.slug(line.substring(2, colon)).equals(Words.slug(theme));
    }

    /** The lessons about the task, asked in the same conversation; none when nobody answers in time. */
    static String lessons(JsonNode in, String session) {
        if (lessonsFrom.isEmpty()) return "";
        try {
            ObjectNode ask = lessonsInput.isObject() ? lessonsInput.deepCopy() : KernelEvent.MAPPER.createObjectNode();
            ask.set("about", in.path("about"));
            var r = KernelClient.invoke(lessonsFrom, ask, lessonsTimeoutMs, session);
            if (r != null && r.ok()) return KernelEvent.MAPPER.readTree(r.payload()).path("result").path("content").asText("").strip();
            Log.rawInfo("[SKILL-LIBRARY] no lessons: " + (r == null ? lessonsFrom + " did not answer" : r.payload()));
        } catch (Exception e) { Log.rawInfo("[SKILL-LIBRARY] no lessons: " + e.getMessage()); }
        return "";
    }

    // ── The skills on disk ────────────────────────────────────────────────────

    /** The agent's active skills, each read and checked now; one that changed on disk is suspended. */
    static List<Skill> active(String agent, OutputStream out) throws Exception {
        List<Skill> found = new ArrayList<>();
        ObjectNode index = locked(() -> index());
        for (var e : index.properties()) for (JsonNode v : e.getValue()) {
            if (!v.path("status").asText().equals("active") || !v.path("agent").asText().equals(agent)) continue;
            String id = e.getKey(), problem;
            int version = v.path("version").asInt();
            try {
                byte[] bytes = Files.readAllBytes(file(id, version));
                if (sha(bytes).equals(v.path("sha256").asText())) {
                    JsonNode text = check(bytes);
                    found.add(new Skill(id, version, sha(bytes), text.path("theme").asText(), text));
                    continue;
                }
                problem = "its file changed after it was approved";
            } catch (IllegalArgumentException | java.io.IOException x) { problem = "its file cannot be used: " + x.getMessage(); }
            suspend(id, problem, out);
            PluginBase.publish(KernelEvent.of("system.error", KernelEvent.MAPPER.writeValueAsString(Map.of(
                    "source", SOURCE_ID, "message", "skill '" + id + "' v" + version + " suspended: " + problem)), SOURCE_ID), out);
        }
        return found;
    }

    /** Checks the text, keeps it as the next version of its theme's skill and makes it the active one. */
    static Skill add(byte[] bytes) throws Exception {
        JsonNode text = check(bytes);
        String theme = text.path("theme").asText(), id = Words.slug(theme), agent = text.path("agent").asText();
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("theme: too long, or with no letters (it names the skill: '" + id + "')");
        return locked(() -> {
            ObjectNode index = index();
            ArrayNode versions = index.withArray("/" + id);
            for (JsonNode v : versions) {
                if (!v.path("agent").asText().equals(agent))
                    throw new IllegalArgumentException("'" + id + "' already belongs to " + v.path("agent").asText());
                if (v.path("status").asText().equals("active")) ((ObjectNode) v).put("status", "replaced");
            }
            int version = versions.size() + 1;
            Files.createDirectories(dir.resolve(id));
            Files.write(file(id, version), bytes);
            versions.addObject().put("version", version).put("agent", agent).put("theme", theme).put("sha256", sha(bytes))
                    .put("status", "active").put("at", now());
            save(index);
            return new Skill(id, version, sha(bytes), theme, text);
        });
    }

    /** The skill's text, or why it cannot be one. */
    static JsonNode check(byte[] bytes) {
        String s = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        if (s.length() > maxChars) throw new IllegalArgumentException("longer than " + maxChars + " characters");
        JsonNode t;
        try { t = YAML.readTree(s); } catch (Exception e) { throw new IllegalArgumentException("not valid YAML: " + e.getMessage()); }
        if (t == null || !t.isObject()) throw new IllegalArgumentException("not a skill: it needs agent, theme, allow and steps");
        t.fieldNames().forEachRemaining(f -> { if (!FIELDS.contains(f)) throw new IllegalArgumentException("unknown field '" + f + "'"); });
        if (!ID.matcher(t.path("agent").asText("")).matches()) throw new IllegalArgumentException("agent: the id of the agent that uses it");
        if (Words.of(t.path("theme").asText("")).size() < minThemeWords)
            throw new IllegalArgumentException("theme: at least " + minThemeWords + " words of 4 letters or more that say what it is about");
        if (!t.path("steps").isArray() || t.path("steps").isEmpty()) throw new IllegalArgumentException("steps: a list");
        for (JsonNode step : t.path("steps"))
            if (!step.isTextual() || step.asText().isBlank()) throw new IllegalArgumentException("steps: each one is a line of text");
        if (!t.path("allow").isArray() || t.path("allow").isEmpty()) throw new IllegalArgumentException("allow: the list of tools it may use");
        for (JsonNode a : t.path("allow")) {
            String cap = a.path("capability").asText("");
            if (allowOnly.stream().noneMatch(cap::startsWith) || neverAllow.stream().anyMatch(cap::startsWith))
                throw new IllegalArgumentException("allow: a skill may not use '" + cap + "'");
            if (a.has("pins") && (!a.path("pins").isObject() || a.path("pins").isEmpty()))
                throw new IllegalArgumentException("allow: the pins of " + cap + " are {field: value}");
            for (JsonNode pin : a.path("pins"))
                if (!pin.isValueNode() || pin.isNull() || pin.asText().isBlank() || pin.asText().equals("*"))
                    throw new IllegalArgumentException("allow: a pin of " + cap + " needs a value, or what it starts with and \"*\"");
        }
        return t;
    }

    static List<Map<String, Object>> list(String status) throws Exception {
        List<Map<String, Object>> l = new ArrayList<>();
        for (var e : locked(() -> index()).properties()) for (JsonNode v : e.getValue()) {
            if (!status.isEmpty() && !v.path("status").asText().equals(status)) continue;
            Map<String, Object> one = new LinkedHashMap<>(Map.of("id", e.getKey()));
            for (String f : List.of("version", "agent", "theme", "status", "reason")) if (v.has(f)) one.put(f, v.get(f));
            l.add(one);
        }
        return l;
    }

    static Map<String, Object> block(String id, String reason, OutputStream out) throws Exception {
        int version = suspend(id, reason, out);
        if (version == 0) throw new IllegalArgumentException("no active skill '" + id + "' (skill.list has them)");
        return Map.of("id", id, "version", version, "status", "suspended");
    }

    /** Suspends the active version, and tells the kernel, which stops the tasks using it. 0: none was active. */
    static int suspend(String id, String reason, OutputStream out) throws Exception {
        int version = locked(() -> {
            ObjectNode index = index();
            for (JsonNode v : index.path(id)) if (v.path("status").asText().equals("active")) {
                ((ObjectNode) v).put("status", "suspended").put("reason", reason).put("at", now());
                save(index);
                return v.path("version").asInt();
            }
            return 0;
        });
        if (version > 0) {
            Log.rawInfo("[SKILL-LIBRARY] " + id + " v" + version + " suspended");
            PluginBase.publish(KernelEvent.of("skill.changed", KernelEvent.MAPPER.writeValueAsString(
                    Map.of("id", id, "version", version, "status", "suspended")), SOURCE_ID), out);
        }
        return version;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static Path file(String id, int version) { return dir.resolve(id).resolve("v" + version + ".yaml"); }

    static String now() { return LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString(); }

    static String sha(byte[] b) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }

    /** {id: [{version, agent, theme, sha256, status, at, reason?}]}. Unreadable: an error, never "no skills yet". */
    static ObjectNode index() throws Exception {
        Path f = dir.resolve("index.json");
        if (!Files.exists(f)) return KernelEvent.MAPPER.createObjectNode();
        if (KernelEvent.MAPPER.readTree(f.toFile()) instanceof ObjectNode o) return o;
        throw new IllegalStateException(f + " is not readable: restore it, or remove data/skills to start over");
    }

    static void save(ObjectNode index) throws Exception {
        Path tmp = dir.resolve("index.json.tmp");
        KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), index);
        Files.move(tmp, dir.resolve("index.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    interface Work<T> { T run() throws Exception; }

    /** One at a time, in this process and against an --add in another. */
    static synchronized <T> T locked(Work<T> work) throws Exception {
        Files.createDirectories(dir);
        try (var ch = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = ch.lock()) {
            return work.run();
        }
    }
}
