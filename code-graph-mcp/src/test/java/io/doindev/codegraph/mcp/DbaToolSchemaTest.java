package io.doindev.codegraph.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DbaToolSchemaTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void theAgentSurfaceIsSmallAndBlocking() {
        Set<String> names = new TreeSet<>();
        DbaMcpTools.definitions().forEach(t -> names.add(t.spec().name()));
        assertEquals(new TreeSet<>(List.of("get_workspace_context", "dba_list_connections", "dba_execute", "dba_describe", "dba_explain",
                "dba_native_command", "dba_test_connection", "dba_recent_failures")), names);
        for (var tool : DbaMcpTools.definitions()) {
            String text = tool.spec().description() + tool.spec().inputSchemaJson();
            for (String gone : List.of("jobId", "dba_job_status", "dba_release_job", "operationId", "connectionId", "bindingId"))
                assertFalse(text.contains(gone), tool.spec().name() + " still mentions " + gone);
        }
    }

    @Test void descriptionsSayWritesAreSubmittedForApprovalNotReadOnly() {
        for (String name : List.of("dba_list_connections", "dba_execute")) {
            String description = DbaMcpTools.definitions().stream().filter(t -> t.spec().name().equals(name)).findFirst().orElseThrow().spec().description();
            assertTrue(description.contains("not read-only"), name);
            assertTrue(description.contains("approval prompt"), name);
            assertFalse(description.toLowerCase(Locale.ROOT).contains("read-only select"), name);
        }
    }

    @Test void readOnlyToolsSayTheConnectionIsNotReadOnly() {
        for (String name : List.of("dba_describe", "dba_explain", "dba_test_connection")) {
            String description = DbaMcpTools.definitions().stream().filter(t -> t.spec().name().equals(name)).findFirst().orElseThrow().spec().description();
            assertTrue(description.contains("not read-only"), name + ": " + description);
        }
    }

    @Test void serverInstructionsTellEveryAgentConnectionsAreNotReadOnly() {
        String withDba = CodeGraphMcpServer.instructions(DbaMcpTools.definitions());
        assertTrue(withDba.contains("NOT read-only"), withDba);
        assertTrue(withDba.contains("blocked_by_user"), withDba);
        assertTrue(withDba.contains("readOnlyHint"), withDba);
        assertFalse(CodeGraphMcpServer.instructions(List.of()).contains("dba_"), "no database text without database tools");
    }

    @Test void schemasAreStrictAndNameConnectionsByName() throws Exception {
        for (var tool : DbaMcpTools.definitions()) {
            var schema = json.readTree(tool.spec().inputSchemaJson());
            assertFalse(schema.path("additionalProperties").asBoolean(true), tool.spec().name());
            if (tool.spec().name().matches("dba_(execute|describe|explain|native_command|test_connection)")) {
                assertTrue(schema.path("required").toString().contains("\"connection\""), tool.spec().name());
                assertTrue(schema.path("properties").has("repository"), tool.spec().name());
            }
        }
        var execute = json.readTree(DbaMcpTools.definitions().stream().filter(t -> t.spec().name().equals("dba_execute")).findFirst().orElseThrow().spec().inputSchemaJson());
        assertFalse(execute.path("properties").path("sql").has("maxLength"), "the SQL limit is a server setting, not a schema constant");
    }
}
