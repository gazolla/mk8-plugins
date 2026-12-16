# tool-sqlite — Native SQLite JDBC Tool

Native MK8 tool for local SQLite databases in-process via JDBC (`org.xerial:sqlite-jdbc`) with zero external `sqlite3` CLI required.

## Setup & Onboarding

- **No Vault secrets required.**
- **Optional environment variable (`envFrom`)**:
  - `SQLITE_DB_PATH`: default SQLite database path relative to the caller's authorized MK8 workspace (e.g., `app.db` or `data/notes.sqlite`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `defaultDbPath`, `allowedExtensions` (`.db`, `.sqlite`, `.sqlite3`), `queryTimeoutSeconds`, `defaultMaxRows`, `maxRowsLimit`, `maxExportRows`, `maxImportRows`, `maxCellChars`, `allowWriteStatements`, `allowCreateDatabase`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.sqlite.schema` `{op: "tables|describe|indexes|views", database?, table?}` — inspects SQLite metadata (`sqlite_master` / `PRAGMA table_info`) with identifier validation.
- `tool.sqlite.query` `{sql, database?, params?, maxRows?, timeoutSeconds?}` — executes a single read-only `SELECT`, `WITH`, or non-mutating `EXPLAIN` statement via `PreparedStatement`.
- `tool.sqlite.export` `{sql, output, database?, params?, format?, maxRows?, timeoutSeconds?, announce?}` — exports query results directly to a `.csv` or `.json` file in the workspace without passing large result sets through LLM context.

### Write (`guarded: true`, `sensitive: true`, tags `database`/`filesystem`)
- `tool.sqlite.execute` `{sql, database?, params?, timeoutSeconds?}` — runs a single parameterized write/DDL statement inside an explicit transaction with rollback on error, announcing new DB files to the workspace.
- `tool.sqlite.import_csv` `{file, table, database?, mode?, delimiter?, createIfMissing?, maxRows?, timeoutSeconds?}` — bulk-imports a workspace `.csv` file into SQLite inside one transaction.

## Safety

- Every database path is strictly confined to the caller's authorized `Workspace` area and checked against path traversal, symlinks, `:memory:`/`file:` URIs, and disallowed extensions.
- `schema` and `query` enforce both SQL keyword/comment/multi-statement guards (`SqlKit`) and SQLite engine-level `PRAGMA query_only = ON` + read-only `SQLiteConfig`.
- Query results carry the untrusted external-data `notice`.
