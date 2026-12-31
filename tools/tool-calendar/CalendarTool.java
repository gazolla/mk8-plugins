///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.xerial:sqlite-jdbc:3.46.1.3
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * CalendarTool — local SQLite calendar for Kiwi (holidays, events, recurrences, free slots, ICS import).
 *
 * Capabilities:
 *   - local.calendar.add        (single event or idempotent batch)
 *   - local.calendar.list       (date range query with recurrence expansion and conflict detection)
 *   - local.calendar.update     (edit existing event in caller's area)
 *   - local.calendar.delete     (delete by id or by source/year in caller's area)
 *   - local.calendar.free       (find free time windows respecting timed events and holidays)
 *   - local.calendar.import_ics (import VEVENT entries from a workspace .ics file)
 *
 * Areas: respects the kernel's "principal" stamp (home + shared spaces like "familia").
 * Without a stamp, everything lives in the default "owner" area.
 */
public class CalendarTool {

    static final String DEFAULT_AREA = "owner";
    static final Set<String> RECURRENCES = Set.of("none", "daily", "weekly", "monthly", "yearly");
    static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    static volatile PluginConfig cfg;
    static volatile Path dbPathOverride; // for unit tests

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            "capability.local.calendar.add", CalendarTool::add,
            "capability.local.calendar.list", CalendarTool::list,
            "capability.local.calendar.update", CalendarTool::update,
            "capability.local.calendar.delete", CalendarTool::delete,
            "capability.local.calendar.free", CalendarTool::free,
            "capability.local.calendar.import_ics", CalendarTool::importIcs
    );

    public static void main(String[] args) throws Exception {
        cfg = PluginConfig.load("plugin.json");
        Path db = resolveDbPath();
        initDb(db);
        System.out.println("[TOOL-CALENDAR] Starting. DB: " + db);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, CalendarTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        cfg = ToolKit.ensureConfig(cfg);
        ToolKit.dispatch(json, out, cfg, ROUTES);
    }

    // ── Config & DB ───────────────────────────────────────────────────────────

    static Path resolveDbPath() {
        if (dbPathOverride != null) return dbPathOverride;
        String configured = ToolKit.cfgStr(ToolKit.ensureConfig(cfg), "dbPath", "MK8_CALENDAR_DB", "");
        if (!configured.isBlank()) {
            Path p = Path.of(configured);
            return p.isAbsolute() ? p.normalize() : Workspace.PROJECT_ROOT.resolve(p).normalize();
        }
        return Workspace.PROJECT_ROOT.resolve("data").resolve("calendar.db").normalize();
    }

    static int maxBatchSize() {
        int v = ToolKit.cfgInt(ToolKit.ensureConfig(cfg), "maxBatchSize", 500, 1, 5000);
        if (v <= 0) throw new IllegalStateException("config.maxBatchSize must be > 0");
        return v;
    }

    static int maxRangeDays() {
        int v = ToolKit.cfgInt(ToolKit.ensureConfig(cfg), "maxRangeDays", 730, 1, 3660);
        if (v <= 0) throw new IllegalStateException("config.maxRangeDays must be > 0");
        return v;
    }

    static String defaultWorkStart() { return ToolKit.cfgStr(ToolKit.ensureConfig(cfg), "defaultWorkStart", null, "08:00"); }
    static String defaultWorkEnd()   { return ToolKit.cfgStr(ToolKit.ensureConfig(cfg), "defaultWorkEnd", null, "18:00"); }

    static Connection openDb() throws Exception {
        Path db = resolveDbPath();
        initDb(db);
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout = 5000");
        }
        return conn;
    }

    static synchronized void initDb(Path db) throws Exception {
        if (db.getParent() != null) Files.createDirectories(db.getParent());
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA busy_timeout = 5000");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS events (
                        id TEXT PRIMARY KEY,
                        area TEXT NOT NULL,
                        title TEXT NOT NULL,
                        event_date TEXT NOT NULL,
                        start_time TEXT,
                        end_time TEXT,
                        all_day INTEGER NOT NULL DEFAULT 1,
                        category TEXT NOT NULL DEFAULT 'event',
                        recurrence TEXT NOT NULL DEFAULT 'none',
                        recurrence_until TEXT,
                        location TEXT NOT NULL DEFAULT '',
                        notes TEXT NOT NULL DEFAULT '',
                        source TEXT NOT NULL DEFAULT '',
                        created_by TEXT NOT NULL DEFAULT '',
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE UNIQUE INDEX IF NOT EXISTS idx_events_dedup
                    ON events(area, event_date, COALESCE(start_time, ''), lower(title))""");
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_events_area_date
                    ON events(area, event_date)""");
        }
    }

    // ── Area / Principal scoping ──────────────────────────────────────────────

    record AreaScope(String defaultArea, Set<String> allowedAreas, String actor) {
        String resolveWriteArea(String requested) {
            String target = (requested == null || requested.isBlank()) ? defaultArea : requested.strip().toLowerCase(Locale.ROOT);
            if (allowedAreas != null && !allowedAreas.contains(target)) {
                throw new SecurityException("area not allowed: " + target);
            }
            return target;
        }

        List<String> resolveReadAreas(String requested) {
            if (requested != null && !requested.isBlank()) {
                return List.of(resolveWriteArea(requested));
            }
            return allowedAreas == null ? List.of(defaultArea) : new ArrayList<>(allowedAreas);
        }

        void requireCanAccess(String eventArea) {
            if (allowedAreas != null && !allowedAreas.contains(eventArea)) {
                throw new SecurityException("event belongs to an area you cannot access");
            }
        }
    }

    static AreaScope scope(KernelEvent ev) {
        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        JsonNode principal = Workspace.principal(payload);
        if (principal == null) {
            return new AreaScope(DEFAULT_AREA, null, ev == null ? "owner" : ev.source());
        }
        String home = principal.path("home").asText("").strip().toLowerCase(Locale.ROOT);
        if (home.isEmpty()) {
            throw new SecurityException("calendar access denied: unknown principal");
        }
        Set<String> allowed = new LinkedHashSet<>();
        allowed.add(home);
        for (JsonNode a : principal.path("areas")) {
            String n = a.asText("").strip().toLowerCase(Locale.ROOT);
            if (!n.isEmpty()) allowed.add(n);
        }
        String actor = principal.path("id").asText(home);
        return new AreaScope(home, Set.copyOf(allowed), actor);
    }

    // ── Validation helpers ────────────────────────────────────────────────────

    static LocalDate reqDate(JsonNode in, String field) {
        String raw = ToolKit.reqStr(in, field);
        try { return LocalDate.parse(raw); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException(field + " must be YYYY-MM-DD: " + raw); }
    }

    static LocalDate optDate(JsonNode in, String field) {
        String raw = ToolKit.optStr(in, field, "");
        if (raw.isEmpty()) return null;
        try { return LocalDate.parse(raw); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException(field + " must be YYYY-MM-DD: " + raw); }
    }

    static LocalTime optTime(JsonNode in, String field) {
        String raw = ToolKit.optStr(in, field, "");
        if (raw.isEmpty()) return null;
        try { return LocalTime.parse(raw, TIME_FMT); }
        catch (DateTimeParseException e) {
            try { return LocalTime.parse(raw); }
            catch (DateTimeParseException e2) { throw new IllegalArgumentException(field + " must be HH:mm: " + raw); }
        }
    }

    static String normalizeRecurrence(String raw) {
        String r = (raw == null || raw.isBlank()) ? "none" : raw.strip().toLowerCase(Locale.ROOT);
        if (!RECURRENCES.contains(r)) throw new IllegalArgumentException("recurrence must be one of " + RECURRENCES);
        return r;
    }

    record EventInput(String area, String title, LocalDate date, LocalTime start, LocalTime end,
                      boolean allDay, String category, String recurrence, LocalDate recurrenceUntil,
                      String location, String notes, String source) {}

    static EventInput parseEvent(JsonNode in, AreaScope sc, String defaultSource, String defaultAreaOverride) {
        String title = ToolKit.reqStr(in, "title");
        LocalDate date = reqDate(in, "date");
        LocalTime start = optTime(in, "startTime");
        LocalTime end = optTime(in, "endTime");
        boolean allDay = in.hasNonNull("allDay") ? ToolKit.optBool(in, "allDay", start == null) : (start == null);
        if (allDay) {
            start = null;
            end = null;
        } else {
            if (start == null) throw new IllegalArgumentException("startTime is required when allDay is false");
            if (end != null && !end.isAfter(start)) {
                throw new IllegalArgumentException("endTime must be after startTime (" + start + " .. " + end + ")");
            }
        }
        String category = ToolKit.optStr(in, "category", "event").toLowerCase(Locale.ROOT);
        String recurrence = normalizeRecurrence(ToolKit.optStr(in, "recurrence", "none"));
        LocalDate until = optDate(in, "recurrenceUntil");
        if (until != null && until.isBefore(date)) {
            throw new IllegalArgumentException("recurrenceUntil cannot be before date");
        }
        String areaReq = ToolKit.optStr(in, "area", defaultAreaOverride == null ? "" : defaultAreaOverride);
        String area = sc.resolveWriteArea(areaReq);
        String location = ToolKit.optStr(in, "location", "");
        String notes = ToolKit.optStr(in, "notes", "");
        String source = ToolKit.optStr(in, "source", defaultSource == null ? "" : defaultSource);
        return new EventInput(area, title, date, start, end, allDay, category, recurrence, until, location, notes, source);
    }

    // ── Capability: local.calendar.add ────────────────────────────────────────

    static Object add(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        String defaultSource = ToolKit.optStr(in, "source", "");
        String defaultArea = ToolKit.optStr(in, "area", "");
        List<EventInput> batch = new ArrayList<>();
        if (in.has("events") && in.get("events").isArray()) {
            JsonNode arr = in.get("events");
            int limit = maxBatchSize();
            if (arr.isEmpty()) throw new IllegalArgumentException("events array must not be empty");
            if (arr.size() > limit) throw new IllegalArgumentException("events batch exceeds limit of " + limit);
            for (JsonNode item : arr) batch.add(parseEvent(item, sc, defaultSource, defaultArea));
        } else {
            batch.add(parseEvent(in, sc, defaultSource, defaultArea));
        }
        return insertBatch(batch, sc.actor());
    }

    static ObjectNode insertBatch(List<EventInput> batch, String actor) throws Exception {
        String now = Instant.now().toString();
        ArrayNode added = KernelEvent.MAPPER.createArrayNode();
        ArrayNode skipped = KernelEvent.MAPPER.createArrayNode();
        try (Connection conn = openDb()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT OR IGNORE INTO events
                    (id, area, title, event_date, start_time, end_time, all_day, category, recurrence,
                     recurrence_until, location, notes, source, created_by, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
                for (EventInput e : batch) {
                    String id = UUID.randomUUID().toString().substring(0, 8);
                    ps.setString(1, id);
                    ps.setString(2, e.area());
                    ps.setString(3, e.title());
                    ps.setString(4, e.date().toString());
                    if (e.start() != null) ps.setString(5, e.start().format(TIME_FMT)); else ps.setNull(5, Types.VARCHAR);
                    if (e.end() != null) ps.setString(6, e.end().format(TIME_FMT)); else ps.setNull(6, Types.VARCHAR);
                    ps.setInt(7, e.allDay() ? 1 : 0);
                    ps.setString(8, e.category());
                    ps.setString(9, e.recurrence());
                    if (e.recurrenceUntil() != null) ps.setString(10, e.recurrenceUntil().toString()); else ps.setNull(10, Types.VARCHAR);
                    ps.setString(11, e.location());
                    ps.setString(12, e.notes());
                    ps.setString(13, e.source());
                    ps.setString(14, actor);
                    ps.setString(15, now);
                    ps.setString(16, now);
                    int n = ps.executeUpdate();
                    ObjectNode summary = KernelEvent.MAPPER.createObjectNode();
                    summary.put("id", id);
                    summary.put("area", e.area());
                    summary.put("date", e.date().toString());
                    summary.put("title", e.title());
                    summary.put("category", e.category());
                    if (n > 0) added.add(summary);
                    else skipped.add(summary);
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("addedCount", added.size());
        res.put("skippedCount", skipped.size());
        res.set("added", added);
        res.set("skipped", skipped);
        return res;
    }

    // ── Capability: local.calendar.list ───────────────────────────────────────

    record StoredEvent(String id, String area, String title, LocalDate date, LocalTime start, LocalTime end,
                       boolean allDay, String category, String recurrence, LocalDate recurrenceUntil,
                       String location, String notes, String source) {}

    record Occurrence(String id, String area, String title, LocalDate date, LocalTime start, LocalTime end,
                      boolean allDay, String category, String recurrence, String location, String notes, String source) {}

    static Object list(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = reqDate(in, "from");
        LocalDate to = reqDate(in, "to");
        if (to.isBefore(from)) throw new IllegalArgumentException("to cannot be before from");
        long span = ChronoUnit.DAYS.between(from, to);
        if (span > maxRangeDays()) throw new IllegalArgumentException("date range exceeds limit of " + maxRangeDays() + " days");
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
        String category = ToolKit.optStr(in, "category", "").toLowerCase(Locale.ROOT);
        String query = ToolKit.optStr(in, "query", "").toLowerCase(Locale.ROOT);

        List<Occurrence> occurrences = queryOccurrences(areas, from, to, category, query);
        ArrayNode items = KernelEvent.MAPPER.createArrayNode();
        for (Occurrence o : occurrences) items.add(toJson(o));

        ArrayNode conflicts = detectConflicts(occurrences);
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("from", from.toString());
        res.put("to", to.toString());
        res.put("count", occurrences.size());
        res.set("events", items);
        res.set("conflicts", conflicts);
        return res;
    }

    static List<Occurrence> queryOccurrences(List<String> areas, LocalDate from, LocalDate to,
                                             String category, String query) throws Exception {
        List<StoredEvent> raw = new ArrayList<>();
        String placeholders = String.join(",", Collections.nCopies(areas.size(), "?"));
        String sql = "SELECT id, area, title, event_date, start_time, end_time, all_day, category, "
                + "recurrence, recurrence_until, location, notes, source FROM events "
                + "WHERE area IN (" + placeholders + ") "
                + "AND ((recurrence = 'none' AND event_date >= ? AND event_date <= ?) "
                + "  OR (recurrence <> 'none' AND event_date <= ? AND (recurrence_until IS NULL OR recurrence_until >= ?)))";
        if (!category.isEmpty()) sql += " AND lower(category) = ?";

        try (Connection conn = openDb();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            for (String a : areas) ps.setString(idx++, a);
            ps.setString(idx++, from.toString());
            ps.setString(idx++, to.toString());
            ps.setString(idx++, to.toString());
            ps.setString(idx++, from.toString());
            if (!category.isEmpty()) ps.setString(idx++, category);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    raw.add(fromRow(rs));
                }
            }
        }

        List<Occurrence> out = new ArrayList<>();
        for (StoredEvent e : raw) {
            if (!query.isEmpty()
                    && !e.title().toLowerCase(Locale.ROOT).contains(query)
                    && !e.notes().toLowerCase(Locale.ROOT).contains(query)
                    && !e.location().toLowerCase(Locale.ROOT).contains(query)) {
                continue;
            }
            for (LocalDate d : expandDates(e, from, to)) {
                out.add(new Occurrence(e.id(), e.area(), e.title(), d, e.start(), e.end(),
                        e.allDay(), e.category(), e.recurrence(), e.location(), e.notes(), e.source()));
            }
        }
        out.sort(Comparator.comparing(Occurrence::date)
                .thenComparing(Occurrence::allDay, Comparator.reverseOrder())
                .thenComparing(o -> o.start() == null ? LocalTime.MIN : o.start())
                .thenComparing(Occurrence::title, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    static List<LocalDate> expandDates(StoredEvent e, LocalDate from, LocalDate to) {
        if ("none".equals(e.recurrence())) {
            return (!e.date().isBefore(from) && !e.date().isAfter(to)) ? List.of(e.date()) : List.of();
        }
        LocalDate end = e.recurrenceUntil() != null && e.recurrenceUntil().isBefore(to) ? e.recurrenceUntil() : to;
        if (end.isBefore(from) || e.date().isAfter(end)) return List.of();
        List<LocalDate> dates = new ArrayList<>();
        LocalDate cur = e.date();
        int step = 0;
        while (!cur.isAfter(end) && step < 4000) {
            if (!cur.isBefore(from)) dates.add(cur);
            step++;
            cur = switch (e.recurrence()) {
                case "daily"   -> e.date().plusDays(step);
                case "weekly"  -> e.date().plusWeeks(step);
                case "monthly" -> e.date().plusMonths(step);
                case "yearly"  -> e.date().plusYears(step);
                default -> end.plusDays(1);
            };
        }
        return dates;
    }

    static ArrayNode detectConflicts(List<Occurrence> occurrences) {
        ArrayNode conflicts = KernelEvent.MAPPER.createArrayNode();
        Map<LocalDate, List<Occurrence>> byDay = new LinkedHashMap<>();
        for (Occurrence o : occurrences) {
            if (!o.allDay() && o.start() != null) {
                byDay.computeIfAbsent(o.date(), k -> new ArrayList<>()).add(o);
            }
        }
        for (var entry : byDay.entrySet()) {
            List<Occurrence> timed = entry.getValue();
            for (int i = 0; i < timed.size(); i++) {
                Occurrence a = timed.get(i);
                LocalTime aEnd = a.end() != null ? a.end() : a.start().plusMinutes(30);
                for (int j = i + 1; j < timed.size(); j++) {
                    Occurrence b = timed.get(j);
                    LocalTime bEnd = b.end() != null ? b.end() : b.start().plusMinutes(30);
                    if (a.start().isBefore(bEnd) && b.start().isBefore(aEnd)) {
                        ObjectNode c = KernelEvent.MAPPER.createObjectNode();
                        c.put("date", entry.getKey().toString());
                        c.put("firstId", a.id());
                        c.put("firstTitle", a.title());
                        c.put("secondId", b.id());
                        c.put("secondTitle", b.title());
                        conflicts.add(c);
                    }
                }
            }
        }
        return conflicts;
    }

    // ── Capability: local.calendar.update ─────────────────────────────────────

    static Object update(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        String id = ToolKit.reqStr(in, "id");
        try (Connection conn = openDb()) {
            StoredEvent existing = loadById(conn, id);
            if (existing == null) throw new IllegalArgumentException("event not found: " + id);
            sc.requireCanAccess(existing.area());

            String title = in.hasNonNull("title") ? ToolKit.reqStr(in, "title") : existing.title();
            LocalDate date = in.hasNonNull("date") ? reqDate(in, "date") : existing.date();
            LocalTime start = in.has("startTime") ? optTime(in, "startTime") : existing.start();
            LocalTime end = in.has("endTime") ? optTime(in, "endTime") : existing.end();
            boolean allDay = in.hasNonNull("allDay") ? ToolKit.optBool(in, "allDay", start == null)
                    : (in.has("startTime") ? start == null : existing.allDay());
            if (allDay) {
                start = null;
                end = null;
            } else {
                if (start == null) throw new IllegalArgumentException("startTime is required when allDay is false");
                if (end != null && !end.isAfter(start)) throw new IllegalArgumentException("endTime must be after startTime");
            }
            String category = in.hasNonNull("category") ? ToolKit.optStr(in, "category", existing.category()).toLowerCase(Locale.ROOT) : existing.category();
            String recurrence = in.hasNonNull("recurrence") ? normalizeRecurrence(in.get("recurrence").asText("")) : existing.recurrence();
            LocalDate until = in.has("recurrenceUntil") ? optDate(in, "recurrenceUntil") : existing.recurrenceUntil();
            if (until != null && until.isBefore(date)) throw new IllegalArgumentException("recurrenceUntil cannot be before date");
            String location = in.has("location") ? ToolKit.optStr(in, "location", "") : existing.location();
            String notes = in.has("notes") ? ToolKit.optStr(in, "notes", "") : existing.notes();
            String source = in.has("source") ? ToolKit.optStr(in, "source", "") : existing.source();

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE events SET title=?, event_date=?, start_time=?, end_time=?, all_day=?,
                    category=?, recurrence=?, recurrence_until=?, location=?, notes=?, source=?, updated_at=?
                    WHERE id=?""")) {
                ps.setString(1, title);
                ps.setString(2, date.toString());
                if (start != null) ps.setString(3, start.format(TIME_FMT)); else ps.setNull(3, Types.VARCHAR);
                if (end != null) ps.setString(4, end.format(TIME_FMT)); else ps.setNull(4, Types.VARCHAR);
                ps.setInt(5, allDay ? 1 : 0);
                ps.setString(6, category);
                ps.setString(7, recurrence);
                if (until != null) ps.setString(8, until.toString()); else ps.setNull(8, Types.VARCHAR);
                ps.setString(9, location);
                ps.setString(10, notes);
                ps.setString(11, source);
                ps.setString(12, Instant.now().toString());
                ps.setString(13, id);
                ps.executeUpdate();
            }
            ObjectNode res = KernelEvent.MAPPER.createObjectNode();
            res.put("updated", true);
            res.put("id", id);
            res.put("area", existing.area());
            res.put("date", date.toString());
            res.put("title", title);
            return res;
        }
    }

    // ── Capability: local.calendar.delete ─────────────────────────────────────

    static Object delete(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        String id = ToolKit.optStr(in, "id", "");
        String source = ToolKit.optStr(in, "source", "");
        if (id.isEmpty() && source.isEmpty()) {
            throw new IllegalArgumentException("either id or source is required to delete");
        }
        try (Connection conn = openDb()) {
            if (!id.isEmpty()) {
                StoredEvent existing = loadById(conn, id);
                if (existing == null) throw new IllegalArgumentException("event not found: " + id);
                sc.requireCanAccess(existing.area());
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM events WHERE id = ?")) {
                    ps.setString(1, id);
                    int n = ps.executeUpdate();
                    return Map.of("deletedCount", n, "id", id);
                }
            }
            List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
            String year = ToolKit.optStr(in, "year", "");
            if (!year.isEmpty() && !year.matches("\\d{4}")) throw new IllegalArgumentException("year must be YYYY");
            String placeholders = String.join(",", Collections.nCopies(areas.size(), "?"));
            String sql = "DELETE FROM events WHERE source = ? AND area IN (" + placeholders + ")"
                    + (year.isEmpty() ? "" : " AND event_date LIKE ?");
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int idx = 1;
                ps.setString(idx++, source);
                for (String a : areas) ps.setString(idx++, a);
                if (!year.isEmpty()) ps.setString(idx++, year + "-%");
                int n = ps.executeUpdate();
                return Map.of("deletedCount", n, "source", source);
            }
        }
    }

    // ── Capability: local.calendar.free ───────────────────────────────────────

    static Object free(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = reqDate(in, "from");
        LocalDate to = reqDate(in, "to");
        if (to.isBefore(from)) throw new IllegalArgumentException("to cannot be before from");
        if (ChronoUnit.DAYS.between(from, to) > 62) {
            throw new IllegalArgumentException("free-slot search range cannot exceed 62 days");
        }
        LocalTime workStart = LocalTime.parse(ToolKit.optStr(in, "workStart", defaultWorkStart()), TIME_FMT);
        LocalTime workEnd = LocalTime.parse(ToolKit.optStr(in, "workEnd", defaultWorkEnd()), TIME_FMT);
        if (!workEnd.isAfter(workStart)) throw new IllegalArgumentException("workEnd must be after workStart");
        int minMinutes = ToolKit.optInt(in, "minMinutes", 30, 5, 720);
        boolean skipHolidays = ToolKit.optBool(in, "skipHolidays", true);
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));

        List<Occurrence> all = queryOccurrences(areas, from, to, "", "");
        Map<LocalDate, List<Occurrence>> byDay = new HashMap<>();
        for (Occurrence o : all) byDay.computeIfAbsent(o.date(), k -> new ArrayList<>()).add(o);

        ArrayNode days = KernelEvent.MAPPER.createArrayNode();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            List<Occurrence> dayEvents = byDay.getOrDefault(d, List.of());
            List<String> holidayTitles = dayEvents.stream()
                    .filter(o -> "holiday".equals(o.category()))
                    .map(Occurrence::title).toList();
            ObjectNode dayNode = KernelEvent.MAPPER.createObjectNode();
            dayNode.put("date", d.toString());
            if (skipHolidays && !holidayTitles.isEmpty()) {
                dayNode.put("holiday", true);
                ArrayNode hArr = dayNode.putArray("holidays");
                holidayTitles.forEach(hArr::add);
                dayNode.putArray("slots");
                days.add(dayNode);
                continue;
            }
            List<LocalTime[]> busy = new ArrayList<>();
            for (Occurrence o : dayEvents) {
                if (o.allDay() || o.start() == null) continue;
                LocalTime s = o.start().isBefore(workStart) ? workStart : o.start();
                LocalTime e = o.end() != null ? o.end() : o.start().plusMinutes(30);
                if (e.isAfter(workEnd)) e = workEnd;
                if (e.isAfter(s)) busy.add(new LocalTime[]{s, e});
            }
            busy.sort(Comparator.comparing(a -> a[0]));
            ArrayNode slots = dayNode.putArray("slots");
            LocalTime cursor = workStart;
            for (LocalTime[] b : busy) {
                if (b[0].isAfter(cursor) && ChronoUnit.MINUTES.between(cursor, b[0]) >= minMinutes) {
                    slots.add(slotJson(cursor, b[0]));
                }
                if (b[1].isAfter(cursor)) cursor = b[1];
            }
            if (workEnd.isAfter(cursor) && ChronoUnit.MINUTES.between(cursor, workEnd) >= minMinutes) {
                slots.add(slotJson(cursor, workEnd));
            }
            days.add(dayNode);
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("from", from.toString());
        res.put("to", to.toString());
        res.set("days", days);
        return res;
    }

    static ObjectNode slotJson(LocalTime start, LocalTime end) {
        ObjectNode n = KernelEvent.MAPPER.createObjectNode();
        n.put("start", start.format(TIME_FMT));
        n.put("end", end.format(TIME_FMT));
        n.put("minutes", ChronoUnit.MINUTES.between(start, end));
        return n;
    }

    // ── Capability: local.calendar.import_ics ─────────────────────────────────

    static Object importIcs(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        String rawPath = ToolKit.reqStr(in, "file");
        if (!rawPath.toLowerCase(Locale.ROOT).endsWith(".ics")) {
            throw new IllegalArgumentException("file must be a .ics path: " + rawPath);
        }
        Path resolved = Workspace.resolve(ToolKit.CURRENT_PAYLOAD.get(), rawPath);
        if (!Files.isRegularFile(resolved)) {
            throw new IllegalArgumentException("ICS file not found in workspace: " + rawPath);
        }
        String area = sc.resolveWriteArea(ToolKit.optStr(in, "area", ""));
        String defaultCategory = ToolKit.optStr(in, "category", "event").toLowerCase(Locale.ROOT);
        String source = ToolKit.optStr(in, "source", resolved.getFileName().toString());
        String content = Files.readString(resolved, StandardCharsets.UTF_8);
        List<EventInput> parsed = parseIcs(content, area, defaultCategory, source);
        if (parsed.isEmpty()) throw new IllegalArgumentException("no VEVENT entries found in " + rawPath);
        if (parsed.size() > maxBatchSize()) {
            throw new IllegalArgumentException("ICS contains " + parsed.size() + " events (limit " + maxBatchSize() + ")");
        }
        ObjectNode res = insertBatch(parsed, sc.actor());
        res.put("file", rawPath);
        res.put("source", source);
        return res;
    }

    static List<EventInput> parseIcs(String content, String area, String defaultCategory, String source) {
        // RFC 5545 line unfolding: CRLF/LF followed by space or tab
        String unfolded = content.replace("\r\n ", "").replace("\r\n\t", "")
                .replace("\n ", "").replace("\n\t", "");
        List<EventInput> events = new ArrayList<>();
        boolean inEvent = false;
        String summary = "", dtStart = "", dtEnd = "", location = "", desc = "", rrule = "", cat = "";
        for (String line : unfolded.split("\\r?\\n")) {
            String t = line.strip();
            if ("BEGIN:VEVENT".equalsIgnoreCase(t)) {
                inEvent = true;
                summary = dtStart = dtEnd = location = desc = rrule = cat = "";
            } else if ("END:VEVENT".equalsIgnoreCase(t) && inEvent) {
                inEvent = false;
                if (!summary.isBlank() && !dtStart.isBlank()) {
                    EventInput e = buildFromIcs(area, summary, dtStart, dtEnd, location, desc, rrule,
                            cat.isBlank() ? defaultCategory : cat.toLowerCase(Locale.ROOT), source);
                    if (e != null) events.add(e);
                }
            } else if (inEvent) {
                int colon = t.indexOf(':');
                if (colon <= 0) continue;
                String key = t.substring(0, colon).toUpperCase(Locale.ROOT);
                String baseKey = key.contains(";") ? key.substring(0, key.indexOf(';')) : key;
                String val = t.substring(colon + 1).replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";").strip();
                switch (baseKey) {
                    case "SUMMARY"     -> summary = val;
                    case "DTSTART"     -> dtStart = val;
                    case "DTEND"       -> dtEnd = val;
                    case "LOCATION"    -> location = val;
                    case "DESCRIPTION" -> desc = val;
                    case "RRULE"       -> rrule = val;
                    case "CATEGORIES"  -> cat = val.split(",")[0].strip();
                }
            }
        }
        return events;
    }

    static EventInput buildFromIcs(String area, String summary, String dtStart, String dtEnd,
                                   String location, String desc, String rrule, String category, String source) {
        LocalDate date;
        LocalTime start = null, end = null;
        boolean allDay = true;
        if (dtStart.matches("\\d{8}")) {
            date = LocalDate.parse(dtStart, DateTimeFormatter.BASIC_ISO_DATE);
        } else if (dtStart.matches("\\d{8}T\\d{6}Z?")) {
            date = LocalDate.parse(dtStart.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE);
            start = LocalTime.of(Integer.parseInt(dtStart.substring(9, 11)), Integer.parseInt(dtStart.substring(11, 13)));
            allDay = false;
            if (dtEnd.matches("\\d{8}T\\d{6}Z?")) {
                LocalTime e = LocalTime.of(Integer.parseInt(dtEnd.substring(9, 11)), Integer.parseInt(dtEnd.substring(11, 13)));
                if (e.isAfter(start)) end = e;
            }
        } else {
            return null;
        }
        String recurrence = "none";
        LocalDate until = null;
        if (!rrule.isBlank()) {
            for (String part : rrule.split(";")) {
                String[] kv = part.split("=", 2);
                if (kv.length != 2) continue;
                if ("FREQ".equalsIgnoreCase(kv[0]) && RECURRENCES.contains(kv[1].toLowerCase(Locale.ROOT))) {
                    recurrence = kv[1].toLowerCase(Locale.ROOT);
                } else if ("UNTIL".equalsIgnoreCase(kv[0]) && kv[1].length() >= 8) {
                    try { until = LocalDate.parse(kv[1].substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE); } catch (Exception ignored) {}
                }
            }
        }
        return new EventInput(area, summary, date, start, end, allDay, category, recurrence, until, location, desc, source);
    }

    // ── SQL / JSON mapping ────────────────────────────────────────────────────

    static StoredEvent loadById(Connection conn, String id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, area, title, event_date, start_time, end_time, all_day, category,
                       recurrence, recurrence_until, location, notes, source
                FROM events WHERE id = ?""")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? fromRow(rs) : null;
            }
        }
    }

    static StoredEvent fromRow(ResultSet rs) throws SQLException {
        String st = rs.getString("start_time");
        String et = rs.getString("end_time");
        String until = rs.getString("recurrence_until");
        return new StoredEvent(
                rs.getString("id"),
                rs.getString("area"),
                rs.getString("title"),
                LocalDate.parse(rs.getString("event_date")),
                st == null || st.isBlank() ? null : LocalTime.parse(st, TIME_FMT),
                et == null || et.isBlank() ? null : LocalTime.parse(et, TIME_FMT),
                rs.getInt("all_day") != 0,
                rs.getString("category"),
                rs.getString("recurrence"),
                until == null || until.isBlank() ? null : LocalDate.parse(until),
                rs.getString("location"),
                rs.getString("notes"),
                rs.getString("source"));
    }

    static ObjectNode toJson(Occurrence o) {
        ObjectNode n = KernelEvent.MAPPER.createObjectNode();
        n.put("id", o.id());
        n.put("area", o.area());
        n.put("title", o.title());
        n.put("date", o.date().toString());
        n.put("allDay", o.allDay());
        if (o.start() != null) n.put("startTime", o.start().format(TIME_FMT));
        if (o.end() != null) n.put("endTime", o.end().format(TIME_FMT));
        n.put("category", o.category());
        n.put("recurrence", o.recurrence());
        if (!o.location().isEmpty()) n.put("location", o.location());
        if (!o.notes().isEmpty()) n.put("notes", o.notes());
        if (!o.source().isEmpty()) n.put("source", o.source());
        return n;
    }
}
