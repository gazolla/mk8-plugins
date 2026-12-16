///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.xerial:sqlite-jdbc:3.55.0.0
//DEPS org.apache.commons:commons-csv:1.14.1
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/SqlKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.apache.commons.csv.*;
import org.sqlite.SQLiteConfig;

/**
 * SqliteTool — native SQLite JDBC tool (zero external sqlite3 CLI).
 *
 * Confines every database and CSV/JSON import-export file inside the caller's authorized MK8
 * workspace area, enforces SQLite read-only mode + SQL AST/comment guards on schema/query/export,
 * and runs parameterized writes and CSV imports in transactions under guarded approval.
 */
public class SqliteTool {

    static final String PREFIX = "capability.tool.sqlite.";
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "schema",     SqliteTool::schema,
            PREFIX + "query",      SqliteTool::query,
            PREFIX + "export",     SqliteTool::exportFile,
            PREFIX + "execute",    SqliteTool::execute,
            PREFIX + "import_csv", SqliteTool::importCsv
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, SqliteTool::handle);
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
        String table = ToolKit.optStr(in, "table", "");
        if ("describe".equals(op) && table.isEmpty()) throw new IllegalArgumentException("table is required for describe");

        Path db = resolveDbPath(in, true);
        int timeoutSec = ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300);
        int maxRows = ToolKit.cfgInt(config, "maxRowsLimit", 1000, 1, 5000);
        int maxCell = ToolKit.cfgInt(config, "maxCellChars", 1000, 100, 10_000);

        try (Connection conn = openSqlite(db, true, timeoutSec)) {
            String sql;
            List<Object> params;
            switch (op) {
                case "tables" -> {
                    sql = "SELECT name, type FROM sqlite_master WHERE type IN ('table', 'view') "
                        + "AND name NOT LIKE 'sqlite_%' ORDER BY name";
                    params = List.of();
                }
                case "describe" -> {
                    String safeTable = SqlKit.requireIdentifier(table, "table");
                    ObjectNode check = SqlKit.runSelect(conn,
                            "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name = ?",
                            List.of(safeTable), 1, timeoutSec, maxCell, "tool-sqlite");
                    if (check.path("rowCount").asInt(0) == 0) {
                        throw new IllegalArgumentException("table or view not found: " + safeTable);
                    }
                    sql = "PRAGMA table_info(\"" + safeTable + "\")";
                    params = List.of();
                }
                case "indexes" -> {
                    if (table.isEmpty()) {
                        sql = "SELECT name, tbl_name AS table_name, sql FROM sqlite_master "
                            + "WHERE type = 'index' AND name NOT LIKE 'sqlite_autoindex_%' ORDER BY tbl_name, name";
                        params = List.of();
                    } else {
                        sql = "SELECT name, tbl_name AS table_name, sql FROM sqlite_master "
                            + "WHERE type = 'index' AND tbl_name = ? ORDER BY name";
                        params = List.of(SqlKit.requireIdentifier(table, "table"));
                    }
                }
                default -> {
                    sql = "SELECT name, sql FROM sqlite_master WHERE type = 'view' ORDER BY name";
                    params = List.of();
                }
            }
            ObjectNode res = SqlKit.runSelect(conn, sql, params, maxRows, timeoutSec, maxCell, "tool-sqlite");
            res.put("op", op);
            res.put("database", db.getFileName().toString());
            if (!table.isEmpty()) res.put("table", table);
            return res;
        }
    }

    static Object query(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String sql = ToolKit.reqStr(in, "sql");
        SqlKit.requireReadOnlySql(sql, "tool.sqlite.query");
        List<Object> params = SqlKit.extractParams(in.path("params"));
        Path db = resolveDbPath(in, true);

        int maxCap = ToolKit.cfgInt(config, "maxRowsLimit", 1000, 1, 10_000);
        int defMax = ToolKit.cfgInt(config, "defaultMaxRows", 100, 1, maxCap);
        int maxRows = ToolKit.optInt(in, "maxRows", defMax, 1, maxCap);
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);
        int maxCell = ToolKit.cfgInt(config, "maxCellChars", 1000, 100, 10_000);

        try (Connection conn = openSqlite(db, true, timeoutSec)) {
            return SqlKit.runSelect(conn, sql, params, maxRows, timeoutSec, maxCell, "tool-sqlite");
        }
    }

    static Object exportFile(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String sql = ToolKit.reqStr(in, "sql");
        SqlKit.requireReadOnlySql(sql, "tool.sqlite.export");
        String outArg = ToolKit.reqStr(in, "output");
        String fmt = ToolKit.optStr(in, "format",
                outArg.toLowerCase(Locale.ROOT).endsWith(".json") ? "json" : "csv").toLowerCase(Locale.ROOT);
        if (!Set.of("csv", "json").contains(fmt)) throw new IllegalArgumentException("format must be csv or json");

        Path db = resolveDbPath(in, true);
        Path outFile = resolveWorkspaceFile(outArg, List.of(".csv", ".json"), false);
        List<Object> params = SqlKit.extractParams(in.path("params"));

        int maxCap = ToolKit.cfgInt(config, "maxExportRows", 10_000, 1, 100_000);
        int maxRows = ToolKit.optInt(in, "maxRows", maxCap, 1, maxCap);
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);
        int maxCell = ToolKit.cfgInt(config, "maxCellChars", 4000, 100, 50_000);
        boolean announce = ToolKit.optBool(in, "announce", true);

        ObjectNode data;
        try (Connection conn = openSqlite(db, true, timeoutSec)) {
            data = SqlKit.runSelect(conn, sql, params, maxRows, timeoutSec, maxCell, "tool-sqlite");
        }

        if (outFile.getParent() != null) Files.createDirectories(outFile.getParent());
        Path tmp = Files.createTempFile(outFile.getParent(), ".export-", ".tmp");
        try {
            if ("json".equals(fmt)) {
                ArrayNode rows = (ArrayNode) data.path("rows");
                Files.writeString(tmp, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(rows), StandardCharsets.UTF_8);
            } else {
                List<String> cols = new ArrayList<>();
                data.path("columns").forEach(c -> cols.add(c.asText()));
                try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
                     CSVPrinter printer = new CSVPrinter(w, CSVFormat.DEFAULT.builder().setHeader(cols.toArray(String[]::new)).get())) {
                    for (JsonNode row : data.path("rows")) {
                        List<Object> vals = new ArrayList<>(cols.size());
                        for (String col : cols) {
                            JsonNode v = row.get(col);
                            vals.add(v == null || v.isNull() ? "" : v.asText());
                        }
                        printer.printRecord(vals);
                    }
                }
            }
            Workspace.copyAtomic(tmp, outFile);
        } finally {
            Files.deleteIfExists(tmp);
        }

        if (announce && out != null) Workspace.announce(outFile, ev, "tool-sqlite", out);
        ObjectNode res = ToolKit.resultEnvelope("tool-sqlite", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("output", relDisplay(outFile));
        res.put("format", fmt);
        res.put("rowCount", data.path("rowCount").asInt(0));
        res.put("truncated", data.path("truncated").asBoolean(false));
        res.put("bytes", Files.size(outFile));
        return res;
    }

    static Object execute(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        if (!ToolKit.cfgBool(config, "allowWriteStatements", true)) {
            throw new IllegalStateException("write statements are disabled by config.allowWriteStatements");
        }
        String sql = ToolKit.reqStr(in, "sql");
        SqlKit.requireSingleStatement(sql);
        List<Object> params = SqlKit.extractParams(in.path("params"));
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);

        boolean allowCreate = ToolKit.cfgBool(config, "allowCreateDatabase", true);
        Path db = resolveDbPath(in, !allowCreate);
        boolean existed = Files.exists(db);
        if (!existed && db.getParent() != null) Files.createDirectories(db.getParent());

        try (Connection conn = openSqlite(db, false, timeoutSec)) {
            ObjectNode res = SqlKit.runExecute(conn, sql, params, timeoutSec, "tool-sqlite");
            res.put("database", db.getFileName().toString());
            if (!existed && out != null) Workspace.announce(db, ev, "tool-sqlite", out);
            return res;
        }
    }

    static Object importCsv(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        if (!ToolKit.cfgBool(config, "allowWriteStatements", true)) {
            throw new IllegalStateException("write statements are disabled by config.allowWriteStatements");
        }
        Path csvPath = resolveWorkspaceFile(ToolKit.reqStr(in, "file"), List.of(".csv"), true);
        String table = SqlKit.requireIdentifier(ToolKit.reqStr(in, "table"), "table");
        String mode = ToolKit.optStr(in, "mode", "insert").toLowerCase(Locale.ROOT);
        if (!Set.of("insert", "replace", "ignore").contains(mode)) {
            throw new IllegalArgumentException("mode must be insert, replace, or ignore");
        }
        String delimStr = ToolKit.optStr(in, "delimiter", ",");
        char delim = delimStr.isEmpty() ? ',' : delimStr.charAt(0);
        boolean createIfMissing = ToolKit.optBool(in, "createIfMissing", true);
        int maxCap = ToolKit.cfgInt(config, "maxImportRows", 5000, 1, 50_000);
        int maxRows = ToolKit.optInt(in, "maxRows", maxCap, 1, maxCap);
        int timeoutSec = ToolKit.optInt(in, "timeoutSeconds",
                ToolKit.cfgInt(config, "queryTimeoutSeconds", 30, 1, 300), 1, 300);

        boolean allowCreate = ToolKit.cfgBool(config, "allowCreateDatabase", true);
        Path db = resolveDbPath(in, !allowCreate);
        boolean existed = Files.exists(db);
        if (!existed && db.getParent() != null) Files.createDirectories(db.getParent());

        int imported = 0;
        List<String> cols = new ArrayList<>();
        try (Reader r = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8);
             CSVParser parser = CSVFormat.DEFAULT.builder().setDelimiter(delim).setHeader().setSkipHeaderRecord(true).get().parse(r);
             Connection conn = openSqlite(db, false, timeoutSec)) {
            List<String> headers = parser.getHeaderNames();
            if (headers == null || headers.isEmpty()) throw new IllegalArgumentException("CSV file has no header row");
            for (String h : headers) cols.add(SqlKit.requireIdentifier(h.strip(), "column"));

            if (createIfMissing) {
                String ddlCols = String.join(", ", cols.stream().map(c -> "\"" + c + "\" TEXT").toList());
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(timeoutSec);
                    st.execute("CREATE TABLE IF NOT EXISTS \"" + table + "\" (" + ddlCols + ")");
                }
            }

            String verb = switch (mode) {
                case "replace" -> "INSERT OR REPLACE INTO";
                case "ignore"  -> "INSERT OR IGNORE INTO";
                default        -> "INSERT INTO";
            };
            String colList = String.join(", ", cols.stream().map(c -> "\"" + c + "\"").toList());
            String qMarks = String.join(", ", Collections.nCopies(cols.size(), "?"));
            String insertSql = verb + " \"" + table + "\" (" + colList + ") VALUES (" + qMarks + ")";

            try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                ps.setQueryTimeout(timeoutSec);
                for (CSVRecord rec : parser) {
                    if (imported >= maxRows) {
                        throw new IllegalArgumentException("CSV row count exceeds maxRows limit (" + maxRows + ")");
                    }
                    for (int i = 0; i < cols.size(); i++) {
                        String val = i < rec.size() ? rec.get(i) : "";
                        ps.setString(i + 1, val);
                    }
                    ps.addBatch();
                    imported++;
                    if (imported % 250 == 0) ps.executeBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (Exception e) {
                try { conn.rollback(); } catch (Exception ignored) {}
                throw e;
            }
        }

        if (!existed && out != null) Workspace.announce(db, ev, "tool-sqlite", out);
        ObjectNode res = ToolKit.resultEnvelope("tool-sqlite", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("database", db.getFileName().toString());
        res.put("table", table);
        res.put("mode", mode);
        res.put("rowsImported", imported);
        res.set("columns", KernelEvent.MAPPER.valueToTree(cols));
        return res;
    }

    // ── Path confinement & JDBC connection ───────────────────────────────────

    static Path resolveDbPath(JsonNode in, boolean mustExist) throws IOException {
        String raw = ToolKit.optStr(in, "database", ToolKit.cfgStr(config, "defaultDbPath", "SQLITE_DB_PATH", ""));
        if (raw.isEmpty()) throw new IllegalArgumentException("database path is required (or set SQLITE_DB_PATH)");
        List<String> exts = ToolKit.cfgStrList(config, "allowedExtensions", List.of(".db", ".sqlite", ".sqlite3"));
        return resolveWorkspaceFile(raw, exts, mustExist);
    }

    static Path resolveWorkspaceFile(String raw, List<String> allowedExts, boolean mustExist) throws IOException {
        String norm = raw.replace('\\', '/').strip();
        if (norm.contains("\0") || norm.startsWith(":memory:") || norm.startsWith("file:")) {
            throw new SecurityException("only workspace file paths are allowed");
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        if (allowedExts.stream().noneMatch(ext -> lower.endsWith(ext.toLowerCase(Locale.ROOT)))) {
            throw new IllegalArgumentException("filename must end with one of " + allowedExts + ": " + raw);
        }

        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        Path resolved = Workspace.resolve(payload, norm);
        Path areaRoot = Workspace.locate(payload, norm).root().toAbsolutePath().normalize();
        if (Files.exists(areaRoot)) areaRoot = areaRoot.toRealPath().normalize();

        if (Files.exists(resolved)) {
            Path real = resolved.toRealPath().normalize();
            if (!real.startsWith(areaRoot)) throw new SecurityException("symlink escapes workspace: " + raw);
            if (!Files.isRegularFile(real)) throw new IllegalArgumentException("path is not a regular file: " + raw);
            return real;
        }
        if (mustExist) throw new IllegalArgumentException("file not found in workspace: " + raw);
        Path ancestor = resolved.getParent();
        while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
        if (ancestor != null && !ancestor.toRealPath().normalize().startsWith(areaRoot)) {
            throw new SecurityException("parent directory escapes workspace: " + raw);
        }
        return resolved;
    }

    static String relDisplay(Path p) {
        try {
            Path root = Workspace.locate(ToolKit.CURRENT_PAYLOAD.get(), "").root().toAbsolutePath().normalize();
            if (Files.exists(root)) root = root.toRealPath().normalize();
            return root.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (Exception e) {
            return p.getFileName().toString();
        }
    }

    static Connection openSqlite(Path db, boolean readOnly, int timeoutSec) throws SQLException {
        SQLiteConfig sc = new SQLiteConfig();
        sc.setReadOnly(readOnly);
        sc.setBusyTimeout(Math.max(1000, timeoutSec * 1000));
        sc.enforceForeignKeys(true);
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath().normalize(), sc.toProperties());
        try (Statement st = conn.createStatement()) {
            st.execute(readOnly ? "PRAGMA query_only = ON" : "PRAGMA foreign_keys = ON");
        }
        if (!readOnly) conn.setAutoCommit(false);
        return conn;
    }
}
