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
    static final Map<String, DayOfWeek> DAY_CODES = Map.ofEntries(
            Map.entry("MON", DayOfWeek.MONDAY), Map.entry("MO", DayOfWeek.MONDAY), Map.entry("SEG", DayOfWeek.MONDAY),
            Map.entry("TUE", DayOfWeek.TUESDAY), Map.entry("TU", DayOfWeek.TUESDAY), Map.entry("TER", DayOfWeek.TUESDAY),
            Map.entry("WED", DayOfWeek.WEDNESDAY), Map.entry("WE", DayOfWeek.WEDNESDAY), Map.entry("QUA", DayOfWeek.WEDNESDAY),
            Map.entry("THU", DayOfWeek.THURSDAY), Map.entry("TH", DayOfWeek.THURSDAY), Map.entry("QUI", DayOfWeek.THURSDAY),
            Map.entry("FRI", DayOfWeek.FRIDAY), Map.entry("FR", DayOfWeek.FRIDAY), Map.entry("SEX", DayOfWeek.FRIDAY),
            Map.entry("SAT", DayOfWeek.SATURDAY), Map.entry("SA", DayOfWeek.SATURDAY), Map.entry("SAB", DayOfWeek.SATURDAY),
            Map.entry("SUN", DayOfWeek.SUNDAY), Map.entry("SU", DayOfWeek.SUNDAY), Map.entry("DOM", DayOfWeek.SUNDAY)
    );
    static final Map<DayOfWeek, String> DAY_TO_CODE = Map.of(
            DayOfWeek.MONDAY, "MON", DayOfWeek.TUESDAY, "TUE", DayOfWeek.WEDNESDAY, "WED",
            DayOfWeek.THURSDAY, "THU", DayOfWeek.FRIDAY, "FRI", DayOfWeek.SATURDAY, "SAT", DayOfWeek.SUNDAY, "SUN"
    );
    static final Map<DayOfWeek, String> DAY_TO_ICS = Map.of(
            DayOfWeek.MONDAY, "MO", DayOfWeek.TUESDAY, "TU", DayOfWeek.WEDNESDAY, "WE",
            DayOfWeek.THURSDAY, "TH", DayOfWeek.FRIDAY, "FR", DayOfWeek.SATURDAY, "SA", DayOfWeek.SUNDAY, "SU"
    );
    static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    static volatile PluginConfig cfg;
    static volatile Path dbPathOverride; // for unit tests

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.ofEntries(
            Map.entry("capability.local.calendar.add", CalendarTool::add),
            Map.entry("capability.local.calendar.list", CalendarTool::list),
            Map.entry("capability.local.calendar.update", CalendarTool::update),
            Map.entry("capability.local.calendar.delete", CalendarTool::delete),
            Map.entry("capability.local.calendar.free", CalendarTool::free),
            Map.entry("capability.local.calendar.import_ics", CalendarTool::importIcs),
            Map.entry("capability.local.calendar.export_ics", CalendarTool::exportIcs),
            Map.entry("capability.local.calendar.digest", CalendarTool::digest),
            Map.entry("capability.local.calendar.next", CalendarTool::next),
            Map.entry("capability.local.calendar.workdays", CalendarTool::workdays)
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
                        recurrence_interval INTEGER NOT NULL DEFAULT 1,
                        recurrence_days TEXT NOT NULL DEFAULT '',
                        recurrence_until TEXT,
                        location TEXT NOT NULL DEFAULT '',
                        notes TEXT NOT NULL DEFAULT '',
                        source TEXT NOT NULL DEFAULT '',
                        created_by TEXT NOT NULL DEFAULT '',
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )""");
            ensureColumn(conn, "events", "recurrence_interval", "INTEGER NOT NULL DEFAULT 1");
            ensureColumn(conn, "events", "recurrence_days", "TEXT NOT NULL DEFAULT ''");
            st.execute("""
                    CREATE UNIQUE INDEX IF NOT EXISTS idx_events_dedup
                    ON events(area, event_date, COALESCE(start_time, ''), lower(title))""");
            st.execute("""
                    CREATE INDEX IF NOT EXISTS idx_events_area_date
                    ON events(area, event_date)""");
        }
    }

    /** Additive schema migration for existing calendar.db files (backwards-compatible). */
    static void ensureColumn(Connection conn, String table, String col, String ddl) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
        }
        if (!cols.contains(col.toLowerCase(Locale.ROOT))) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + ddl);
            }
        }
    }

    // ── Area / Principal scoping ──────────────────────────────────────────────

    record AreaScope(String defaultArea, Set<String> allowedAreas, String actor) {
        String resolveWriteArea(String requested) {
            String target = (requested == null || requested.isBlank()) ? defaultArea : requested.strip().toLowerCase(Locale.ROOT);
            if (allowedAreas != null && !allowedAreas.contains(target)) {
                throw new SecurityException("area not allowed: " + target
                        + " (allowed: " + String.join(", ", allowedAreas)
                        + " — or omit area to use your home '" + defaultArea + "')");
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

    static String normalizeDaysOfWeek(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "";
        List<String> tokens = new ArrayList<>();
        if (node.isArray()) node.forEach(n -> tokens.add(n.asText("")));
        else for (String s : node.asText("").split(",")) tokens.add(s);
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (String tok : tokens) {
            String k = tok.strip().toUpperCase(Locale.ROOT);
            if (k.isEmpty()) continue;
            DayOfWeek d = DAY_CODES.get(k);
            if (d == null) throw new IllegalArgumentException("invalid day of week: " + tok + " (use MON..SUN)");
            days.add(d);
        }
        return days.stream().map(DAY_TO_CODE::get).reduce((a, b) -> a + "," + b).orElse("");
    }

    static Set<DayOfWeek> parseDaysOfWeek(String stored) {
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        if (stored == null || stored.isBlank()) return days;
        for (String tok : stored.split(",")) {
            DayOfWeek d = DAY_CODES.get(tok.strip().toUpperCase(Locale.ROOT));
            if (d != null) days.add(d);
        }
        return days;
    }

    record EventInput(String area, String title, LocalDate date, LocalTime start, LocalTime end,
                      boolean allDay, String category, String recurrence, int recurrenceInterval,
                      String recurrenceDays, LocalDate recurrenceUntil,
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
        int interval = ToolKit.optInt(in, "interval", 1, 1, 365);
        String daysOfWeek = normalizeDaysOfWeek(in.path("daysOfWeek"));
        if (!daysOfWeek.isEmpty() && "none".equals(recurrence)) recurrence = "weekly";
        LocalDate until = optDate(in, "recurrenceUntil");
        if (until != null && until.isBefore(date)) {
            throw new IllegalArgumentException("recurrenceUntil cannot be before date");
        }
        String areaReq = ToolKit.optStr(in, "area", defaultAreaOverride == null ? "" : defaultAreaOverride);
        String area = sc.resolveWriteArea(areaReq);
        String location = ToolKit.optStr(in, "location", "");
        String notes = ToolKit.optStr(in, "notes", "");
        String source = ToolKit.optStr(in, "source", defaultSource == null ? "" : defaultSource);
        return new EventInput(area, title, date, start, end, allDay, category, recurrence, interval, daysOfWeek, until, location, notes, source);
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
            for (JsonNode item : arr) {
                JsonNode obj = item;
                if (item.isTextual()) {
                    try { obj = KernelEvent.MAPPER.readTree(item.asText()); } catch (Exception ignored) {}
                }
                if (!obj.isObject()) {
                    throw new IllegalArgumentException("each item in events must be an object with {title, date, ...}");
                }
                batch.add(parseEvent(obj, sc, defaultSource, defaultArea));
            }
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
                     recurrence_interval, recurrence_days, recurrence_until, location, notes, source, created_by, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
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
                    ps.setInt(10, e.recurrenceInterval());
                    ps.setString(11, e.recurrenceDays());
                    if (e.recurrenceUntil() != null) ps.setString(12, e.recurrenceUntil().toString()); else ps.setNull(12, Types.VARCHAR);
                    ps.setString(13, e.location());
                    ps.setString(14, e.notes());
                    ps.setString(15, e.source());
                    ps.setString(16, actor);
                    ps.setString(17, now);
                    ps.setString(18, now);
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
                       boolean allDay, String category, String recurrence, int recurrenceInterval,
                       String recurrenceDays, LocalDate recurrenceUntil,
                       String location, String notes, String source) {}

    record Occurrence(String id, String area, String title, LocalDate date, LocalTime start, LocalTime end,
                      boolean allDay, String category, String recurrence, int recurrenceInterval,
                      String recurrenceDays, String location, String notes, String source) {}

    static Object list(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = reqDate(in, "from");
        LocalDate to = reqDate(in, "to");
        if (to.isBefore(from)) throw new IllegalArgumentException("to cannot be before from");
        long span = ChronoUnit.DAYS.between(from, to);
        if (span > maxRangeDays()) throw new IllegalArgumentException("date range exceeds limit of " + maxRangeDays() + " days");
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
        List<String> categories = parseCategories(ToolKit.optStr(in, "category", ""));
        String query = ToolKit.optStr(in, "query", "").toLowerCase(Locale.ROOT);

        List<Occurrence> occurrences = queryOccurrences(areas, from, to, categories, query);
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

    static List<String> parseCategories(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String c = part.strip().toLowerCase(Locale.ROOT);
            if (!c.isEmpty()) out.add(c);
        }
        return out;
    }

    static List<Occurrence> queryOccurrences(List<String> areas, LocalDate from, LocalDate to,
                                             List<String> categories, String query) throws Exception {
        List<StoredEvent> raw = new ArrayList<>();
        String placeholders = String.join(",", Collections.nCopies(areas.size(), "?"));
        String sql = "SELECT id, area, title, event_date, start_time, end_time, all_day, category, "
                + "recurrence, recurrence_interval, recurrence_days, recurrence_until, location, notes, source FROM events "
                + "WHERE area IN (" + placeholders + ") "
                + "AND ((recurrence = 'none' AND event_date >= ? AND event_date <= ?) "
                + "  OR (recurrence <> 'none' AND event_date <= ? AND (recurrence_until IS NULL OR recurrence_until >= ?)))";
        if (!categories.isEmpty()) {
            sql += " AND lower(category) IN (" + String.join(",", Collections.nCopies(categories.size(), "?")) + ")";
        }

        try (Connection conn = openDb();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            for (String a : areas) ps.setString(idx++, a);
            ps.setString(idx++, from.toString());
            ps.setString(idx++, to.toString());
            ps.setString(idx++, to.toString());
            ps.setString(idx++, from.toString());
            for (String c : categories) ps.setString(idx++, c);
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
                        e.allDay(), e.category(), e.recurrence(), e.recurrenceInterval(), e.recurrenceDays(),
                        e.location(), e.notes(), e.source()));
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
        int iv = Math.max(1, e.recurrenceInterval());
        List<LocalDate> dates = new ArrayList<>();
        if ("weekly".equals(e.recurrence()) && !e.recurrenceDays().isBlank()) {
            Set<DayOfWeek> targetDays = parseDaysOfWeek(e.recurrenceDays());
            if (!targetDays.isEmpty()) {
                LocalDate weekStart = e.date().with(DayOfWeek.MONDAY);
                int w = 0;
                while (!weekStart.isAfter(end) && w < 2000) {
                    for (DayOfWeek dow : targetDays) {
                        LocalDate cand = weekStart.with(dow);
                        if (!cand.isBefore(e.date()) && !cand.isBefore(from) && !cand.isAfter(end)) {
                            dates.add(cand);
                        }
                    }
                    w++;
                    weekStart = e.date().with(DayOfWeek.MONDAY).plusWeeks((long) w * iv);
                }
                Collections.sort(dates);
                return dates;
            }
        }
        LocalDate cur = e.date();
        int step = 0;
        while (!cur.isAfter(end) && step < 4000) {
            if (!cur.isBefore(from)) dates.add(cur);
            step++;
            long delta = (long) step * iv;
            cur = switch (e.recurrence()) {
                case "daily"   -> e.date().plusDays(delta);
                case "weekly"  -> e.date().plusWeeks(delta);
                case "monthly" -> e.date().plusMonths(delta);
                case "yearly"  -> e.date().plusYears(delta);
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

            String area = in.hasNonNull("area") ? sc.resolveWriteArea(in.get("area").asText("")) : existing.area();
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
            int interval = in.hasNonNull("interval") ? ToolKit.optInt(in, "interval", existing.recurrenceInterval(), 1, 365) : existing.recurrenceInterval();
            String daysOfWeek = in.has("daysOfWeek") ? normalizeDaysOfWeek(in.get("daysOfWeek")) : existing.recurrenceDays();
            if (!daysOfWeek.isEmpty() && "none".equals(recurrence)) recurrence = "weekly";
            LocalDate until = in.has("recurrenceUntil") ? optDate(in, "recurrenceUntil") : existing.recurrenceUntil();
            if (until != null && until.isBefore(date)) throw new IllegalArgumentException("recurrenceUntil cannot be before date");
            String location = in.has("location") ? ToolKit.optStr(in, "location", "") : existing.location();
            String notes = in.has("notes") ? ToolKit.optStr(in, "notes", "") : existing.notes();
            String source = in.has("source") ? ToolKit.optStr(in, "source", "") : existing.source();

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE events SET area=?, title=?, event_date=?, start_time=?, end_time=?, all_day=?,
                    category=?, recurrence=?, recurrence_interval=?, recurrence_days=?, recurrence_until=?,
                    location=?, notes=?, source=?, updated_at=?
                    WHERE id=?""")) {
                ps.setString(1, area);
                ps.setString(2, title);
                ps.setString(3, date.toString());
                if (start != null) ps.setString(4, start.format(TIME_FMT)); else ps.setNull(4, Types.VARCHAR);
                if (end != null) ps.setString(5, end.format(TIME_FMT)); else ps.setNull(5, Types.VARCHAR);
                ps.setInt(6, allDay ? 1 : 0);
                ps.setString(7, category);
                ps.setString(8, recurrence);
                ps.setInt(9, interval);
                ps.setString(10, daysOfWeek);
                if (until != null) ps.setString(11, until.toString()); else ps.setNull(11, Types.VARCHAR);
                ps.setString(12, location);
                ps.setString(13, notes);
                ps.setString(14, source);
                ps.setString(15, Instant.now().toString());
                ps.setString(16, id);
                ps.executeUpdate();
            }
            ObjectNode res = KernelEvent.MAPPER.createObjectNode();
            res.put("updated", true);
            res.put("id", id);
            res.put("area", area);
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

        List<Occurrence> all = queryOccurrences(areas, from, to, List.of(), "");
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

    // ── Capability: local.calendar.digest ─────────────────────────────────────

    static Object digest(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = in.hasNonNull("date") && !in.path("date").asText("").isBlank()
                ? reqDate(in, "date") : LocalDate.now();
        int daysAhead = ToolKit.optInt(in, "daysAhead", 0, 0, 30);
        LocalDate to = from.plusDays(daysAhead);
        String requestedArea = ToolKit.optStr(in, "area", "");
        List<String> areas = sc.resolveReadAreas(requestedArea);
        List<String> categories = parseCategories(ToolKit.optStr(in, "category", ""));
        boolean notify = ToolKit.optBool(in, "notify", true);
        String icon = ToolKit.optStr(in, "icon", "📅");

        List<Occurrence> occurrences = queryOccurrences(areas, from, to, categories, "");
        ArrayNode items = KernelEvent.MAPPER.createArrayNode();
        for (Occurrence o : occurrences) items.add(toJson(o));

        boolean notified = false;
        String message = "";
        if (!occurrences.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            if (daysAhead == 0) sb.append("Agenda de ").append(from).append(":");
            else sb.append("Agenda de ").append(from).append(" a ").append(to).append(":");
            for (Occurrence o : occurrences) {
                sb.append("\n• ");
                if (daysAhead > 0) sb.append(o.date()).append(" — ");
                if (!o.allDay() && o.start() != null) {
                    sb.append(o.start().format(TIME_FMT));
                    if (o.end() != null) sb.append("–").append(o.end().format(TIME_FMT));
                    sb.append(" ");
                }
                sb.append(o.title());
                if (!o.location().isEmpty()) sb.append(" (").append(o.location()).append(")");
            }
            message = sb.toString();
            if (notify && out != null) {
                Map<String, Object> notice = new LinkedHashMap<>();
                notice.put("icon", icon);
                notice.put("text", message);
                if (!requestedArea.isBlank() && !DEFAULT_AREA.equalsIgnoreCase(requestedArea)) {
                    notice.put("to", requestedArea.strip().toLowerCase(Locale.ROOT));
                }
                String src = cfg != null && !cfg.id().isBlank() ? cfg.id() : "tool-calendar";
                PluginBase.publishSafe(KernelEvent.of("owner.notify",
                        KernelEvent.MAPPER.writeValueAsString(notice), src), out);
                notified = true;
            }
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("from", from.toString());
        res.put("to", to.toString());
        res.put("count", occurrences.size());
        res.put("notified", notified);
        if (!message.isEmpty()) res.put("message", message);
        res.set("events", items);
        return res;
    }

    // ── Capability: local.calendar.next ───────────────────────────────────────

    static Object next(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = in.hasNonNull("from") && !in.path("from").asText("").isBlank()
                ? reqDate(in, "from") : LocalDate.now();
        int limit = ToolKit.optInt(in, "limit", 10, 1, 100);
        int horizon = ToolKit.optInt(in, "horizonDays", 365, 1, maxRangeDays());
        LocalDate to = from.plusDays(horizon);
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
        List<String> categories = parseCategories(ToolKit.optStr(in, "category", ""));
        String query = ToolKit.optStr(in, "query", "").toLowerCase(Locale.ROOT);

        List<Occurrence> all = queryOccurrences(areas, from, to, categories, query);
        ArrayNode items = KernelEvent.MAPPER.createArrayNode();
        int n = Math.min(limit, all.size());
        for (int i = 0; i < n; i++) {
            Occurrence o = all.get(i);
            ObjectNode node = toJson(o);
            node.put("daysUntil", ChronoUnit.DAYS.between(from, o.date()));
            node.put("dayOfWeek", o.date().getDayOfWeek().name());
            items.add(node);
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("from", from.toString());
        res.put("to", to.toString());
        res.put("count", n);
        res.put("totalInHorizon", all.size());
        res.set("events", items);
        return res;
    }

    // ── Capability: local.calendar.workdays ───────────────────────────────────

    static Object workdays(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        String op = ToolKit.optStr(in, "op", "count").toLowerCase(Locale.ROOT);
        if (!Set.of("count", "add").contains(op)) throw new IllegalArgumentException("op must be 'count' or 'add'");
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
        boolean includeOptional = ToolKit.optBool(in, "includeOptionalHolidays", false);
        List<String> holCats = includeOptional ? List.of("holiday", "optional_holiday") : List.of("holiday");

        if ("count".equals(op)) {
            LocalDate from = reqDate(in, "from");
            LocalDate to = reqDate(in, "to");
            if (to.isBefore(from)) throw new IllegalArgumentException("to cannot be before from");
            if (ChronoUnit.DAYS.between(from, to) > maxRangeDays()) {
                throw new IllegalArgumentException("date range exceeds limit of " + maxRangeDays() + " days");
            }
            Map<LocalDate, String> holidays = new LinkedHashMap<>();
            for (Occurrence o : queryOccurrences(areas, from, to, holCats, "")) {
                holidays.merge(o.date(), o.title(), (a, b) -> a + "; " + b);
            }
            int total = 0, weekends = 0, weekdayHolidays = 0, work = 0;
            ArrayNode holList = KernelEvent.MAPPER.createArrayNode();
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                total++;
                DayOfWeek dow = d.getDayOfWeek();
                if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
                    weekends++;
                } else if (holidays.containsKey(d)) {
                    weekdayHolidays++;
                    ObjectNode h = KernelEvent.MAPPER.createObjectNode();
                    h.put("date", d.toString());
                    h.put("title", holidays.get(d));
                    holList.add(h);
                } else {
                    work++;
                }
            }
            ObjectNode res = KernelEvent.MAPPER.createObjectNode();
            res.put("op", "count");
            res.put("from", from.toString());
            res.put("to", to.toString());
            res.put("totalDays", total);
            res.put("weekendDays", weekends);
            res.put("holidayWeekdays", weekdayHolidays);
            res.put("workdays", work);
            res.set("holidays", holList);
            return res;
        }

        // op == "add": advance (or rewind) N business days from 'from'
        LocalDate from = in.hasNonNull("from") && !in.path("from").asText("").isBlank()
                ? reqDate(in, "from") : LocalDate.now();
        int days = ToolKit.optInt(in, "days", 0, -365, 365);
        int dir = days >= 0 ? 1 : -1;
        int remaining = Math.abs(days);
        LocalDate windowStart = dir > 0 ? from : from.minusDays((long) remaining * 3 + 30);
        LocalDate windowEnd = dir > 0 ? from.plusDays((long) remaining * 3 + 30) : from;
        Map<LocalDate, String> holidays = new HashMap<>();
        for (Occurrence o : queryOccurrences(areas, windowStart, windowEnd, holCats, "")) {
            holidays.merge(o.date(), o.title(), (a, b) -> a + "; " + b);
        }
        LocalDate cur = from;
        ArrayNode skipped = KernelEvent.MAPPER.createArrayNode();
        while (remaining > 0) {
            cur = cur.plusDays(dir);
            DayOfWeek dow = cur.getDayOfWeek();
            if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) continue;
            if (holidays.containsKey(cur)) {
                ObjectNode h = KernelEvent.MAPPER.createObjectNode();
                h.put("date", cur.toString());
                h.put("title", holidays.get(cur));
                skipped.add(h);
                continue;
            }
            remaining--;
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("op", "add");
        res.put("from", from.toString());
        res.put("days", days);
        res.put("targetDate", cur.toString());
        res.put("dayOfWeek", cur.getDayOfWeek().name());
        res.set("skippedHolidays", skipped);
        return res;
    }

    // ── Capability: local.calendar.export_ics ─────────────────────────────────

    static Object exportIcs(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        AreaScope sc = scope(ev);
        LocalDate from = reqDate(in, "from");
        LocalDate to = reqDate(in, "to");
        if (to.isBefore(from)) throw new IllegalArgumentException("to cannot be before from");
        if (ChronoUnit.DAYS.between(from, to) > maxRangeDays()) {
            throw new IllegalArgumentException("date range exceeds limit of " + maxRangeDays() + " days");
        }
        List<String> areas = sc.resolveReadAreas(ToolKit.optStr(in, "area", ""));
        List<String> categories = parseCategories(ToolKit.optStr(in, "category", ""));
        String query = ToolKit.optStr(in, "query", "").toLowerCase(Locale.ROOT);
        String calName = ToolKit.optStr(in, "calendarName", "Kiwi Calendar");
        String defaultFile = "calendario-" + from + "-a-" + to + ".ics";
        String rawOut = ToolKit.optStr(in, "output", defaultFile);
        if (!rawOut.toLowerCase(Locale.ROOT).endsWith(".ics")) rawOut += ".ics";
        boolean announce = ToolKit.optBool(in, "announce", true);

        List<Occurrence> occurrences = queryOccurrences(areas, from, to, categories, query);
        String ics = renderIcs(calName, occurrences);
        Path dest = Workspace.resolve(ToolKit.CURRENT_PAYLOAD.get(), rawOut);
        Workspace.writeAtomic(dest, ics);
        if (announce && out != null) {
            String src = cfg != null && !cfg.id().isBlank() ? cfg.id() : "tool-calendar";
            Workspace.announce(dest, ev, src, out);
        }
        ObjectNode res = KernelEvent.MAPPER.createObjectNode();
        res.put("output", rawOut);
        res.put("count", occurrences.size());
        res.put("from", from.toString());
        res.put("to", to.toString());
        return res;
    }

    static String renderIcs(String calName, List<Occurrence> occurrences) {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now());
        StringBuilder sb = new StringBuilder();
        sb.append("BEGIN:VCALENDAR\r\n");
        sb.append("VERSION:2.0\r\n");
        sb.append("PRODID:-//MK8 Kiwi//tool-calendar//EN\r\n");
        sb.append("X-WR-CALNAME:").append(escIcs(calName)).append("\r\n");
        for (Occurrence o : occurrences) {
            sb.append("BEGIN:VEVENT\r\n");
            sb.append("UID:").append(o.id()).append("-").append(o.date()).append("@mk8.local\r\n");
            sb.append("DTSTAMP:").append(stamp).append("\r\n");
            if (o.allDay() || o.start() == null) {
                sb.append("DTSTART;VALUE=DATE:").append(o.date().format(DateTimeFormatter.BASIC_ISO_DATE)).append("\r\n");
                sb.append("DTEND;VALUE=DATE:").append(o.date().plusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE)).append("\r\n");
            } else {
                String d = o.date().format(DateTimeFormatter.BASIC_ISO_DATE);
                sb.append("DTSTART:").append(d).append("T").append(o.start().format(DateTimeFormatter.ofPattern("HHmmss"))).append("\r\n");
                LocalTime e = o.end() != null ? o.end() : o.start().plusMinutes(30);
                sb.append("DTEND:").append(d).append("T").append(e.format(DateTimeFormatter.ofPattern("HHmmss"))).append("\r\n");
            }
            sb.append("SUMMARY:").append(escIcs(o.title())).append("\r\n");
            if (!o.category().isEmpty()) sb.append("CATEGORIES:").append(escIcs(o.category())).append("\r\n");
            if (!o.location().isEmpty()) sb.append("LOCATION:").append(escIcs(o.location())).append("\r\n");
            if (!o.notes().isEmpty()) sb.append("DESCRIPTION:").append(escIcs(o.notes())).append("\r\n");
            sb.append("END:VEVENT\r\n");
        }
        sb.append("END:VCALENDAR\r\n");
        return sb.toString();
    }

    static String escIcs(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\n", "\\n");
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
        int interval = 1;
        String daysOfWeek = "";
        LocalDate until = null;
        if (!rrule.isBlank()) {
            for (String part : rrule.split(";")) {
                String[] kv = part.split("=", 2);
                if (kv.length != 2) continue;
                if ("FREQ".equalsIgnoreCase(kv[0]) && RECURRENCES.contains(kv[1].toLowerCase(Locale.ROOT))) {
                    recurrence = kv[1].toLowerCase(Locale.ROOT);
                } else if ("INTERVAL".equalsIgnoreCase(kv[0])) {
                    try { interval = Math.clamp(Integer.parseInt(kv[1].strip()), 1, 365); } catch (Exception ignored) {}
                } else if ("BYDAY".equalsIgnoreCase(kv[0])) {
                    try { daysOfWeek = normalizeDaysOfWeek(KernelEvent.MAPPER.getNodeFactory().textNode(kv[1])); } catch (Exception ignored) {}
                } else if ("UNTIL".equalsIgnoreCase(kv[0]) && kv[1].length() >= 8) {
                    try { until = LocalDate.parse(kv[1].substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE); } catch (Exception ignored) {}
                }
            }
        }
        return new EventInput(area, summary, date, start, end, allDay, category, recurrence, interval, daysOfWeek, until, location, desc, source);
    }

    // ── SQL / JSON mapping ────────────────────────────────────────────────────

    static StoredEvent loadById(Connection conn, String id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, area, title, event_date, start_time, end_time, all_day, category,
                       recurrence, recurrence_interval, recurrence_days, recurrence_until, location, notes, source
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
                Math.max(1, rs.getInt("recurrence_interval")),
                rs.getString("recurrence_days") == null ? "" : rs.getString("recurrence_days"),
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
        if (o.recurrenceInterval() > 1) n.put("interval", o.recurrenceInterval());
        if (!o.recurrenceDays().isEmpty()) n.put("daysOfWeek", o.recurrenceDays());
        if (!o.location().isEmpty()) n.put("location", o.location());
        if (!o.notes().isEmpty()) n.put("notes", o.notes());
        if (!o.source().isEmpty()) n.put("source", o.source());
        return n;
    }
}
