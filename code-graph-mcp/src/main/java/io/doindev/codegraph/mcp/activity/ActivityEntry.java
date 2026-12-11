package io.doindev.codegraph.mcp.activity;

/** One recorded MCP tool call. Text fields are already redacted and bounded. */
public record ActivityEntry(long tsMs, String tool, String status, long durationMs,
                            String errorCode, String errorMessage, String signature, String hint,
                            String repositoryId, String repositoryName, String project,
                            String clientName, String clientVersion, String sessionHash,
                            String argsJson, String resultSummaryJson, long requestBytes, long responseBytes) {
    public boolean failure() { return "error".equals(status); }
}
