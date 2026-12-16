# tool-postgres — Native PostgreSQL JDBC Tool

Native MK8 tool for PostgreSQL over JDBC (`org.postgresql:postgresql`, no external `psql` binary required).

## Setup & Onboarding

- **Secret (`POSTGRES_URL`)**: full PostgreSQL URI (`postgresql://user:password@host:5432/dbname?sslmode=require`) or `jdbc:postgresql://...` URL kept encrypted in the Vault.
  - Configure via `jbang mk8 onboard <app>` or in chat when prompted by `secret.elicit`.
- **Optional environment variable (`envFrom`)**:
  - `POSTGRES_SSLMODE`: default `sslmode` appended when `POSTGRES_URL` does not already specify one (e.g. `require`, `verify-full`).
- **Dynamic settings (`plugin.json` -> `config`)**:
  - `connectTimeoutSeconds`, `queryTimeoutSeconds`, `defaultMaxRows`, `maxRowsLimit`, `maxCellChars`, `defaultSchema`, `defaultSslMode`, `allowWriteStatements`.

## Capabilities

### Read (`idempotent: true`, `cacheScope: "session"`)
- `tool.postgres.schema` `{op: "tables|describe|indexes|views", schema?, table?}`
- `tool.postgres.query` `{sql, params?, maxRows?, timeoutSeconds?}`

### Write (`guarded: true`, `sensitive: true`, tag `external`)
- `tool.postgres.execute` `{sql, params?, timeoutSeconds?}`

## Safety

- `tool.postgres.query` rejects multiple statements and non-read-only SQL (`DELETE`, `INSERT`, `UPDATE`, DDL, `EXPLAIN ANALYZE`, etc.) and enforces `conn.setReadOnly(true)` + `SET TRANSACTION READ ONLY`.
- Supports positional `PreparedStatement` binding (`?` + `params`) to prevent SQL injection.
- Credentials live strictly in the Vault/memory and are never echoed in errors or logs.
- Returned rows are marked as untrusted external data (`notice` field).
