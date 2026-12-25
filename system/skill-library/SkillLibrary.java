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
 *   cases:                                        # optional here: what tool-skill-trial asks the agent
 *     - { task: "Quanto custa em reais o item desta página?", contains: ["R$"] }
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
 *
 * An agent may also propose one (skill.propose): it is kept as a candidate, which no agent receives. One
 * per need: while a skill for it is a candidate, active or refused, nothing else is written. It must use
 * tools that exist, and repeat nothing particular of the request it came from.
 *
 * The skill-guard has a candidate tried and approved, and says here how it ended: skill.activate puts it to use,
 * skill.close ends it. This library decides nothing: it keeps the states true. States of a version:
 *   candidate → active | refused (nothing else is written for its need) | failed (one corrected version may
 *   be) | expired (not decided: it may be written again); active → replaced by a newer one | suspended.
 * One that was approved and then replaced comes back when the newer one is suspended for how it worked.
 *
 * The tools of an active skill are compared with the catalog each time this changes: one is missing, the
 * skill is not delivered until it is back; one takes another input, the skill is a candidate again.
 */
public class SkillLibrary {

    static final String SOURCE_ID = "skill-library";
    static final YAMLMapper YAML = new YAMLMapper();
    static final Set<String> FIELDS = Set.of("agent", "theme", "allow", "steps", "cases");
    static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    static volatile Path dir = Workspace.PROJECT_ROOT.resolve("data").resolve("skills");
    static final String CATALOG = "system.capability.list";
    /** The states in which a need already has its skill (or the owner's no): no other is proposed. */
    static final Set<String> TAKEN = Set.of("candidate", "active", "refused");
    static int minThemeWords, maxChars, minCases, maxFailed;
    /** Tools of active skills that the catalog does not have now. */
    static volatile Set<String> missing = Set.of();
    static Set<String> proposeFor;
    static List<String> allowOnly, neverAllow;
    static String lessonsFrom;
    static JsonNode lessonsInput;
    static long lessonsTimeoutMs;
    static long catalogTimeoutMs;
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
            if (KernelEvent.MAPPER.readTree(json).path("type").asText().equals("system.catalog.ready")) { compare(out); return; }
            ToolKit.dispatch(json, out, config, Map.of(
                    "capability.skill.load",  (in, event, o) -> load(event.source(), ToolKit.reqStr(in, "about"),
                            ToolKit.CURRENT_PAYLOAD.get().path("scopeGuard").asBoolean(false), lessons(in, event.sessionId()), o),
                    "capability.skill.list",  (in, event, o) -> Map.of("skills", list(in.path("status").asText(""))),
                    "capability.skill.get",   (in, event, o) -> get(ToolKit.reqStr(in, "id"), in.path("version").asInt(0), o),
                    "capability.skill.propose", (in, event, o) -> propose(ToolKit.reqStr(in, "skill"), ToolKit.reqStr(in, "request"),
                            catalog(event.sessionId()), o),
                    "capability.skill.activate", (in, event, o) -> activate(ToolKit.reqStr(in, "id"), (int) ToolKit.reqPosLong(in, "version"),
                            ToolKit.reqStr(in, "sha256"), catalog(event.sessionId()), o),
                    "capability.skill.close", (in, event, o) -> close(ToolKit.reqStr(in, "id"), (int) ToolKit.reqPosLong(in, "version"),
                            ToolKit.reqStr(in, "status"), ToolKit.reqStr(in, "reason"), o),
                    "capability.skill.block", (in, event, o) -> block(ToolKit.reqStr(in, "id"), ToolKit.reqStr(in, "reason"), o)));
        }, SkillLibrary::compare);
    }

    /** What the plugin.json says; a limit missing or invalid stops the library, and it says which. */
    static void configure(JsonNode c) {
        minThemeWords    = positive(c, "minThemeWords");
        maxChars         = positive(c, "maxChars");
        allowOnly        = prefixes(c, "allowOnly");
        neverAllow       = prefixes(c, "neverAllow");
        minCases         = positive(c, "minCases");
        maxFailed        = positive(c, "maxFailed");
        proposeFor       = Set.copyOf(prefixes(c, "proposeFor"));
        catalogTimeoutMs = positive(c, "catalogTimeoutMs");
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
        if (l.isEmpty()) throw new IllegalArgumentException("plugin.json: skills." + name + " needs at least one value");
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
            if (allowed(s.text()).stream().anyMatch(missing::contains)) {     // look again, for the next task
                Log.rawInfo("[SKILL-LIBRARY] " + s.id() + " not delivered: a tool it uses is missing " + missing);
                Thread.ofVirtual().start(() -> compare(out));
                continue;
            }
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
            tampered(id, version, problem, out);
        }
        return found;
    }

    /** A version whose file is not the one that was kept: out of use, and the owner hears of it. */
    static void tampered(String id, int version, String problem, OutputStream out) throws Exception {
        if (move(id, version, Set.of("active", "candidate"), "suspended", problem, out) == 0) return;
        PluginBase.publish(KernelEvent.of("system.error", KernelEvent.MAPPER.writeValueAsString(Map.of(
                "source", SOURCE_ID, "message", "skill '" + id + "' v" + version + " suspended: " + problem)), SOURCE_ID), out);
    }

    /** The owner's own: checked, kept as the next version of its theme's skill, and active. */
    static Skill add(byte[] bytes) throws Exception {
        JsonNode text = check(bytes);
        return locked(() -> store(index(), bytes, text, "active"));
    }

    /** An agent's: kept as a candidate, unless its need already has a skill, which is the answer then. */
    static Map<String, Object> propose(String yaml, String request, JsonNode catalog, OutputStream out) throws Exception {
        byte[] bytes = yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        JsonNode text = check(bytes);
        String agent = text.path("agent").asText();
        if (!proposeFor.contains(agent)) throw new IllegalArgumentException("agent: a skill may be proposed for " + new TreeSet<>(proposeFor) + ", not " + agent);
        if (text.path("cases").size() < minCases) throw new IllegalArgumentException("cases: at least " + minCases + " are needed");
        Set<String> agents = new HashSet<>(), tools = new HashSet<>();
        for (JsonNode c : catalog) {
            tools.add(c.path("capability").asText());
            if (c.path("type").asText().equals("agent")) agents.add(c.path("provider").asText());
        }
        if (!agents.contains(agent)) throw new IllegalArgumentException("agent: " + agent + " is not installed");
        for (JsonNode a : text.path("allow")) if (!tools.contains(a.path("capability").asText()))
            throw new IllegalArgumentException("allow: no capability is called '" + a.path("capability").asText() + "'");
        List<String> repeated = particulars(request, yaml);
        if (!repeated.isEmpty())
            throw new IllegalArgumentException("it repeats what is particular to the request: " + repeated + ". Say the kind of thing instead, and invent the cases");

        Map<String, Object> answer = locked(() -> {
            ObjectNode index = index();
            for (var e : index.properties()) for (JsonNode v : e.getValue())
                if (TAKEN.contains(v.path("status").asText()) && sameNeed(v.path("theme").asText(), text.path("theme").asText()))
                    return Map.of("id", e.getKey(), "version", v.path("version").asInt(), "status", v.path("status").asText(), "existing", true);
            Skill s = store(index, bytes, text, "candidate");
            return Map.of("id", s.id(), "version", s.version(), "status", "candidate", "existing", false);
        });
        if (answer.get("existing").equals(false)) {
            Log.rawInfo("[SKILL-LIBRARY] candidate " + answer.get("id") + " v" + answer.get("version") + " for " + agent);
            proposed("" + answer.get("id"), (int) answer.get("version"), agent, out);
        }
        return answer;
    }

    /** Every word of one theme is in the other. */
    static boolean sameNeed(String a, String b) {
        Set<String> x = Words.of(a), y = Words.of(b), few = x.size() <= y.size() ? x : y, many = few == x ? y : x;
        return few.stream().allMatch(w -> Words.matches(w, many));
    }

    /**
     * What is particular to a request and is also in the skill: addresses, e-mails, numbers of two digits or
     * more, and names (a capital inside a sentence). It cannot tell a name that opens a sentence, or in capitals.
     */
    static List<String> particulars(String request, String skill) {
        String words = "-" + Words.slug(skill) + "-", raw = skill.toLowerCase(Locale.ROOT);
        Set<String> found = new LinkedHashSet<>();
        boolean opens = true;
        for (String token : request.strip().split("\\s+")) {
            String t = token.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
            boolean first = opens;
            opens = token.matches(".*[.!?:][\"')»”]*");
            if (t.isEmpty()) continue;
            if (t.contains("://")) {
                String host = t.replaceFirst("^.*?://(www\\.)?", "").replaceFirst("[/?#:].*$", "").toLowerCase(Locale.ROOT);
                if (!host.isEmpty() && raw.contains(host)) found.add(host);
            } else if ((t.contains("@") || t.matches(".*\\w\\.\\p{L}{2,}.*") || t.replaceAll("\\D", "").length() >= 2
                    || !first && t.matches("\\p{Lu}\\p{Ll}{2,}.*")) && words.contains("-" + Words.slug(t) + "-")) found.add(t);
        }
        return List.copyOf(found);
    }

    /** What exists now, from the kernel. */
    static JsonNode catalog(String session) throws Exception {
        var r = KernelClient.invoke(CATALOG, KernelEvent.MAPPER.createObjectNode(), catalogTimeoutMs, session);
        if (r == null || !r.ok()) throw new IllegalStateException("the catalog did not answer: try again later");
        JsonNode list = KernelEvent.MAPPER.readTree(r.payload()).path("result");
        return list.isTextual() ? KernelEvent.MAPPER.readTree(list.asText()) : list;
    }

    /** The next version of its theme's skill; what was active or waiting there is replaced. Called under the lock. */
    static Skill store(ObjectNode index, byte[] bytes, JsonNode text, String status) throws Exception {
        String theme = text.path("theme").asText(), id = Words.slug(theme), agent = text.path("agent").asText();
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("theme: too long, or with no letters (it names the skill: '" + id + "')");
        ArrayNode versions = index.withArray("/" + id);
        for (JsonNode v : versions) {
            if (!v.path("agent").asText().equals(agent))
                throw new IllegalArgumentException("'" + id + "' already belongs to " + v.path("agent").asText());
            replace((ObjectNode) v, Set.of("active", "candidate"));
        }
        int version = versions.size() + 1;
        Files.createDirectories(dir.resolve(id));
        Files.write(file(id, version), bytes);
        versions.addObject().put("version", version).put("agent", agent).put("theme", theme).put("sha256", sha(bytes))
                .put("status", status).put("at", now());
        save(index);
        return new Skill(id, version, sha(bytes), theme, text);
    }

    /** A newer one takes its place; one that was in use may come back (approved). */
    static void replace(ObjectNode v, Set<String> from) {
        String status = v.path("status").asText();
        if (!from.contains(status)) return;
        if (status.equals("active")) v.put("approved", true);
        v.put("status", "replaced");
    }

    static ObjectNode version(ObjectNode index, String id, int version) {
        JsonNode v = index.path(id).path((version > 0 ? version : index.path(id).size()) - 1);
        if (v instanceof ObjectNode one) return one;
        throw new IllegalArgumentException("no skill '" + id + "'" + (version > 0 ? " v" + version : "") + " (skill.list has them)");
    }

    /** One version (0: the newest) with its text, as it was kept, and the procedure its agent receives. */
    static Map<String, Object> get(String id, int version, OutputStream out) throws Exception {
        JsonNode v = version(locked(() -> index()), id, version);
        Skill s = read(id, v, out);
        Map<String, Object> one = described(id, v);
        one.put("sha256", s.sha256());
        one.put("text", Files.readString(file(id, s.version())));
        one.put("allow", s.text().path("allow"));
        one.put("steps", s.text().path("steps"));
        one.put("procedure", procedure(s));
        return one;
    }

    /** A version's text, as it was kept; changed on disk, it goes out of use and this is an error. */
    static Skill read(String id, JsonNode v, OutputStream out) throws Exception {
        int version = v.path("version").asInt();
        byte[] bytes;
        try { bytes = Files.readAllBytes(file(id, version)); } catch (java.io.IOException e) { bytes = new byte[0]; }
        if (sha(bytes).equals(v.path("sha256").asText()))
            return new Skill(id, version, v.path("sha256").asText(), v.path("theme").asText(), check(bytes));
        tampered(id, version, "its file changed after it was kept", out);
        throw new IllegalStateException("the file of '" + id + "' v" + version + " changed after it was kept");
    }

    // ── What the guard decided ────────────────────────────────────────────────

    /** Puts a candidate to use, in the place of the active one: the very text that was tried and approved. */
    static Map<String, Object> activate(String id, int version, String sha256, JsonNode catalog, OutputStream out) throws Exception {
        Skill s = read(id, version(locked(() -> index()), id, version), out);
        if (!s.sha256().equals(sha256)) throw new IllegalArgumentException("'" + id + "' v" + version + " is not the text that was approved");
        String contracts = contracts(s.text(), catalog);
        if (contracts == null) throw new IllegalArgumentException("a tool that '" + id + "' v" + version + " uses is not in the system now");
        boolean now = locked(() -> {
            ObjectNode index = index(), v = version(index, id, version);
            if (v.path("status").asText().equals("active")) return false;            // asked again: it already is
            if (!v.path("status").asText().equals("candidate"))
                throw new IllegalArgumentException("'" + id + "' v" + version + " is " + v.path("status").asText() + ", not a candidate");
            for (JsonNode other : index.path(id)) replace((ObjectNode) other, Set.of("active"));
            v.put("status", "active").put("tools", contracts).put("at", now()).remove("reason");
            save(index);
            return true;
        });
        if (now) changed(id, version, "active", out);
        return Map.of("id", id, "version", version, "status", "active");
    }

    static final Map<String, String> ENDS = Map.of("failed", "candidate", "refused", "candidate", "expired", "candidate", "suspended", "active");

    /**
     * Ends a version, from the only state each end comes from. failed: again says whether a corrected one may still be
     * proposed; after maxFailed for the same need it is refused instead. suspended: the last one that was approved
     * and replaced comes back, in the same write (active: its version, 0 when there is none).
     */
    static Map<String, Object> close(String id, int version, String status, String reason, OutputStream out) throws Exception {
        String from = ENDS.get(status);
        if (from == null) throw new IllegalArgumentException("status: one of " + new TreeSet<>(ENDS.keySet()));
        Map<String, Object> answer = locked(() -> {
            ObjectNode index = index(), v = version(index, id, version);
            if (!v.path("status").asText().equals(from))
                throw new IllegalArgumentException("'" + id + "' v" + version + " is " + v.path("status").asText() + ", not " + from);
            int before = 0, back = 0;
            for (var e : index.properties()) for (JsonNode o : e.getValue())
                if (o.path("status").asText().equals("failed") && sameNeed(o.path("theme").asText(), v.path("theme").asText())) before++;
            String to = status.equals("failed") && before + 1 >= maxFailed ? "refused" : status;
            v.put("status", to).put("reason", reason).put("at", now());
            if (to.equals("suspended"))
                for (int n = index.path(id).size(); n > 0 && back == 0; n--) {
                    ObjectNode o = version(index, id, n);
                    if (!o.path("status").asText().equals("replaced") || !o.path("approved").asBoolean(false)) continue;
                    o.put("status", "active").put("at", now());
                    back = n;
                }
            save(index);
            return Map.of("id", id, "version", version, "status", to, "active", back, "again", to.equals("failed"));
        });
        Log.rawInfo("[SKILL-LIBRARY] " + id + " v" + version + " " + answer.get("status") + ": " + reason);
        changed(id, version, "" + answer.get("status"), out);
        if (!answer.get("active").equals(0)) changed(id, (int) answer.get("active"), "active", out);
        return answer;
    }

    static void changed(String id, int version, String status, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.of("skill.changed", KernelEvent.MAPPER.writeValueAsString(
                Map.of("id", id, "version", version, "status", status)), SOURCE_ID), out);
    }

    // ── The tools a skill uses ────────────────────────────────────────────────

    static Set<String> allowed(JsonNode text) {
        Set<String> l = new TreeSet<>();
        text.path("allow").forEach(a -> l.add(a.path("capability").asText()));
        return l;
    }

    /** What the skill's tools take, in one hash: names, types, choices and what is required, not descriptions. Null: one is missing. */
    static String contracts(JsonNode text, JsonNode catalog) throws Exception {
        TreeMap<String, String> all = new TreeMap<>();
        for (JsonNode c : catalog) if (allowed(text).contains(c.path("capability").asText())) {
            TreeMap<String, String> fields = new TreeMap<>();
            c.path("inputSchema").path("properties").properties().forEach(f -> fields.put(f.getKey(), f.getValue().path("type") + " " + f.getValue().path("enum")));
            TreeSet<String> required = new TreeSet<>();
            c.path("inputSchema").path("required").forEach(f -> required.add(f.asText()));
            all.put(c.path("capability").asText(), required + " " + fields);
        }
        return all.keySet().equals(allowed(text)) ? sha(all.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)) : null;
    }

    static void compare(OutputStream out) {
        try { compare(catalog(null), out); }
        catch (Exception e) { Log.rawInfo("[SKILL-LIBRARY] the tools of the skills were not compared: " + e.getMessage()); }
    }

    /** The active skills against the catalog as it is now. */
    static void compare(JsonNode catalog, OutputStream out) throws Exception {
        Set<String> there = new HashSet<>(), gone = new TreeSet<>();
        catalog.forEach(c -> there.add(c.path("capability").asText()));
        List<Skill> again = new ArrayList<>();
        locked(() -> {
            ObjectNode index = index();
            boolean write = false;
            for (var e : index.properties()) for (JsonNode n : e.getValue()) {
                if (!n.path("status").asText().equals("active")) continue;
                ObjectNode v = (ObjectNode) n;
                JsonNode text;
                try { text = check(Files.readAllBytes(file(e.getKey(), v.path("version").asInt()))); }
                catch (Exception x) { continue; }                           // the next delivery says so
                String now = contracts(text, catalog);
                if (now == null) { allowed(text).stream().filter(t -> !there.contains(t)).forEach(gone::add); continue; }
                if (now.equals(v.path("tools").asText())) continue;
                if (v.has("tools")) {
                    v.put("status", "candidate").put("reason", "a tool it uses takes another input now").put("at", now()).remove(List.of("tools", "approved"));
                    again.add(new Skill(e.getKey(), v.path("version").asInt(), v.path("sha256").asText(), v.path("theme").asText(), text));
                } else v.put("tools", now);                                 // the owner's own, seen for the first time
                write = true;
            }
            if (write) save(index);
            return null;
        });
        missing = Set.copyOf(gone);
        for (Skill s : again) {
            Log.rawInfo("[SKILL-LIBRARY] " + s.id() + " v" + s.version() + " is a candidate again: a tool it uses changed");
            changed(s.id(), s.version(), "suspended", out);                 // whoever is using it stops
            proposed(s.id(), s.version(), s.text().path("agent").asText(), out);
        }
    }

    static void proposed(String id, int version, String agent, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.of("skill.proposed", KernelEvent.MAPPER.writeValueAsString(
                Map.of("id", id, "version", version, "agent", agent)), SOURCE_ID), out);
    }

    static Map<String, Object> described(String id, JsonNode v) {
        Map<String, Object> one = new LinkedHashMap<>(Map.of("id", id));
        for (String f : List.of("version", "agent", "theme", "status", "reason")) if (v.has(f)) one.put(f, v.get(f));
        return one;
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
        if (t.has("cases") && !t.path("cases").isArray()) throw new IllegalArgumentException("cases: a list");
        for (JsonNode c : t.path("cases")) {
            boolean ok = c.path("task").isTextual() && !c.path("task").asText().isBlank() && c.path("contains").isArray() && !c.path("contains").isEmpty();
            for (JsonNode w : c.path("contains")) ok &= w.isTextual() && !w.asText().isBlank();
            if (!ok) throw new IllegalArgumentException("cases: each one is {task: text, contains: [what the answer must have]}");
        }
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
            l.add(described(e.getKey(), v));
        }
        return l;
    }

    static Map<String, Object> block(String id, String reason, OutputStream out) throws Exception {
        int version = move(id, 0, Set.of("active"), "suspended", reason, out);
        if (version > 0) return Map.of("id", id, "version", version, "status", "suspended");
        version = move(id, 0, Set.of("candidate"), "refused", reason, out);
        if (version > 0) return Map.of("id", id, "version", version, "status", "refused");
        throw new IllegalArgumentException("no skill '" + id + "' active or waiting (skill.list has them)");
    }

    /**
     * Takes a version (0: any) from one of these states to another, and says so on the bus: suspended, the kernel stops
     * the tasks using it. 0: none was in them.
     */
    static int move(String id, int which, Set<String> from, String to, String reason, OutputStream out) throws Exception {
        int version = locked(() -> {
            ObjectNode index = index();
            for (JsonNode v : index.path(id)) if (from.contains(v.path("status").asText()) && (which == 0 || which == v.path("version").asInt())) {
                ((ObjectNode) v).put("status", to).put("reason", reason).put("at", now());
                save(index);
                return v.path("version").asInt();
            }
            return 0;
        });
        if (version > 0) {
            Log.rawInfo("[SKILL-LIBRARY] " + id + " v" + version + " " + to);
            changed(id, version, to, out);
        }
        return version;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static Path file(String id, int version) { return dir.resolve(id).resolve("v" + version + ".yaml"); }

    static String now() { return LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString(); }

    static String sha(byte[] b) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }

    /** {id: [{version, agent, theme, sha256, status, at, reason?, approved?, tools?}]}. Unreadable: an error, never "no skills yet". */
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
