package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;

/**
 * Persists the DBA runtime limits that Settings can change ({@code runtime-settings.json}).
 * Explicit command-line flags win over persisted values, which win over built-in defaults.
 */
final class RuntimeSettings {
    /** Persisted key → the command-line flag that overrides it. */
    static final Map<String,String> FLAGS = Map.of(
            "memory", "--dba-memory", "concurrency", "--dba-concurrency", "uiRows", "--dba-ui-rows",
            "agentRows", "--dba-agent-rows", "timeoutSeconds", "--dba-timeout",
            "decisionTimeoutSeconds", "--dba-decision-timeout", "compareTimeoutSeconds", "--dba-compare-timeout");
    private final Path file;
    private ObjectNode saved;
    private String warning = "";

    RuntimeSettings(Path directory) {
        file = directory.resolve("runtime-settings.json");
        ObjectNode loaded = Profiles.JSON.createObjectNode();
        try {
            if (Files.exists(file)) {
                if (Files.size(file) > 4096) throw new IOException("Settings file exceeds 4 KiB");
                JsonNode node = Profiles.JSON.readTree(file.toFile());
                if (!(node instanceof ObjectNode object) || node.path("version").asInt() != 1) throw new IOException("Unsupported settings version");
                loaded = object;
            }
        } catch (Exception invalid) {
            warning = "Saved DBA runtime settings could not be loaded; defaults are in use.";
            loaded = Profiles.JSON.createObjectNode();
        }
        saved = loaded;
        try { if (saved.has("maxSqlBytes")) DbaLimits.maxSqlBytes(saved.path("maxSqlBytes").asInt()); }
        catch (IllegalArgumentException invalid) { warning = "Saved max SQL size was invalid; the default is in use."; }
    }

    String warning() { return warning; }

    /** Applies persisted values for every setting that was not given explicitly on the command line. */
    DbaConfig overlay(DbaConfig config) {
        try {
            return apply(config, saved, config.explicitFlags());
        } catch (RuntimeException invalid) {
            warning = "Saved DBA runtime settings were invalid; startup values are in use.";
            return config;
        }
    }

    static DbaConfig apply(DbaConfig c, JsonNode values, java.util.Set<String> explicit) {
        java.util.function.Predicate<String> use = key -> values.has(key) && !explicit.contains(FLAGS.get(key));
        return new DbaConfig(c.directory(),
                use.test("memory") ? DbaConfig.budget(values.path("memory").asText()) : c.memoryBytes(),
                use.test("concurrency") ? values.path("concurrency").asInt() : c.concurrency(),
                use.test("uiRows") ? values.path("uiRows").asInt() : c.uiRows(),
                use.test("agentRows") ? values.path("agentRows").asInt() : c.agentRows(),
                use.test("timeoutSeconds") ? values.path("timeoutSeconds").asInt() : c.timeoutSeconds(),
                use.test("decisionTimeoutSeconds") ? values.path("decisionTimeoutSeconds").asInt() : c.decisionTimeoutSeconds(),
                c.approvalMode(), c.yolo(), c.driverDownloads(),
                use.test("compareTimeoutSeconds") ? values.path("compareTimeoutSeconds").asInt() : c.compareTimeoutSeconds(),
                c.explicitFlags());
    }

    /** Persists the accepted values from a validated settings update. */
    synchronized void save(DbaConfig accepted, JsonNode request) throws IOException {
        ObjectNode next = saved.deepCopy().put("version", 1);
        for (String key : FLAGS.keySet()) if (request.has(key)) {
            switch (key) {
                case "memory" -> next.put(key, (accepted.memoryBytes() >> 20) + "m");
                case "concurrency" -> next.put(key, accepted.concurrency());
                case "uiRows" -> next.put(key, accepted.uiRows());
                case "agentRows" -> next.put(key, accepted.agentRows());
                case "timeoutSeconds" -> next.put(key, accepted.timeoutSeconds());
                case "decisionTimeoutSeconds" -> next.put(key, accepted.decisionTimeoutSeconds());
                default -> next.put(key, accepted.compareTimeoutSeconds());
            }
        }
        Integer maxSql = null;
        if (request.has("maxSqlBytes")) {
            JsonNode value = request.get("maxSqlBytes");
            if (!value.isIntegralNumber()) throw new IllegalArgumentException("maxSqlBytes must be a whole number of bytes");
            maxSql = DbaLimits.validateMaxSqlBytes(value.asLong());
            next.put("maxSqlBytes", maxSql);
        }
        Path temporary = Files.createTempFile(file.getParent(), ".runtime-settings-", ".json");
        try {
            Profiles.protect(temporary);
            Files.write(temporary, Profiles.JSON.writeValueAsBytes(next));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            saved = next; warning = "";
            if (maxSql != null) DbaLimits.maxSqlBytes(maxSql);
        } finally { Files.deleteIfExists(temporary); }
    }

    /** Settings the user changed in the UI but which a command-line flag currently overrides. */
    java.util.List<String> overridden(DbaConfig config) {
        return FLAGS.entrySet().stream().filter(e -> saved.has(e.getKey()) && config.explicitFlags().contains(e.getValue()))
                .map(Map.Entry::getKey).sorted().toList();
    }
}
