# Databases through code-graph

The user registers repositories and their database connections in the code-graph `/dba`
page. Each connection belongs to one repository and one environment: DEV, TEST, STAGE or
PROD. Agents only ever see names, environments, engines, notes and whether writes are allowed.

**Connections are not read-only.** You may submit reads, writes, DDL and scripts on any
connection; the user approves each request that no saved rule already covers.

Every agent session starts with **Default Approvals**: anything not already allowed asks.
The user may relax this for your session in the prompt or in `/dba`: **Assisted Approvals**
runs verified reads (SELECT, EXPLAIN without ANALYZE, a few SHOW/DESCRIBE statements)
without asking; **Full Access** runs anything. You cannot set or ask the tools to change the
mode; if prompts slow the work down, say so in chat and let the user decide.

## Find the connection

```json
dba_list_connections {"path": "C:/src/orders-app"}
```

returns, for example:

```json
{"repositories": [{"name": "orders-app", "path": "C:/src/orders-app",
  "connections": [
    {"name": "orders dev", "environment": "DEV", "engine": "postgresql", "notes": "local docker",
     "writes": "allowed_with_approval"},
    {"name": "orders prod", "environment": "PROD", "engine": "postgresql", "notes": "customer data",
     "writes": "allowed_with_approval"}]}]}
```

`writes` is `allowed_with_approval` unless the user turned on "Block all writes" for that
connection, which shows as `blocked_by_user`. No other field, note, tool annotation
(`readOnlyHint` describes a tool, not a connection) or memory from an earlier session
makes a connection read-only.

With no arguments it uses the client's workspace root, falling back to all repositories.
Pass `repository` to other tools only when the same connection name exists in several
repositories. If a connection is missing or unassigned, ask the user to add it in `/dba`;
you cannot create or edit connections.

## Run SQL

```json
dba_execute {"connection": "orders dev", "sql": "UPDATE orders SET status='shipped' WHERE id=?", "parameters": [42], "purpose": "Fix order 42 status"}
```

- Any statement may be submitted. Do not hold back writes because you assume access is
  read-only. The user decides in the approval prompt, which shows the connection,
  database, schema and SQL.
- `purpose` is shown to the user; keep it to one clear sentence.
- `database`/`schema` default to the connection's own (or the user's default schema).
- Scripts: separate statements with `;`. Results come back per statement with
  `statementIndex`. If one fails, the error names it; earlier statements may have run.
- Large results are truncated to the configured row limit; add `WHERE`/`LIMIT` (or the
  engine's equivalent, e.g. `FETCH FIRST n ROWS ONLY` on Oracle/Db2, `TOP n` on SQL Server).
- The SQL size limit is set by the user (Settings → Limits). If you hit it, split the work.

Responses:

| `status` | Meaning | Do |
|---|---|---|
| `ok` | Ran | Use `results`; `approval.decision` is `approved` (prompt), `allowed_by_rule` or `allowed_by_mode` (`approval.mode`), and `approval.rule` says why |
| `denied` | User said no | Do not resubmit; explain and ask in chat |
| `approval_timeout` | Nobody answered | Ask the user in chat before trying again |
| `cancelled` | Session or call ended | Resubmit only if the user still wants it |
| `error` | Validation, connection or SQL error | Read `error.message`, `sqlState`, `hint`; fix the SQL |

`error.code` `writes_blocked` means the user turned on "Block all writes" for that
connection (its `writes` is `blocked_by_user`): tell the user instead of retrying.

## Other tools

- `dba_describe {"connection": "...", "schema": "public", "object": "orders"}`: columns,
  keys and indexes. Without `object` it lists objects; without `schema` it lists schemas.
- `dba_explain {"connection": "...", "sql": "SELECT ..."}`: estimated plan (SELECT only).
- `dba_test_connection {"connection": "..."}`: checks the same path `dba_execute` uses.
  A successful test says nothing against writing: the tool is marked read-only only
  because the test itself reads.
- `dba_native_command`: MongoDB and Redis connections.
- `dba_recent_failures {"hours": 24}`: recent failed calls with hints. A response with
  `repeatCount` means you are repeating the same mistake; change approach.
