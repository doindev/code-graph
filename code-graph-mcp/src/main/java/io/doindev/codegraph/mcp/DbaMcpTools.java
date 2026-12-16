package io.doindev.codegraph.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.doindev.codegraph.dba.DbaRuntime;
import io.doindev.codegraph.tools.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * The agent database toolset: a small set of blocking request/response tools. Connections are managed
 * by the user in the /dba page; agents address them by repository + connection name and never see
 * credentials, URLs, hosts or usernames.
 */
public final class DbaMcpTools {
    public static final String PRINCIPAL = "codegraph.dba.principal";
    public static final String SESSION = "codegraph.dba.session";
    private static final ObjectMapper JSON = new ObjectMapper();

    static final String WRITES = "Connections are not read-only to you: SELECT, INSERT/UPDATE/DELETE, DDL and multi-statement scripts may all be submitted. "
            + "Anything the user has not already allowed opens an approval prompt for the user and this call waits for their decision, then returns the result. "
            + "Never assume you lack write access; submit the statement and let the user decide. If the result is denied or approval_timeout, do not resubmit; ask the user in chat. "
            + "Each connection's writes field is allowed_with_approval unless the user blocked writes (blocked_by_user). "
            + "A request runs without a prompt when one of the user's rules allows it (approval.decision allowed_by_rule) or the user relaxed this session's approval mode (allowed_by_mode: Assisted runs verified reads, Full Access runs anything); only the user can change the mode.";
    /** For tools that only read: their readOnlyHint describes the tool, never the connection. */
    static final String TOOL_ONLY_READS = " This tool itself only reads; that says nothing about the connection, which is not read-only: submit writes with dba_execute.";

    private DbaMcpTools() {}

    public static List<GraphTool> tools(DbaRuntime runtime, Supplier<String> stdioPrincipal) {
        List<GraphTool> tools = new ArrayList<>();
        tools.add(new AgentTool(runtime, stdioPrincipal, new ToolSpec("get_workspace_context",
                "Get bounded project and repository summaries without connecting to databases.", schema(Map.of("limit", "integer", "cursor", "string"), List.of()).toString())));
        tools.add(blocking(runtime, stdioPrincipal, "dba_list_connections",
                "List the database connections the user registered for application repositories: repository name/path and, per connection, its name, environment (DEV/TEST/STAGE/PROD), engine (SQL dialect) and the user's notes. "
                        + "Never returns credentials, usernames, hosts or URLs. Pass path (your working directory) to see the repository you are working in. " + WRITES,
                props(p -> {
                    p.putObject("path").put("type", "string").put("description", "A directory inside the repository you are working on; selects that repository.");
                    p.putObject("repository").put("type", "string").put("description", "Repository name (from this tool).");
                    p.putObject("environment").put("type", "string").put("enum", JSON.valueToTree(List.of("DEV", "TEST", "STAGE", "PROD")));
                }), List.of()));
        tools.add(blocking(runtime, stdioPrincipal, "dba_execute",
                "Run SQL on a registered connection and return the results in this call (no job ids, polling or release). Accepts any statement or a multi-statement script. "
                        + WRITES + " Results include per-statement rows (bounded) and update counts; errors include SQLSTATE and the database message.",
                props(p -> {
                    target(p);
                    p.putObject("sql").put("type", "string").put("minLength", 1).put("description", "SQL for this connection's engine; separate multiple statements with semicolons.");
                    p.putObject("parameters").put("type", "array").put("description", "Values for ? markers, in order.");
                    p.putObject("database").put("type", "string").put("description", "Database/catalog when different from the connection default.");
                    p.putObject("schema").put("type", "string").put("description", "Schema when different from the connection default.");
                    p.putObject("autoCommit").put("type", "boolean").put("description", "Commit each statement as it runs (default: one transaction, committed at the end).");
                    p.putObject("purpose").put("type", "string").put("description", "One line shown to the user in the approval prompt.");
                }), List.of("connection", "sql")));
        tools.add(blocking(runtime, stdioPrincipal, "dba_describe",
                "Describe database structure without reading row data: no arguments beyond the connection lists schemas; schema lists its tables/views; schema + object returns columns, primary key, foreign keys and indexes. Runs without an approval prompt." + TOOL_ONLY_READS,
                props(p -> {
                    target(p);
                    p.putObject("database").put("type", "string");
                    p.putObject("schema").put("type", "string");
                    p.putObject("object").put("type", "string").put("description", "Table or view name.");
                }), List.of("connection")));
        tools.add(blocking(runtime, stdioPrincipal, "dba_explain",
                "Return the estimated execution plan for one SELECT (not executed) with analysis. Uses the same permissions/approval as running the query." + TOOL_ONLY_READS,
                props(p -> {
                    target(p);
                    p.putObject("sql").put("type", "string").put("minLength", 1);
                    p.putObject("parameters").put("type", "array");
                    p.putObject("database").put("type", "string");
                    p.putObject("schema").put("type", "string");
                    p.putObject("purpose").put("type", "string");
                }), List.of("connection", "sql")));
        tools.add(blocking(runtime, stdioPrincipal, "dba_native_command",
                "Run a MongoDB command (Extended JSON document) or a Redis command (argument array) on a registered MongoDB/Redis connection. Reads and writes are submitted for approval like SQL; the call waits and returns the result.",
                props(p -> {
                    target(p);
                    p.putObject("command").put("description", "MongoDB command document or Redis argument array.");
                    p.putObject("database").put("type", "string");
                    p.putObject("collection").put("type", "string");
                    p.putObject("purpose").put("type", "string");
                }), List.of("connection", "command")));
        tools.add(blocking(runtime, stdioPrincipal, "dba_test_connection",
                "Test a registered connection using exactly the path dba_execute uses; returns ok with product/version, the selected database/schema and the connection's writes field, or the database's error with guidance." + TOOL_ONLY_READS,
                props(p -> { target(p); p.putObject("database").put("type", "string"); p.putObject("schema").put("type", "string"); }), List.of("connection")));
        tools.add(new RecentFailuresTool(runtime, stdioPrincipal));
        if (runtime != null && stdioPrincipal != null) {
            String principal = stdioPrincipal.get(), session = "stdio:" + UUID.randomUUID();
            runtime.registerMcpSession(session, principal, Long.MAX_VALUE);
            for (GraphTool tool : tools) if (tool instanceof AgentTool agent) agent.stdioSession = session;
        }
        return List.copyOf(tools);
    }

    /** Schema-only inventory for documentation. Never starts a runtime or opens a connection. */
    static List<GraphTool> definitions() { return tools(null, null); }

    private static void target(ObjectNode p) {
        p.putObject("connection").put("type", "string").put("minLength", 1).put("description", "Connection name exactly as listed by dba_list_connections.");
        p.putObject("repository").put("type", "string").put("description", "Repository name; needed only when the connection name exists in several repositories.");
        p.putObject("path").put("type", "string").put("description", "Optional directory inside your repository, used to pick the repository when names repeat.");
    }

    private static ObjectNode props(java.util.function.Consumer<ObjectNode> fill) { ObjectNode p = JSON.createObjectNode(); fill.accept(p); return p; }

    private static ObjectNode schema(Map<String, String> optional, List<String> required) {
        ObjectNode schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        optional.forEach((k, t) -> properties.putObject(k).put("type", t));
        schema.set("required", JSON.valueToTree(required));
        return schema;
    }

    private static GraphTool blocking(DbaRuntime runtime, Supplier<String> stdio, String name, String description, ObjectNode properties, List<String> required) {
        ObjectNode schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.set("properties", properties);
        schema.set("required", JSON.valueToTree(required));
        return new AgentTool(runtime, stdio, new ToolSpec(name, description, schema.toString()), true);
    }

    static final class AgentTool implements GraphTool {
        private final DbaRuntime runtime; private final Supplier<String> stdio; private final ToolSpec spec; private final boolean blocking;
        private String stdioSession;
        AgentTool(DbaRuntime runtime, Supplier<String> stdio, ToolSpec spec) { this(runtime, stdio, spec, false); }
        AgentTool(DbaRuntime runtime, Supplier<String> stdio, ToolSpec spec, boolean blocking) { this.runtime = runtime; this.stdio = stdio; this.spec = spec; this.blocking = blocking; }
        void endSession() { if (runtime != null && stdioSession != null) runtime.endMcpSession(stdioSession); }
        /** Records the client's self-reported name and version for this tool's MCP session (display only). */
        void describeClient(String transportSession, String name, String version) {
            String session = stdio != null ? stdioSession : transportSession;
            if (runtime != null && session != null && !session.isBlank()) runtime.describeMcpSession(session, name, version);
        }
        public ToolSpec spec() { return spec; }
        public ToolResponse call(JsonNode args) { return execute(null, null, args, null); }
        ToolResponse execute(String transportPrincipal, JsonNode args) { return execute(transportPrincipal, null, args, null); }
        ToolResponse execute(String transportPrincipal, String transportSession, JsonNode args) { return execute(transportPrincipal, transportSession, args, null); }
        ToolResponse execute(String transportPrincipal, String transportSession, JsonNode args, BiConsumer<String, Long> progress) {
            if (runtime == null) return ToolResponse.fail("{\"error\":{\"code\":\"dba_disabled\",\"message\":\"Database tools are not enabled on this server\"}}");
            try {
                String principal = stdio != null ? stdio.get() : transportPrincipal;
                String session = stdio != null ? stdioSession : transportSession;
                session = session == null || session.isBlank() ? null : session;
                if (!blocking) {
                    JsonNode result = runtime.agentToolCall(principal, session, spec.name(), args);
                    return new ToolResponse(result.toString(), Set.of("failed", "cancelled").contains(result.path("state").asText()));
                }
                JsonNode result = runtime.agentBlockingCall(principal, session, spec.name(), args == null ? JSON.createObjectNode() : args, progress);
                return new ToolResponse(result.toString(), false);
            } catch (IllegalStateException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("approval_unavailable:"))
                    return error("approval_unavailable", "No approval prompt is available: open the code-graph /dba page (or enable desktop approvals) so the user can review requests.");
                return error("unavailable", e.getMessage() == null ? "Database tools are unavailable" : e.getMessage());
            } catch (SecurityException e) {
                return error("access_denied", e.getMessage() == null ? "Access denied" : e.getMessage());
            } catch (IllegalArgumentException e) {
                return error("invalid_request", e.getMessage() == null ? "Invalid request" : e.getMessage());
            } catch (Exception e) {
                return error("failed", "Database operation failed: " + e.getClass().getSimpleName());
            }
        }
        private static ToolResponse error(String code, String message) {
            ObjectNode out = JSON.createObjectNode().put("status", "error");
            out.putObject("error").put("code", code).put("message", message);
            return new ToolResponse(out.toString(), true);
        }
    }

    /**
     * Recent failed tool calls with hints, read from the MCP activity log. Trusted local agents see every
     * session's failures; any other identity (for example a token-authenticated remote agent) sees only the
     * failures of its own MCP session, because error text can contain row data from other connections.
     */
    static final class RecentFailuresTool implements GraphTool {
        private final DbaRuntime runtime; private final Supplier<String> stdio;
        RecentFailuresTool(DbaRuntime runtime, Supplier<String> stdio) { this.runtime = runtime; this.stdio = stdio; }
        private final ToolSpec spec = new ToolSpec("dba_recent_failures",
                "List recent failed code-graph tool calls (database and graph) with their error, hint and how often each happened. Use it when you are stuck or a call keeps failing.",
                schema(Map.of("hours", "integer", "tool", "string", "limit", "integer"), List.of()).toString());
        public ToolSpec spec() { return spec; }
        /** Without a caller identity nothing is known about the caller, so it gets no other session's failures. */
        public ToolResponse call(JsonNode args) { return execute(null, null, args); }
        ToolResponse execute(String transportPrincipal, String session, JsonNode args) {
            var recorder = CodeGraphMcpServer.recorder();
            if (recorder == null || recorder.log() == null) return ToolResponse.ok("{\"failures\":[],\"message\":\"The activity log is not enabled\"}");
            try {
                int hours = Math.max(1, Math.min(24 * 30, args == null ? 24 : args.path("hours").asInt(24)));
                int limit = Math.max(1, Math.min(50, args == null ? 20 : args.path("limit").asInt(20)));
                Map<String, String> filter = new HashMap<>();
                filter.put("since", String.valueOf(System.currentTimeMillis() - hours * 3_600_000L));
                filter.put("limit", String.valueOf(limit));
                if (args != null && !args.path("tool").asText("").isBlank()) filter.put("tool", args.path("tool").asText());
                if (!trusted(stdio != null ? stdio.get() : transportPrincipal)) {
                    String own = io.doindev.codegraph.mcp.activity.McpCallRecorder.hash(session);
                    if (own == null) return ToolResponse.ok("{\"failures\":[],\"message\":\"No MCP session: only the calling session's own failures can be listed\"}");
                    filter.put("session", own);
                }
                JsonNode groups = recorder.log().failureGroups(filter);
                ObjectNode out = JSON.createObjectNode().put("hours", hours);
                ArrayNode failures = out.putArray("failures");
                for (JsonNode g : groups.path("groups")) {
                    ObjectNode f = failures.addObject();
                    for (String key : List.of("tool", "count", "firstSeen", "lastSeen")) if (g.has(key)) f.set(key, g.get(key));
                    JsonNode sample = g.path("sample");
                    for (String key : List.of("errorCode", "errorMessage", "hint", "repositoryName")) if (sample.hasNonNull(key)) f.set(key, sample.get(key));
                }
                return ToolResponse.ok(out.toString());
            } catch (Exception e) {
                return ToolResponse.fail("Activity log query failed: " + e.getMessage());
            }
        }
        private boolean trusted(String principal) {
            if (runtime == null || principal == null) return false;
            String local = runtime.trustedLocalAgent();
            return local != null && local.equals(principal);
        }
    }
}
