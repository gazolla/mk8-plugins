///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.postgresql:postgresql:42.7.4
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * PostgresTool — native PostgreSQL JDBC tool (zero external psql CLI).
 *
 * Uses PreparedStatement binding, strict SQL read-only checks on query, engine-level READ ONLY
 * transaction enforcement, and dynamic limits/defaults from plugin.json "config" + POSTGRES_SSLMODE.
 * Connection string lives in the Vault under POSTGRES_URL and is never logged or echoed.
 */
public class PostgresTool {

    static final String PREFIX = "capability.tool.postgres.";
    static final String SECRET_KEY = "POSTGRES_URL";
    static final Pattern MUTATING = Pattern.compile(
            "(?i)\\b(ANALYZE|INSERT|UPDATE|DELETE|MERGE|UPSERT|DROP|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|COPY|CALL|DO|EXECUTE|VACUUM|REINDEX|CLUSTER|LOCK|COMMENT|SET)\\b");
    static volatile PluginConfig config;

    @FunctionalInterface
    public interface SecretLookup { String get(String key, String sessionId); }

    @FunctionalInterface
    public interface ConnectionOpener { Connection open(ParsedDsn dsn, int connectTimeoutSec) throws SQLException; }

    public record ParsedDsn(String jdbcUrl, String user, String password) {}

    static volatile SecretLookup secretLookup = SecretClient::get;
    static volatile ConnectionOpener opener = PostgresTool::openJdbc;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "schema",  PostgresTool::schema,
            PREFIX + "query",   PostgresTool::query,
            PREFIX + "execute", PostgresTool::execute
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, PostgresTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object schema(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("tables", "describe", "indexes", "views").contains(op)) {
            throw new IllegalArgumentException("unsupported schema op: " + op);
        }
        String defSchema = ToolKit.cfgStr(config, "defaultSchema", null, "public");
        String schema = ToolKit.optStr(in, "schema", defSchema);
        String table = ToolKit.optStr(in, "table", "");
        if ("describe".equals(op) && table.isEmpty()) throw new IllegalArgumentException("table is required for describe");

        int timeoutSec = ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300);
        int maxRows = ToolKit.cfgInt(config, "maxRowsLimit", 1000, 1, 5000);
        try (Connection conn = connect(ev.sessionId(), true)) {
            String sql;
            List<Object> args;
            switch (op) {
                case "tables" -> {
                    sql = "SELECT table_name, table_type FROM information_schema.tables "
                        + "WHERE table_schema = ? ORDER BY table_name";
                    args = List.of(schema);
                }
                case "describe" -> {
                    sql = "SELECT column_name, data_type, is_nullable, column_default, character_maximum_length "
                        + "FROM information_schema.columns WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position";
                    args = List.of(schema, table);
                }
                case "indexes" -> {
                    if (table.isEmpty()) {
                        sql = "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = ? ORDER BY tablename, indexname";
                        args = List.of(schema);
                    } else {
                        sql = "SELECT tablename, indexname, indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = ? ORDER BY indexname";
                        args = List.of(schema, table);
                    }
                }
                default -> {
                    sql = "SELECT table_name AS view_name, view_definition FROM information_schema.views "
                        + "WHERE table_schema = ? ORDER BY table_name";
                    args = List.of(schema);
                }
            }
            ObjectNode res = runSelect(conn, sql, args, maxRows, timeoutSec);
            res.put("op", op);
            res.put("schema", schema);
            if (!table.isEmpty()) res.put("table", table);
            return res;
        }
    }

    static Object query(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String sql = ToolKit.reqStr(in, "sql");
        requireReadOnlySql(sql);
        List<Object> params = extractParams(in.path("params"));
        int maxCap = ToolKit.cfgInt(config, "maxRowsLimit", 1000, 1, 10_000);
        int defMax = ToolKit.cfgInt(config, "defaultMaxRows", 100, 1, maxCap);
        int maxRows = ToolKit.optInt(in, "maxRows", defMax, 1, maxCap);
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);

        try (Connection conn = connect(ev.sessionId(), true)) {
            return runSelect(conn, sql, params, maxRows, timeoutSec);
        }
    }

    static Object execute(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        if (!ToolKit.cfgBool(config, "allowWriteStatements", true)) {
            throw new IllegalStateException("write statements are disabled by config.allowWriteStatements");
        }
        String sql = ToolKit.reqStr(in, "sql");
        requireSingleStatement(sql);
        List<Object> params = extractParams(in.path("params"));
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);

        try (Connection conn = connect(ev.sessionId(), false)) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setQueryTimeout(timeoutSec);
                bindParams(ps, params);
                boolean hasRs = ps.execute();
                int updated = hasRs ? 0 : ps.getUpdateCount();
                conn.commit();
                ObjectNode res = ToolKit.resultEnvelope("tool-postgres", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("affectedRows", Math.max(0, updated));
                return res;
            } catch (Exception e) {
                try { conn.rollback(); } catch (Exception ignored) {}
                throw e;
            }
        }
    }

    // ── SQL & DSN guards ──────────────────────────────────────────────────────

    static void requireReadOnlySql(String sql) {
        String stripped = stripCommentsAndStrings(sql).trim();
        if (stripped.isEmpty()) throw new IllegalArgumentException("sql must not be empty");
        requireSingleStatement(sql);
        String upper = stripped.toUpperCase(Locale.ROOT);
        if (upper.startsWith("SELECT") || upper.startsWith("WITH")) return;
        if (upper.startsWith("EXPLAIN")) {
            if (MUTATING.matcher(upper).find()) {
                throw new IllegalArgumentException("read-only EXPLAIN cannot contain mutating or ANALYZE keywords");
            }
            return;
        }
        throw new IllegalArgumentException("tool.postgres.query only allows read-only SELECT, WITH or EXPLAIN statements");
    }

    static void requireSingleStatement(String sql) {
        String stripped = stripCommentsAndStrings(sql).trim();
        if (stripped.isEmpty()) throw new IllegalArgumentException("sql must not be empty");
        String body = stripped.endsWith(";") ? stripped.substring(0, stripped.length() - 1).trim() : stripped;
        if (body.contains(";")) throw new IllegalArgumentException("multiple SQL statements are not allowed");
    }

    /** Strips SQL comments and string literals so semicolon/keyword checks cannot be fooled or false-positived. */
    static String stripCommentsAndStrings(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        for (int i = 0; i < n; ) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? n : nl + 1;
                out.append(' ');
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
                out.append(' ');
            } else if (c == '\'') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '\'' && i + 1 < n && sql.charAt(i + 1) == '\'') { i += 2; continue; }
                    if (sql.charAt(i) == '\'') { i++; break; }
                    i++;
                }
                out.append(" '' ");
            } else if (c == '"') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '"' && i + 1 < n && sql.charAt(i + 1) == '"') { i += 2; continue; }
                    if (sql.charAt(i) == '"') { i++; break; }
                    i++;
                }
                out.append(" id ");
            } else if (c == '$') {
                int endTag = sql.indexOf('$', i + 1);
                if (endTag > i && isDollarTag(sql.substring(i + 1, endTag))) {
                    String tag = sql.substring(i, endTag + 1);
                    int close = sql.indexOf(tag, endTag + 1);
                    i = close < 0 ? n : close + tag.length();
                    out.append(" '' ");
                } else {
                    out.append(c);
                    i++;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    static boolean isDollarTag(String s) {
        if (s.isEmpty()) return true;
        if (!(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) return false;
        for (int i = 1; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_')) return false;
        }
        return true;
    }

    static ParsedDsn parseDsn(String raw, String defaultSslMode) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty()) throw new IllegalStateException("POSTGRES_URL is not set");
        String urlPart = s.startsWith("jdbc:") ? s.substring("jdbc:".length()) : s;
        if (urlPart.startsWith("postgres://")) urlPart = "postgresql://" + urlPart.substring("postgres://".length());
        if (!urlPart.startsWith("postgresql://")) {
            throw new IllegalArgumentException("POSTGRES_URL must start with postgresql:// or jdbc:postgresql://");
        }
        URI uri = URI.create(urlPart);
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("POSTGRES_URL is missing host");
        int port = uri.getPort();
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/postgres" : uri.getRawPath();
        String query = uri.getRawQuery();
        if (defaultSslMode != null && !defaultSslMode.isBlank()
                && (query == null || !query.toLowerCase(Locale.ROOT).contains("sslmode="))) {
            query = (query == null || query.isBlank())
                    ? "sslmode=" + ToolKit.urlEnc(defaultSslMode)
                    : query + "&sslmode=" + ToolKit.urlEnc(defaultSslMode);
        }
        String jdbc = "jdbc:postgresql://" + host + (port > 0 ? ":" + port : "") + path
                + (query != null && !query.isBlank() ? "?" + query : "");
        String user = null, pass = null;
        String ui = uri.getRawUserInfo();
        if (ui != null && !ui.isEmpty()) {
            int colon = ui.indexOf(':');
            user = decode(colon < 0 ? ui : ui.substring(0, colon));
            if (colon >= 0) pass = decode(ui.substring(colon + 1));
        }
        return new ParsedDsn(jdbc, user, pass);
    }

    static String decode(String s) { return URLDecoder.decode(s, StandardCharsets.UTF_8); }

    // ── Execution helpers ─────────────────────────────────────────────────────

    static Connection connect(String sessionId, boolean readOnly) throws Exception {
        String raw = secretLookup.get(SECRET_KEY, sessionId);
        if (raw == null || raw.isBlank() || "-".equals(raw.strip())) raw = System.getenv(SECRET_KEY);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(SECRET_KEY + " is not set: store your PostgreSQL connection URL in the vault");
        }
        String sslMode = ToolKit.cfgStr(config, "defaultSslMode", "POSTGRES_SSLMODE", "");
        ParsedDsn dsn = parseDsn(raw, sslMode);
        int connTimeout = ToolKit.cfgInt(config, "connectTimeoutSeconds", 10, 1, 60);
        Connection conn = opener.open(dsn, connTimeout);
        conn.setAutoCommit(false);
        if (readOnly) {
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) { st.execute("SET TRANSACTION READ ONLY"); }
        }
        return conn;
    }

    static Connection openJdbc(ParsedDsn dsn, int connectTimeoutSec) throws SQLException {
        Properties props = new Properties();
        if (dsn.user() != null) props.setProperty("user", dsn.user());
        if (dsn.password() != null) props.setProperty("password", dsn.password());
        props.setProperty("connectTimeout", String.valueOf(connectTimeoutSec));
        props.setProperty("ApplicationName", "MK8-Kiwi-PostgresTool");
        return DriverManager.getConnection(dsn.jdbcUrl(), props);
    }

    static ObjectNode runSelect(Connection conn, String sql, List<Object> params, int maxRows, int timeoutSec) throws SQLException {
        int maxCellChars = ToolKit.cfgInt(config, "maxCellChars", 1000, 100, 20_000);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSec);
            ps.setMaxRows(maxRows + 1);
            bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                ObjectNode res = ToolKit.resultEnvelope("tool-postgres", ToolKit.UNTRUSTED_DATA_NOTE);
                ArrayNode colArr = res.putArray("columns");
                List<String> colNames = new ArrayList<>(cols);
                for (int c = 1; c <= cols; c++) {
                    String name = md.getColumnLabel(c);
                    colNames.add(name);
                    colArr.add(name);
                }
                ArrayNode rows = res.putArray("rows");
                boolean truncated = false;
                while (rs.next()) {
                    if (rows.size() >= maxRows) { truncated = true; break; }
                    ObjectNode row = rows.addObject();
                    for (int c = 1; c <= cols; c++) {
                        Object val = rs.getObject(c);
                        if (val == null) row.putNull(colNames.get(c - 1));
                        else if (val instanceof Number n) {
                            if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte)
                                row.put(colNames.get(c - 1), n.longValue());
                            else if (val instanceof Double || val instanceof Float)
                                row.put(colNames.get(c - 1), n.doubleValue());
                            else
                                row.put(colNames.get(c - 1), ToolKit.cut(String.valueOf(val), maxCellChars));
                        } else if (val instanceof Boolean b) {
                            row.put(colNames.get(c - 1), b);
                        } else {
                            row.put(colNames.get(c - 1), ToolKit.cut(String.valueOf(val), maxCellChars));
                        }
                    }
                }
                res.put("rowCount", rows.size());
                res.put("truncated", truncated);
                return res;
            }
        } finally {
            try { conn.rollback(); } catch (Exception ignored) {}
        }
    }

    static List<Object> extractParams(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) return List.of();
        List<Object> out = new ArrayList<>(node.size());
        for (JsonNode n : node) {
            if (n.isNull()) out.add(null);
            else if (n.isBoolean()) out.add(n.asBoolean());
            else if (n.isIntegralNumber()) out.add(n.asLong());
            else if (n.isFloatingPointNumber()) out.add(n.asDouble());
            else out.add(n.asText());
        }
        return out;
    }

    static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object v = params.get(i);
            if (v == null) ps.setNull(i + 1, Types.VARCHAR);
            else ps.setObject(i + 1, v);
        }
    }
}
