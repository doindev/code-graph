package io.doindev.codegraph.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.doindev.codegraph.mcp.activity.ActivitySettings;
import io.doindev.codegraph.mcp.activity.ErrorAdvisor;
import io.doindev.codegraph.mcp.activity.McpActivityLog;
import io.doindev.codegraph.mcp.activity.McpCallRecorder;
import io.doindev.codegraph.tools.ToolResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** dba_recent_failures never shows one caller another session's errors unless it is a trusted local agent. */
class RecentFailuresToolTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach void reset() { CodeGraphMcpServer.recorder(null); }

    @Test void untrustedCallersSeeOnlyTheirOwnSessionsFailures() throws Exception {
        try (var log = new McpActivityLog(directory.resolve("activity.db"), ActivitySettings::defaults)) {
            var recorder = new McpCallRecorder(log, new ErrorAdvisor(), (tool, args) -> new McpCallRecorder.Repo("r1", "orders-app", null));
            CodeGraphMcpServer.recorder(recorder);
            var args = json.createObjectNode().put("connection", "orders").put("sql", "SELECT 1");
            recorder.completed("dba_execute", args, "session-mine", "client", "1", System.currentTimeMillis(), 3,
                    ToolResponse.ok("{\"status\":\"error\",\"error\":{\"message\":\"relation \\\"mine\\\" does not exist\",\"sqlState\":\"42P01\"}}"));
            recorder.completed("dba_execute", args, "session-other", "client", "1", System.currentTimeMillis(), 3,
                    ToolResponse.ok("{\"status\":\"error\",\"error\":{\"message\":\"duplicate key value (email)=(alice@corp.example)\",\"sqlState\":\"23505\"}}"));
            for (int i = 0; i < 100 && log.failureGroups(Map.of()).path("groups").size() < 2; i++) Thread.sleep(50);
            assertEquals(2, log.failureGroups(Map.of()).path("groups").size(), "both failures were recorded");

            var tool = new DbaMcpTools.RecentFailuresTool(null, null);
            JsonNode mine = json.readTree(tool.execute("remote-agent", "session-mine", json.createObjectNode()).json());
            assertEquals(1, mine.path("failures").size(), mine.toPrettyString());
            assertTrue(mine.toString().contains("mine"), mine.toPrettyString());
            assertFalse(mine.toString().contains("alice@corp.example"), "another session's error text must not leak: " + mine);

            JsonNode anonymous = json.readTree(tool.call(json.createObjectNode()).json());
            assertEquals(0, anonymous.path("failures").size(), anonymous.toPrettyString());
        }
    }
}
