///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * ListsTool — lists anyone can read: shopping (optionally grouped by aisle/section), pantry,
 * "where is it?", gift ideas, menus.
 *
 * A list is a Markdown file, listas/<name>.md, in the area of whoever asks (no stamp: the
 * workspace): "- [ ] leite — Ana, 15/12" open, "- [x] …" done. Optional "## <Section>" headings
 * group items by aisle or category. "<area>:<name>" is a list of another of her areas (a space).
 * Other lines of the file are kept as they are.
 */
public class ListsTool {

    static final String SOURCE = "tool-lists";
    static final String DIR = "listas";
    static final int SHOWN = 200;                                       // items shown at most per list
    static Supplier<LocalDate> today = LocalDate::now;
    static Path WORKSPACE = Workspace.ROOT, AREAS = Workspace.AREAS_ROOT;  // tests point these elsewhere

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-LISTS] Starting...");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, ListsTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!event.type().startsWith("capability.lists.")) return;
        String type;
        Object result;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            result = run(event.type(), payload);
            type = "capability.result";
        } catch (Exception e) {
            result = null;
            type = "capability.error";
            PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(
                    Map.of("reason", String.valueOf(e.getMessage()))), SOURCE, event.correlationId(), event.sessionId()), out);
            System.out.println("[TOOL-LISTS] ERROR: " + e.getMessage());
            return;
        }
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(
                Map.of("result", result)), SOURCE, event.correlationId(), event.sessionId()), out);
    }

    /** One capability ("lists.add" or its event "capability.lists.add" …) on a payload {input, principal?}. */
    static Object run(String capability, JsonNode payload) throws IOException {
        JsonNode in = payload.path("input");
        String event = capability.startsWith("capability.") ? capability : "capability." + capability;
        return switch (event) {
            case "capability.lists.add"    -> change(payload, in, Op.ADD);
            case "capability.lists.done"   -> change(payload, in, Op.DONE);
            case "capability.lists.remove" -> change(payload, in, Op.REMOVE);
            case "capability.lists.show"   -> in.path("list").asText("").isBlank()
                    ? names(payload) : show(payload, in.path("list").asText(), in.path("grouped").asBoolean(false));
            case "capability.lists.find"   -> find(payload, in.path("query").asText(""));
            default -> throw new IllegalArgumentException("unknown capability " + capability);
        };
    }

    // ── The file of a list ──────────────────────────────────────────────────────

    record Item(String text, boolean done, String rest, String section) {
        Item(String text, boolean done, String rest) { this(text, done, rest, ""); }
        String line() { return "- [" + (done ? "x" : " ") + "] " + text + rest; }
    }

    /** "familia:Compras do mês" → the file of the list in the caller's area, and its name. */
    record Place(Path file, String label) {}

    static Place place(JsonNode payload, String list) {
        Workspace.Where w = Workspace.locate(payload, list == null ? "" : list.strip());
        String name = slug(w.path());
        if (name.isEmpty()) throw new IllegalArgumentException("which list? e.g. compras, despensa, onde-esta");
        JsonNode who = Workspace.principal(payload);
        boolean workspace = who == null || (who.path("primary").asBoolean(false) && w.home());
        Path root = workspace ? WORKSPACE : AREAS.resolve(w.area());
        return new Place(root.resolve(DIR).resolve(name + ".md").normalize(), (w.home() ? "" : w.area() + ":") + name);
    }

    /** A list name as a file name: no accents ("cardápio" is "cardapio"), lower case, spaces as "-", letters and digits only. */
    static String slug(String s) {
        String t = key(s).replaceAll("\\s+", "-").replaceAll("[^\\p{L}\\p{N}-]", "");
        return t.replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
    }

    /** For comparing items and sections: no case, no accents, single spaces. */
    static String key(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ").strip();
    }

    static String cleanSection(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").strip();
        if (s.length() > 60) throw new IllegalArgumentException("section must be at most 60 characters");
        return s;
    }

    static String sectionOf(String line) {
        String l = line.strip();
        return l.startsWith("## ") ? l.substring(3).strip() : null;
    }

    static Item parse(String line) { return parse(line, ""); }

    static Item parse(String line, String section) {
        String l = line.strip();
        if (!(l.startsWith("- [ ] ") || l.startsWith("- [x] ") || l.startsWith("- [X] "))) return null;
        String body = l.substring(6);
        int dash = body.indexOf(" — ");
        return dash < 0 ? new Item(body.strip(), l.charAt(3) != ' ', "", section)
                : new Item(body.substring(0, dash).strip(), l.charAt(3) != ' ', body.substring(dash), section);
    }

    /** Inserts an unsectioned line before the first "## " heading (or at the end if none). */
    static void insertUnsectioned(List<String> lines, String line) {
        int firstSec = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (sectionOf(lines.get(i)) != null) { firstSec = i; break; }
        }
        if (firstSec < 0) { lines.add(line); return; }
        int pos = firstSec;
        while (pos > 0 && lines.get(pos - 1).isBlank()) pos--;
        lines.add(pos, line);
    }

    /** Inserts {@code line} at the end of section {@code section} (creating "## <section>" when absent). */
    static void insertInSection(List<String> lines, String section, String line) {
        String want = key(section);
        int headerAt = -1;
        for (int i = 0; i < lines.size(); i++) {
            String h = sectionOf(lines.get(i));
            if (h != null && key(h).equals(want)) { headerAt = i; break; }
        }
        if (headerAt < 0) {
            if (!lines.isEmpty() && !lines.get(lines.size() - 1).isBlank()) lines.add("");
            lines.add("## " + section);
            lines.add(line);
            return;
        }
        int end = headerAt + 1;
        while (end < lines.size() && sectionOf(lines.get(end)) == null) end++;
        while (end > headerAt + 1 && lines.get(end - 1).isBlank()) end--;
        lines.add(end, line);
    }

    enum Op { ADD, DONE, REMOVE }

    static Map<String, Object> change(JsonNode payload, JsonNode in, Op op) throws IOException {
        Place p = place(payload, in.path("list").asText(""));
        List<String> asked = new ArrayList<>();
        for (JsonNode i : in.path("items")) if (!i.asText("").isBlank()) asked.add(i.asText().strip().replaceAll("\\s+", " "));
        if (asked.isEmpty() && in.path("item").isTextual()) asked.add(in.path("item").asText().strip());
        if (asked.isEmpty()) throw new IllegalArgumentException("no items: give items, e.g. [\"leite\", \"pão\"]");
        JsonNode who = Workspace.principal(payload);
        String by = who == null ? "" : who.path("name").asText(who.path("id").asText(""));
        String note = in.path("note").asText("").strip();
        String section = cleanSection(in.path("section").asText(""));
        List<String> changed = new ArrayList<>(), unchanged = new ArrayList<>();
        synchronized (Workspace.lockOf(p.file())) {
            List<String> lines = Files.exists(p.file()) ? new ArrayList<>(Files.readAllLines(p.file())) : new ArrayList<>();
            if (lines.isEmpty()) { lines.add("# " + p.label()); lines.add(""); }
            for (String a : asked) {
                int at = -1;
                for (int n = 0; n < lines.size(); n++) {
                    Item it = parse(lines.get(n));
                    if (it != null && key(it.text()).equals(key(a))) { at = n; break; }
                }
                Item it = at < 0 ? null : parse(lines.get(at));
                switch (op) {
                    case ADD -> {
                        if (it != null && !it.done()) { unchanged.add(a); continue; }
                        String rest = " — " + (note.isEmpty() ? "" : note + " · ")
                                + (by.isEmpty() ? "" : by + ", ") + today.get().format(DateTimeFormatter.ofPattern("dd/MM"));
                        Item fresh = new Item(a, false, rest, section);
                        if (at < 0) {
                            if (section.isEmpty()) insertUnsectioned(lines, fresh.line());
                            else insertInSection(lines, section, fresh.line());
                        } else if (!section.isEmpty()) {
                            lines.remove(at);
                            insertInSection(lines, section, fresh.line());
                        } else {
                            lines.set(at, fresh.line());   // bought again: open again
                        }
                        changed.add(a);
                    }
                    case DONE -> {
                        if (it == null || it.done()) { unchanged.add(a); continue; }
                        lines.set(at, new Item(it.text(), true, it.rest()).line());
                        changed.add(it.text());
                    }
                    case REMOVE -> {
                        if (it == null) { unchanged.add(a); continue; }
                        lines.remove(at);
                        changed.add(it.text());
                    }
                }
            }
            if (!changed.isEmpty()) Workspace.writeAtomic(p.file(), String.join("\n", lines) + "\n");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("list", p.label());
        r.put(switch (op) { case ADD -> "added"; case DONE -> "done"; case REMOVE -> "removed"; }, changed);
        if (!unchanged.isEmpty()) r.put(switch (op) { case ADD -> "alreadyThere"; default -> "notFound"; }, unchanged);
        if (op == Op.ADD && !section.isEmpty()) r.put("section", section);
        r.put("open", items(p.file()).stream().filter(i -> !i.done()).count());
        return r;
    }

    static List<Item> items(Path file) throws IOException {
        List<Item> l = new ArrayList<>();
        String sec = "";
        if (Files.exists(file)) for (String line : Files.readAllLines(file)) {
            String h = sectionOf(line);
            if (h != null) { sec = h; continue; }
            Item i = parse(line, sec);
            if (i != null) l.add(i);
        }
        return l;
    }

    static Map<String, Object> show(JsonNode payload, String list) throws IOException { return show(payload, list, false); }

    static Map<String, Object> show(JsonNode payload, String list, boolean grouped) throws IOException {
        Place p = place(payload, list);
        if (!Files.exists(p.file())) throw new IllegalArgumentException("there is no list '" + p.label() + "' (lists.show with no list names them)");
        List<Item> all = items(p.file());
        List<String> open = new ArrayList<>(), done = new ArrayList<>();
        Map<String, List<String>> bySection = new LinkedHashMap<>();
        for (Item i : all) {
            String label = i.text() + i.rest();
            if (i.done()) done.add(label);
            else {
                open.add(label);
                if (grouped && open.size() <= SHOWN) {
                    String sec = i.section().isBlank() ? "geral" : i.section();
                    bySection.computeIfAbsent(sec, k -> new ArrayList<>()).add(label);
                }
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("list", p.label());
        r.put("open", open.size() > SHOWN ? open.subList(0, SHOWN) : open);
        if (grouped) r.put("bySection", bySection);
        r.put("done", done.size() > SHOWN / 4 ? done.subList(done.size() - SHOWN / 4, done.size()) : done);
        if (open.size() > SHOWN) r.put("moreOpen", open.size() - SHOWN);
        return r;
    }

    /** The lists of every area the caller has, "<area>:<name>" outside her home. */
    static Map<String, Object> names(JsonNode payload) throws IOException {
        List<Map<String, Object>> l = new ArrayList<>();
        for (String area : areas(payload)) {
            Place base = place(payload, area + "x");
            Path dir = base.file().getParent();
            if (!Files.isDirectory(dir)) continue;
            String prefix = base.label().substring(0, base.label().indexOf(':') + 1);   // "" in her home
            try (var s = Files.list(dir)) {
                for (Path f : s.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                    String n = f.getFileName().toString();
                    l.add(Map.of("list", prefix + n.substring(0, n.length() - 3),
                            "open", items(f).stream().filter(i -> !i.done()).count()));
                }
            }
        }
        return Map.of("lists", l);
    }

    /** "<area>:" for each area the caller may use ("" for her home, or with no stamp). */
    static List<String> areas(JsonNode payload) {
        JsonNode who = Workspace.principal(payload);
        if (who == null) return List.of("");
        Workspace.locate(payload, "");                                     // nobody: refused here
        List<String> l = new ArrayList<>();
        String home = who.path("home").asText("");
        for (JsonNode a : who.path("areas")) l.add(a.asText().equals(home) ? "" : a.asText() + ":");
        return l;
    }

    /** Items of every list of the caller's areas that contain {@code query} ("onde está o passaporte?"). */
    static Map<String, Object> find(JsonNode payload, String query) throws IOException {
        String q = key(query);
        if (q.isEmpty()) throw new IllegalArgumentException("what to look for? e.g. passaporte");
        List<Map<String, Object>> found = new ArrayList<>();
        for (Object o : (List<?>) names(payload).get("lists")) {
            String list = (String) ((Map<?, ?>) o).get("list");
            for (Item i : items(place(payload, list).file()))
                if (key(i.text() + i.rest() + " " + i.section()).contains(q)) {
                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("list", list);
                    if (!i.section().isBlank()) hit.put("section", i.section());
                    hit.put("item", i.text() + i.rest());
                    hit.put("done", i.done());
                    found.add(hit);
                }
        }
        return Map.of("query", query, "found", found);
    }
}
