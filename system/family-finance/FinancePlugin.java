///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.xerial:sqlite-jdbc:3.46.1.3
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Reach.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.*;

/**
 * FinancePlugin (family-finance) — household expense tracking, recurring bills & subscriptions
 * with due-date reminders, price-hike alerts, monthly summaries and shared-expense splitting.
 *
 * Uses local SQLite (data/family-finance.db or MK8_FINANCE_DB) isolated by person/space via
 * Reach.java. Tracking and reminders only — never executes payments or stores card/bank credentials.
 */
public class FinancePlugin {

    static final String SOURCE = "family-finance";
    static final Object LOCK = new Object();
    static final Pattern CARD_CANDIDATE = Pattern.compile("(?:\\d[\\s-]?){13,19}");

    static volatile Path dbPath = Workspace.PROJECT_ROOT.resolve("data").resolve("family-finance.db");
    static volatile Supplier<ZonedDateTime> clock = ZonedDateTime::now;
    static volatile String defaultCurrency = "BRL";
    static volatile String checkHour = "08:30";
    static volatile int tickSeconds = 60;
    static volatile List<Integer> defaultBillWarnDays = List.of(5, 1, 0);
    static volatile double priceHikeAlertPercent = 10.0;
    static volatile int maxLimit = 200;
    static volatile OutputStream bus;

    static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    static final AtomicBoolean started = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(PluginConfig.load("plugin.json").raw().path("config"));
        String envDb = System.getenv("MK8_FINANCE_DB");
        if (envDb != null && !envDb.isBlank()) dbPath = Path.of(envDb.strip());
        ensureSchema();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, FinancePlugin::handle, out -> {
            bus = out;
            if (started.compareAndSet(false, true)) {
                TIMER.scheduleWithFixedDelay(FinancePlugin::tickSafe, tickSeconds, tickSeconds, TimeUnit.SECONDS);
            }
        });
    }

    static void configure(JsonNode cfg) {
        if (cfg == null || !cfg.isObject()) return;
        if (!cfg.path("dbPath").asText("").isBlank())
            dbPath = Workspace.PROJECT_ROOT.resolve(cfg.path("dbPath").asText().strip());
        if (!cfg.path("defaultCurrency").asText("").isBlank())
            defaultCurrency = cfg.path("defaultCurrency").asText().strip().toUpperCase(Locale.ROOT);
        if (cfg.hasNonNull("checkHour")) {
            LocalTime.parse(cfg.path("checkHour").asText());
            checkHour = cfg.path("checkHour").asText();
        }
        if (cfg.hasNonNull("tickSeconds")) {
            int t = cfg.path("tickSeconds").asInt(-1);
            if (t <= 0) throw new IllegalArgumentException("config.tickSeconds must be > 0");
            tickSeconds = t;
        }
        if (cfg.hasNonNull("priceHikeAlertPercent")) {
            double p = cfg.path("priceHikeAlertPercent").asDouble(-1);
            if (p <= 0) throw new IllegalArgumentException("config.priceHikeAlertPercent must be > 0");
            priceHikeAlertPercent = p;
        }
        if (cfg.hasNonNull("maxLimit")) {
            int m = cfg.path("maxLimit").asInt(-1);
            if (m <= 0) throw new IllegalArgumentException("config.maxLimit must be > 0");
            maxLimit = m;
        }
        if (cfg.path("defaultBillWarnDays").isArray()) defaultBillWarnDays = parseWarnDays(cfg.path("defaultBillWarnDays"));
    }

    // ══ SQLite connection & schema ═══════════════════════════════════════════

    static Connection open() throws Exception {
        if (dbPath.getParent() != null) Files.createDirectories(dbPath.getParent());
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA foreign_keys=ON");
        }
        return c;
    }

    static void ensureSchema() throws Exception {
        try (Connection c = open(); Statement st = c.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS expenses (
                  id TEXT PRIMARY KEY,
                  area TEXT NOT NULL,
                  description TEXT NOT NULL,
                  amount REAL NOT NULL,
                  currency TEXT NOT NULL,
                  category TEXT NOT NULL,
                  date TEXT NOT NULL,
                  paid_by TEXT NOT NULL,
                  doc_path TEXT,
                  notes TEXT,
                  created_at TEXT NOT NULL
                )""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS expense_splits (
                  expense_id TEXT NOT NULL REFERENCES expenses(id) ON DELETE CASCADE,
                  person TEXT NOT NULL,
                  share REAL NOT NULL
                )""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS bills (
                  id TEXT PRIMARY KEY,
                  area TEXT NOT NULL,
                  name TEXT NOT NULL,
                  kind TEXT NOT NULL,
                  frequency TEXT NOT NULL,
                  due_day INTEGER NOT NULL,
                  due_month INTEGER,
                  amount REAL,
                  currency TEXT NOT NULL,
                  category TEXT NOT NULL,
                  next_due TEXT NOT NULL,
                  warn_days TEXT NOT NULL,
                  notes TEXT,
                  last_paid_on TEXT,
                  last_paid_amount REAL
                )""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS told (
                  key TEXT PRIMARY KEY,
                  at TEXT NOT NULL
                )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_exp_area_date ON expenses(area, date)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_bills_area ON bills(area, next_due)");
        }
    }

    // ══ Validation helpers ═══════════════════════════════════════════════════

    static void rejectSensitiveData(String text, String field) {
        if (text == null || text.isBlank()) return;
        Matcher m = CARD_CANDIDATE.matcher(text);
        while (m.find()) {
            String digits = m.group().replaceAll("\\D", "");
            if (digits.length() >= 13 && digits.length() <= 19 && luhnValid(digits))
                throw new IllegalArgumentException(field + " looks like a payment card number: never store card or bank details");
        }
    }

    static boolean luhnValid(String digits) {
        int sum = 0;
        boolean alt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alt) { n *= 2; if (n > 9) n -= 9; }
            sum += n;
            alt = !alt;
        }
        return sum % 10 == 0;
    }

    static String validateDocPath(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String p = raw.strip();
        if (p.length() > 240 || p.contains("..") || p.startsWith("/") || p.startsWith("\\") || p.matches("^[A-Za-z]:.*"))
            throw new IllegalArgumentException("docPath must be a safe workspace-relative path");
        return p;
    }

    static List<Integer> parseWarnDays(JsonNode arr) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode n : arr) {
            int d = n.asInt(-1);
            if (d < 0 || d > 90) throw new IllegalArgumentException("warnDays values must be 0..90");
            if (!out.contains(d)) out.add(d);
        }
        return List.copyOf(out);
    }

    static String areaKey(String target) { return target == null || target.isBlank() ? "owner" : target; }

    static boolean seesArea(Reach.Who who, String area) {
        if (!who.stamped()) return true;
        return Reach.sees(who, area);
    }

    static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    static LocalDate nextBillDate(LocalDate from, String frequency, int dueDay, Integer dueMonth) {
        if ("yearly".equals(frequency)) {
            int m = dueMonth == null ? 1 : dueMonth;
            int y = from.getYear();
            LocalDate cand = LocalDate.of(y, m, Math.min(dueDay, YearMonth.of(y, m).lengthOfMonth()));
            return cand.isBefore(from) ? LocalDate.of(y + 1, m, Math.min(dueDay, YearMonth.of(y + 1, m).lengthOfMonth())) : cand;
        }
        YearMonth ym = YearMonth.from(from);
        LocalDate cand = ym.atDay(Math.min(dueDay, ym.lengthOfMonth()));
        if (cand.isBefore(from)) {
            YearMonth next = ym.plusMonths(1);
            cand = next.atDay(Math.min(dueDay, next.lengthOfMonth()));
        }
        return cand;
    }

    static LocalDate advanceBillDate(LocalDate currentDue, String frequency, int dueDay, Integer dueMonth) {
        if ("yearly".equals(frequency)) {
            int y = currentDue.getYear() + 1;
            int m = dueMonth == null ? currentDue.getMonthValue() : dueMonth;
            return LocalDate.of(y, m, Math.min(dueDay, YearMonth.of(y, m).lengthOfMonth()));
        }
        YearMonth next = YearMonth.from(currentDue).plusMonths(1);
        return next.atDay(Math.min(dueDay, next.lengthOfMonth()));
    }

    // ══ Dispatch ═════════════════════════════════════════════════════════════

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!ev.type().startsWith("capability.finance.")) return;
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
            ensureSchema();
            return switch (type) {
                case "capability.finance.expense.add"   -> expenseAdd(who, session, in);
                case "capability.finance.bill.add"      -> billAdd(who, session, in);
                case "capability.finance.bill.paid"     -> billPaid(who, in);
                case "capability.finance.summary"       -> summary(who, in);
                case "capability.finance.split.balance" -> splitBalance(who, in);
                case "capability.finance.list"          -> list(who, in);
                case "capability.finance.remove"        -> remove(who, in);
                default -> throw new IllegalArgumentException("unknown capability " + type);
            };
        }
    }

    static Map<String, Object> expenseAdd(Reach.Who who, String session, JsonNode in) throws Exception {
        String desc = in.path("description").asText("").strip();
        if (desc.isEmpty()) throw new IllegalArgumentException("description is required");
        double amount = in.path("amount").asDouble(-1);
        if (!Double.isFinite(amount) || amount <= 0) throw new IllegalArgumentException("amount must be > 0");
        amount = round2(amount);
        String notes = in.path("notes").asText("").strip();
        rejectSensitiveData(desc, "description");
        rejectSensitiveData(notes, "notes");
        String currency = in.path("currency").asText(defaultCurrency).strip().toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        String category = in.path("category").asText("outros").strip().toLowerCase(Locale.ROOT);
        LocalDate date = in.hasNonNull("date") && !in.path("date").asText("").isBlank()
                ? LocalDate.parse(in.path("date").asText().strip()) : clock.get().toLocalDate();
        String docPath = validateDocPath(in.path("docPath").asText(""));

        Reach.Directory dir = Reach.directory(who, session);
        String target = Reach.target(who, dir, in.path("area").asText(""));
        String area = areaKey(target);
        String paidBy = in.hasNonNull("paidBy") && !in.path("paidBy").asText("").isBlank()
                ? areaKey(Reach.target(who, dir, in.path("paidBy").asText()))
                : (who.stamped() ? who.id() : "owner");

        List<String> splitters = new ArrayList<>();
        if (in.path("splitWith").isArray()) {
            for (JsonNode p : in.path("splitWith")) {
                String ref = p.asText("").strip();
                if (ref.isEmpty()) continue;
                String resolved = who.stamped() ? areaKey(Reach.target(who, dir, ref)) : ref;
                if (!splitters.contains(resolved)) splitters.add(resolved);
            }
        }

        String id = Reach.newId("e", Set.of());
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO expenses(id,area,description,amount,currency,category,date,paid_by,doc_path,notes,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, id); ps.setString(2, area); ps.setString(3, desc);
                ps.setDouble(4, amount); ps.setString(5, currency); ps.setString(6, category);
                ps.setString(7, date.toString()); ps.setString(8, paidBy);
                ps.setString(9, docPath.isEmpty() ? null : docPath);
                ps.setString(10, notes.isEmpty() ? null : notes);
                ps.setString(11, clock.get().toInstant().toString());
                ps.executeUpdate();
            }
            if (!splitters.isEmpty()) {
                double share = round2(amount / splitters.size());
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO expense_splits(expense_id,person,share) VALUES(?,?,?)")) {
                    for (String person : splitters) {
                        ps.setString(1, id); ps.setString(2, person); ps.setDouble(3, share);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            c.commit();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id); r.put("description", desc); r.put("amount", amount); r.put("currency", currency);
        r.put("category", category); r.put("date", date.toString()); r.put("area", area);
        if (!splitters.isEmpty()) r.put("splitCount", splitters.size());
        return r;
    }

    static Map<String, Object> billAdd(Reach.Who who, String session, JsonNode in) throws Exception {
        String name = in.path("name").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("name is required");
        int dueDay = in.path("dueDay").asInt(-1);
        if (dueDay < 1 || dueDay > 31) throw new IllegalArgumentException("dueDay must be 1..31");
        String freq = in.path("frequency").asText("monthly").strip().toLowerCase(Locale.ROOT);
        if (!freq.equals("monthly") && !freq.equals("yearly"))
            throw new IllegalArgumentException("frequency must be 'monthly' or 'yearly'");
        Integer dueMonth = in.hasNonNull("dueMonth") ? in.path("dueMonth").asInt(-1) : null;
        if ("yearly".equals(freq) && (dueMonth == null || dueMonth < 1 || dueMonth > 12))
            throw new IllegalArgumentException("dueMonth (1..12) is required for yearly bills");
        String kind = in.path("kind").asText("bill").strip().toLowerCase(Locale.ROOT);
        if (!kind.equals("bill") && !kind.equals("subscription"))
            throw new IllegalArgumentException("kind must be 'bill' or 'subscription'");
        Double amount = in.hasNonNull("amount") ? round2(in.path("amount").asDouble(-1)) : null;
        if (amount != null && (!Double.isFinite(amount) || amount <= 0))
            throw new IllegalArgumentException("amount must be > 0");
        String currency = in.path("currency").asText(defaultCurrency).strip().toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        String category = in.path("category").asText(kind.equals("subscription") ? "assinaturas" : "moradia").strip().toLowerCase(Locale.ROOT);
        String notes = in.path("notes").asText("").strip();
        rejectSensitiveData(name, "name");
        rejectSensitiveData(notes, "notes");
        List<Integer> warn = in.path("warnDays").isArray() ? parseWarnDays(in.path("warnDays")) : defaultBillWarnDays;

        Reach.Directory dir = Reach.directory(who, session);
        String target = Reach.target(who, dir, in.path("to").asText(""));
        String area = areaKey(target);
        LocalDate nextDue = nextBillDate(clock.get().toLocalDate(), freq, dueDay, dueMonth);
        String id = Reach.newId("b", Set.of());
        String warnCsv = String.join(",", warn.stream().map(String::valueOf).toList());

        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO bills(id,area,name,kind,frequency,due_day,due_month,amount,currency,category,next_due,warn_days,notes) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, id); ps.setString(2, area); ps.setString(3, name);
            ps.setString(4, kind); ps.setString(5, freq); ps.setInt(6, dueDay);
            if (dueMonth != null) ps.setInt(7, dueMonth); else ps.setNull(7, Types.INTEGER);
            if (amount != null) ps.setDouble(8, amount); else ps.setNull(8, Types.REAL);
            ps.setString(9, currency); ps.setString(10, category);
            ps.setString(11, nextDue.toString()); ps.setString(12, warnCsv);
            ps.setString(13, notes.isEmpty() ? null : notes);
            ps.executeUpdate();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id); r.put("name", name); r.put("kind", kind); r.put("frequency", freq);
        r.put("nextDue", nextDue.toString()); r.put("to", area);
        if (amount != null) r.put("amount", amount);
        return r;
    }

    static Map<String, Object> billPaid(Reach.Who who, JsonNode in) throws Exception {
        String id = in.path("id").asText("").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("id is required");
        LocalDate paidOn = in.hasNonNull("date") && !in.path("date").asText("").isBlank()
                ? LocalDate.parse(in.path("date").asText().strip()) : clock.get().toLocalDate();
        boolean recordExp = in.path("recordExpense").asBoolean(true);
        String notes = in.path("notes").asText("").strip();
        rejectSensitiveData(notes, "notes");

        try (Connection c = open()) {
            String area, name, freq, currency, category, nextDueStr;
            int dueDay;
            Integer dueMonth;
            Double expected, lastPaid;
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM bills WHERE id=?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new IllegalArgumentException("no bill '" + id + "'");
                    area = rs.getString("area");
                    if (!seesArea(who, area)) throw new IllegalStateException("you cannot mark another area's bill as paid");
                    name = rs.getString("name");
                    freq = rs.getString("frequency");
                    dueDay = rs.getInt("due_day");
                    dueMonth = rs.getObject("due_month") == null ? null : rs.getInt("due_month");
                    expected = rs.getObject("amount") == null ? null : rs.getDouble("amount");
                    lastPaid = rs.getObject("last_paid_amount") == null ? null : rs.getDouble("last_paid_amount");
                    currency = rs.getString("currency");
                    category = rs.getString("category");
                    nextDueStr = rs.getString("next_due");
                }
            }
            Double actual = in.hasNonNull("amount") ? round2(in.path("amount").asDouble(-1)) : expected;
            if (actual == null || !Double.isFinite(actual) || actual <= 0)
                throw new IllegalArgumentException("amount is required (bill has no default amount)");

            Double baseline = lastPaid != null ? lastPaid : expected;
            Double hikePct = null;
            if (baseline != null && baseline > 0) {
                double pct = ((actual - baseline) / baseline) * 100.0;
                if (pct >= priceHikeAlertPercent) hikePct = round2(pct);
            }
            LocalDate newNext = advanceBillDate(LocalDate.parse(nextDueStr), freq, dueDay, dueMonth);
            String expId = null;
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE bills SET next_due=?, last_paid_on=?, last_paid_amount=?, amount=? WHERE id=?")) {
                ps.setString(1, newNext.toString());
                ps.setString(2, paidOn.toString());
                ps.setDouble(3, actual);
                ps.setDouble(4, actual);
                ps.setString(5, id);
                ps.executeUpdate();
            }
            if (recordExp) {
                expId = Reach.newId("e", Set.of());
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO expenses(id,area,description,amount,currency,category,date,paid_by,doc_path,notes,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, expId); ps.setString(2, area); ps.setString(3, name);
                    ps.setDouble(4, actual); ps.setString(5, currency); ps.setString(6, category);
                    ps.setString(7, paidOn.toString()); ps.setString(8, who.stamped() ? who.id() : "owner");
                    ps.setNull(9, Types.VARCHAR); ps.setString(10, notes.isEmpty() ? null : notes);
                    ps.setString(11, clock.get().toInstant().toString());
                    ps.executeUpdate();
                }
            }
            c.commit();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", id); r.put("name", name); r.put("paidOn", paidOn.toString());
            r.put("amount", actual); r.put("nextDue", newNext.toString());
            if (hikePct != null) r.put("priceHikePercent", hikePct);
            if (expId != null) r.put("expenseId", expId);
            return r;
        }
    }

    static Map<String, Object> summary(Reach.Who who, JsonNode in) throws Exception {
        LocalDate from, to;
        String period;
        if (in.hasNonNull("from") && in.hasNonNull("to")) {
            from = LocalDate.parse(in.path("from").asText().strip());
            to = LocalDate.parse(in.path("to").asText().strip());
            period = from + ".." + to;
        } else {
            YearMonth ym = in.hasNonNull("month") && !in.path("month").asText("").isBlank()
                    ? YearMonth.parse(in.path("month").asText().strip()) : YearMonth.from(clock.get().toLocalDate());
            from = ym.atDay(1); to = ym.atEndOfMonth(); period = ym.toString();
        }
        long spanDays = ChronoUnit.DAYS.between(from, to) + 1;
        LocalDate prevFrom = from.minusDays(spanDays), prevTo = from.minusDays(1);
        String areaFilter = in.path("area").asText("").strip();
        if (!areaFilter.isEmpty() && !seesArea(who, areaFilter))
            throw new IllegalStateException("you do not have access to area '" + areaFilter + "'");

        double total = 0, prevTotal = 0, subsMonthly = 0;
        Map<String, Double> byCat = new LinkedHashMap<>();
        try (Connection c = open()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT area, category, amount, date FROM expenses WHERE date >= ? AND date <= ?")) {
                ps.setString(1, prevFrom.toString()); ps.setString(2, to.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String a = rs.getString("area");
                        if (!seesArea(who, a)) continue;
                        if (!areaFilter.isEmpty() && !areaFilter.equals(a)) continue;
                        LocalDate d = LocalDate.parse(rs.getString("date"));
                        double amt = rs.getDouble("amount");
                        if (!d.isBefore(from) && !d.isAfter(to)) {
                            total += amt;
                            byCat.merge(rs.getString("category"), amt, Double::sum);
                        } else if (!d.isBefore(prevFrom) && !d.isAfter(prevTo)) {
                            prevTotal += amt;
                        }
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT area, frequency, amount FROM bills WHERE kind='subscription' AND amount IS NOT NULL")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String a = rs.getString("area");
                        if (!seesArea(who, a)) continue;
                        if (!areaFilter.isEmpty() && !areaFilter.equals(a)) continue;
                        double amt = rs.getDouble("amount");
                        subsMonthly += "yearly".equals(rs.getString("frequency")) ? amt / 12.0 : amt;
                    }
                }
            }
        }
        List<Map<String, Object>> cats = byCat.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .map(e -> Map.<String, Object>of("category", e.getKey(), "total", round2(e.getValue())))
                .toList();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("period", period);
        r.put("total", round2(total));
        r.put("previousPeriodTotal", round2(prevTotal));
        r.put("byCategory", cats);
        r.put("subscriptionsMonthlyTotal", round2(subsMonthly));
        return r;
    }

    static Map<String, Object> splitBalance(Reach.Who who, JsonNode in) throws Exception {
        String area = in.path("area").asText("").strip();
        if (area.isEmpty()) area = who.stamped() && who.areas().size() > 1 ? who.areas().get(1) : "owner";
        if (!seesArea(who, area)) throw new IllegalStateException("you do not have access to area '" + area + "'");
        String from = in.path("from").asText("").strip();
        String to = in.path("to").asText("").strip();
        String cat = in.path("category").asText("").strip().toLowerCase(Locale.ROOT);

        Map<String, Double> net = new LinkedHashMap<>();
        String currency = defaultCurrency;
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT e.id, e.paid_by, e.amount, e.currency, e.date, e.category, s.person, s.share "
                        + "FROM expenses e JOIN expense_splits s ON e.id = s.expense_id WHERE e.area=?")) {
            ps.setString(1, area);
            Set<String> credited = new HashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String d = rs.getString("date");
                    if (!from.isEmpty() && d.compareTo(from) < 0) continue;
                    if (!to.isEmpty() && d.compareTo(to) > 0) continue;
                    if (!cat.isEmpty() && !cat.equals(rs.getString("category"))) continue;
                    currency = rs.getString("currency");
                    String eid = rs.getString("id");
                    if (credited.add(eid)) net.merge(rs.getString("paid_by"), rs.getDouble("amount"), Double::sum);
                    net.merge(rs.getString("person"), -rs.getDouble("share"), Double::sum);
                }
            }
        }
        Map<String, Double> rounded = new LinkedHashMap<>();
        List<Map.Entry<String, Double>> debtors = new ArrayList<>(), creditors = new ArrayList<>();
        for (var e : net.entrySet()) {
            double v = round2(e.getValue());
            rounded.put(e.getKey(), v);
            if (v < -0.009) debtors.add(new AbstractMap.SimpleEntry<>(e.getKey(), -v));
            else if (v > 0.009) creditors.add(new AbstractMap.SimpleEntry<>(e.getKey(), v));
        }
        List<Map<String, Object>> settlements = new ArrayList<>();
        int i = 0, j = 0;
        while (i < debtors.size() && j < creditors.size()) {
            var d = debtors.get(i);
            var cr = creditors.get(j);
            double pay = round2(Math.min(d.getValue(), cr.getValue()));
            if (pay > 0) settlements.add(Map.of("from", d.getKey(), "to", cr.getKey(), "amount", pay));
            d.setValue(round2(d.getValue() - pay));
            cr.setValue(round2(cr.getValue() - pay));
            if (d.getValue() <= 0.009) i++;
            if (cr.getValue() <= 0.009) j++;
        }
        return Map.of("area", area, "currency", currency, "netByPerson", rounded, "settlements", settlements);
    }

    static Map<String, Object> list(Reach.Who who, JsonNode in) throws Exception {
        String kind = in.path("kind").asText("all").strip().toLowerCase(Locale.ROOT);
        String areaFilter = in.path("area").asText("").strip();
        if (!areaFilter.isEmpty() && !seesArea(who, areaFilter))
            throw new IllegalStateException("you do not have access to area '" + areaFilter + "'");
        String cat = in.path("category").asText("").strip().toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(maxLimit, in.path("limit").asInt(20)));
        Map<String, Object> r = new LinkedHashMap<>();

        try (Connection c = open()) {
            if (kind.equals("all") || kind.equals("expenses")) {
                List<Map<String, Object>> exps = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM expenses ORDER BY date DESC, created_at DESC")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next() && exps.size() < limit) {
                            String a = rs.getString("area");
                            if (!seesArea(who, a) || (!areaFilter.isEmpty() && !areaFilter.equals(a))) continue;
                            if (!cat.isEmpty() && !cat.equals(rs.getString("category"))) continue;
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("id", rs.getString("id")); m.put("area", a); m.put("description", rs.getString("description"));
                            m.put("amount", rs.getDouble("amount")); m.put("currency", rs.getString("currency"));
                            m.put("category", rs.getString("category")); m.put("date", rs.getString("date"));
                            m.put("paidBy", rs.getString("paid_by"));
                            exps.add(m);
                        }
                    }
                }
                r.put("expenses", exps);
            }
            if (kind.equals("all") || kind.equals("bills") || kind.equals("subscriptions")) {
                List<Map<String, Object>> bills = new ArrayList<>(), subs = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM bills ORDER BY next_due ASC")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String a = rs.getString("area");
                            if (!seesArea(who, a) || (!areaFilter.isEmpty() && !areaFilter.equals(a))) continue;
                            if (!cat.isEmpty() && !cat.equals(rs.getString("category"))) continue;
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("id", rs.getString("id")); m.put("area", a); m.put("name", rs.getString("name"));
                            m.put("kind", rs.getString("kind")); m.put("frequency", rs.getString("frequency"));
                            m.put("nextDue", rs.getString("next_due"));
                            if (rs.getObject("amount") != null) m.put("amount", rs.getDouble("amount"));
                            m.put("currency", rs.getString("currency"));
                            if ("subscription".equals(rs.getString("kind"))) { if (subs.size() < limit) subs.add(m); }
                            else { if (bills.size() < limit) bills.add(m); }
                        }
                    }
                }
                if (kind.equals("all") || kind.equals("bills")) r.put("bills", bills);
                if (kind.equals("all") || kind.equals("subscriptions")) r.put("subscriptions", subs);
            }
        }
        return r;
    }

    static Map<String, Object> remove(Reach.Who who, JsonNode in) throws Exception {
        String id = in.path("id").asText("").strip();
        if (id.isEmpty()) throw new IllegalArgumentException("id is required");
        try (Connection c = open()) {
            for (String table : List.of("expenses", "bills")) {
                try (PreparedStatement ps = c.prepareStatement("SELECT area FROM " + table + " WHERE id=?")) {
                    ps.setString(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) continue;
                        if (!seesArea(who, rs.getString("area")))
                            throw new IllegalStateException("you cannot remove another area's record");
                    }
                }
                try (PreparedStatement del = c.prepareStatement("DELETE FROM " + table + " WHERE id=?")) {
                    del.setString(1, id);
                    del.executeUpdate();
                }
                return Map.of("removed", id, "kind", table);
            }
        }
        throw new IllegalArgumentException("no record '" + id + "'");
    }

    // ══ Bill due-date reminders tick ═════════════════════════════════════════

    static void tickSafe() {
        try { tick(bus); } catch (Exception ignored) { }
    }

    static List<Map<String, Object>> tick(OutputStream out) throws Exception {
        List<Map<String, Object>> sent = new ArrayList<>();
        ZonedDateTime now = clock.get();
        if (now.toLocalTime().isBefore(LocalTime.parse(checkHour))) return sent;
        LocalDate today = now.toLocalDate();
        synchronized (LOCK) {
            ensureSchema();
            try (Connection c = open();
                 PreparedStatement ps = c.prepareStatement("SELECT id, area, name, amount, currency, next_due, warn_days FROM bills");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString("id"), area = rs.getString("area"), name = rs.getString("name");
                    LocalDate due = LocalDate.parse(rs.getString("next_due"));
                    long diff = ChronoUnit.DAYS.between(today, due);
                    for (String tok : rs.getString("warn_days").split(",")) {
                        if (tok.isBlank() || Long.parseLong(tok.strip()) != diff) continue;
                        String key = id + ":" + due + ":" + diff;
                        try (PreparedStatement chk = c.prepareStatement("SELECT 1 FROM told WHERE key=?")) {
                            chk.setString(1, key);
                            if (chk.executeQuery().next()) continue;
                        }
                        String when = diff == 0 ? "hoje" : (diff == 1 ? "amanhã" : "em " + diff + " dias");
                        String amt = rs.getObject("amount") == null ? "" : " (" + rs.getString("currency") + " " + round2(rs.getDouble("amount")) + ")";
                        Map<String, Object> note = new LinkedHashMap<>();
                        if (!"owner".equals(area)) note.put("to", area);
                        note.put("icon", "🧾");
                        note.put("text", "Conta vence " + when + ": " + name + amt + " [" + id + "]");
                        sent.add(note);
                        if (out != null) PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(note), SOURCE), out);
                        try (PreparedStatement ins = c.prepareStatement("INSERT OR IGNORE INTO told(key,at) VALUES(?,?)")) {
                            ins.setString(1, key); ins.setString(2, today.toString());
                            ins.executeUpdate();
                        }
                    }
                }
            }
        }
        return sent;
    }
}
