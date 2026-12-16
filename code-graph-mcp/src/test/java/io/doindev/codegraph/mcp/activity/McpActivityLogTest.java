package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.doindev.codegraph.tools.ToolResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class McpActivityLogTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    private McpActivityLog open(ActivitySettings settings) throws Exception {
        return new McpActivityLog(directory.resolve("activity.db"), () -> settings, now::get, false);
    }

    private ActivityEntry entry(String tool, String status, String repo) {
        return new ActivityEntry(now.get(), tool, status, 5, status.equals("error") ? "sql_error" : null,
                status.equals("error") ? "syntax error at or near \"LIMT\"" : null, status.equals("error") ? "sig" : null, null,
                repo, repo == null ? null : "repo-" + repo, null, "claude-code", "1.0", "abc", "{\"sql\":\"" + "x".repeat(2000) + "\"}", "{}", 10, 20);
    }

    @Test void recordsQueriesAndRedactsThroughTheRecorder() throws Exception {
        try (var log = open(ActivitySettings.defaults())) {
            var recorder = new McpCallRecorder(log, new ErrorAdvisor(now::get), (tool, args) -> new McpCallRecorder.Repo("r1", "orders-app", null));
            var args = json.createObjectNode().put("connection", "orders").put("sql", "SELECT 1").put("password", "hunter2")
                    .put("url", "jdbc:postgresql://bob:s3cret@db/x");
            var ok = recorder.completed("dba_execute", args, "session-1", "claude-code", "2.0", now.get(), 12, ToolResponse.ok("{\"status\":\"ok\",\"statements\":[{\"rows\":[[1]]}]}"));
            assertFalse(ok.json().contains("hint"));
            var failed = recorder.completed("dba_execute", args, "session-1", "claude-code", "2.0", now.get(), 9,
                    ToolResponse.ok("{\"status\":\"error\",\"error\":{\"message\":\"syntax error at or near \\\"LIMIT\\\"\",\"sqlState\":\"42601\"},\"connection\":{\"engine\":\"oracle\"}}"));
            assertTrue(failed.json().contains("FETCH FIRST"), failed.json());
            var again = recorder.completed("dba_execute", args, "session-1", "claude-code", "2.0", now.get(), 9,
                    ToolResponse.ok("{\"status\":\"error\",\"error\":{\"message\":\"syntax error at or near \\\"LIMIT\\\"\",\"sqlState\":\"42601\"},\"connection\":{\"engine\":\"oracle\"}}"));
            assertEquals(2, json.readTree(again.json()).path("repeatCount").asInt(), again.json());
            log.drain();

            var listed = log.list(Map.of("repository", "r1"));
            assertEquals(3, listed.path("items").size());
            long id = listed.path("items").get(0).path("id").asLong();
            var detail = log.get("calls", id).orElseThrow();
            assertEquals("[redacted]", detail.path("arguments").path("password").asText());
            assertFalse(detail.toString().contains("s3cret"), detail.toString());
            assertFalse(detail.toString().contains("hunter2"));
            var groups = log.failureGroups(Map.of());
            assertEquals(1, groups.path("groups").size());
            assertEquals(2, groups.path("groups").get(0).path("count").asInt());
            assertEquals(1, log.list(Map.of("status", "error", "limit", "1")).path("items").size());
            assertTrue(log.list(Map.of("status", "error", "limit", "1")).has("nextBefore"));
            assertEquals("orders-app", log.repositories().get(0).path("name").asText());
        }
    }

    @Test void sizeLimitDropsOldestCallsBeforeFailures() throws Exception {
        var settings = new ActivitySettings(ActivitySettings.MIN_MAX_BYTES, 30, true);
        try (var log = open(settings)) {
            for (int i = 0; i < 40; i++) log.record(entry("search_symbols", i % 10 == 0 ? "error" : "ok", "r1"));
            log.drain();
            long failuresBefore = log.stats().path("failureRows").asLong();
            for (int round = 0; round < 12; round++) {
                for (int i = 0; i < 1000; i++) log.record(entry("search_symbols", "ok", "r1"));
                log.drain();
            }
            var stats = log.stats();
            assertTrue(stats.path("liveBytes").asLong() <= settings.maxBytes(), stats.toString());
            assertTrue(stats.path("pruned").asLong() > 0, stats.toString());
            assertEquals(failuresBefore, stats.path("failureRows").asLong(), "ordinary traffic must not evict failures");
            assertTrue(stats.path("callRows").asLong() > 1000, "only the excess is pruned: " + stats);
            var oldestFirst = log.list(Map.of("limit", "500", "since", "0"));
            long newest = oldestFirst.path("items").get(0).path("id").asLong();
            assertTrue(newest > 12_000, "the newest calls are retained");
            assertTrue(log.list(Map.of("until", String.valueOf(now.get()))).path("items").size() > 0);
        }
    }

    @Test void failuresExpireAfterRetentionAndClearEmptiesTheLog() throws Exception {
        try (var log = open(new ActivitySettings(ActivitySettings.DEFAULT_MAX_BYTES, 30, true))) {
            log.record(entry("dba_execute", "error", null));
            log.drain();
            assertEquals(1, log.stats().path("failureRows").asLong());
            now.addAndGet(TimeUnit.DAYS.toMillis(31));
            log.drain();
            assertEquals(0, log.stats().path("failureRows").asLong());
            assertEquals(1, log.stats().path("callRows").asLong(), "calls are bounded by size, not age");
            assertEquals("Unattributed", log.repositories().get(0).path("name").asText());
            log.clear();
            assertEquals(0, log.stats().path("callRows").asLong());
        }
    }

    @Test void queueNeverBlocksAndSchemaIsVersioned() throws Exception {
        try (var log = open(ActivitySettings.defaults())) {
            for (int i = 0; i < McpActivityLog.QUEUE_CAPACITY + 25; i++) log.record(entry("index_status", "ok", null));
            assertEquals(25, log.stats().path("dropped").asLong());
        }
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("activity.db"));
             var rs = c.createStatement().executeQuery("PRAGMA user_version")) {
            assertTrue(rs.next());
            assertEquals(McpActivityLog.SCHEMA_VERSION, rs.getInt(1));
        }
    }

    @Test void settingsValidateAndMerge() {
        var merged = ActivitySettings.merge(ActivitySettings.defaults(), json.createObjectNode().put("maxBytes", 64L << 20).put("logArguments", false));
        assertEquals(64L << 20, merged.maxBytes());
        assertFalse(merged.logArguments());
        assertThrows(IllegalArgumentException.class, () -> ActivitySettings.merge(merged, json.createObjectNode().put("maxBytes", 1024)));
        assertThrows(IllegalArgumentException.class, () -> ActivitySettings.merge(merged, json.createObjectNode().put("bogus", 1)));
        assertEquals("dba_execute", "dba_execute");
        assertEquals(ErrorAdvisor.signature("t", "c", "Table 'ORDERS_2024' not found at line 42"), ErrorAdvisor.signature("t", "c", "Table 'CUSTOMERS' not found at line 7"));
    }

    @Test void sqlPasswordClausesAndBindValuesAreRedacted() {
        var args = json.createObjectNode().put("sql", "CREATE USER app WITH PASSWORD 'S3cret!'; ALTER USER scott IDENTIFIED BY hunter2;"
                + " CREATE USER y IDENTIFIED WITH mysql_native_password BY 'p@ss'; ALTER ROLE r ENCRYPTED PASSWORD \"dq-secret\"");
        args.putArray("parameters").add("bind-secret").add(4242);
        var redacted = ActivityRedactor.arguments(args);
        String text = redacted.toString();
        for (String secret : new String[] {"S3cret!", "hunter2", "p@ss", "dq-secret", "bind-secret", "4242"}) assertFalse(text.contains(secret), text);
        assertEquals(2, redacted.path("parameters").size(), "only the number of bind values is kept");
        assertTrue(redacted.path("sql").asText().startsWith("CREATE USER app WITH PASSWORD '[redacted]';"), text);
        // A password column is not a password clause.
        assertEquals("SELECT password FROM users", ActivityRedactor.text("SELECT password FROM users"));
    }

    @Test void argumentLoggingOffAlsoCoversFailures() throws Exception {
        var settings = ActivitySettings.merge(ActivitySettings.defaults(), json.createObjectNode().put("logArguments", false));
        try (var log = open(settings)) {
            log.record(entry("dba_execute", "error", "r1"));
            log.drain();
            long failureId = log.failureGroups(Map.of()).path("groups").get(0).path("latestId").asLong();
            var failure = log.get("failures", failureId).orElseThrow();
            assertFalse(failure.toString().contains("xxxx"), "failure rows must not keep arguments: " + failure);
            var call = log.get("calls", log.list(Map.of()).path("items").get(0).path("id").asLong()).orElseThrow();
            assertFalse(call.toString().contains("xxxx"), call.toString());
        }
    }
}
