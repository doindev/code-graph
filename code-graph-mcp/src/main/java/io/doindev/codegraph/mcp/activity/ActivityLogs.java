package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import io.doindev.codegraph.index.Workspace;
import io.doindev.codegraph.mcp.ServerSettings;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Opens the shared activity log for a server process and builds repository attribution. */
public final class ActivityLogs {
    private ActivityLogs() {}

    /** Mutable holder so a settings change applies to the running log without reopening it. */
    public static final class SettingsHolder {
        private final ServerSettings store;
        private volatile ActivitySettings current;
        SettingsHolder(ServerSettings store) { this.store = store; this.current = ActivitySettings.load(store); }
        public ActivitySettings get() { return current; }
        public synchronized ActivitySettings update(JsonNode partial) {
            ActivitySettings next = ActivitySettings.merge(current, partial);
            next.save(store);
            current = next;
            return next;
        }
    }

    public record Opened(McpCallRecorder recorder, SettingsHolder settings) implements AutoCloseable {
        @Override public void close() { if (recorder.log() != null) recorder.log().close(); }
    }

    /**
     * Opens {@code <home>/logs/mcp-activity.db}. If the database cannot be opened, hints still work and
     * calls are simply not logged; the server never fails to start because of the log.
     */
    public static Opened open(BiFunction<String, JsonNode, McpCallRecorder.Repo> attribution) {
        ServerSettings store = ServerSettings.load();
        SettingsHolder holder = new SettingsHolder(store);
        McpActivityLog log = null;
        Path file = ServerSettings.home().resolve("logs").resolve("mcp-activity.db");
        try { log = new McpActivityLog(file, holder::get); }
        catch (Exception e) { System.err.println("code-graph: MCP activity log disabled (" + file + "): " + e.getMessage()); }
        return new Opened(new McpCallRecorder(log, new ErrorAdvisor(), attribution), holder);
    }

    /**
     * Attribution from the arguments: an explicit repository resolver (DBA repositories, by id/name/path)
     * first, then the graph tools' {@code project} argument mapped to its onboarded root.
     */
    public static BiFunction<String, JsonNode, McpCallRecorder.Repo> attribution(Workspace workspace,
            Function<JsonNode, Optional<McpCallRecorder.Repo>> repositories) {
        return (tool, args) -> {
            if (args == null) return McpCallRecorder.Repo.NONE;
            if (repositories != null) {
                try { var repo = repositories.apply(args); if (repo.isPresent()) return repo.get(); }
                catch (RuntimeException ignored) { /* fall through to project attribution */ }
            }
            String project = args.path("project").asText(null);
            if (project == null || project.isBlank() || workspace == null) return McpCallRecorder.Repo.NONE;
            try {
                var p = workspace.project(project);
                if (p == null) return new McpCallRecorder.Repo(null, null, project);
                String root = p.root().toString();
                if (repositories != null) {
                    var byPath = repositories.apply(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("path", root));
                    if (byPath.isPresent()) return new McpCallRecorder.Repo(byPath.get().id(), byPath.get().name(), project);
                }
                return new McpCallRecorder.Repo(UUID.nameUUIDFromBytes(root.getBytes(StandardCharsets.UTF_8)).toString(), p.name(), project);
            } catch (RuntimeException unknown) {
                return new McpCallRecorder.Repo(null, null, project);
            }
        };
    }
}
