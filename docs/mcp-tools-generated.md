# Generated MCP tool reference

Generated from tool definitions; do not edit tool entries manually.

Availability depends on DBA and browser-editor configuration. Definitions never authorize execution.

Database tools are blocking: each call returns its result (approval prompt included). There are no job ids to poll or release.

## `add_project`

Onboard a directory on the server: index it and start watching for changes. Returns the project name when the initial scan is ready (may take time). Rejects duplicate roots and children of onboarded or in-flight roots. Does not require the UI or UI admin mode; projects are session-local.

```json
{ "type": "object",
  "properties": {
    "path": { "type": "string", "minLength": 1,
      "description": "Existing directory on the server machine. Prefer an absolute path; relative paths resolve against the server working directory." } },
  "required": ["path"] }

```

## `analyze_change`

Analyze explicit files, symbol IDs, an exact Git working-tree/revision selection, or proposed database-name changes against the current code index. Returns bounded dependencies, static ORM/SQL mappings, migration references, candidate tests and uncertainty. Git evidence records resolved commits; results still describe the current index and do not access live database catalogs.

```json
{"type":"object","additionalProperties":false,"properties":{"symbols":{"type":"array","maxItems":100,"items":{"type":"string","minLength":1,"maxLength":4096}},"files":{"type":"array","maxItems":100,"items":{"type":"string","minLength":1,"maxLength":4096}},"databaseChanges":{"type":"array","maxItems":100,"items":{"type":"object","additionalProperties":false,"required":["table"],"properties":{"column":{"type":"string","maxLength":128},"schema":{"type":"string","maxLength":128},"table":{"type":"string","maxLength":128},"operation":{"type":"string","enum":["add","alter","remove","rename"]},"newName":{"type":"string","maxLength":128}}}},"git":{"type":"object","additionalProperties":false,"properties":{"kind":{"type":"string","enum":["working_tree","revisions"]},"head":{"type":"string","minLength":1,"maxLength":200},"base":{"type":"string","minLength":1,"maxLength":200}}},"depth":{"type":"integer","minimum":1,"maximum":10,"default":5},"limit":{"type":"integer","minimum":1,"maximum":100,"default":50},"minConfidence":{"type":"number","minimum":0,"maximum":1,"default":0},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `compare_architectural_drift`

Architecture violations vs the code-graph.json blueprint: forbidden module dependencies and module cycles, with witness edges and stable fingerprints.

```json
{"type":"object","properties":{"include":{"type":"array","items":{"type":"string","enum":["layers","cycles"]},"description":"Violation types to report; default both"},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `dba_describe`

Describe database structure without reading row data: no arguments beyond the connection lists schemas; schema lists its tables/views; schema + object returns columns, primary key, foreign keys and indexes. Runs without an approval prompt.

```json
{"type":"object","additionalProperties":false,"properties":{"connection":{"type":"string","minLength":1,"description":"Connection name exactly as listed by dba_list_connections."},"repository":{"type":"string","description":"Repository name; needed only when the connection name exists in several repositories."},"path":{"type":"string","description":"Optional directory inside your repository, used to pick the repository when names repeat."},"database":{"type":"string"},"schema":{"type":"string"},"object":{"type":"string","description":"Table or view name."}},"required":["connection"]}
```

## `dba_execute`

Run SQL on a registered connection and return the results in this call (no job ids, polling or release). Accepts any statement or a multi-statement script. Connections are not read-only to you: SELECT, INSERT/UPDATE/DELETE, DDL and multi-statement scripts may all be submitted. Anything the user has not already allowed opens an approval prompt for the user and this call waits for their decision, then returns the result. Never assume you lack write access; submit the statement and let the user decide. If the result is denied or approval_timeout, do not resubmit; ask the user in chat. Results include per-statement rows (bounded) and update counts; errors include SQLSTATE and the database message.

```json
{"type":"object","additionalProperties":false,"properties":{"connection":{"type":"string","minLength":1,"description":"Connection name exactly as listed by dba_list_connections."},"repository":{"type":"string","description":"Repository name; needed only when the connection name exists in several repositories."},"path":{"type":"string","description":"Optional directory inside your repository, used to pick the repository when names repeat."},"sql":{"type":"string","minLength":1,"description":"SQL for this connection's engine; separate multiple statements with semicolons."},"parameters":{"type":"array","description":"Values for ? markers, in order."},"database":{"type":"string","description":"Database/catalog when different from the connection default."},"schema":{"type":"string","description":"Schema when different from the connection default."},"autoCommit":{"type":"boolean","description":"Commit each statement as it runs (default: one transaction, committed at the end)."},"purpose":{"type":"string","description":"One line shown to the user in the approval prompt."}},"required":["connection","sql"]}
```

## `dba_explain`

Return the estimated execution plan for one SELECT (not executed) with analysis. Uses the same permissions/approval as running the query.

```json
{"type":"object","additionalProperties":false,"properties":{"connection":{"type":"string","minLength":1,"description":"Connection name exactly as listed by dba_list_connections."},"repository":{"type":"string","description":"Repository name; needed only when the connection name exists in several repositories."},"path":{"type":"string","description":"Optional directory inside your repository, used to pick the repository when names repeat."},"sql":{"type":"string","minLength":1},"parameters":{"type":"array"},"database":{"type":"string"},"schema":{"type":"string"},"purpose":{"type":"string"}},"required":["connection","sql"]}
```

## `dba_list_connections`

List the database connections the user registered for application repositories: repository name/path and, per connection, its name, environment (DEV/TEST/STAGE/PROD), engine (SQL dialect) and the user's notes. Never returns credentials, usernames, hosts or URLs. Pass path (your working directory) to see the repository you are working in. Connections are not read-only to you: SELECT, INSERT/UPDATE/DELETE, DDL and multi-statement scripts may all be submitted. Anything the user has not already allowed opens an approval prompt for the user and this call waits for their decision, then returns the result. Never assume you lack write access; submit the statement and let the user decide. If the result is denied or approval_timeout, do not resubmit; ask the user in chat.

```json
{"type":"object","additionalProperties":false,"properties":{"path":{"type":"string","description":"A directory inside the repository you are working on; selects that repository."},"repository":{"type":"string","description":"Repository name (from this tool)."},"environment":{"type":"string","enum":["DEV","TEST","STAGE","PROD"]}},"required":[]}
```

## `dba_native_command`

Run a MongoDB command (Extended JSON document) or a Redis command (argument array) on a registered MongoDB/Redis connection. Reads and writes are submitted for approval like SQL; the call waits and returns the result.

```json
{"type":"object","additionalProperties":false,"properties":{"connection":{"type":"string","minLength":1,"description":"Connection name exactly as listed by dba_list_connections."},"repository":{"type":"string","description":"Repository name; needed only when the connection name exists in several repositories."},"path":{"type":"string","description":"Optional directory inside your repository, used to pick the repository when names repeat."},"command":{"description":"MongoDB command document or Redis argument array."},"database":{"type":"string"},"collection":{"type":"string"},"purpose":{"type":"string"}},"required":["connection","command"]}
```

## `dba_recent_failures`

List recent failed code-graph tool calls (database and graph) with their error, hint and how often each happened. Use it when you are stuck or a call keeps failing.

```json
{"type":"object","additionalProperties":false,"properties":{"tool":{"type":"string"},"hours":{"type":"integer"},"limit":{"type":"integer"}},"required":[]}
```

## `dba_test_connection`

Test a registered connection using exactly the path dba_execute uses; returns ok with product/version and the selected database/schema, or the database's error with guidance.

```json
{"type":"object","additionalProperties":false,"properties":{"connection":{"type":"string","minLength":1,"description":"Connection name exactly as listed by dba_list_connections."},"repository":{"type":"string","description":"Repository name; needed only when the connection name exists in several repositories."},"path":{"type":"string","description":"Optional directory inside your repository, used to pick the repository when names repeat."},"database":{"type":"string"},"schema":{"type":"string"}},"required":["connection"]}
```

## `find_affected_tests`

Recommend candidate tests from explicit file/symbol/database-name changes using bounded indexed dependency paths and confidence. Does not execute tests or claim complete test coverage.

```json
{"type":"object","additionalProperties":false,"properties":{"symbols":{"type":"array","maxItems":100,"items":{"type":"string","minLength":1,"maxLength":4096}},"files":{"type":"array","maxItems":100,"items":{"type":"string","minLength":1,"maxLength":4096}},"databaseChanges":{"type":"array","maxItems":100,"items":{"type":"object","additionalProperties":false,"required":["table"],"properties":{"column":{"type":"string","maxLength":128},"schema":{"type":"string","maxLength":128},"table":{"type":"string","maxLength":128},"operation":{"type":"string","enum":["add","alter","remove","rename"]},"newName":{"type":"string","maxLength":128}}}},"git":{"type":"object","additionalProperties":false,"properties":{"kind":{"type":"string","enum":["working_tree","revisions"]},"head":{"type":"string","minLength":1,"maxLength":200},"base":{"type":"string","minLength":1,"maxLength":200}}},"depth":{"type":"integer","minimum":1,"maximum":10,"default":5},"limit":{"type":"integer","minimum":1,"maximum":100,"default":50},"minConfidence":{"type":"number","minimum":0,"maximum":1,"default":0},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `find_code_smells`

Structural code smells (god class, long method, hub, cyclic files, unstable dependencies...) with the measured evidence behind every finding.

```json
{"type":"object","properties":{"scope":{"type":"string","description":"Glob narrowing the search, e.g. 'src/main/**'"},"smell":{"type":"string","description":"Single detector id, e.g. 'god-class'"},"severity":{"type":"string","enum":["info","warning","error"]},"limit":{"type":"integer","minimum":1,"maximum":200,"default":50},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `find_dead_code`

Symbols with no inbound references, with confidence tiers (reflection/DI are invisible to static analysis — read the caveats).

```json
{"type":"object","properties":{"scope":{"type":"string","description":"Glob narrowing the search, e.g. 'src/main/**'"},"kind":{"type":"string","enum":["function","class","variable"]},"limit":{"type":"integer","minimum":1,"maximum":200,"default":50},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `find_implementations`

Find direct type inheritance or indexed method override/implementation evidence. Includes confidence and coverage limits; this is not exhaustive runtime dispatch.

```json
{"type":"object","additionalProperties":false,"properties":{"symbol_id":{"type":"string","minLength":1,"maxLength":4096},"minConfidence":{"type":"number","minimum":0,"maximum":1,"default":0},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"cursor":{"type":"string","maxLength":16384},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["symbol_id"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `find_references`

Find indexed incoming call/reference/read/write/import relationships, with confidence and exact-versus-containing location precision. Not a complete textual occurrence search.

```json
{"type":"object","additionalProperties":false,"properties":{"symbol_id":{"type":"string","minLength":1,"maxLength":4096},"minConfidence":{"type":"number","minimum":0,"maximum":1,"default":0},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"cursor":{"type":"string","maxLength":16384},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["symbol_id"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_blast_score`

Auditable change-risk score (0-100) for a symbol or file: weighted factors (transitive reach, fan-in, module spread, cross-language reach, test coverage), each itemized.

```json
{"type":"object","properties":{"target":{"type":"string","description":"Symbol ID or repo-relative file path"},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["target"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_call_graph`

Callers (up) and callees (down) of a function, as a compact adjacency graph.

```json
{"type":"object","properties":{"function":{"type":"string","description":"Symbol ID of the function"},"direction":{"type":"string","enum":["up","down","both"],"default":"both"},"depth":{"type":"integer","minimum":1,"maximum":6,"default":2},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["function"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_file_outline`

List indexed declarations in one relative file, with source spans and stable symbol IDs.

```json
{"type":"object","additionalProperties":false,"properties":{"file":{"type":"string","minLength":1,"maxLength":4096},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"cursor":{"type":"string","maxLength":16384},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["file"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_impact_radius`

What breaks if this changes: direct and transitive dependents (or dependencies) of a symbol or file, compressed to counts and spread.

```json
{"type":"object","properties":{"target":{"type":"string","description":"Symbol ID or repo-relative file path"},"direction":{"type":"string","enum":["dependents","dependencies","both"],"default":"dependents"},"depth":{"type":"integer","minimum":1,"maximum":10,"default":3},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["target"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_symbol`

Signature, location and dependency counts for a symbol ID (from search_symbols).

```json
{"type":"object","properties":{"symbol_id":{"type":"string","description":"Full symbol ID, e.g. 'java:src/A.java#A.m/1'"},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["symbol_id"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_symbol_context`

Get declarations and optional references, distinct callers/callees, or implementations for 1..20 known symbols in one published generation. Defaults to declarations plus coverage; no source bodies. Use detail=locations when IDs and source locations suffice; it omits display name/kind/signature, never relationship confidence or coverage. One shared result/byte/work budget, not one per symbol. Follow the cursor unchanged; incomplete counts are lower bounds.

```json
{"type":"object","additionalProperties":false,"required":["symbol_ids","project"],"properties":{"symbol_ids":{"type":"array","minItems":1,"maxItems":20,"uniqueItems":true,"items":{"type":"string","minLength":1,"maxLength":4096}},"include":{"type":"array","minItems":1,"maxItems":5,"uniqueItems":true,"default":["declaration"],"items":{"type":"string","enum":["declaration","references","callers","callees","implementations"]}},"detail":{"type":"string","enum":["full","locations"],"default":"full"},"minConfidence":{"type":"number","minimum":0,"maximum":1,"default":0},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"cursor":{"type":"string","maxLength":16384},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Exact onboarded project name; required for bundled evidence.","minLength":1}},"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `get_workspace_context`

Get bounded project and repository summaries without connecting to databases.

```json
{"type":"object","additionalProperties":false,"properties":{"cursor":{"type":"string"},"limit":{"type":"integer"}},"required":[]}
```

## `index_status`

Observe published index freshness without renewing project TTL. Optionally wait up to 5 seconds for an index instance/generation and up to 20 exact file hashes or deletions. Timeout is not success; no read lock is held while waiting.

```json
{"type":"object","additionalProperties":false,"properties":{"indexInstanceId":{"type":"string","format":"uuid","description":"Instance from an earlier status; a replacement index is rejected."},"minGeneration":{"type":"integer","minimum":0,"description":"Minimum published generation. Requires indexInstanceId."},"waitMillis":{"type":"integer","minimum":0,"maximum":5000,"default":0},"files":{"type":"array","minItems":1,"maxItems":20,"items":{"type":"object","additionalProperties":false,"required":["path"],"properties":{"path":{"type":"string","minLength":1,"maxLength":4096},"sha256":{"type":"string","pattern":"^[a-fA-F0-9]{64}$","description":"SHA-256 of UTF-8 decoded source, re-encoded as UTF-8."},"deleted":{"type":"boolean","const":true}},"oneOf":[{"required":["sha256"],"not":{"required":["deleted"]}},{"required":["deleted"],"not":{"required":["sha256"]}}]}},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"dependentRequired":{"minGeneration":["indexInstanceId"]}}
```

## `list_projects`

Ready projects plus a separate onboarding array with initial-scan phase/counts. Only projects are queryable; polling does not renew TTL. Pass a ready name as the 'project' parameter of other tools.

```json
{ "type": "object", "properties": {} }
```

## `reindex`

Trigger re-indexing (async; poll index_status). Optional path narrows the scope.

```json
{"type":"object","properties":{"path":{"type":"string","description":"Repo-relative path to re-index; omit for full"},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}}}
```

## `remove_project`

Remove a project from this server: drops its in-memory graph and stops its file watcher. Never touches source on disk.

```json
{ "type": "object",
  "properties": {
    "project": { "type": "string", "description": "Project name (see list_projects)" } },
  "required": ["project"] }

```

## `resolve_symbol_at_position`

Resolve indexed reference-expression candidates at a 1-based position, or return containing declarations when no reference is indexed. Confidence and range precision are explicit; this is not a token-level language server.

```json
{"type":"object","additionalProperties":false,"properties":{"file":{"type":"string","minLength":1,"maxLength":4096},"line":{"type":"integer","minimum":1},"column":{"type":"integer","minimum":1,"default":1},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"cursor":{"type":"string","maxLength":16384},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["file","line"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

## `search_symbols`

Find symbols by name to obtain stable IDs and declaration locations for symbol-based navigation. Case-insensitive substring match over simple and qualified names. Optional cursors expire after five minutes; restart discovery when the index generation changes.

```json
{"type":"object","properties":{"query":{"type":"string","description":"Name or qualified-name substring, e.g. 'Service.validate'"},"kind":{"type":"string","enum":["function","class","file","variable"]},"lang":{"type":"string","description":"Language id, e.g. java, ts, js, py"},"cursor":{"type":"string","maxLength":16384,"description":"Opaque continuation from this exact query and project; does not retain a graph generation."},"limit":{"type":"integer","minimum":1,"maximum":100,"default":20},"expectedIndexInstance":{"type":"string","format":"uuid","description":"Index instance returned by index_status; protects against removal/re-onboarding."},"expectedGeneration":{"type":"integer","minimum":0,"description":"Require this exact published generation. Requires expectedIndexInstance; mismatches never execute."},"project":{"type":"string","description":"Project to query. If omitted, the first onboarded project is used; call list_projects to see available names."}},"required":["query"],"dependentRequired":{"expectedGeneration":["expectedIndexInstance"]}}
```

