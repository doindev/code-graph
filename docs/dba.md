# DBA: repository databases for agents

The `/dba` page (served by `cgraph` / `code-graph-http` on the web UI port, default `:8137`) lets
you register application repositories or directories and the database connections that belong to
them. Agents connected over MCP can then run SQL against those connections by name. Every
statement you have not already allowed is shown to you in an approval prompt first.

## Repositories and connections

- **Repositories**: add a directory (type it, or **Browse…** with the same folder picker as the graph page's Add project). A directory inside a git work tree is
  registered as the work-tree root. Stored in `repositories.json` in the DBA directory.
- **Connections**: each belongs to one repository and has a required environment: `DEV`, `TEST`,
  `STAGE` or `PROD`. A repository can have several connections per environment. Names are unique
  within a repository. Optional *default schema* and *notes* (shown to agents).
- **Block all writes**: an optional per-connection switch. When on, agents' non-SELECT
  statements are refused without a prompt. It is off by default: connections are not read-only.
- Connections created before repositories existed are migrated from project bindings (`local`
  becomes `DEV`). Any that cannot be matched are listed under *Connections without a repository*
  until you edit them.

Credentials are kept in the OS vault; the connection editor, driver downloads and connection test
are the same as before (see [connection setup](dba-connections.md) and
[driver downloads](dba-driver-downloads.md)).

## What agents see and can do

| Tool | Purpose |
|---|---|
| `dba_list_connections` | Repositories and their connection **names**, environment, engine and notes. Never URLs, hosts, usernames, credentials or ids. Filters: `path`, `repository`, `environment`; with none, the client's workspace root is used. |
| `dba_execute` | Any SQL, including writes, DDL and `;`-separated scripts. Blocks until approved and finished; returns results per statement. |
| `dba_describe` | Schemas, objects, columns, keys and indexes (no prompt). |
| `dba_explain` | Estimated plan for a SELECT. |
| `dba_test_connection` | Uses the exact open path `dba_execute` uses. |
| `dba_native_command` | MongoDB and Redis connections. |
| `dba_recent_failures` | Recent failed MCP calls with hints, for self-diagnosis. |

Calls are plain request/response: there are no job ids to poll or release, and parallel calls
are fine (up to 16 run at once; the rest queue). Responses carry `status`: `ok`, `denied`,
`approval_timeout`, `cancelled` or `error`. Errors include the database message, `sqlState`,
vendor code and a `hint` when a common mistake is recognised; repeating the same failure adds
`repeatCount`.

## Approvals and remembered permissions

The prompt (desktop window, or the browser modal when the page is open) leads with the
**connection, database, schema and SQL**, the environment (PROD in red) and, for scripts, each
statement marked *allowed* or *needs approval*. Choices:

- **Deny**
- **Allow once**: this call only.
- **Always allow this session**: this exact statement until that agent session ends.
- **Always allow**: this exact statement on this target, for all local agents, until revoked.
- ▾ **Similar statements** (this session / always): the same category of statement on the same
  target, where the engine supports it.
- **Allow SELECTs…**: table, schema, database or connection-wide read permission.

A script runs without a prompt only when every statement is covered. Rules are listed and
revoked on the **Permissions** page. `--yolo` (startup flag) skips prompts entirely.

## Activity log

Every MCP request (code and database tools) is recorded in a SQLite database at
`<code-graph home>/logs/mcp-activity.db`, attributed to a repository where possible:

- `calls`: all requests, pruned oldest-first to stay under the configured size (default
  256 MiB, 16 MiB to 10 GiB).
- `failures`: errors kept for a rolling 30 days (configurable), separate so heavy traffic never
  pushes them out.
- Arguments are redacted (passwords, tokens, URL credentials) and can be turned off; result
  rows are never stored.

Review it on the **Activity** page (filters, details, failures grouped by error, JSON/CSV
export). Size, retention, argument logging and *Clear log* are under **Settings**.

## Settings

All persisted; an explicit command-line flag wins over the saved value.

- **Limits**: maximum SQL size (default 256 KiB, 16 KiB to 4 MiB), agent result rows,
  statement timeout, DBA memory budget.
- **Approvals**: prompt timeout (default 300 s).
- **Activity log**: see above.
- **Agent skills**: install, update or remove the code-graph skill for Claude Code, GitHub
  Copilot, Codex and Windsurf (also `cgraph skills status|install|uninstall`).
- **Driver downloads**: installed Maven (auto-detected, uses your `settings.xml` mirrors,
  proxies and certificates) or embedded Maven Central.

The code-graph root view's project TTL (default 4 h) and graph memory are also persisted, in
`<code-graph home>/settings.json`.
