// Shared helper — JDBC SQL safety guards, parameter binding and bounded ResultSet formatting.
// No JBang header (not an entry point). Included via //SOURCES ../../helpers/SqlKit.java.
//SOURCES ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

public final class SqlKit {

    private static final Pattern MUTATING = Pattern.compile(
            "(?i)\\b(ANALYZE|ATTACH|DETACH|INSERT|UPDATE|DELETE|MERGE|REPLACE|UPSERT|DROP|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|COPY|CALL|DO|EXECUTE|PRAGMA|VACUUM|REINDEX|CLUSTER|LOCK|COMMENT|SET)\\b");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

    private SqlKit() {}

    public static String requireIdentifier(String raw, String fieldName) {
        String s = raw == null ? "" : raw.strip();
        if (!IDENTIFIER.matcher(s).matches()) {
            throw new IllegalArgumentException(fieldName + " must match [A-Za-z_][A-Za-z0-9_]*");
        }
        return s;
    }

    public static void requireReadOnlySql(String sql, String capabilityName) {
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
        throw new IllegalArgumentException(capabilityName + " only allows read-only SELECT, WITH or EXPLAIN statements");
    }

    public static void requireSingleStatement(String sql) {
        String stripped = stripCommentsAndStrings(sql).trim();
        if (stripped.isEmpty()) throw new IllegalArgumentException("sql must not be empty");
        String body = stripped.endsWith(";") ? stripped.substring(0, stripped.length() - 1).trim() : stripped;
        if (body.contains(";")) throw new IllegalArgumentException("multiple SQL statements are not allowed");
    }

    /** Strips SQL comments, quoted strings, and identifiers so semicolon/keyword checks cannot be bypassed. */
    public static String stripCommentsAndStrings(String sql) {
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
            } else if (c == '\'' || c == '"' || c == '`') {
                char q = c;
                i++;
                while (i < n) {
                    if (sql.charAt(i) == q && i + 1 < n && sql.charAt(i + 1) == q) { i += 2; continue; }
                    if (sql.charAt(i) == q) { i++; break; }
                    i++;
                }
                out.append(q == '\'' ? " '' " : " id ");
            } else if (c == '[') {
                int end = sql.indexOf(']', i + 1);
                i = end < 0 ? n : end + 1;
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

    private static boolean isDollarTag(String s) {
        if (s.isEmpty()) return true;
        if (!(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) return false;
        for (int i = 1; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_')) return false;
        }
        return true;
    }

    public static List<Object> extractParams(JsonNode paramsNode) {
        if (paramsNode == null || paramsNode.isMissingNode() || paramsNode.isNull()) return List.of();
        if (!paramsNode.isArray()) throw new IllegalArgumentException("params must be an array");
        List<Object> out = new ArrayList<>();
        for (JsonNode p : paramsNode) {
            if (p.isNull()) out.add(null);
            else if (p.isBoolean()) out.add(p.asBoolean());
            else if (p.isIntegralNumber()) out.add(p.asLong());
            else if (p.isFloatingPointNumber()) out.add(p.asDouble());
            else out.add(p.asText());
        }
        return out;
    }

    public static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object v = params.get(i);
            if (v == null) ps.setNull(i + 1, Types.NULL);
            else if (v instanceof Boolean b) ps.setBoolean(i + 1, b);
            else if (v instanceof Long l) ps.setLong(i + 1, l);
            else if (v instanceof Integer n) ps.setInt(i + 1, n);
            else if (v instanceof Double d) ps.setDouble(i + 1, d);
            else ps.setString(i + 1, String.valueOf(v));
        }
    }

    public static ObjectNode runSelect(Connection conn, String sql, List<Object> params,
                                       int maxRows, int timeoutSec, int maxCellChars, String source) throws SQLException {
        ObjectNode res = ToolKit.resultEnvelope(source, ToolKit.UNTRUSTED_DATA_NOTE);
        ArrayNode columns = res.putArray("columns");
        ArrayNode rows = res.putArray("rows");
        boolean truncated = false;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSec);
            ps.setMaxRows(maxRows + 1);
            bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                List<String> colNames = new ArrayList<>(cols);
                for (int c = 1; c <= cols; c++) {
                    String name = meta.getColumnLabel(c);
                    if (name == null || name.isBlank()) name = meta.getColumnName(c);
                    colNames.add(name);
                    columns.add(name);
                }
                while (rs.next()) {
                    if (rows.size() >= maxRows) { truncated = true; break; }
                    ObjectNode row = rows.addObject();
                    for (int c = 1; c <= cols; c++) putCell(row, colNames.get(c - 1), rs.getObject(c), maxCellChars);
                }
            }
        }
        res.put("rowCount", rows.size());
        res.put("truncated", truncated);
        return res;
    }

    public static ObjectNode runExecute(Connection conn, String sql, List<Object> params,
                                        int timeoutSec, String source) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(timeoutSec);
            bindParams(ps, params);
            boolean hasRs = ps.execute();
            int updated = hasRs ? 0 : ps.getUpdateCount();
            conn.commit();
            ObjectNode res = ToolKit.resultEnvelope(source, ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("affectedRows", Math.max(0, updated));
            return res;
        } catch (Exception e) {
            try { conn.rollback(); } catch (Exception ignored) {}
            if (e instanceof SQLException se) throw se;
            throw new SQLException(e);
        }
    }

    private static void putCell(ObjectNode row, String col, Object val, int maxCellChars) {
        switch (val) {
            case null -> row.putNull(col);
            case Boolean b -> row.put(col, b);
            case Integer i -> row.put(col, i);
            case Long l -> row.put(col, l);
            case Short s -> row.put(col, s.intValue());
            case Byte b -> row.put(col, b.intValue());
            case Float f -> row.put(col, f);
            case Double d -> row.put(col, d);
            case BigDecimal bd -> row.put(col, bd);
            case byte[] bytes -> row.put(col, "<" + bytes.length + " bytes>");
            default -> row.put(col, ToolKit.cut(String.valueOf(val), maxCellChars));
        }
    }
}
