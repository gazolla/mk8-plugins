// Included via //SOURCES by ContextPlugin.java. No JBang header (not an entry point).
// Needs org.xerial:sqlite-jdbc on the classpath (declared by the including entry point).

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MemoryIndex — full-text search (SQLite FTS5) over the steward's journal.
 *
 * Journal.md is the source of truth (human-readable, append-only); this index is derived from
 * it. Only ContextPlugin writes either, under one lock, so they cannot diverge: each new entry
 * goes to both, and {@link #sync} rebuilds the index from the journal whenever the counts differ
 * (a crash between the two writes, a deleted database, a journal from before the index existed).
 *
 * Accents are folded (unicode61 remove_diacritics 2) and every query word is a prefix, so
 * "relatorio cripto" finds "Relatório de criptomoedas". Results are ranked by bm25.
 */
final class MemoryIndex implements AutoCloseable {

    /** One journal entry; goal = the Pasta of the goal it belongs to ("" for none). */
    record Entry(String ts, String kind, String content, String goal) {
        Entry(String ts, String kind, String content) { this(ts, kind, content, ""); }
    }

    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
    private final Connection conn;

    private MemoryIndex(Connection conn) { this.conn = conn; }

    static MemoryIndex open(Path dbFile) throws Exception {
        Files.createDirectories(dbFile.toAbsolutePath().getParent());
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            // An index from before entries had a goal is dropped: sync rebuilds it from the journal.
            boolean hasGoal = false, exists = false;
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(memory)")) {
                while (rs.next()) { exists = true; hasGoal |= "goal".equals(rs.getString("name")); }
            }
            if (exists && !hasGoal) st.execute("DROP TABLE memory");
            st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS memory USING fts5("
                     + "ts UNINDEXED, kind, content, goal UNINDEXED, tokenize = 'unicode61 remove_diacritics 2')");
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return new MemoryIndex(c);
    }

    synchronized int count() throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT count(*) FROM memory")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    synchronized void add(Entry e) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO memory(ts, kind, content, goal) VALUES (?,?,?,?)")) {
            ps.setString(1, e.ts()); ps.setString(2, e.kind()); ps.setString(3, e.content()); ps.setString(4, e.goal());
            ps.executeUpdate();
        }
    }

    /** Makes the index hold exactly {@code journal}; returns true when it had to rebuild. */
    synchronized boolean sync(List<Entry> journal) throws SQLException {
        if (count() == journal.size()) return false;
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM memory");
            for (Entry e : journal) add(e);
            conn.commit();
        } catch (SQLException ex) {
            conn.rollback();
            throw ex;
        } finally {
            conn.setAutoCommit(true);
        }
        return true;
    }

    /** The {@code k} entries most relevant to {@code query} (any word, as prefix), best first. */
    synchronized List<Entry> search(String query, int k) throws SQLException {
        return search(query, k, null, null);
    }

    /**
     * With {@code kind} (and/or {@code goal}), only entries of that kind (or goal): the most
     * relevant first, then — when fewer than k match the words — the most recent such entries. A learning written in general
     * words ("prices vary between shops") is found by a goal that never uses them.
     */
    synchronized List<Entry> search(String query, int k, String kind, String goal) throws SQLException {
        boolean byKind = kind != null && !kind.isBlank(), byGoal = goal != null && !goal.isBlank();
        String filter = (byKind ? " AND kind = ?" : "") + (byGoal ? " AND goal = ?" : "");
        List<String> values = new ArrayList<>();
        if (byKind) values.add(kind);
        if (byGoal) values.add(goal);
        String match = matchExpression(query);
        List<Entry> found = new ArrayList<>();
        if (!match.isEmpty()) {
            List<String> params = new ArrayList<>(List.of(match));
            params.addAll(values);
            collect(found, "SELECT ts, kind, content, goal FROM memory WHERE memory MATCH ?" + filter
                    + " ORDER BY bm25(memory) LIMIT ?", k, params);
        }
        if ((byKind || byGoal) && found.size() < k)
            collect(found, "SELECT ts, kind, content, goal FROM memory WHERE 1=1" + filter + " ORDER BY rowid DESC LIMIT ?", k, values);
        return found;
    }

    /** Runs a query whose last parameter is the limit, adding the entries not yet in {@code found}. */
    private void collect(List<Entry> found, String sql, int k, List<String> params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            ps.setInt(params.size() + 1, k);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < k) {
                    Entry e = new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
                    if (!found.contains(e)) found.add(e);
                }
            }
        }
    }

    /**
     * Free text → FTS5 expression, OR-ed per whitespace-separated term, every token quoted (no
     * operator injection). A plain word is a prefix ("cripto"*); a term made of several tokens —
     * an id such as a workflow UUID or "JEP-480" — is an exact phrase, so it matches only itself.
     */
    static String matchExpression(String query) {
        StringJoiner j = new StringJoiner(" OR ");
        for (String term : (query == null ? "" : query).split("\\s+")) {
            List<String> tokens = new ArrayList<>();
            Matcher m = TOKEN.matcher(term);
            while (m.find()) tokens.add(m.group());
            if (tokens.size() > 1)                                  j.add("\"" + String.join(" ", tokens) + "\"");
            else if (tokens.size() == 1 && tokens.get(0).length() >= 2) j.add("\"" + tokens.get(0) + "\"*");
        }
        return j.toString();
    }

    @Override public synchronized void close() throws SQLException { conn.close(); }
}
