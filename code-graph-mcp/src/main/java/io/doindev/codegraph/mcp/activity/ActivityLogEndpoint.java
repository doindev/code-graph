package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import io.doindev.codegraph.dba.ActivityLogSource;
import java.util.Map;

/** Exposes an opened activity log to the DBA web UI. */
public final class ActivityLogEndpoint implements ActivityLogSource {
    private final McpActivityLog log;
    private final ActivityLogs.SettingsHolder settings;

    public ActivityLogEndpoint(ActivityLogs.Opened opened) {
        this.log = opened.recorder().log();
        this.settings = opened.settings();
        if (log == null) throw new IllegalStateException("Activity log is not open");
    }

    @Override public JsonNode list(Map<String, String> query) throws Exception { return log.list(query); }
    @Override public JsonNode get(String table, long id) throws Exception { return log.get(table, id).map(n -> (JsonNode) n).orElse(NullNode.getInstance()); }
    @Override public JsonNode failures(Map<String, String> query) throws Exception { return log.failureGroups(query); }
    @Override public JsonNode repositories() throws Exception { return log.repositories(); }
    @Override public JsonNode stats() throws Exception { return log.stats(); }
    @Override public JsonNode settings() { return settings.get().json(); }
    @Override public JsonNode saveSettings(JsonNode update) throws Exception {
        var next = settings.update(update);
        log.settingsChanged();
        return next.json();
    }
    @Override public void clear() throws Exception { log.clear(); }
}
