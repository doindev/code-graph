package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.doindev.codegraph.mcp.ServerSettings;

/** Activity-log settings persisted under {@code activityLog} in the user's {@link ServerSettings}. */
public record ActivitySettings(long maxBytes, int failureRetentionDays, boolean logArguments) {
    public static final long DEFAULT_MAX_BYTES = 256L << 20, MIN_MAX_BYTES = 16L << 20, MAX_MAX_BYTES = 10L << 30;
    public static final int DEFAULT_RETENTION_DAYS = 30;
    static final String KEY = "activityLog";
    private static final ObjectMapper JSON = new ObjectMapper();

    public ActivitySettings {
        if (maxBytes < MIN_MAX_BYTES || maxBytes > MAX_MAX_BYTES)
            throw new IllegalArgumentException("Activity log size must be from 16 MiB to 10 GiB");
        if (failureRetentionDays < 1 || failureRetentionDays > 365)
            throw new IllegalArgumentException("Failure retention must be from 1 to 365 days");
    }

    public static ActivitySettings defaults() { return new ActivitySettings(DEFAULT_MAX_BYTES, DEFAULT_RETENTION_DAYS, true); }

    public static ActivitySettings load(ServerSettings settings) {
        try { return settings.node(KEY).map(n -> merge(defaults(), n)).orElse(defaults()); }
        catch (IllegalArgumentException invalid) {
            System.err.println("code-graph: ignoring invalid activity log settings: " + invalid.getMessage());
            return defaults();
        }
    }

    /** Applies a partial update; unknown keys and wrong types are rejected. */
    public static ActivitySettings merge(ActivitySettings base, JsonNode update) {
        if (update == null || !update.isObject()) throw new IllegalArgumentException("Activity log settings must be an object");
        update.fieldNames().forEachRemaining(k -> {
            if (!java.util.Set.of("maxBytes", "failureRetentionDays", "logArguments").contains(k))
                throw new IllegalArgumentException("Unknown activity log setting: " + k);
        });
        long max = base.maxBytes; int days = base.failureRetentionDays; boolean args = base.logArguments;
        if (update.has("maxBytes")) { if (!update.get("maxBytes").isIntegralNumber()) throw new IllegalArgumentException("maxBytes must be a whole number"); max = update.get("maxBytes").asLong(); }
        if (update.has("failureRetentionDays")) { if (!update.get("failureRetentionDays").isIntegralNumber()) throw new IllegalArgumentException("failureRetentionDays must be a whole number"); days = update.get("failureRetentionDays").asInt(); }
        if (update.has("logArguments")) { if (!update.get("logArguments").isBoolean()) throw new IllegalArgumentException("logArguments must be true or false"); args = update.get("logArguments").asBoolean(); }
        return new ActivitySettings(max, days, args);
    }

    public ObjectNode json() {
        return JSON.createObjectNode().put("maxBytes", maxBytes).put("failureRetentionDays", failureRetentionDays).put("logArguments", logArguments)
                .put("minMaxBytes", MIN_MAX_BYTES).put("maxMaxBytes", MAX_MAX_BYTES);
    }

    void save(ServerSettings settings) {
        settings.putNode(KEY, JSON.createObjectNode().put("maxBytes", maxBytes).put("failureRetentionDays", failureRetentionDays).put("logArguments", logArguments));
    }
}
