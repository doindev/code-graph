package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/**
 * Read/administer access to the MCP activity log, supplied by the MCP module so the DBA module has no
 * MCP or SQLite dependency. Served under {@code /api/dba/activity} with the DBA browser session.
 */
public interface ActivityLogSource {
    /** Calls (or failures with {@code table=failures}); filters: repository, tool, status, client, q, since, until, before, limit. */
    JsonNode list(Map<String, String> query) throws Exception;
    JsonNode get(String table, long id) throws Exception;
    /** Failures grouped by tool and signature. */
    JsonNode failures(Map<String, String> query) throws Exception;
    JsonNode repositories() throws Exception;
    JsonNode stats() throws Exception;
    JsonNode settings();
    JsonNode saveSettings(JsonNode update) throws Exception;
    void clear() throws Exception;
}
