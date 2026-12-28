// Shared source of the workflow plugin — included via //SOURCES. Knows JSON, a DAG and the catalog's
// schemas; no kernel, no store, no capability by name.

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PlanReader — from what a model wrote to a DAG the engine may run, before anything starts.
 *
 *   RUN      the plan, with what was corrected on the way ({@code repairs}; empty: exactly as given)
 *   SUGGEST  a corrected plan its author must confirm: it reaches the outside world, or the
 *            correction may not be what was meant
 *   REFUSED  every problem found, each with its task and field, for the author to correct at once
 *
 * Broken JSON: every correction of ONE character is tried, and the contract is the judge. It is
 * taken only when all the corrections that make a valid plan make the SAME plan; a cut plan, two
 * slips, or two possible plans are never guessed. Without a catalog nothing can be proved: broken
 * JSON is refused and capabilities and inputs are not checked.
 *
 * The contract: the known fields; unique ids; dependencies that exist, without a cycle; a task that
 * uses {{T1.output.x}} depends on T1; policies with known values; capabilities and input fields of
 * the catalog. Only what has one reading is corrected; nothing the author wrote is thrown away in silence.
 */
final class PlanReader {

    enum Status { RUN, SUGGEST, REFUSED }

    record Result(Status status, ObjectNode dag, List<String> repairs, List<String> problems) {}

    /** {@code form}: same plan, other writing. {@code fixes}: the plan changed. {@code unused}: fields nobody reads. */
    private record Check(ObjectNode dag, List<String> form, List<String> fixes, List<String> unused, List<String> problems) {
        List<String> all() {
            List<String> l = new ArrayList<>(form);
            l.addAll(fixes);
            l.addAll(unused);
            return l;
        }
    }

    static final Pattern BINDING = Pattern.compile("\\{\\{\\s*([\\w-]+)\\.output\\.([\\w-]+)\\s*}}");

    private static final long REPAIR_MS      = 2_000;     // a repair not finished by then proves nothing
    private static final int  REPAIR_CHARS   = 60_000;
    private static final int  NEAR           = 4;         // letters apart, for "is it X?"
    private static final List<String> FIELDS = List.of("id", "capability", "input", "dependsOn", "onFailure", "onDependencyFailure");
    private static final List<String> ACTIONS = List.of("fail", "retryTask", "skipTask");
    private static final List<String> ON_DEPENDENCY = List.of("fail", "skip", "skipWithNull");
    private static final Set<String>  LABELS = Set.of("name", "title", "label", "description", "comment", "note");  // tell nothing to do

    // A line break inside a text and a comma before a bracket have one reading.
    private static final JsonMapper M = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS, JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final Map<String, JsonNode> catalog = new LinkedHashMap<>();   // capability → its catalog entry
    private final boolean hasCatalog;

    /** {@code catalog}: the kernel's system.capability.list, or null when it cannot be asked. */
    PlanReader(JsonNode catalog) {
        hasCatalog = catalog != null;
        if (hasCatalog) catalog.forEach(c -> this.catalog.put(c.path("capability").asText(), c));
    }

    /** Reads {@code given}: the DAG as an object, or as text (also text inside text). */
    Result read(JsonNode given) {
        List<String> repairs = new ArrayList<>();
        JsonNode n = given;
        for (int depth = 0; n.isTextual() && depth < 3; depth++) {
            String text = n.asText();
            try { n = M.readTree(text); continue; } catch (JsonProcessingException e) { /* below */ }
            String inner = unwrap(text);
            if (inner == null) return refused("the text has no JSON object, or more than one: send only the plan");
            try {
                n = M.readTree(inner);
                repairs.add("text around the JSON left out");
            } catch (JsonProcessingException e) {
                return repair(inner, e, repairs);
            }
        }
        Check c = check(n);
        repairs.addAll(c.all());
        if (!c.problems.isEmpty()) return new Result(Status.REFUSED, null, repairs, c.problems);
        if (external(c.dag) && !(c.fixes.isEmpty() && c.unused.isEmpty()))
            return new Result(Status.SUGGEST, withoutUnused(c.dag), repairs, List.of());
        return new Result(Status.RUN, c.dag, repairs, List.of());
    }

    private static Result refused(String problem) { return new Result(Status.REFUSED, null, List.of(), List.of(problem)); }

    // ── Writing: what surrounds the JSON, and one wrong character ─────────────

    /** The JSON between fences or sentences; null when nothing starts one, or when a second one follows. */
    private static String unwrap(String s) {
        String start = s.strip();
        if (!start.startsWith("{") && !start.startsWith("[")) {
            Matcher fence = Pattern.compile("(?s)```\\w*\\s*(.*?)\\s*```").matcher(s);
            List<String> blocks = fence.results().map(r -> r.group(1)).toList();
            if (blocks.size() > 1) return null;
            if (blocks.size() == 1) s = blocks.getFirst();
        }
        int a = s.indexOf('{'), list = s.indexOf('[');
        if (list >= 0 && (a < 0 || list < a) && s.substring(list + 1).stripLeading().startsWith("{")) a = list;
        if (a < 0) return null;
        String t = s.substring(a).strip();
        try (JsonParser p = M.createParser(t)) {
            p.nextToken();
            p.skipChildren();
            if (p.currentToken() == null) return t;
            int end = (int) p.currentLocation().getCharOffset();
            String rest = t.substring(end);
            if (rest.contains("{\"") || rest.contains("[{")) return null;
            return rest.strip().matches("[}\\]\",]+") ? t : t.substring(0, end);   // leftover signs are a slip, not words
        } catch (Exception e) {
            return t.endsWith("```") ? t.substring(0, t.length() - 3).strip() : t;
        }
    }

    /** One character added at {@code at} ({@code sign}), or removed ({@code sign} 0). */
    private record Edit(int at, char sign) {
        String apply(String s) { return s.substring(0, at) + (sign == 0 ? "" : sign) + s.substring(sign == 0 ? at + 1 : at); }
        String told(String s) {
            return (sign == 0 ? "removed " + s.charAt(at) : "added " + sign)
                    + " near «" + s.substring(Math.max(0, at - 25), Math.min(s.length(), at + 15)) + "»";
        }
    }

    private Result repair(String s, JsonProcessingException error, List<String> before) {
        int stop = s.length();                                       // what reads well before the error reads the same in every candidate
        if (error.getLocation() != null && !(error instanceof JsonEOFException))
            stop = (int) Math.min(s.length(), Math.max(0, error.getLocation().getCharOffset()) + 1);
        String where = where(s, stop);
        Matcher twice = Pattern.compile("Duplicate field '([^']*)'").matcher(String.valueOf(error.getOriginalMessage()));
        if (twice.find()) return refused("the same object has the field \"" + twice.group(1) + "\" twice; " + where.replaceFirst(": often a quote.*$", ""));
        if (!hasCatalog || s.length() > REPAIR_CHARS) return refused(where);

        long limit = System.nanoTime() + REPAIR_MS * 1_000_000;
        Map<ObjectNode, Edit> found = new LinkedHashMap<>();
        Map<ObjectNode, Check> checks = new HashMap<>();
        for (Edit e : edits(s, stop).reversed()) {
            if (System.nanoTime() > limit) return refused(where);    // not every candidate was seen: nothing is proved
            String t = e.apply(s);
            if (!parses(t)) continue;
            try {
                Check c = check(M.readTree(t));
                if (!c.problems.isEmpty()) continue;
                found.putIfAbsent(c.dag, e);
                checks.putIfAbsent(c.dag, c);
            } catch (JsonProcessingException x) { /* not a candidate */ }
        }
        if (found.isEmpty()) return refused(where);
        if (found.size() > 1) return refused(where + " (" + found.size() + " corrections are possible)");
        ObjectNode dag = found.keySet().iterator().next();
        Edit e = found.get(dag);
        List<String> repairs = new ArrayList<>(before);
        repairs.add(e.told(s));
        repairs.addAll(checks.get(dag).all());
        boolean confirm = external(dag) || (e.sign == '\\' && oddQuotes(e.apply(s), e.at));
        return new Result(confirm ? Status.SUGGEST : Status.RUN, confirm ? withoutUnused(dag) : dag, repairs, List.of());
    }

    /** Every one-character correction up to {@code stop}. Inside a text signs are only added: its content is the author's. */
    private static List<Edit> edits(String s, int stop) {
        List<Edit> all = new ArrayList<>();
        boolean text = false, escaped = false;
        for (int i = 0; i <= stop; i++) {
            char ch = i < s.length() ? s.charAt(i) : 0;
            if ((ch == '"' || ch == '\\') && !escaped) all.add(new Edit(i, '\\'));
            if (ch == '"' && ((i > 0 && s.charAt(i - 1) == '"') || (i + 1 < s.length() && s.charAt(i + 1) == '"')))
                all.add(new Edit(i, (char) 0));                      // of two quotes together, one may be too many
            if (!escaped) all.add(new Edit(i, '"'));                 // after a backslash it would be a new character of the text
            if (!text) {
                for (char sign : ",:{}[]".toCharArray()) all.add(new Edit(i, sign));
                if (ch != 0 && ",:{}[]".indexOf(ch) >= 0) all.add(new Edit(i, (char) 0));
            }
            if (!text) text = ch == '"';
            else if (escaped) escaped = false;
            else if (ch == '\\') escaped = true;
            else if (ch == '"') text = false;
        }
        return all;
    }

    private static boolean parses(String t) {
        try (JsonParser p = M.createParser(t)) {
            while (p.nextToken() != null) { /* reads it all */ }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Quotes inside a text come in pairs: an odd count says the quote may be the slip, not its missing backslash. */
    private static boolean oddQuotes(String t, int at) {
        try (JsonParser p = M.createParser(t)) {
            String text = "";
            while (p.nextToken() != null && p.currentTokenLocation().getCharOffset() <= at) text = p.getText();
            return text.chars().filter(c -> c == '"').count() % 2 == 1;
        } catch (Exception e) {
            return true;
        }
    }

    /** "the JSON breaks at task 2 (T2), field input.code, near «…»: …" */
    private static String where(String s, int pos) {
        String path = "", id = "", idAt = "";
        try (JsonParser p = M.createParser(s)) {
            while (p.nextToken() != null) {
                path = p.getParsingContext().pathAsPointer().toString();
                if (p.currentToken() == JsonToken.VALUE_STRING && path.matches("/tasks/\\d+/id")) { id = p.getText(); idAt = path; }
            }
        } catch (Exception e) { /* path is where it stopped */ }
        Matcher m = Pattern.compile("/tasks/(\\d+)(?:/(.*))?").matcher(path);
        String at = "the start of the plan";
        if (m.matches()) at = "task " + (Integer.parseInt(m.group(1)) + 1)
                + (idAt.startsWith("/tasks/" + m.group(1) + "/") ? " (" + id + ")" : "")
                + (m.group(2) == null ? "" : ", field " + m.group(2).replace('/', '.'));
        return "the JSON breaks at " + at + ", near «" + s.substring(Math.max(0, pos - 40), Math.min(s.length(), pos + 10)) + "»"
                + (pos >= s.length() ? ": it ends before it is closed" : ": often a quote that belongs to a text, without its backslash");
    }

    // ── Contract ──────────────────────────────────────────────────────────────

    private Check check(JsonNode n) {
        List<String> form = new ArrayList<>(), fixes = new ArrayList<>(), unused = new ArrayList<>(), bad = new ArrayList<>();
        if (n.isObject() && n.size() == 1 && n.has("dag")) {
            n = n.get("dag");
            if (n.isTextual()) try { n = M.readTree(n.asText()); } catch (JsonProcessingException e) { /* no tasks: said below */ }
        }
        if (n.isArray()) {
            n = M.createObjectNode().set("tasks", n);
            form.add("the list of tasks put in \"tasks\"");
        } else if (n.isObject() && !n.has("tasks") && n.has("capability")) {
            n = M.createObjectNode().set("tasks", M.createArrayNode().add(n));
            form.add("the single task put in \"tasks\"");
        }
        if (!n.isObject() || !n.path("tasks").isArray() || n.path("tasks").isEmpty())
            return new Check(null, form, fixes, unused, List.of("the DAG must contain a non-empty 'tasks' array"));

        ObjectNode dag = n.deepCopy();
        List<ObjectNode> tasks = new ArrayList<>();
        int k = 0;
        for (JsonNode t : dag.path("tasks")) {
            k++;
            if (!t.isObject()) bad.add("task " + k + " is not an object");
            else if (tasks.contains(t)) fixes.add("task " + k + ", an exact copy of another, left out");
            else tasks.add((ObjectNode) t);
        }
        Set<String> ids = ids(tasks, form, fixes, bad);              // everything else refers to them
        for (ObjectNode t : tasks) {
            String id = t.path("id").asText();
            unknownFields(t, id, ids, fixes, unused, bad);
            if (hasCatalog) capability(t, id, fixes, bad);
            input(t, id, form, fixes, bad);
            dependencies(t, id, ids, form, fixes, bad);
            policies(t, id, form, fixes, bad);
        }
        if (tasks.size() != dag.path("tasks").size()) {
            ArrayNode kept = M.createArrayNode();
            tasks.forEach(kept::add);
            dag.set("tasks", kept);
        }
        if (bad.isEmpty()) cycle(tasks, ids).ifPresent(bad::add);
        return new Check(dag, form, fixes, unused, bad);
    }

    private static Set<String> ids(List<ObjectNode> tasks, List<String> form, List<String> fixes, List<String> bad) {
        Set<String> ids = new LinkedHashSet<>();
        int k = 0;
        for (ObjectNode t : tasks) {
            k++;
            for (String f : names(t)) {
                String known = FIELDS.contains(f) ? null : field(f, t);
                if (known == null) continue;
                t.set(known, t.remove(f));
                fixes.add(t.path("id").asText("task " + k) + ": \"" + f + "\" read as \"" + known + "\"");
            }
            if (t.path("id").isNumber()) t.put("id", t.get("id").asText());
            String id = t.path("id").asText("");
            if (!id.isBlank() && !ids.add(id)) bad.add("two different tasks have the id " + id);
        }
        k = 0;
        for (ObjectNode t : tasks) {
            k++;
            if (!t.path("id").asText("").isBlank()) continue;
            List<String> strange = names(t).stream().filter(f -> !FIELDS.contains(f) && !LABELS.contains(f)).toList();
            if (!strange.isEmpty()) bad.add("task " + k + " has no \"id\", and has unknown fields: " + String.join(", ", strange));
            int free = k;
            while (ids.contains("T" + free)) free++;
            ids.add("T" + free);
            t.put("id", "T" + free);
            form.add("task " + k + " had no id: T" + free);
        }
        return ids;
    }

    /** A field the engine does not read: a dependency under another name, a mere label, or a problem. */
    private static void unknownFields(ObjectNode t, String id, Set<String> ids, List<String> fixes, List<String> unused, List<String> bad) {
        for (String f : names(t)) {
            if (FIELDS.contains(f)) continue;
            JsonNode v = t.get(f);
            boolean namesTasks = namesTasks(v, ids);
            if (namesTasks && !t.has("dependsOn") && !LABELS.contains(f)) {
                t.set("dependsOn", t.remove(f));
                fixes.add(id + ": \"" + f + "\" names other tasks: read as \"dependsOn\"");
            } else if (v.isContainerNode() || (namesTasks && !LABELS.contains(f))) {
                bad.add(id + ": unknown field \"" + f + "\" (known: " + String.join(", ", FIELDS) + ")");
            } else if (!LABELS.contains(f)) {
                unused.add(id + ": \"" + f + "\" is not a field of a task: it has no effect");
            }
        }
    }

    private void capability(ObjectNode t, String id, List<String> fixes, List<String> bad) {
        String c = t.path("capability").asText("");
        if (catalog.containsKey(c)) return;
        if (c.isBlank()) { bad.add(id + ": no \"capability\""); return; }
        List<String> same = catalog.keySet().stream().filter(x -> plain(x).equals(plain(c))).toList();
        if (same.size() == 1) {
            t.put("capability", same.getFirst());
            fixes.add(id + ": " + c + " read as " + same.getFirst());
            return;
        }
        String near = catalog.keySet().stream().min(Comparator.comparingInt(x -> distance(plain(x), plain(c)))).orElse("");
        bad.add(id + ": no provider for " + c + (distance(plain(near), plain(c)) <= NEAR ? ": the name in the catalog is probably " + near
                : " (not in the catalog: it does not exist or its creation has not finished)"));
    }

    private void input(ObjectNode t, String id, List<String> form, List<String> fixes, List<String> bad) {
        if (t.path("capability").asText("").isBlank() && !hasCatalog) bad.add(id + ": no \"capability\"");
        JsonNode in = t.path("input");
        if (in.isTextual()) try {
            JsonNode x = M.readTree(in.asText());
            if (x.isObject()) {
                t.set("input", in = x);
                form.add(id + ": input read as an object");
            }
        } catch (JsonProcessingException e) { /* said below */ }
        if (in.isNull()) t.remove("input");
        else if (!in.isMissingNode() && !in.isObject()) { bad.add(id + ": input must be an object"); return; }

        JsonNode entry = catalog.getOrDefault(t.path("capability").asText(), M.nullNode()), schema = entry.path("inputSchema");
        boolean agent = entry.path("type").asText().equals("agent");  // its model reads every field it is given, declared or not
        JsonNode props = schema.path("properties");
        if (props.isEmpty()) return;                                 // says nothing about its fields
        String takes = "; it takes " + String.join(", ", names(props));
        if (in instanceof ObjectNode o && !schema.path("additionalProperties").asBoolean(false)) for (String f : names(o)) {
            if (props.has(f)) continue;
            List<String> same = names(props).stream().filter(x -> plain(x).equals(plain(f)) && !o.has(x)).toList();
            if (same.size() == 1) {
                o.set(same.getFirst(), o.remove(f));
                fixes.add(id + ": input " + f + " read as " + same.getFirst());
            } else if (!agent) bad.add(id + ": " + t.path("capability").asText() + " has no field \"" + f + "\"" + takes);
        }
        for (JsonNode r : schema.path("required"))
            if (!in.has(r.asText())) bad.add(id + ": " + t.path("capability").asText() + " needs \"" + r.asText() + "\"" + takes);
    }

    private static void dependencies(ObjectNode t, String id, Set<String> ids, List<String> form, List<String> fixes, List<String> bad) {
        JsonNode d = t.path("dependsOn");
        Set<String> deps = new LinkedHashSet<>();
        if (d.isTextual() || d.isNumber()) {
            for (String x : ids.contains(d.asText()) ? new String[]{d.asText()} : d.asText().split(",")) if (!x.isBlank()) deps.add(x.strip());
            form.add(id + ": dependsOn put in a list");
        } else if (d.isArray()) d.forEach(x -> deps.add(x.asText()));
        else if (!d.isMissingNode() && !d.isNull()) bad.add(id + ": dependsOn must be a list of task ids");

        for (String x : List.copyOf(deps)) {
            if (ids.contains(x)) continue;
            List<String> same = ids.stream().filter(i -> plain(i).equals(plain(x))).toList();
            if (same.size() == 1) {
                deps.remove(x);
                deps.add(same.getFirst());
                fixes.add(id + ": dependsOn " + x + " read as " + same.getFirst());
            } else bad.add(id + ": depends on unknown task " + x + " (tasks: " + String.join(", ", ids) + ")");
        }
        Matcher m = BINDING.matcher(t.path("input").toString());
        while (m.find()) {
            String used = m.group(1);
            if (used.equals(id)) bad.add(id + ": uses its own output");
            else if (!ids.contains(used)) bad.add(id + ": uses {{" + used + ".output…}}, which is not a task");
            else if (deps.add(used)) fixes.add(id + ": uses the output of " + used + ": added to dependsOn");
        }
        ArrayNode list = M.createArrayNode();
        deps.forEach(list::add);
        if (d.isNull() || (d.isMissingNode() && deps.isEmpty())) t.remove("dependsOn");
        if (!deps.isEmpty() || d.isArray()) t.set("dependsOn", list);
    }

    private static void policies(ObjectNode t, String id, List<String> form, List<String> fixes, List<String> bad) {
        JsonNode f = t.path("onFailure");
        if (f.isNull()) t.remove("onFailure");
        else if (f.isTextual()) {
            f = M.createObjectNode().put("action", f.asText());
            t.set("onFailure", f);
            form.add(id + ": onFailure put in {\"action\"}");
        }
        if (f instanceof ObjectNode o) {
            option(o, "action", id + ": onFailure", ACTIONS, fixes, bad);
            JsonNode max = o.path("maxAttempts");
            if (max.isTextual() && max.asText().matches("\\d{1,3}")) {
                o.put("maxAttempts", Integer.parseInt(max.asText()));
                form.add(id + ": maxAttempts read as a number");
            }
            max = o.path("maxAttempts");
            if (!max.isMissingNode() && (!max.isInt() || max.asInt() < 1)) bad.add(id + ": maxAttempts must be 1 or more");
        } else if (!f.isMissingNode() && !f.isNull()) bad.add(id + ": onFailure must be {\"action\": …}");

        if (t.path("onDependencyFailure").isNull()) t.remove("onDependencyFailure");
        else if (t.has("onDependencyFailure")) option(t, "onDependencyFailure", id + ": onDependencyFailure", ON_DEPENDENCY, fixes, bad);
    }

    /** The value of {@code field} as one of {@code known}: the same letters, or their beginning ("retry"). */
    private static void option(ObjectNode o, String field, String what, List<String> known, List<String> fixes, List<String> bad) {
        String v = o.path(field).asText(""), p = plain(v);
        if (known.contains(v)) return;
        List<String> same = known.stream().filter(x -> plain(x).equals(p)).toList();
        if (same.isEmpty() && p.length() >= 4) same = known.stream().filter(x -> plain(x).startsWith(p)).toList();
        if (same.size() != 1) { bad.add(what + " \"" + v + "\" is not one of " + String.join(", ", known)); return; }
        o.put(field, same.getFirst());
        fixes.add(what + " read as " + same.getFirst());
    }

    private static Optional<String> cycle(List<ObjectNode> tasks, Set<String> ids) {
        Set<String> left = new LinkedHashSet<>(ids);
        boolean moved = true;
        while (moved) {
            moved = false;
            for (ObjectNode t : tasks) {
                boolean waits = false;
                for (JsonNode d : t.path("dependsOn")) waits |= left.contains(d.asText());
                if (!waits) moved |= left.remove(t.path("id").asText());
            }
        }
        return left.isEmpty() ? Optional.empty() : Optional.of("cycle detected: these tasks wait for each other: " + String.join(", ", left));
    }

    // ── Small things ──────────────────────────────────────────────────────────

    /** Whether a task's capability is tagged "external" in the catalog (it reaches the outside world). */
    private boolean external(ObjectNode dag) {
        for (JsonNode t : dag.path("tasks"))
            for (JsonNode tag : catalog.getOrDefault(t.path("capability").asText(), M.nullNode()).path("tags"))
                if (tag.asText().equals("external")) return true;
        return false;
    }

    private static ObjectNode withoutUnused(ObjectNode dag) {
        ObjectNode d = dag.deepCopy();
        for (JsonNode t : d.path("tasks"))
            for (String f : names(t)) if (!FIELDS.contains(f) && !LABELS.contains(f)) ((ObjectNode) t).remove(f);
        return d;
    }

    /** The one free field a name clearly means: the same letters, one the start of the other, or two letters apart. */
    private static String field(String f, JsonNode t) {
        if (LABELS.contains(f)) return null;
        String p = plain(f);
        List<String> l = FIELDS.stream().filter(x -> !t.has(x)).filter(x -> {
            String q = plain(x);
            return p.equals(q) || (p.length() >= 5 && (q.startsWith(p) || p.startsWith(q) || distance(p, q) <= 2));
        }).toList();
        return l.size() == 1 ? l.getFirst() : null;
    }

    private static boolean namesTasks(JsonNode v, Set<String> ids) {
        if (v.isTextual()) return ids.contains(v.asText());
        if (!v.isArray() || v.isEmpty()) return false;
        for (JsonNode x : v) if (!ids.contains(x.asText())) return false;
        return true;
    }

    private static List<String> names(JsonNode o) {
        List<String> l = new ArrayList<>();
        o.fieldNames().forEachRemaining(l::add);
        return l;
    }

    private static String plain(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    /** Levenshtein. */
    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int up = row[j];
                row[j] = Math.min(Math.min(up, row[j - 1]) + 1, diagonal + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diagonal = up;
            }
        }
        return row[b.length()];
    }
}
