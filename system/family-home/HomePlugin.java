///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Reach.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * HomePlugin (family-home) — household assets, preventive maintenance, warranties and house facts.
 *
 * Scoped by person/space via Reach.java (generic principal + person.list + owner.notify).
 * Persists atomically in data/family-home.json and runs a fixed-delay tick for advance reminders.
 */
public class HomePlugin {

    static final String SOURCE = "family-home";
    static final Object LOCK = new Object();

    static volatile Path file = Workspace.PROJECT_ROOT.resolve("data").resolve("family-home.json");
    static volatile Supplier<ZonedDateTime> clock = ZonedDateTime::now;
    static volatile String checkHour = "09:00";
    static volatile int tickSeconds = 60;
    static volatile List<Integer> defaultMaintWarnDays = List.of(7, 1, 0);
    static volatile List<Integer> defaultWarrantyWarnDays = List.of(30, 7);
    static volatile int maxItemsPerArea = 500;
    static volatile OutputStream bus;

    static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    static final AtomicBoolean started = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(PluginConfig.load("plugin.json").raw().path("config"));
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, HomePlugin::handle, out -> {
            bus = out;
            if (started.compareAndSet(false, true)) {
                TIMER.scheduleWithFixedDelay(HomePlugin::tickSafe, tickSeconds, tickSeconds, TimeUnit.SECONDS);
            }
        });
    }

    static void configure(JsonNode cfg) {
        if (cfg == null || !cfg.isObject()) return;
        if (cfg.hasNonNull("checkHour")) {
            LocalTime.parse(cfg.path("checkHour").asText());
            checkHour = cfg.path("checkHour").asText();
        }
        if (cfg.hasNonNull("tickSeconds")) {
            int t = cfg.path("tickSeconds").asInt(-1);
            if (t <= 0) throw new IllegalArgumentException("config.tickSeconds must be > 0");
            tickSeconds = t;
        }
        if (cfg.hasNonNull("maxItemsPerArea")) {
            int m = cfg.path("maxItemsPerArea").asInt(-1);
            if (m <= 0) throw new IllegalArgumentException("config.maxItemsPerArea must be > 0");
            maxItemsPerArea = m;
        }
        if (cfg.path("defaultMaintWarnDays").isArray()) defaultMaintWarnDays = parseWarnDays(cfg.path("defaultMaintWarnDays"));
        if (cfg.path("defaultWarrantyWarnDays").isArray()) defaultWarrantyWarnDays = parseWarnDays(cfg.path("defaultWarrantyWarnDays"));
    }

    // ══ Store ════════════════════════════════════════════════════════════════

    static ObjectNode load() throws Exception {
        ObjectNode s = Files.isRegularFile(file)
                ? (ObjectNode) KernelEvent.MAPPER.readTree(Files.readString(file))
                : KernelEvent.MAPPER.createObjectNode();
        for (String a : List.of("maintenance", "warranties", "facts")) if (!s.path(a).isArray()) s.putArray(a);
        if (!s.path("told").isObject()) s.putObject("told");
        return s;
    }

    static void save(ObjectNode s) throws Exception {
        Files.createDirectories(file.getParent());
        Workspace.writeAtomic(file, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s));
    }

    static Set<String> allIds(ObjectNode s) {
        Set<String> ids = new HashSet<>();
        for (String a : List.of("maintenance", "warranties", "facts"))
            s.path(a).forEach(n -> ids.add(n.path("id").asText()));
        return ids;
    }

    static int countInArea(ObjectNode s, String area) {
        int n = 0;
        for (String a : List.of("maintenance", "warranties", "facts"))
            for (JsonNode x : s.path(a)) if (Objects.equals(area, x.path("to").asText(null))) n++;
        return n;
    }

    static void checkCapacity(ObjectNode s, String area) {
        if (countInArea(s, area) >= maxItemsPerArea)
            throw new IllegalStateException("limit reached: at most " + maxItemsPerArea + " items per area");
    }

    static List<Integer> parseWarnDays(JsonNode arr) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode n : arr) {
            int d = n.asInt(-1);
            if (d < 0 || d > 365) throw new IllegalArgumentException("warnDays values must be between 0 and 365");
            if (!out.contains(d)) out.add(d);
        }
        return List.copyOf(out);
    }

    static LocalDate parseDate(String raw, String field) {
        try { return LocalDate.parse(raw.strip()); }
        catch (Exception e) { throw new IllegalArgumentException(field + " must be YYYY-MM-DD"); }
    }

    static String validateDocPath(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String p = raw.strip();
        if (p.length() > 240 || p.contains("..") || p.startsWith("/") || p.startsWith("\\") || p.matches("^[A-Za-z]:.*"))
            throw new IllegalArgumentException("docPath must be a safe workspace-relative path (no '..' or absolute paths)");
        return p;
    }

    static LocalDate advance(LocalDate base, int months, int days) {
        LocalDate d = base;
        if (months > 0) d = d.plusMonths(months);
        if (days > 0) d = d.plusDays(days);
        return d;
    }

    // ══ Dispatch ═════════════════════════════════════════════════════════════

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!ev.type().startsWith("capability.home.")) return;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(ev.payload());
            Object res = dispatch(ev.type(), payload, ev.sessionId());
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", res)),
                    SOURCE, ev.correlationId(), ev.sessionId()), out);
        } catch (Exception e) {
            PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))),
                    SOURCE, ev.correlationId(), ev.sessionId()), out);
        }
    }

    static Object dispatch(String type, JsonNode payload, String session) throws Exception {
        JsonNode in = payload.path("input");
        Reach.Who who = Reach.who(payload);
        synchronized (LOCK) {
            return switch (type) {
                case "capability.home.maint.add"    -> maintAdd(who, session, in);
                case "capability.home.maint.done"   -> maintDone(who, in);
                case "capability.home.warranty.add" -> warrantyAdd(who, session, in);
                case "capability.home.fact.set"     -> factSet(who, session, in);
                case "capability.home.list"         -> list(who, in);
                case "capability.home.remove"       -> remove(who, in);
                default -> throw new IllegalArgumentException("unknown capability " + type);
            };
        }
    }

    static Map<String, Object> maintAdd(Reach.Who who, String session, JsonNode in) throws Exception {
        String what = in.path("what").asText("").strip();
        if (what.isEmpty()) throw new IllegalArgumentException("what is required");
        int months = in.path("everyMonths").asInt(0);
        int days = in.path("everyDays").asInt(0);
        if (months < 0 || days < 0 || (months == 0 && days == 0) || months > 120 || days > 3650)
            throw new IllegalArgumentException("provide everyMonths (1..120) or everyDays (1..3650)");
        LocalDate today = clock.get().toLocalDate();
        LocalDate last = in.hasNonNull("lastDone") && !in.path("lastDone").asText("").isBlank()
                ? parseDate(in.path("lastDone").asText(), "lastDone") : null;
        LocalDate next = in.hasNonNull("nextDue") && !in.path("nextDue").asText("").isBlank()
                ? parseDate(in.path("nextDue").asText(), "nextDue")
                : advance(last != null ? last : today, months, days);
        List<Integer> warn = in.path("warnDays").isArray() ? parseWarnDays(in.path("warnDays")) : defaultMaintWarnDays;
        Reach.Directory dir = Reach.directory(who, session);
        String to = Reach.target(who, dir, in.path("to").asText(""));

        ObjectNode s = load();
        checkCapacity(s, to);
        String id = Reach.newId("m", allIds(s));
        ObjectNode item = ((ArrayNode) s.get("maintenance")).addObject();
        item.put("id", id).put("what", what).put("nextDue", next.toString());
        if (months > 0) item.put("everyMonths", months);
        if (days > 0) item.put("everyDays", days);
        if (last != null) item.put("lastDone", last.toString());
        if (to != null) item.put("to", to);
        if (!in.path("notes").asText("").isBlank()) item.put("notes", in.path("notes").asText().strip());
        ArrayNode wa = item.putArray("warnDays");
        warn.forEach(wa::add);
        item.putArray("history");
        save(s);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id); r.put("what", what); r.put("to", to == null ? "owner" : to); r.put("nextDue", next.toString());
        if (months > 0) r.put("everyMonths", months);
        if (days > 0) r.put("everyDays", days);
        return r;
    }

    static Map<String, Object> maintDone(Reach.Who who, JsonNode in) throws Exception {
        String id = in.path("id").asText("").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("id is required");
        LocalDate doneOn = in.hasNonNull("date") && !in.path("date").asText("").isBlank()
                ? parseDate(in.path("date").asText(), "date") : clock.get().toLocalDate();
        ObjectNode s = load();
        for (JsonNode n : s.path("maintenance")) {
            if (!id.equals(n.path("id").asText())) continue;
            if (!Reach.sees(who, n.path("to").asText(null)))
                throw new IllegalStateException("you cannot update another area's maintenance item");
            ObjectNode m = (ObjectNode) n;
            LocalDate next = advance(doneOn, m.path("everyMonths").asInt(0), m.path("everyDays").asInt(0));
            m.put("lastDone", doneOn.toString());
            m.put("nextDue", next.toString());
            ArrayNode hist = m.path("history").isArray() ? (ArrayNode) m.get("history") : m.putArray("history");
            ObjectNode entry = hist.addObject();
            entry.put("date", doneOn.toString());
            if (!in.path("notes").asText("").isBlank()) entry.put("notes", in.path("notes").asText().strip());
            if (!in.path("cost").asText("").isBlank()) entry.put("cost", in.path("cost").asText().strip());
            save(s);
            return Map.of("id", id, "what", m.path("what").asText(), "doneOn", doneOn.toString(),
                    "nextDue", next.toString(), "historyCount", hist.size());
        }
        throw new IllegalArgumentException("no maintenance item '" + id + "'");
    }

    static Map<String, Object> warrantyAdd(Reach.Who who, String session, JsonNode in) throws Exception {
        String itemName = in.path("item").asText("").strip();
        if (itemName.isEmpty()) throw new IllegalArgumentException("item is required");
        LocalDate expiresOn = parseDate(in.path("expiresOn").asText(""), "expiresOn");
        LocalDate boughtOn = in.hasNonNull("boughtOn") && !in.path("boughtOn").asText("").isBlank()
                ? parseDate(in.path("boughtOn").asText(), "boughtOn") : null;
        if (boughtOn != null && expiresOn.isBefore(boughtOn))
            throw new IllegalArgumentException("expiresOn cannot be before boughtOn");
        String docPath = validateDocPath(in.path("docPath").asText(""));
        List<Integer> warn = in.path("warnDays").isArray() ? parseWarnDays(in.path("warnDays")) : defaultWarrantyWarnDays;
        Reach.Directory dir = Reach.directory(who, session);
        String to = Reach.target(who, dir, in.path("to").asText(""));

        ObjectNode s = load();
        checkCapacity(s, to);
        String id = Reach.newId("w", allIds(s));
        ObjectNode w = ((ArrayNode) s.get("warranties")).addObject();
        w.put("id", id).put("item", itemName).put("expiresOn", expiresOn.toString());
        if (boughtOn != null) w.put("boughtOn", boughtOn.toString());
        if (!in.path("store").asText("").isBlank()) w.put("store", in.path("store").asText().strip());
        if (!in.path("serial").asText("").isBlank()) w.put("serial", in.path("serial").asText().strip());
        if (!docPath.isEmpty()) w.put("docPath", docPath);
        if (to != null) w.put("to", to);
        if (!in.path("notes").asText("").isBlank()) w.put("notes", in.path("notes").asText().strip());
        ArrayNode wa = w.putArray("warnDays");
        warn.forEach(wa::add);
        save(s);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id); r.put("item", itemName); r.put("to", to == null ? "owner" : to); r.put("expiresOn", expiresOn.toString());
        if (!docPath.isEmpty()) r.put("docPath", docPath);
        return r;
    }

    static Map<String, Object> factSet(Reach.Who who, String session, JsonNode in) throws Exception {
        String key = in.path("key").asText("").strip();
        String value = in.path("value").asText("").strip();
        if (key.isEmpty() || value.isEmpty()) throw new IllegalArgumentException("key and value are required");
        String category = in.path("category").asText("general").strip().toLowerCase(Locale.ROOT);
        Reach.Directory dir = Reach.directory(who, session);
        String to = Reach.target(who, dir, in.path("to").asText(""));

        ObjectNode s = load();
        ArrayNode facts = (ArrayNode) s.get("facts");
        String now = clock.get().toLocalDate().toString();
        for (JsonNode n : facts) {
            if (Reach.fold(n.path("key").asText()).equals(Reach.fold(key))
                    && Objects.equals(to, n.path("to").asText(null))) {
                ObjectNode f = (ObjectNode) n;
                f.put("key", key).put("value", value).put("category", category).put("updatedAt", now);
                save(s);
                return Map.of("id", f.path("id").asText(), "key", key, "category", category,
                        "to", to == null ? "owner" : to, "updatedAt", now);
            }
        }
        checkCapacity(s, to);
        String id = Reach.newId("f", allIds(s));
        ObjectNode f = facts.addObject();
        f.put("id", id).put("key", key).put("value", value).put("category", category).put("updatedAt", now);
        if (to != null) f.put("to", to);
        save(s);
        return Map.of("id", id, "key", key, "category", category, "to", to == null ? "owner" : to, "updatedAt", now);
    }

    static Map<String, Object> list(Reach.Who who, JsonNode in) throws Exception {
        String kind = in.path("kind").asText("all").strip().toLowerCase(Locale.ROOT);
        String q = Reach.fold(in.path("query").asText(""));
        int days = in.hasNonNull("days") ? in.path("days").asInt(-1) : -1;
        LocalDate today = clock.get().toLocalDate();
        ObjectNode s = load();

        Map<String, Object> r = new LinkedHashMap<>();
        if (kind.equals("all") || kind.equals("maint")) {
            List<Object> maint = new ArrayList<>();
            for (JsonNode m : s.path("maintenance")) {
                if (!Reach.sees(who, m.path("to").asText(null))) continue;
                if (!q.isEmpty() && !Reach.fold(m.path("what").asText() + " " + m.path("notes").asText()).contains(q)) continue;
                long until = ChronoUnit.DAYS.between(today, LocalDate.parse(m.path("nextDue").asText()));
                if (days >= 0 && until > days) continue;
                ObjectNode copy = m.deepCopy();
                copy.put("daysUntil", until);
                maint.add(copy);
            }
            r.put("maintenance", maint);
        }
        if (kind.equals("all") || kind.equals("warranty")) {
            List<Object> warr = new ArrayList<>();
            for (JsonNode w : s.path("warranties")) {
                if (!Reach.sees(who, w.path("to").asText(null))) continue;
                if (!q.isEmpty() && !Reach.fold(w.path("item").asText() + " " + w.path("store").asText() + " " + w.path("notes").asText()).contains(q)) continue;
                long until = ChronoUnit.DAYS.between(today, LocalDate.parse(w.path("expiresOn").asText()));
                if (days >= 0 && until > days) continue;
                ObjectNode copy = w.deepCopy();
                copy.put("daysUntil", until);
                warr.add(copy);
            }
            r.put("warranties", warr);
        }
        if (kind.equals("all") || kind.equals("fact")) {
            List<Object> facts = new ArrayList<>();
            for (JsonNode f : s.path("facts")) {
                if (!Reach.sees(who, f.path("to").asText(null))) continue;
                if (!q.isEmpty() && !Reach.fold(f.path("key").asText() + " " + f.path("value").asText() + " " + f.path("category").asText()).contains(q)) continue;
                facts.add(f.deepCopy());
            }
            r.put("facts", facts);
        }
        return r;
    }

    static Map<String, Object> remove(Reach.Who who, JsonNode in) throws Exception {
        String id = in.path("id").asText("").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("id is required");
        ObjectNode s = load();
        for (String bucket : List.of("maintenance", "warranties", "facts")) {
            ArrayNode arr = (ArrayNode) s.get(bucket);
            for (int i = 0; i < arr.size(); i++) {
                JsonNode n = arr.get(i);
                if (!id.equals(n.path("id").asText())) continue;
                if (!Reach.sees(who, n.path("to").asText(null)))
                    throw new IllegalStateException("you cannot remove another area's item");
                arr.remove(i);
                save(s);
                return Map.of("removed", id, "kind", bucket);
            }
        }
        throw new IllegalArgumentException("no item '" + id + "'");
    }

    // ══ Reminders tick ═══════════════════════════════════════════════════════

    static void tickSafe() {
        try { tick(bus); } catch (Exception ignored) { }
    }

    static List<Map<String, Object>> tick(OutputStream out) throws Exception {
        List<Map<String, Object>> sent = new ArrayList<>();
        ZonedDateTime now = clock.get();
        if (now.toLocalTime().isBefore(LocalTime.parse(checkHour))) return sent;
        LocalDate today = now.toLocalDate();
        synchronized (LOCK) {
            ObjectNode s = load();
            ObjectNode told = (ObjectNode) s.get("told");
            boolean dirty = false;
            for (JsonNode m : s.path("maintenance")) {
                LocalDate due = LocalDate.parse(m.path("nextDue").asText());
                long diff = ChronoUnit.DAYS.between(today, due);
                for (JsonNode wd : m.path("warnDays")) {
                    if (wd.asLong() != diff) continue;
                    String key = m.path("id").asText() + ":" + due + ":" + diff;
                    if (told.has(key)) continue;
                    String when = diff == 0 ? "hoje" : (diff == 1 ? "amanhã" : "em " + diff + " dias");
                    Map<String, Object> note = new LinkedHashMap<>();
                    if (m.hasNonNull("to")) note.put("to", m.path("to").asText());
                    note.put("icon", "🔧");
                    note.put("text", "Manutenção (" + when + "): " + m.path("what").asText() + " [" + m.path("id").asText() + "]");
                    sent.add(note);
                    if (out != null) PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(note), SOURCE), out);
                    told.put(key, today.toString());
                    dirty = true;
                }
            }
            for (JsonNode w : s.path("warranties")) {
                LocalDate exp = LocalDate.parse(w.path("expiresOn").asText());
                long diff = ChronoUnit.DAYS.between(today, exp);
                for (JsonNode wd : w.path("warnDays")) {
                    if (wd.asLong() != diff) continue;
                    String key = w.path("id").asText() + ":" + exp + ":" + diff;
                    if (told.has(key)) continue;
                    String when = diff == 0 ? "hoje" : (diff == 1 ? "amanhã" : "em " + diff + " dias");
                    Map<String, Object> note = new LinkedHashMap<>();
                    if (w.hasNonNull("to")) note.put("to", w.path("to").asText());
                    note.put("icon", "🛡️");
                    note.put("text", "Garantia vence " + when + ": " + w.path("item").asText() + " (" + exp + ")");
                    sent.add(note);
                    if (out != null) PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(note), SOURCE), out);
                    told.put(key, today.toString());
                    dirty = true;
                }
            }
            if (dirty) save(s);
        }
        return sent;
    }
}
