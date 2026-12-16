package io.doindev.codegraph.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.doindev.codegraph.tools.GraphTool;
import io.doindev.codegraph.tools.ToolResponse;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;

import java.util.List;

/**
 * MCP adapter — the only class that touches the MCP SDK (2.0.0). Tools stay SDK-free
 * {@link GraphTool}s; schemas pass through verbatim; a throwing tool becomes an MCP error
 * result, never a crashed server. Modeled on soma-graphs' SomaMcpServer idiom.
 */
public final class CodeGraphMcpServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JacksonMcpJsonMapper JSON = new JacksonMcpJsonMapper(MAPPER);
    /** Process-wide observer for every tool call (activity log + hints); null disables recording. */
    private static volatile io.doindev.codegraph.mcp.activity.McpCallRecorder recorder;
    public static void recorder(io.doindev.codegraph.mcp.activity.McpCallRecorder value) { recorder = value; }
    public static io.doindev.codegraph.mcp.activity.McpCallRecorder recorder() { return recorder; }

    private final McpSyncServer server;
    private final java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.node.ObjectNode> identity;
    private List<GraphTool> ownedTools=List.of();
    private java.util.concurrent.CountDownLatch stdioEnded;

    private CodeGraphMcpServer(McpSyncServer server, java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.node.ObjectNode> identity) {
        this.server = server;
        this.identity = identity;
    }

    /** Serve over stdio — the transport local agent hosts (Claude Code, IDEs) use. */
    public static CodeGraphMcpServer serveStdio(String serverName, String version, List<GraphTool> tools) {
        var ended=new java.util.concurrent.CountDownLatch(1);
        java.io.InputStream input=new java.io.FilterInputStream(System.in){
            private void finish(){endSessions(tools);ended.countDown();}
            @Override public int read()throws java.io.IOException{try{int n=super.read();if(n<0)finish();return n;}catch(java.io.IOException e){finish();throw e;}}
            @Override public int read(byte[] b,int off,int len)throws java.io.IOException{try{int n=in.read(b,off,len);if(n<0)finish();return n;}catch(java.io.IOException e){finish();throw e;}}
            @Override public void close()throws java.io.IOException{try{super.close();}finally{finish();}}
        };
        CodeGraphMcpServer result=serve(serverName, version, tools, new StdioServerTransportProvider(JSON,input,System.out));
        result.ownedTools=tools;result.stdioEnded=ended;return result;
    }
    /** MCP progress notifications keep clients from timing out while a call waits for the user's approval. */
    private static java.util.function.BiConsumer<String, Long> progress(io.modelcontextprotocol.server.McpSyncServerExchange exchange, Object token) {
        if (token == null) return null;
        java.util.concurrent.atomic.AtomicLong step = new java.util.concurrent.atomic.AtomicLong();
        return (message, elapsed) -> {
            try { exchange.progressNotification(new io.modelcontextprotocol.spec.McpSchema.ProgressNotification(token, (double) step.incrementAndGet(), null, message)); }
            catch (RuntimeException ignored) { /* the client went away; the call itself notices */ }
        };
    }
    /** dba_list_connections without a path: use the client's first workspace root, when it advertises roots. */
    private static JsonNode withClientRoot(io.modelcontextprotocol.server.McpSyncServerExchange exchange, String tool, JsonNode args) {
        if (!"dba_list_connections".equals(tool) || !(args instanceof com.fasterxml.jackson.databind.node.ObjectNode object) || object.hasNonNull("path") || object.hasNonNull("repository")) return args;
        try {
            var capabilities = exchange.getClientCapabilities();
            if (capabilities == null || capabilities.roots() == null) return args;
            var roots = exchange.listRoots();
            if (roots == null || roots.roots() == null || roots.roots().isEmpty()) return args;
            String uri = roots.roots().get(0).uri();
            if (uri != null && uri.startsWith("file:")) object.put("path", java.nio.file.Path.of(java.net.URI.create(uri)).toString());
        } catch (RuntimeException unsupported) { /* fall back to all repositories */ }
        return args;
    }
    private static void endSessions(List<GraphTool> tools){for(GraphTool tool:tools)if(tool instanceof DbaMcpTools.AgentTool agent)agent.endSession();}
    public void awaitStdioTermination()throws InterruptedException{if(stdioEnded==null)throw new IllegalStateException("Not a stdio server");stdioEnded.await();}

    /**
     * Server instructions, which clients put in the agent's system prompt: the one place every agent sees, with or
     * without the code-graph skill installed. The database part says plainly that connections are not read-only.
     */
    static String instructions(List<GraphTool> tools) {
        StringBuilder out = new StringBuilder("code-graph indexes the user's code. For code navigation prefer its symbol, reference, "
                + "call-graph and impact tools over text search; get the project name from list_projects and pass it on every query.");
        if (tools.stream().anyMatch(t -> t.spec().name().equals("dba_execute")))
            out.append("\n\nIt also runs SQL on the databases the user registered for their repositories. Call dba_list_connections, then "
                    + "dba_execute with a connection name. Connections are NOT read-only to you: submit any SQL the task needs (SELECT, "
                    + "INSERT/UPDATE/DELETE, DDL or a multi-statement script). Statements the user has not already allowed open an approval "
                    + "prompt, and the call waits for the user's decision and returns the result. Writes are refused only when a connection's "
                    + "writes field is blocked_by_user. The readOnlyHint on tools such as dba_test_connection and dba_describe describes the "
                    + "tool, not the connection. If an older note, memory or earlier session says a connection is read-only, it is out of date. "
                    + "If a request is denied or times out, do not resubmit it; ask the user in chat.");
        return out.toString();
    }

    /** Serve over any single-session SDK transport provider. */
    public static CodeGraphMcpServer serve(String serverName, String version, List<GraphTool> tools,
                                           McpServerTransportProvider transportProvider) {
        var identity = initialIdentity(tools);
        var builder = McpServer.sync(transportProvider)
                .serverInfo(serverName, version)
                .jsonMapper(JSON)
                .instructions(instructions(tools))
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build());
        for (GraphTool tool : tools) {
            builder.tools(toSpecification(tool, identity::get));
        }
        return new CodeGraphMcpServer(builder.build(), identity);
    }

    /** Serve over a streamable HTTP transport provider (used by code-graph-mcp-http). */
    public static CodeGraphMcpServer serve(String serverName, String version, List<GraphTool> tools,
                                           McpStreamableServerTransportProvider transportProvider) {
        var identity = initialIdentity(tools);
        var builder = McpServer.sync(transportProvider)
                .serverInfo(serverName, version)
                .jsonMapper(JSON)
                .instructions(instructions(tools))
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build());
        for (GraphTool tool : tools) {
            builder.tools(toSpecification(tool, identity::get));
        }
        return new CodeGraphMcpServer(builder.build(), identity);
    }

    private static java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.node.ObjectNode> initialIdentity(List<GraphTool> tools) {
        var specs = tools.stream().map(CodeGraphMcpServer::toSpecification).map(McpServerFeatures.SyncToolSpecification::tool).toList();
        if (specs.stream().map(McpSchema.Tool::name).distinct().count() != specs.size()) throw new IllegalArgumentException("Duplicate tool names");
        return new java.util.concurrent.atomic.AtomicReference<>(ToolCatalogIdentity.describe(specs));
    }

    /** Owner-only catalog updates. SDK mutations notify clients; indexing never calls this. */
    public synchronized boolean replaceTools(List<GraphTool> tools) {
        var desired = initialIdentity(tools).get();
        if (desired.path("toolCatalogFingerprint").equals(identity.get().path("toolCatalogFingerprint"))) return false;
        var old = new java.util.HashMap<String, McpSchema.Tool>();
        server.listTools().forEach(tool -> old.put(tool.name(), tool));
        try {
            for (GraphTool tool : tools) {
                var specification = toSpecification(tool, identity::get);
                var previous = old.remove(tool.spec().name());
                if (!specification.tool().equals(previous)) server.addTool(specification);
            }
            for (String removed : old.keySet()) server.removeTool(removed);
        } finally {
            identity.set(ToolCatalogIdentity.describe(server.listTools()));
        }
        return true;
    }

    static McpServerFeatures.SyncToolSpecification toSpecification(GraphTool tool) {
        return toSpecification(tool, () -> null);
    }
    private static McpServerFeatures.SyncToolSpecification toSpecification(GraphTool tool,
            java.util.function.Supplier<com.fasterxml.jackson.databind.node.ObjectNode> identity) {
        McpSchema.Tool mcpTool = McpSchema.Tool.builder()
                .name(tool.spec().name())
                .description(tool.spec().description())
                .inputSchema(JSON, tool.spec().inputSchemaJson())
                .outputSchema(JSON, McpToolContracts.OUTPUT_SCHEMA)
                .annotations(McpToolContracts.annotations(tool.spec().name()))
                .build();
        return new McpServerFeatures.SyncToolSpecification(mcpTool, (exchange, request) -> {
            long startedMs = System.currentTimeMillis(), startedNanos = System.nanoTime();
            if (tool instanceof DbaMcpTools.AgentTool agent) {
                // Display only: the /dba Sessions panel shows which client each agent session belongs to.
                var client = exchange.getClientInfo();
                if (client != null) agent.describeClient((String)exchange.transportContext().get(DbaMcpTools.SESSION), client.name(), client.version());
            }
            ToolResponse response = tool instanceof DbaMcpTools.AgentTool agent
                    ? agent.execute((String)exchange.transportContext().get(DbaMcpTools.PRINCIPAL), (String)exchange.transportContext().get(DbaMcpTools.SESSION),
                            withClientRoot(exchange, tool.spec().name(), MAPPER.valueToTree(request.arguments())), progress(exchange, request.progressToken()))
                    : tool instanceof DbaMcpTools.RecentFailuresTool failures
                    ? failures.execute((String)exchange.transportContext().get(DbaMcpTools.PRINCIPAL), loggedSession(exchange), MAPPER.valueToTree(request.arguments()))
                    : execute(tool, request.arguments());
            if (!response.error() && java.util.Set.of("index_status", "get_workspace_context").contains(tool.spec().name()) && identity.get() != null) {
                try {
                    JsonNode data = MAPPER.readTree(response.json());
                    if (data instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                        object.set("server", identity.get());
                        response = ToolResponse.ok(object.toString());
                    }
                } catch (java.io.IOException ignored) { /* Existing structured error handling below. */ }
            }
            var observer = recorder;
            if (observer != null) {
                var client = exchange.getClientInfo();
                response = observer.completed(tool.spec().name(), MAPPER.valueToTree(request.arguments()), loggedSession(exchange),
                        client == null ? null : client.name(), client == null ? null : client.version(),
                        startedMs, (System.nanoTime() - startedNanos) / 1_000_000, response);
            }
            java.util.Map<String, Object> structured;
            try { structured = McpToolContracts.structured(response, tool.spec().name()); }
            catch (IllegalStateException invalidPayload) {
                response = ToolResponse.fail("Tool returned an invalid JSON payload");
                structured = McpToolContracts.structured(response, tool.spec().name());
            }
            return new McpSchema.CallToolResult(
                    List.of((McpSchema.Content) new McpSchema.TextContent(response.json())),
                    response.error(), structured, null);
        });
    }

    /** The session the activity log records a call under (hashed before it is stored). */
    private static String loggedSession(io.modelcontextprotocol.server.McpSyncServerExchange exchange) {
        return exchange.transportContext().get(DbaMcpTools.SESSION) instanceof String s && !s.isBlank() ? s : exchange.sessionId();
    }

    static ToolResponse execute(GraphTool tool, Object arguments) {
        try {
            JsonNode args = MAPPER.valueToTree(arguments);
            return tool.call(args);
        } catch (RuntimeException e) {
            return ToolResponse.fail(tool.spec().name() + " failed: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        endSessions(ownedTools);if(stdioEnded!=null)stdioEnded.countDown();
        server.closeGracefully();
    }
}
