// Included via //SOURCES by WorkflowEngine.java. No JBang header (not an entry point).
// Needs org.xerial:sqlite-jdbc on the classpath (declared by the including entry point).

import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.*;
import java.util.*;

/**
 * WorkflowStore — durable state of the WorkflowEngine (SQLite, WAL).
 *
 * One row per workflow (with its DAG, so it can be rebuilt after a restart) and one row per
 * task (status, output, retry count, and the correlationId of the invoke it is waiting for).
 * The engine writes a task row before publishing its invoke, so a restart always knows which
 * tasks were in flight.
 *
 * Routines (Fase 15): one row per named DAG that the engine runs on a schedule, with the
 * outcome of its last run.
 *
 * All methods are synchronized on the store: one JDBC connection, short statements.
 */
final class WorkflowStore implements AutoCloseable {

    /** A persisted task row. */
    record TaskRow(String taskId, String status, String output, int retryCount, String activeCorrId) {}

    /** A persisted workflow row with its tasks (in DAG order). */
    record WorkflowRow(String workflowId, String correlationId, String sessionId, String originAgent,
                       String status, String dagJson, Map<String, TaskRow> tasks) {}

    /**
     * A routine: a named DAG run as its owner, daily at {@code at} (HH:MM) or every {@code everyHours};
     * {@code sessionId} is the conversation it was saved in (its runs are that conversation's, so the
     * kernel knows whose they are) and {@code person} the id the kernel stamped there (null: none).
     */
    record Routine(String name, String owner, String dagJson, String at, int everyHours, String createdAt,
                   String lastRun, String lastStatus, String lastWorkflow, String lastSummary,
                   int failures, boolean suspended, String sessionId, String person) {}

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS workflows (
                workflow_id    TEXT PRIMARY KEY,
                correlation_id TEXT,
                session_id     TEXT,
                origin_agent   TEXT,
                status         TEXT NOT NULL,
                dag_json       TEXT NOT NULL,
                created_at     INTEGER NOT NULL,
                updated_at     INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS workflow_tasks (
                workflow_id    TEXT NOT NULL REFERENCES workflows(workflow_id) ON DELETE CASCADE,
                task_id        TEXT NOT NULL,
                position       INTEGER NOT NULL,
                status         TEXT NOT NULL,
                output         TEXT,
                retry_count    INTEGER NOT NULL DEFAULT 0,
                active_corr_id TEXT,
                PRIMARY KEY (workflow_id, task_id)
            );
            CREATE INDEX IF NOT EXISTS idx_workflows_status ON workflows(status);
            CREATE TABLE IF NOT EXISTS routines (
                name          TEXT PRIMARY KEY,
                owner         TEXT NOT NULL,
                dag_json      TEXT NOT NULL,
                at            TEXT,
                every_hours   INTEGER NOT NULL DEFAULT 0,
                created_at    TEXT NOT NULL,
                last_run      TEXT,
                last_status   TEXT,
                last_workflow TEXT,
                last_summary  TEXT,
                failures      INTEGER NOT NULL DEFAULT 0,
                suspended     INTEGER NOT NULL DEFAULT 0
            );
            """;

    private final Connection conn;
    private final FileChannel lockChannel;   // holds the single-writer lock for the store's lifetime

    private WorkflowStore(Connection conn, FileChannel lockChannel) { this.conn = conn; this.lockChannel = lockChannel; }

    static WorkflowStore open(Path dbFile) throws Exception { return open(dbFile, 0); }

    /**
     * Opens the database for this engine only. Two engines on one database would both recover
     * and dispatch the same workflows, so the store takes an OS lock on "&lt;db&gt;.lock" and refuses
     * (IllegalStateException) while another engine holds it. The OS frees the lock when its
     * process dies — even on a kill — so a crash never leaves a stale lock. {@code lockWaitMs}
     * lets a restarted engine wait for the old one to finish exiting.
     */
    static WorkflowStore open(Path dbFile, long lockWaitMs) throws Exception {
        Files.createDirectories(dbFile.toAbsolutePath().getParent());
        FileChannel lock = lock(dbFile, lockWaitMs);
        try {
            return new WorkflowStore(connect(dbFile), lock);
        } catch (Exception e) {
            lock.close();
            throw e;
        }
    }

    private static FileChannel lock(Path dbFile, long waitMs) throws Exception {
        Path lockFile = dbFile.resolveSibling(dbFile.getFileName() + ".lock");
        FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        long deadline = System.currentTimeMillis() + waitMs;
        while (true) {
            try {
                if (ch.tryLock() != null) return ch;
            } catch (OverlappingFileLockException sameProcess) { /* held by this JVM: same answer */ }
            if (System.currentTimeMillis() >= deadline) {
                ch.close();
                throw new IllegalStateException("another workflow engine is using " + dbFile.toAbsolutePath());
            }
            Thread.sleep(200);
        }
    }

    private static Connection connect(Path dbFile) throws Exception {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA foreign_keys=ON");
            for (String ddl : SCHEMA.split(";")) if (!ddl.isBlank()) st.execute(ddl);
            addColumnIfMissing(st, "workflows", "origin_agent", "TEXT");   // databases created before it existed
            addColumnIfMissing(st, "routines", "session_id", "TEXT");      // F2: whose conversation a routine runs in
            addColumnIfMissing(st, "routines", "person", "TEXT");
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return c;
    }

    private static void addColumnIfMissing(Statement st, String table, String column, String type) throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) if (column.equalsIgnoreCase(rs.getString("name"))) return;
        }
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    // ── Writes ────────────────────────────────────────────────────────────────

    /** Inserts a workflow and all its tasks (PENDING) in one transaction. */
    synchronized void createWorkflow(String workflowId, String correlationId, String sessionId, String originAgent,
                                     String status, String dagJson, List<String> taskIds) throws SQLException {
        long now = System.currentTimeMillis();
        conn.setAutoCommit(false);
        try (var wf = conn.prepareStatement("""
                     INSERT INTO workflows (workflow_id, correlation_id, session_id, origin_agent,
                                            status, dag_json, created_at, updated_at)
                     VALUES (?,?,?,?,?,?,?,?)""");
             var tk = conn.prepareStatement(
                     "INSERT INTO workflow_tasks (workflow_id, task_id, position, status) VALUES (?,?,?,'PENDING')")) {
            wf.setString(1, workflowId); wf.setString(2, correlationId); wf.setString(3, sessionId);
            wf.setString(4, originAgent); wf.setString(5, status); wf.setString(6, dagJson);
            wf.setLong(7, now); wf.setLong(8, now);
            wf.executeUpdate();
            for (int i = 0; i < taskIds.size(); i++) {
                tk.setString(1, workflowId); tk.setString(2, taskIds.get(i)); tk.setInt(3, i);
                tk.addBatch();
            }
            tk.executeBatch();
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    synchronized void saveTask(String workflowId, String taskId, String status, String output,
                               int retryCount, String activeCorrId) throws SQLException {
        try (var st = conn.prepareStatement("""
                UPDATE workflow_tasks SET status=?, output=?, retry_count=?, active_corr_id=?
                WHERE workflow_id=? AND task_id=?""")) {
            st.setString(1, status); st.setString(2, output); st.setInt(3, retryCount);
            st.setString(4, activeCorrId); st.setString(5, workflowId); st.setString(6, taskId);
            st.executeUpdate();
        }
    }

    synchronized void setWorkflowStatus(String workflowId, String status) throws SQLException {
        try (var st = conn.prepareStatement("UPDATE workflows SET status=?, updated_at=? WHERE workflow_id=?")) {
            st.setString(1, status); st.setLong(2, System.currentTimeMillis()); st.setString(3, workflowId);
            st.executeUpdate();
        }
    }

    /** Deletes finished workflows (anything but RUNNING) not updated for {@code maxAgeMs}. */
    synchronized int pruneFinished(long maxAgeMs) throws SQLException {
        try (var st = conn.prepareStatement("DELETE FROM workflows WHERE status NOT IN ('RUNNING','WAITING') AND updated_at < ?")) {
            st.setLong(1, System.currentTimeMillis() - maxAgeMs);
            return st.executeUpdate();
        }
    }

    // ── Routines ──────────────────────────────────────────────────────────────

    /** Creates or replaces a routine; a replaced one keeps its last run (the schedule goes on) and starts unsuspended. */
    synchronized void saveRoutine(String name, String owner, String dagJson, String at, int everyHours, String now)
            throws SQLException {
        saveRoutine(name, owner, dagJson, at, everyHours, now, null, null);
    }

    /** The same, run in the conversation {@code sessionId} of {@code person} (a replaced one keeps its own). */
    synchronized void saveRoutine(String name, String owner, String dagJson, String at, int everyHours, String now,
                                  String sessionId, String person) throws SQLException {
        try (var st = conn.prepareStatement("""
                INSERT INTO routines (name, owner, dag_json, at, every_hours, created_at, session_id, person) VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT(name) DO UPDATE SET dag_json=excluded.dag_json, at=excluded.at,
                    every_hours=excluded.every_hours, failures=0, suspended=0""")) {
            st.setString(1, name); st.setString(2, owner); st.setString(3, dagJson);
            st.setString(4, at); st.setInt(5, everyHours); st.setString(6, now);
            st.setString(7, sessionId); st.setString(8, person);
            st.executeUpdate();
        }
    }

    synchronized boolean deleteRoutine(String name) throws SQLException {
        try (var st = conn.prepareStatement("DELETE FROM routines WHERE name=?")) {
            st.setString(1, name);
            return st.executeUpdate() > 0;
        }
    }

    /** A run started (status RUNNING, with its workflow) or was refused before starting. */
    synchronized void routineStarted(String name, String when, String status, String workflowId, String summary)
            throws SQLException {
        try (var st = conn.prepareStatement(
                "UPDATE routines SET last_run=?, last_status=?, last_workflow=?, last_summary=? WHERE name=?")) {
            st.setString(1, when); st.setString(2, status); st.setString(3, workflowId);
            st.setString(4, summary); st.setString(5, name);
            st.executeUpdate();
        }
    }

    /**
     * A run ended: a success clears the failure count, anything else adds one, and
     * {@code maxFailures} failures in a row suspend the routine (saving it again resumes it).
     */
    synchronized void routineEnded(String name, String status, String summary, boolean ok, int maxFailures)
            throws SQLException {
        try (var st = conn.prepareStatement("""
                UPDATE routines SET last_status=?, last_summary=?,
                    failures=CASE WHEN ? THEN 0 ELSE failures+1 END WHERE name=?""");
             var sus = conn.prepareStatement("UPDATE routines SET suspended=1 WHERE name=? AND failures>=?")) {
            st.setString(1, status); st.setString(2, summary); st.setBoolean(3, ok); st.setString(4, name);
            st.executeUpdate();
            sus.setString(1, name); sus.setInt(2, maxFailures);
            sus.executeUpdate();
        }
    }

    synchronized Optional<Routine> routine(String name) throws SQLException {
        return routines("WHERE name=?", name).stream().findFirst();
    }

    /** Every routine, by name. */
    synchronized List<Routine> routines() throws SQLException {
        return routines("", null);
    }

    private List<Routine> routines(String where, String arg) throws SQLException {
        var out = new ArrayList<Routine>();
        try (var st = conn.prepareStatement("SELECT name, owner, dag_json, at, every_hours, created_at, last_run,"
                + " last_status, last_workflow, last_summary, failures, suspended, session_id, person FROM routines " + where + " ORDER BY name")) {
            if (arg != null) st.setString(1, arg);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next())
                    out.add(new Routine(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                            rs.getString(10), rs.getInt(11), rs.getInt(12) != 0, rs.getString(13), rs.getString(14)));
            }
        }
        return out;
    }

    // ── Reads ─────────────────────────────────────────────────────────────────

    synchronized Optional<String> status(String workflowId) throws SQLException {
        try (var st = conn.prepareStatement("SELECT status FROM workflows WHERE workflow_id=?")) {
            st.setString(1, workflowId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    /** workflowId → status, most recent first. */
    synchronized Map<String, String> statuses() throws SQLException {
        var out = new LinkedHashMap<String, String>();
        try (var st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT workflow_id, status FROM workflows ORDER BY created_at DESC")) {
            while (rs.next()) out.put(rs.getString(1), rs.getString(2));
        }
        return out;
    }

    /** Every workflow still RUNNING — what a restarted engine must resume. */
    synchronized List<WorkflowRow> running() throws SQLException {
        return rows("status='RUNNING'", null);
    }

    /** Workflows queued behind a resource another workflow holds, oldest first. */
    synchronized List<WorkflowRow> waiting() throws SQLException {
        return rows("status='WAITING'", null);
    }

    /** Workflows that finished DONE, oldest first — what a repeated pattern is looked for in. */
    synchronized List<WorkflowRow> done() throws SQLException {
        return rows("status='DONE'", null);
    }

    /** One workflow with its tasks (any status), if the store still has it. */
    synchronized Optional<WorkflowRow> find(String workflowId) throws SQLException {
        return rows("workflow_id=?", workflowId).stream().findFirst();
    }

    private List<WorkflowRow> rows(String where, String arg) throws SQLException {
        var rows = new ArrayList<WorkflowRow>();
        try (var st = conn.prepareStatement("SELECT workflow_id, correlation_id, session_id, origin_agent, status, dag_json"
                + " FROM workflows WHERE " + where + " ORDER BY created_at")) {
            if (arg != null) st.setString(1, arg);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next())
                    rows.add(new WorkflowRow(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6), new LinkedHashMap<>()));
            }
        }
        try (var st = conn.prepareStatement("""
                SELECT task_id, status, output, retry_count, active_corr_id
                FROM workflow_tasks WHERE workflow_id=? ORDER BY position""")) {
            for (WorkflowRow wf : rows) {
                st.setString(1, wf.workflowId());
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next())
                        wf.tasks().put(rs.getString(1), new TaskRow(rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getInt(4), rs.getString(5)));
                }
            }
        }
        return rows;
    }

    @Override public synchronized void close() throws Exception {
        try { conn.close(); } finally { lockChannel.close(); }   // closing the channel frees the lock
    }
}
