# DBA startup and shutdown cleanup

## Incident recorded: 2026-09-26

The installed application failed during startup while protecting
`~/.code-graph/dba/compare-exports`. Java reported `AccessDeniedException` while
reading that directory's owner (`Files.getOwner`, called by `Profiles.protect`).
A Windows ACL read and a targeted ACL reset were also denied. No application
server was running afterward. The configured hybrid graph budget was accepted as
`1536m` (1,610,612,736 bytes); that is a cache budget, not a total process limit.

The evidence does not establish an outstanding file lock. An access-control or
ownership problem remains possible after a process exits. The inaccessible folder
was not renamed or deleted, and its permissions could not be repaired. Existing
profiles and settings were not replaced. Restoring directory access requires a
separate, authorized repair; restarting or releasing Java handles cannot fix an ACL.

## Lifecycle changes

- DBA resources register ownership immediately during construction. A later startup
  failure closes everything already acquired, including the profile ownership lock.
- Shutdown stops admission and expiry/approval work, cancels query workers, disposes
  queued jobs, closes artifacts and driver pools, and releases directory ownership
  last. A failing cleanup is logged and does not skip subsequent resources.
- Workers receive cancellation and interruption with a five-second termination wait.
  A missed deadline is reported before proceeding with owned-handle/pool cleanup.
- Comparison drafts, previews/downloads, grid exports, and comparison row spools
  track their raw file handles. Shutdown closes those handles even if a consumer is
  blocked writing to an HTTP client. Aborted buffered output is not published.
  Completed artifacts and task-owned temporary paths are then removed.
- In-progress and generation-revalidation spools belong to the comparison budget,
  so shutdown reaches them even if a job has not returned. New file opens and export
  publication are rejected after closure.
- JDBC classloaders close even if pool shutdown fails. HTTP has a JVM shutdown hook,
  and repeated explicit closure is safe. HTTP, MCP, visualization, project registry,
  and workspace cleanup each run even when another stage fails.

Diagnostics go to the application's stderr/startup log. They identify the lifecycle
phase, exception type, and filesystem path where available, without logging JDBC
messages, URLs, SQL or credentials. Access-denied diagnostics explicitly distinguish
filesystem access policy from an established lock conflict.

Graceful shutdown cannot guarantee that an uncooperative third-party driver stops
immediately. Forced process termination or power loss may bypass Java shutdown hooks;
the operating system releases process handles, while temporary-file cleanup may be
left for the next successful startup. Saved database connection permissions are
never broadened as part of shutdown.

## Regression coverage

`ShutdownLifecycleTest` covers early/late startup failure with immediate lock
reacquisition, cleanup exceptions, private diagnostics, held file streams, active
comparison drafts and blocked downloads, comparison spool disposal, cancelled
queued work, repeated close, and immediate runtime restart. `HttpShutdownTest`
checks port/data-directory reuse and a real child JVM's normal-exit shutdown hook.
Comparison, grid-export, connection lifecycle and HTTP/graph regressions run against
disposable test directories; no user database folders need to be modified.

Validation on 2026-09-26: the complete offline DBA suite ran 641 tests with zero
failures/errors and 108 environment-dependent skips. All eight selected HTTP tests
(`HttpShutdownTest`, `DbaMcpHttpTest`, `HybridHttpTest`) passed, including the child
JVM exit check. No user data-directory permission repair was performed.
