package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.doindev.codegraph.tools.ToolResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Observes every MCP tool call: attaches hints to failures ({@link ErrorAdvisor}) and records the call
 * ({@link McpActivityLog}). Never throws into the tool path; a recorder failure leaves the response unchanged.
 */
public final class McpCallRecorder {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> NON_OK = Set.of("error", "denied", "approval_timeout", "cancelled");

    /** Which repository/project a call belongs to; any field may be null. */
    public record Repo(String id, String name, String project) {
        public static final Repo NONE = new Repo(null, null, null);
    }

    private final McpActivityLog log;
    private final ErrorAdvisor advisor;
    private final BiFunction<String, JsonNode, Repo> attribution;

    public McpCallRecorder(McpActivityLog log, ErrorAdvisor advisor, BiFunction<String, JsonNode, Repo> attribution) {
        this.log = log;
        this.advisor = advisor;
        this.attribution = attribution == null ? (tool, args) -> Repo.NONE : attribution;
    }

    public McpActivityLog log() { return log; }

    public ToolResponse completed(String tool, JsonNode args, String sessionId, String clientName, String clientVersion,
                                  long startedMs, long durationMs, ToolResponse response) {
        try {
            JsonNode data = parse(response.json());
            String status = status(response, data);
            String message = null, code = null, sqlState = null, hint = null, signature = null;
            if (NON_OK.contains(status)) {
                message = message(data);
                code = text(data, "errorCode", "code");
                JsonNode error = data.path("error");
                if (error.isObject()) { if (code == null) code = text(error, "code"); sqlState = text(error, "sqlState"); }
                JsonNode exception = data.path("exception");
                if (exception.isObject()) { if (code == null) code = text(exception, "code"); if (sqlState == null) sqlState = text(exception, "sqlState"); }
                if (sqlState == null) sqlState = text(data, "sqlState");
                String engine = data.path("connection").path("engine").asText(null);
                ErrorAdvisor.Advice advice = advisor.advise(sessionId, tool, status, code, message, sqlState, engine);
                signature = advice.signature();
                hint = advice.hint();
                if (data instanceof ObjectNode object && hint != null) {
                    String existing = object.path("hint").asText("");
                    object.put("hint", existing.isEmpty() || existing.equals(hint) ? hint : existing + " " + hint);
                    if (advice.repeatCount() >= 2) object.put("repeatCount", advice.repeatCount());
                    response = new ToolResponse(object.toString(), response.error());
                }
            }
            Repo repo = attribution.apply(tool, args);
            if (repo == null) repo = Repo.NONE;
            if (log != null) {
                JsonNode redacted = ActivityRedactor.arguments(args);
                log.record(new ActivityEntry(startedMs, tool, status, durationMs, code, ActivityRedactor.text(message), signature, hint,
                        repo.id(), repo.name(), repo.project(), clientName, clientVersion, hash(sessionId),
                        redacted == null ? null : redacted.toString(), summary(data).toString(),
                        args == null ? 0 : args.toString().getBytes(StandardCharsets.UTF_8).length,
                        response.json().getBytes(StandardCharsets.UTF_8).length));
            }
        } catch (RuntimeException e) {
            System.err.println("code-graph: activity recording failed for " + tool + ": " + e.getMessage());
        }
        return response;
    }

    static String status(ToolResponse response, JsonNode data) {
        if (response.error()) return "error";
        String s = data.path("status").asText("");
        if (NON_OK.contains(s)) return s;
        switch (data.path("state").asText("")) {
            case "failed": return "error";
            case "cancelled": return "cancelled";
            case "rejected", "denied": return "denied";
            case "expired": return "approval_timeout";
            default: break;
        }
        return "ok";
    }

    private static String message(JsonNode data) {
        JsonNode error = data.path("error");
        if (error.isTextual() && !error.asText().isBlank()) return error.asText();
        if (error.isObject()) { String m = text(error, "message", "summary"); if (m != null) return m; }
        String m = text(data, "message");
        if (m != null) return m;
        JsonNode exception = data.path("exception");
        if (exception.isObject()) return text(exception, "summary", "message");
        return null;
    }

    private static String text(JsonNode node, String... keys) {
        for (String key : keys) { JsonNode v = node.path(key); if (v.isValueNode() && !v.asText().isBlank()) return v.asText(); }
        return null;
    }

    /** Shape-only summary: counts, flags and approval decision; never row data or values. */
    static ObjectNode summary(JsonNode data) {
        ObjectNode out = JSON.createObjectNode();
        if (!data.isObject()) return out;
        for (String key : new String[] {"status", "state", "outcome", "truncated", "elapsedMs", "rowCount", "updateCount", "count", "total"}) {
            JsonNode v = data.get(key);
            if (v != null && v.isValueNode()) out.set(key, v);
        }
        JsonNode statements = data.get("statements");
        if (statements != null && statements.isArray()) {
            out.put("statements", statements.size());
            long rows = 0, updates = 0;
            for (JsonNode st : statements) { rows += st.path("rows").size(); updates += Math.max(0, st.path("updateCount").asLong(0)); }
            out.put("rows", rows).put("updates", updates);
        }
        JsonNode approval = data.get("approval");
        if (approval != null && approval.isObject()) out.set("approval", approval.deepCopy());
        JsonNode connection = data.get("connection");
        if (connection != null && connection.isObject()) out.set("connection", connection.deepCopy());
        data.fields().forEachRemaining(e -> { if (e.getValue().isArray() && !e.getKey().equals("statements")) out.put(e.getKey() + "Count", e.getValue().size()); });
        return out;
    }

    /** The session key stored in the log: a short SHA-256 prefix, never the raw MCP session id. */
    public static String hash(String session) {
        if (session == null || session.isBlank()) return null;
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(session.getBytes(StandardCharsets.UTF_8))).substring(0, 12); }
        catch (Exception impossible) { return null; }
    }

    private static JsonNode parse(String json) {
        try { return JSON.readTree(json); } catch (Exception e) { return JSON.createObjectNode(); }
    }
}
