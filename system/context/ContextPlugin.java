///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES MemoryIndex.java
//DEPS org.xerial:sqlite-jdbc:3.46.1.3

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * ContextPlugin — the single owner of Kiwi's identity files (mind/Soul.md, User.md, the goals in
 * mind/goals/<Pasta>.md with their summaries in mind/summaries/<Pasta>.md, Journal.md). Every agent reads and writes them only through these capabilities, never from
 * disk, so there is one source of truth and one place that enforces the rules.
 *
 *   context.status {}                          → which files exist, Soul ratified?, journal size,
 *                                                and the owner's profile (userProfile) when it exists; "guidance" when the
 *                                                principal carries one (how to talk with her)
 *   context.load   {scope, limit?}             → file content (journal: only the last entries);
 *                                                 a missing file returns its template (template:true)
 *   context.save   {scope, content, version?, kind?, ref?, ratified?}
 *                                              → soul/user/goal/summary: replace the file — only
 *                                                with the version that load returned (an edit
 *                                                made in between is never overwritten);
 *                                                journal: append one dated entry (append-only;
 *                                                with ref, one kind+ref is recorded once);
 *                                                lessons: append one line (the same line once);
 *                                                counted:true, one line per theme: saved again,
 *                                                replaced and counted → {saved, seen, recurring}
 *   context.search {query, k?, kind?}          → the k journal entries most relevant to query
 *                                                (FTS5 index, see MemoryIndex); with kind, only
 *                                                that kind, topped up with its latest entries
 *   context.goal.status {status, pasta?}       → pause/resume/finish a goal (ativo|pausado|concluido)
 *   context.goal.archive {pasta?}              → a concluded goal: its goal and summary move to
 *                                                mind/arquivo/<date>-<Pasta>/; the journal stays
 *
 * Several goals: a goal is named by its Pasta. goal/summary calls take pasta; without it they
 * mean the only goal (several goals and no pasta: refused, naming them). Journal entries carry
 * the goal they belong to ("@pasta"), and load/search can keep only one goal's entries.
 *
 * The journal grows forever, so nobody reads it whole: the steward works from the summary
 * (Summary.md — its own condensed reflection, size-capped), the last few entries and a search.
 * That keeps what goes into an LLM call bounded however long the journal gets.
 *
 * Rules (from docs/steward-design.md §2):
 *   - each scope has its writers (plugin.json "context.owners"; the caller is event.source());
 *   - Soul.md is the constitution: it is only saved with ratified:true, which the assistant
 *     may set only after the user explicitly approved the text;
 *   - the journal is never rewritten and never loaded whole; the summary is capped in size;
 *   - the goal's "Status:" line (ativo/pausado) is the owner's on/off switch: once set, a goal
 *     save never changes it; only context.goal.status does, and only for "statusOwners".
 */
public class ContextPlugin {

    static final String SOURCE_ID = "context";
    static final List<String> SCOPES = List.of("soul", "user", "goal", "journal", "summary", "lessons");
    static final String RATIFIED_MARK = "<!-- ratified: ";
    static final String ENTRY_PREFIX  = "- [";
    static final String COVERS_MARK   = "<!-- covers: ";
    // The Soul template's version ("<!-- soul-template: 2 -->"). A ratified Soul is stamped with the
    // version it was ratified against, so status can say the template has rules not yet reviewed.
    static final String TEMPLATE_MARK = "<!-- soul-template: ";
    static final java.util.regex.Pattern TEMPLATE_VERSION =
            java.util.regex.Pattern.compile("<!-- soul-template: (\\d+) -->");
    // Goal.md's "Status:" line says whether there is a goal to pursue ("Status: ativo"/"active").
    static final java.util.regex.Pattern ACTIVE_GOAL = java.util.regex.Pattern.compile(
            "(?im)^\\s*status:\\s*(ativo|active)\\b");
    // Goal.md's "Próximo ciclo:" line: when the work wants to wake next (local time, AAAA-MM-DDTHH:MM).
    static final java.util.regex.Pattern NEXT_CYCLE = java.util.regex.Pattern.compile(
            "(?im)^[ \\t]*(?:pr[oó]ximo ciclo|next cycle):[ \\t]*(.*)$");
    static final java.util.regex.Pattern ENTRY =
            java.util.regex.Pattern.compile("^- \\[([^\\]]+)\\] (\\S+)(?: @(\\S+))? — (.*)$", java.util.regex.Pattern.DOTALL);
    static final java.util.regex.Pattern PASTA_LINE = java.util.regex.Pattern.compile("(?im)^[ \\t]*pasta:[ \\t]*(.*)$");
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    static final Object LOCK = new Object();

    // Set from plugin.json at start; tests set them directly.
    static volatile Path mindDir      = mindDirDefault();
    static volatile Path templatesDir = Path.of("templates").toAbsolutePath();
    static volatile Map<String, Set<String>> owners = Map.of();
    static volatile int  journalTail  = 20;
    static volatile int  summaryMaxChars = 4000;
    static volatile int  searchK      = 5;
    static volatile int  lessonsRecurringAfter = 3;
    static volatile Set<String> statusOwners = Set.of();
    static final List<String> SWITCH_STATES = List.of("ativo", "pausado", "concluido");
    static final java.util.regex.Pattern STATUS_LINE = java.util.regex.Pattern.compile("(?im)^[ \\t]*status:[ \\t]*(.*)$");
    /** One search index per mind folder (mind/, and each area's), opened on first use. */
    private static final Map<Path, MemoryIndex> indexes = new HashMap<>();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("context"));
        Log.rawInfo("[CONTEXT] Starting. mind/ = " + mindDir);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, ContextPlugin::handle);
    }

    /** MK8_MIND_DIR, else <Kiwi project>/mind. */
    static Path mindDirDefault() {
        String env = System.getenv("MK8_MIND_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Workspace.PROJECT_ROOT.resolve("mind");
    }

    static void configure(JsonNode cfg) {
        Map<String, Set<String>> o = new HashMap<>();
        cfg.path("owners").fields().forEachRemaining(e -> {
            Set<String> ids = new HashSet<>();
            e.getValue().forEach(v -> ids.add(v.asText()));
            o.put(e.getKey(), Set.copyOf(ids));
        });
        owners = Map.copyOf(o);
        journalTail = cfg.path("journalTail").asInt(20);
        summaryMaxChars = cfg.path("summaryMaxChars").asInt(4000);
        searchK = cfg.path("searchK").asInt(5);
        lessonsRecurringAfter = Math.max(1, cfg.path("lessonsRecurringAfter").asInt(3));
        Set<String> so = new HashSet<>();
        cfg.path("statusOwners").forEach(v -> so.add(v.asText()));
        statusOwners = Set.copyOf(so);
    }

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        PRINCIPAL.set(stampOf(event));
        try {
            HERE.set(areaDir(principal(), input(event).path("area").asText("")));
            if (HERE.get() == null && !event.type().equals("capability.context.status"))
                throw new IllegalStateException("this conversation belongs to nobody Kiwi knows: nothing of anyone's here");
            if (HERE.get() != null) synchronized (LOCK) { migrate(); }   // a goal from before Phase 14 moves once
            Object result = switch (event.type()) {
                case "capability.context.status" -> status();
                case "capability.context.load"   -> load(input(event));
                case "capability.context.save"   -> save(event.source(), input(event));
                case "capability.context.search" -> search(input(event));
                case "capability.context.goal.status" -> goalStatus(event.source(), input(event));
                case "capability.context.goal.archive" -> archive(event.source(), input(event));
                default -> null;   // bids are answered by PluginBase
            };
            if (result != null) reply("capability.result", event, Map.of("result", result), out);
        } catch (IllegalArgumentException | IllegalStateException e) {
            Log.rawInfo("[CONTEXT] refused " + event.type() + " from " + event.source() + ": " + e.getMessage());
            reply("capability.error", event, Map.of("reason", e.getMessage()), out);
        } finally {
            PRINCIPAL.remove();
            HERE.remove();
        }
    }

    // ── Access (optional, generic: docs/kiwi/family-f2-plano.md §2) ──────────
    //
    // The kernel stamps a request from a conversation the access policy covers with "principal":
    // {id, name, guarded, primary, home, areas} — or {} when the policy knows nobody there. Each
    // principal keeps her own profile (the primary one the owner's mind/User.md, anyone else
    // mind/users/<id>/User.md), and only one with "guarded" ratifies the Soul, which is the
    // house's. No stamp (no policy, or a plugin's call): one owner, as before.

    /** The "principal" the kernel stamped on the request being handled (null: none). */
    static final ThreadLocal<JsonNode> PRINCIPAL = new ThreadLocal<>();

    static JsonNode stampOf(KernelEvent e) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(e.payload() == null ? "{}" : e.payload()).get("principal");
            return p != null && p.isObject() ? p : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** The principal who asks (null: no stamp; it has no "id" when the policy knows nobody there). */
    static JsonNode principal() { return PRINCIPAL.get(); }

    // Areas (docs/kiwi/family-f2-plano.md §3): goals, summaries, the journal, its archive and its
    // search index live in the folder of the request's area — its "area" input, else the
    // principal's "home"; only one of her "areas". The primary principal's home, and every call
    // with no stamp, is mind/ itself (as before); any other area is mind/areas/<area>/. The Soul,
    // the team's lessons and the profiles are not per area.

    /** The mind folder of the request being handled (null: a conversation of nobody the policy knows). */
    static final ThreadLocal<Path> HERE = new ThreadLocal<>();
    static final java.util.regex.Pattern AREA = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    static Path areaDir(JsonNode who, String requested) {
        String asked = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
        if (who == null) return mindDir;                                  // no policy, or a plugin's own call
        String home = who.path("home").asText("");
        if (!who.has("id") || home.isEmpty()) return null;
        String area = asked.isEmpty() ? home : asked;
        boolean mine = false;
        for (JsonNode a : who.path("areas")) if (a.asText().equals(area)) mine = true;
        if (!mine || !AREA.matcher(area).matches())
            throw new IllegalArgumentException("'" + area + "' is not one of your areas " + who.path("areas"));
        if (area.equals(home) && who.path("primary").asBoolean(false)) return mindDir;
        return mindDir.resolve("areas").resolve(area);
    }

    /** The mind folder for the request (mind/ when there is none: a plugin's own call, a test). */
    static Path here() {
        Path h = HERE.get();
        return h != null ? h : mindDir;
    }

    /** The Soul is the house's: with a stamp, only a guarded principal ratifies it. */
    static void mayRatify() {
        JsonNode who = principal();
        if (who == null || who.path("guarded").asBoolean(false)) return;
        throw new IllegalStateException("Soul.md is the house's: only someone who takes care of the house ratifies it"
                + (who.has("id") ? " (" + who.path("name").asText(who.path("id").asText()) + " may not)" : ""));
    }

    /** Her profile: the owner's (primary, or no policy) mind/User.md; anyone else's mind/users/<id>/User.md. */
    static Path userFile() {
        JsonNode who = principal();
        if (who != null && who.path("shared").asBoolean(false)) return null;   // a group: nobody's profile is read there
        String id = who == null ? "" : who.path("id").asText("");
        if (who == null || who.path("primary").asBoolean(false) || !id.matches("[a-z0-9][a-z0-9-]*")) {
            if (who != null && id.isEmpty()) return null;                 // nobody the policy knows: no profile
            return mindDir.resolve("User.md");
        }
        return mindDir.resolve("users").resolve(id).resolve("User.md");
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Map<String, Object> status() throws Exception {
        if (HERE.get() == null && principal() != null)                    // nobody the policy knows: nothing of anyone's
            return Map.of("bootstrapped", true, "nobody", true,
                    "note", "this conversation belongs to nobody Kiwi knows: no profile, goals or journal here");
        synchronized (LOCK) {
            Map<String, Object> s = new LinkedHashMap<>();
            List<String> goals = goals();
            String only = goals.size() == 1 ? goals.get(0) : null;   // one goal: goal/summary are that one
            for (String scope : SCOPES) {
                boolean perGoal = scope.equals("goal") || scope.equals("summary");
                Path f = !perGoal ? file(scope) : only == null ? null : file(scope, only);
                boolean exists = f != null && Files.exists(f);
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("exists", exists);
                if (exists) e.put("updatedAt", Files.getLastModifiedTime(f).toString());
                if (scope.equals("soul")) {
                    boolean ratified = exists && read(f).startsWith(RATIFIED_MARK);
                    e.put("ratified", ratified);
                    // The template gained rules the owner has not reviewed: offered, never applied alone.
                    e.put("templateNewer", ratified && soulTemplateVersion(template("soul")) > soulTemplateVersion(read(f)));
                    if (ratified) e.put("version", soulTemplateVersion(read(f)));   // which template the owner reviewed
                }
                if (scope.equals("goal")) {
                    if (only != null) e.putAll(goalInfo(only));
                    else if (goals.size() > 1) {                     // several: see "goals"
                        e.put("exists", true);
                        e.put("several", goals.size());
                        e.put("active", goalsInfo(goals).stream().anyMatch(g -> Boolean.TRUE.equals(g.get("active"))));
                    } else e.put("active", false);
                }
                if (scope.equals("journal")) {
                    e.put("entries", exists ? entries(read(f)).size() : 0);
                    if (goals.size() <= 1) e.put("unsummarized", unsummarized(only));   // entries newer than the last summary
                }
                s.put(scope, e);
            }
            s.put("goals", goalsInfo(goals));
            boolean bootstrapped = (boolean) ((Map<?, ?>) s.get("user")).get("exists")
                                && (boolean) ((Map<?, ?>) s.get("soul")).get("ratified");
            s.put("bootstrapped", bootstrapped);
            // Every conversation starts with this call and needs the owner's profile: hand it over
            // here instead of costing a second call.
            Path profile = file("user");
            if (profile != null && Files.exists(profile)) s.put("userProfile", read(profile));
            JsonNode who = principal();
            if (who != null && who.has("id")) s.put("you", Map.of("id", who.path("id").asText(), "name", who.path("name").asText(who.path("id").asText()),
                    "takesCareOfTheHouse", who.path("guarded").asBoolean(false)));
            // A principal's "guidance" (docs/kiwi/family-f7-plano.md §3.4): how to talk with her, from
            // the access policy as it is now — never written to her profile; in a group too.
            if (who != null && !who.path("guidance").asText("").isBlank()) s.put("guidance", who.path("guidance").asText());
            return s;
        }
    }

    /** One goal as status lists it: its Pasta, switch, whether it is active, next cycle, unsummarized entries. */
    static Map<String, Object> goalInfo(String pasta) throws Exception {
        String g = read(file("goal", pasta));
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("exists", true);
        e.put("pasta", pasta);
        e.put("active", "ativo".equals(statusLine(g)));
        e.put("status", statusLine(g));
        var next = nextCycle(g);
        if (next != null) e.put("nextCycle", next.toString());   // absent or invalid: no field
        e.put("unsummarized", unsummarized(pasta));
        return e;
    }

    static List<Map<String, Object>> goalsInfo(List<String> goals) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String p : goals) list.add(goalInfo(p));
        return list;
    }

    static Map<String, Object> load(JsonNode in) throws Exception {
        String scope = scope(in);
        if (scope.equals("user") && principal() != null && userFile() == null)   // a group, or nobody: no profile to read
            throw new IllegalStateException("no profile here: " + (principal().path("shared").asBoolean(false)
                    ? "a shared conversation (a group) shows nobody's profile" : "this conversation belongs to nobody Kiwi knows"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scope", scope);
        if (in.path("template").asBoolean(false)) {           // the template itself, e.g. to review new rules
            r.put("template", true);
            r.put("content", template(scope));
            return r;
        }
        synchronized (LOCK) {
            if (scope.equals("journal")) {
                Path f = file("journal");
                String pasta = slug(in.path("pasta").asText(""));
                List<String> all = new ArrayList<>();
                if (Files.exists(f))
                    for (String e : entries(read(f))) if (pasta.isEmpty() || pasta.equals(parse(e).goal())) all.add(e);
                int limit = Math.max(1, in.path("limit").asInt(journalTail));
                r.put("exists", Files.exists(f));
                r.put("totalEntries", all.size());
                r.put("content", String.join("\n", all.subList(Math.max(0, all.size() - limit), all.size())));
                if (!Files.exists(f)) { r.put("template", true); r.put("content", template(scope)); }
                return r;
            }
            String about = in.path("about").asText("");
            if (scope.equals("lessons") && !about.isBlank()) {   // only the lessons about this task
                Path f = file("lessons");
                r.put("content", relevantLessons(Files.exists(f) ? read(f) : "", about, searchK));
                return r;
            }
            Path f = file(scope);
            if (scope.equals("goal") || scope.equals("summary")) {
                String pasta = resolve(in, null);
                if (pasta != null) r.put("pasta", pasta);
                f = pasta == null ? null : file(scope, pasta);
            }
            if (f == null || !Files.exists(f)) {
                r.put("exists", false);
                r.put("template", true);
                r.put("content", template(scope));
                r.put("version", NEW_VERSION);
                return r;
            }
            r.put("exists", true);
            r.put("content", read(f));
            r.put("version", version(f));
            return r;
        }
    }

    /**
     * How many times a counted lesson was saved and when last, kept at the end of its line:
     * " (×N, AAAA-MM-DD)". Lines written before the date was kept (" (×N)", or nothing: once) are read too.
     */
    static final java.util.regex.Pattern SEEN = java.util.regex.Pattern.compile("\\s*\\(×(\\d+)(?:,\\s*(\\d{4}-\\d{2}-\\d{2}))?\\)\\s*$");
    static volatile java.util.function.Supplier<java.time.LocalDate> today = java.time.LocalDate::now;

    /**
     * A counted lesson: its theme (before ':') names it. Saved again, its line is replaced by the
     * newest and its count goes up; recurring is true once, when the count reaches the configured
     * lessonsRecurringAfter. Called under LOCK.
     */
    static Map<String, Object> counted(Path f, String current, String line) throws Exception {
        line = SEEN.matcher(line).replaceFirst("");          // a line copied from a briefing keeps no count
        String theme = theme(line);
        if (theme.isEmpty()) throw new IllegalArgumentException("a counted lesson needs a theme: \"<theme>: …\"");
        List<String> lines = new ArrayList<>(List.of(current.stripTrailing().split("\n", -1)));
        int seen = 1;
        int at = -1;
        String lastSeen = "";
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i).strip();
            if (l.startsWith("- ") && theme(SEEN.matcher(l).replaceFirst("")).equals(theme)) {
                var m = SEEN.matcher(l);
                boolean counted = m.find();
                seen = (counted ? Integer.parseInt(m.group(1)) : 1) + 1;
                if (counted && m.group(2) != null) lastSeen = m.group(2);
                at = i;
                break;
            }
        }
        String stored = line + " (×" + seen + ", " + today.get() + ")";
        if (at >= 0) lines.set(at, stored); else lines.add(stored);
        write(f, String.join("\n", lines) + "\n");
        Log.rawInfo("[CONTEXT] counted lesson '" + theme + "' seen " + seen);
        Map<String, Object> r = new java.util.LinkedHashMap<>(Map.of("saved", "lessons", "seen", seen, "recurring", seen == lessonsRecurringAfter));
        if (!lastSeen.isEmpty()) r.put("lastSeen", lastSeen);
        return r;
    }

    /** A lesson line's theme, accents, case and spacing aside: "- Tema X: …" → "tema-x"; none → "". */
    static String theme(String line) {
        String l = line.strip().replaceFirst("^[-*]\\s*", "");
        int colon = l.indexOf(':');
        return colon > 0 ? slug(l.substring(0, colon)) : "";
    }

    static Object save(String caller, JsonNode in) throws Exception {
        String scope = scope(in);
        Set<String> allowed = owners.getOrDefault(scope, Set.of());
        if (!allowed.contains(caller))
            throw new IllegalStateException(scope + " can only be written by " + allowed + ", not by " + caller);
        String text = in.path("content").asText("").strip();
        if (text.isEmpty()) throw new IllegalArgumentException("content is required");

        if (scope.equals("soul")) mayRatify();
        synchronized (LOCK) {
            Files.createDirectories(mindDir);
            Path f = file(scope);
            if (f == null) throw new IllegalStateException(principal() != null && principal().path("shared").asBoolean(false)
                    ? "this is a shared conversation (a group): her profile is changed in private, never here"
                    : "this conversation belongs to nobody Kiwi knows: no profile to save here");
            Files.createDirectories(f.getParent());
            String pasta = null;
            if (scope.equals("goal")) {
                pasta = resolve(in, text);
                // The Pasta is the goal's name: a save never renames a goal or writes over another one.
                String line = slug(pastaLine(text));
                if (!line.isEmpty() && !line.equals(pasta))
                    throw new IllegalArgumentException("this save is for goal '" + pasta + "' but its Pasta line says '" + line
                            + "': to create another goal, pass pasta=" + line + " (the Pasta of a goal never changes)");
                f = file("goal", pasta);
            } else if (scope.equals("summary")) {
                pasta = resolve(in, null);
                if (pasta == null || !Files.exists(file("goal", pasta)))
                    throw new IllegalStateException("a summary belongs to a goal: there is no goal" + (pasta == null ? "" : " '" + pasta + "'"));
                f = file("summary", pasta);
            }
            String now = LocalDateTime.now().format(TS);
            String content = text;
            if (!scope.equals("journal") && !scope.equals("lessons")) {
                // Optimistic concurrency: a whole-file save must carry the version it was based on,
                // so an edit made in between (by the owner, or another turn) is never overwritten.
                String expected = in.path("version").asText("");
                if (!version(f).equals(expected))
                    throw new IllegalStateException(scope + " changed since you loaded it, or no version was given:"
                            + " context_load it again, keep the other changes, and save with the version you get");
            }
            if (scope.equals("goal") && Files.exists(f) && !statusLine(read(f)).equals(statusLine(content))
                    && SWITCH_STATES.contains(statusLine(read(f))))
                throw new IllegalStateException("the goal's Status line is the owner's on/off switch: keep it as \""
                        + statusLine(read(f)) + "\" (only context.goal.status, on the owner's request, changes it)");
            Files.createDirectories(f.getParent());
            switch (scope) {
                case "journal" -> {
                    String kind = in.path("kind").asText("nota").strip().replaceAll("\\s+", "-");
                    if (kind.isEmpty()) kind = "nota";
                    // The goal the entry belongs to: pasta when given, else the only goal (none: untagged).
                    String goal = slug(in.path("pasta").asText(""));
                    List<String> goals = goals();
                    if (goal.isEmpty() && goals.size() == 1) goal = goals.get(0);
                    if (!goal.isEmpty() && !goals.contains(goal))
                        throw new IllegalArgumentException("there is no goal '" + goal + "' (goals: " + goals + ")");
                    // ref (e.g. a workflow id) makes the entry idempotent: one kind+ref is recorded once.
                    String ref = in.path("ref").asText("").strip();
                    if (!ref.isEmpty()) {
                        if (Files.exists(f))
                            for (String e : entries(read(f))) {
                                MemoryIndex.Entry pe = parse(e);
                                if (pe.kind().equals(kind) && pe.content().contains(ref))
                                    return "already recorded: " + kind + " for " + ref;
                            }
                        if (!content.contains(ref)) content = content + " (ref " + ref + ")";
                    }
                    String entry = ENTRY_PREFIX + now + "] " + kind + (goal.isEmpty() ? "" : " @" + goal)
                            + " — " + content.replace("\n", "\n  ");
                    MemoryIndex idx = index();             // synced with the file *before* it changes
                    String current = Files.exists(f) ? read(f) : "# Journal\n";
                    write(f, current.stripTrailing() + "\n" + entry + "\n");
                    idx.add(parse(entry));                 // same lock: file and index move together
                }
                case "lessons" -> {
                    // Append-only, one line per lesson; the same lesson (case and spacing aside) is kept once.
                    String line = "- " + content.replaceFirst("^[-*]\\s*", "").replaceAll("\\s+", " ");
                    String current = Files.exists(f) ? read(f) : template("lessons");
                    if (in.path("counted").asBoolean(false)) return counted(f, current, line);
                    String key = line.toLowerCase(Locale.ROOT);
                    for (String l : current.split("\n"))
                        if (l.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT).equals(key)) return "already recorded";
                    write(f, current.stripTrailing() + "\n" + line + "\n");
                }
                case "summary" -> {
                    if (content.length() > summaryMaxChars)
                        throw new IllegalArgumentException("summary too long (" + content.length() + " chars, max "
                                + summaryMaxChars + "): condense it further");
                    int covers = Files.exists(file("journal")) ? entries(read(file("journal"))).size() : 0;
                    write(f, COVERS_MARK + covers + " entries -->\n" + withoutMarks(content) + "\n");
                }
                case "soul" -> {
                    if (!in.path("ratified").asBoolean(false))
                        throw new IllegalStateException("Soul.md is only saved after the user explicitly ratifies the text (ratified:true)");
                    write(f, RATIFIED_MARK + now + " -->\n" + TEMPLATE_MARK + soulTemplateVersion(template("soul"))
                            + " -->\n" + withoutMarks(content) + "\n");
                }
                default -> write(f, content + "\n");
            }
            Log.rawInfo("[CONTEXT] " + caller + " saved " + scope + (pasta == null ? "" : " " + pasta));
            return scope + " saved" + (pasta == null ? "" : " (" + pasta + ")");
        }
    }

    /**
     * context.goal.status {status: ativo|pausado|concluido, pasta?} — a goal's on/off switch, kept
     * apart from the goal's content: the agent that pursues the goal can write the goal but never
     * flip its own switch (it could re-enable itself). Only "context.statusOwners" (the assistant,
     * acting on what the owner says) may call it.
     */
    static String goalStatus(String caller, JsonNode in) throws Exception {
        if (!statusOwners.contains(caller))
            throw new IllegalStateException("the goal can only be paused or resumed by " + statusOwners + ", not by " + caller);
        String status = in.path("status").asText("").strip().toLowerCase(Locale.ROOT);
        if (!SWITCH_STATES.contains(status)) throw new IllegalArgumentException("status must be one of " + SWITCH_STATES);
        synchronized (LOCK) {
            String pasta = resolve(in, null);
            if (pasta == null || !Files.exists(file("goal", pasta)))
                throw new IllegalStateException("there is no goal" + (pasta == null ? " yet" : " '" + pasta + "'"));
            Path f = file("goal", pasta);
            String goal = read(f);
            var m = STATUS_LINE.matcher(goal);
            String updated = m.find() ? goal.substring(0, m.start()) + "Status: " + status + goal.substring(m.end())
                                      : "Status: " + status + "\n" + goal;
            write(f, updated);
            Log.rawInfo("[CONTEXT] " + caller + " set goal " + pasta + " to " + status);
            return "goal " + pasta + " " + status;
        }
    }

    /**
     * context.goal.archive {pasta?} — closes a concluded goal (Status: concluido, set by the owner's
     * switch): its goal and summary move to mind/arquivo/<date>-<Pasta>/ (as Goal.md and Summary.md).
     * The journal is not archived: it stays one and searchable.
     */
    static Map<String, Object> archive(String caller, JsonNode in) throws Exception {
        if (!owners.getOrDefault("goal", Set.of()).contains(caller))
            throw new IllegalStateException("the goal can only be archived by " + owners.get("goal") + ", not by " + caller);
        synchronized (LOCK) {
            String pasta = resolve(in, null);
            if (pasta == null || !Files.exists(file("goal", pasta)))
                throw new IllegalStateException("there is no goal to archive" + (pasta == null ? "" : " ('" + pasta + "')"));
            if (!statusLine(read(file("goal", pasta))).equals("concluido"))
                throw new IllegalStateException("only a concluded goal is archived (Status: concluido, set by the owner)");
            String base = java.time.LocalDate.now() + "-" + pasta;
            Path dir = here().resolve("arquivo").resolve(base);
            for (int i = 2; Files.exists(dir); i++) dir = here().resolve("arquivo").resolve(base + "-" + i);
            Files.createDirectories(dir);
            List<String> moved = new ArrayList<>();
            for (String scope : List.of("goal", "summary")) {
                Path f = file(scope, pasta);
                if (!Files.exists(f)) continue;
                String name = file(scope).getFileName().toString();
                Files.move(f, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE);
                moved.add(name);
            }
            String where = mindDir.relativize(dir).toString().replace('\\', '/');
            Log.rawInfo("[CONTEXT] " + caller + " archived goal " + pasta + " to " + where);
            return Map.of("archived", where, "files", moved, "pasta", pasta);
        }
    }

    static Map<String, Object> search(JsonNode in) throws Exception {
        String query = in.path("query").asText("").strip();
        String kind  = in.path("kind").asText("").strip();
        String pasta = slug(in.path("pasta").asText(""));
        if (query.isEmpty() && kind.isEmpty() && pasta.isEmpty())
            throw new IllegalArgumentException("query (or kind, or pasta) is required");
        int k = Math.max(1, Math.min(20, in.path("k").asInt(searchK)));
        synchronized (LOCK) {
            List<Map<String, String>> matches = new ArrayList<>();
            for (MemoryIndex.Entry e : index().search(query, k, kind, pasta)) {
                Map<String, String> m = new LinkedHashMap<>(Map.of("ts", e.ts(), "kind", e.kind(), "content", e.content()));
                if (!e.goal().isEmpty()) m.put("pasta", e.goal());
                matches.add(m);
            }
            Path j = file("journal");
            return Map.of("query", query, "matches", matches,
                    "totalEntries", Files.exists(j) ? entries(read(j)).size() : 0);
        }
    }

    // ── Goals (mind/goals/<Pasta>.md, mind/summaries/<Pasta>.md) ──────────────

    /** The Pastas of the current goals, sorted. */
    static List<String> goals() throws Exception {
        Path d = here().resolve("goals");
        if (!Files.isDirectory(d)) return List.of();
        try (var s = Files.list(d)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".md"))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        }
    }

    /**
     * Which goal a goal/summary call is about: pasta when given; else the only goal; with none,
     * a new goal's Pasta line (a goal save — "objetivo" when empty) or none. With several goals
     * and no pasta the call is refused, naming them.
     */
    static String resolve(JsonNode in, String newGoalContent) throws Exception {
        String p = slug(in.path("pasta").asText(""));
        if (!p.isEmpty()) return p;
        List<String> goals = goals();
        if (goals.size() == 1) return goals.get(0);
        if (goals.size() > 1) throw new IllegalArgumentException("there are several goals " + goals + ": pass pasta");
        if (newGoalContent == null) return null;
        String line = slug(pastaLine(newGoalContent));
        return line.isEmpty() ? "objetivo" : line;
    }

    /**
     * Before Phase 14 the goal was mind/Goal.md (and its summary mind/Summary.md): it becomes the
     * first goal, named by its Pasta. A summary left without a goal goes to the archive.
     */
    static void migrate() throws Exception {
        Path old = file("goal"), oldSummary = file("summary");
        if (Files.exists(old)) {
            String p = slug(pastaLine(read(old)));
            if (p.isEmpty()) p = "objetivo";
            if (Files.exists(file("goal", p))) return;            // never overwrite: left for the owner to sort out
            Files.createDirectories(file("goal", p).getParent());
            Files.move(old, file("goal", p), StandardCopyOption.ATOMIC_MOVE);
            if (Files.exists(oldSummary)) {
                Files.createDirectories(file("summary", p).getParent());
                Files.move(oldSummary, file("summary", p), StandardCopyOption.ATOMIC_MOVE);
            }
            Log.rawInfo("[CONTEXT] migrated Goal.md to goals/" + p + ".md");
        } else if (Files.exists(oldSummary)) {
            Path dir = here().resolve("arquivo");
            Files.createDirectories(dir);
            Files.move(oldSummary, dir.resolve("Summary-" + java.time.LocalDate.now() + "-" + System.currentTimeMillis() + ".md"),
                    StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /** A goal's file: goals/<pasta>.md or summaries/<pasta>.md. */
    static Path file(String scope, String pasta) {
        return here().resolve(scope.equals("goal") ? "goals" : "summaries").resolve(pasta + ".md");
    }

    /** The goal's "Pasta:" value ("" when absent). */
    static String pastaLine(String goal) {
        var m = PASTA_LINE.matcher(goal);
        return m.find() ? m.group(1).strip() : "";
    }

    /** A Pasta as a file name: lower case, accents dropped, anything else → "-" ("Viagem Lisboa" → "viagem-lisboa"). */
    static String slug(String s) {
        String n = java.text.Normalizer.normalize(s == null ? "" : s.strip(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        return n.replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }

    /** Words too common to say what a task or a lesson is about. */
    static final Set<String> COMMON = Set.of("para", "como", "com", "sobre", "quando", "isso", "esse", "essa",
            "este", "esta", "pelo", "pela", "mais", "porque", "fazer", "quero", "preciso", "favor", "with", "that",
            "this", "from", "when", "what", "then", "have", "please", "tool", "tools", "agent", "worked", "failed");

    /**
     * The lesson lines ("- <theme>: …") about the task, best first, at most k: a word of the theme
     * is in the task, or two words of the lesson are. Words are compared without accents or case,
     * 4+ letters, one a prefix of the other ("grafico" ~ "graficos").
     */
    static String relevantLessons(String lessons, String about, int k) {
        Set<String> task = words(about);
        record Hit(String line, int score) {}
        List<Hit> hits = new ArrayList<>();
        for (String line : lessons.split("\n")) {
            String l = line.strip();
            if (!l.startsWith("- ")) continue;
            int colon = l.indexOf(':');
            boolean theme = colon > 0 && words(l.substring(2, colon)).stream().anyMatch(w -> matches(w, task));
            int score = (int) words(l).stream().filter(w -> matches(w, task)).count();
            if (theme || score >= 2) hits.add(new Hit(l, score + (theme ? 10 : 0)));
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());   // stable: equal scores keep file order
        return String.join("\n", hits.stream().limit(k).map(Hit::line).toList());
    }

    static boolean matches(String w, Set<String> task) {
        return task.stream().anyMatch(t -> t.startsWith(w) || w.startsWith(t));
    }

    static Set<String> words(String s) {
        Set<String> w = new HashSet<>();
        for (String t : slug(s).split("-")) if (t.length() >= 4 && !COMMON.contains(t)) w.add(t);
        return w;
    }

    /** Entries of the goal newer than its summary (untagged ones count too while it is the only goal). */
    static int unsummarized(String pasta) throws Exception {
        Path j = file("journal");
        if (!Files.exists(j)) return 0;
        List<String> all = entries(read(j));
        if (pasta == null) return all.size();
        boolean only = goals().size() == 1;
        int n = 0;
        for (int i = covered(pasta); i < all.size(); i++) {
            String g = parse(all.get(i)).goal();
            if (g.equals(pasta) || (only && g.isEmpty())) n++;
        }
        return n;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** The index of the current mind/, opened (and synced with Journal.md) on first use. Call under LOCK. */
    static MemoryIndex index() throws Exception {
        MemoryIndex index = indexes.get(here());                           // one index per area: a search never crosses one
        if (index == null) {
            Files.createDirectories(here());
            index = MemoryIndex.open(here().resolve("memory.db"));
            indexes.put(here(), index);
            Path j = file("journal");
            List<MemoryIndex.Entry> all = new ArrayList<>();
            if (Files.exists(j)) for (String raw : entries(read(j))) all.add(parse(raw));
            if (index.sync(all)) Log.rawInfo("[CONTEXT] memory index rebuilt from Journal.md (" + all.size() + " entries)");
        }
        return index;
    }

    /** "- [ts] kind @pasta — text\n  more" → Entry(ts, kind, "text\nmore", pasta); "@pasta" is optional. */
    static MemoryIndex.Entry parse(String raw) {
        var m = ENTRY.matcher(raw);
        if (!m.matches()) return new MemoryIndex.Entry("", "nota", raw);
        return new MemoryIndex.Entry(m.group(1), m.group(2), m.group(4).replace("\n  ", "\n"),
                m.group(3) == null ? "" : m.group(3));
    }

    /** How many journal entries the goal's summary covers (0 without one). */
    static int covered(String pasta) throws Exception {
        Path f = file("summary", pasta);
        if (!Files.exists(f)) return 0;
        String first = read(f).lines().findFirst().orElse("");
        if (!first.startsWith(COVERS_MARK)) return 0;
        return Integer.parseInt(first.substring(COVERS_MARK.length()).split(" ")[0]);
    }

    static String scope(JsonNode in) {
        String scope = in.path("scope").asText("").strip().toLowerCase(Locale.ROOT);
        if (!SCOPES.contains(scope)) throw new IllegalArgumentException("scope must be one of " + SCOPES);
        return scope;
    }

    /** The goal's "Próximo ciclo:" time; null when the line is absent, empty or not a date-time. */
    static java.time.LocalDateTime nextCycle(String goal) {
        var m = NEXT_CYCLE.matcher(goal);
        if (!m.find()) return null;
        String v = m.group(1).strip().replaceFirst(" ", "T");
        try { return java.time.LocalDateTime.parse(v); } catch (Exception e) { return null; }
    }

    /** The soul-template version a text carries; a text without the mark is version 1. */
    static int soulTemplateVersion(String text) {
        var m = TEMPLATE_VERSION.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : 1;
    }

    static Path file(String scope) {
        if (scope.equals("user")) return userFile();
        Path where = scope.equals("soul") || scope.equals("lessons") ? mindDir : here();   // the house's, or the area's
        return where.resolve(Character.toUpperCase(scope.charAt(0)) + scope.substring(1) + ".md");
    }

    static String template(String scope) throws Exception {
        Path t = templatesDir.resolve(Character.toUpperCase(scope.charAt(0)) + scope.substring(1) + ".md");
        return Files.exists(t) ? read(t) : "";
    }

    /** Journal entries: each starts with "- [" at the start of a line; continuation lines are indented. */
    static List<String> entries(String journal) {
        List<String> list = new ArrayList<>();
        StringBuilder cur = null;
        for (String line : journal.split("\n", -1)) {
            if (line.startsWith(ENTRY_PREFIX)) {
                if (cur != null) list.add(cur.toString());
                cur = new StringBuilder(line);
            } else if (cur != null && line.startsWith("  ")) {
                cur.append("\n").append(line);
            }
        }
        if (cur != null) list.add(cur.toString());
        return list;
    }

    static String withoutMarks(String soul) {
        return soul.lines().filter(l -> !l.startsWith(RATIFIED_MARK) && !l.startsWith(COVERS_MARK)
                                        && !l.startsWith("<!-- draft") && !l.startsWith(TEMPLATE_MARK))
                   .reduce((a, b) -> a + "\n" + b).orElse("").strip();
    }

    static String read(Path f) throws Exception { return Files.readString(f); }

    static final String NEW_VERSION = "new";

    /** Short content hash of a file; "new" when it does not exist yet. */
    static String version(Path f) throws Exception {
        if (!Files.exists(f)) return NEW_VERSION;
        byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f));
        return java.util.HexFormat.of().formatHex(h, 0, 6);
    }

    /** The value of the goal's "Status:" line, lower-cased ("" when there is none). */
    static String statusLine(String goal) {
        var m = STATUS_LINE.matcher(goal);
        return m.find() ? m.group(1).strip().toLowerCase(Locale.ROOT) : "";
    }

    /** Write via a temp file + atomic move, so a reader never sees half a file. */
    static void write(Path f, String text) throws Exception {
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, text);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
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
