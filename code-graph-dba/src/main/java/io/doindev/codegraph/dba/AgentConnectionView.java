package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/**
 * The only path from saved connections to agent-visible output. It deliberately copies an allow-list
 * (names, environment, engine, notes) and never the URL, host, port, username, credentials, driver,
 * properties or ids.
 */
final class AgentConnectionView {
    private AgentConnectionView() {}

    static final Set<String> AGENT_FIELDS = Set.of("name", "environment", "engine", "notes", "defaultSchema", "writes");
    /**
     * The connection's write access as the agent should read it, stated on every connection so silence is never
     * mistaken for "read-only": writes are submitted for the user's approval unless the user blocked them.
     */
    static final String WRITES_WITH_APPROVAL = "allowed_with_approval", WRITES_BLOCKED = "blocked_by_user";

    static ObjectNode connection(JsonNode profile) {
        ObjectNode out = Profiles.JSON.createObjectNode().put("name", profile.path("name").asText())
                .put("environment", profile.path("environment").asText(""))
                .put("engine", engine(profile));
        String notes = profile.path("notes").asText("");
        if (!notes.isBlank()) out.put("notes", notes);
        String schema = profile.path("defaultSchema").asText("");
        if (!schema.isBlank()) out.put("defaultSchema", schema);
        out.put("writes", writes(profile));
        return out;
    }

    static String writes(JsonNode profile) { return profile.path("readOnly").asBoolean(false) ? WRITES_BLOCKED : WRITES_WITH_APPROVAL; }

    /** A dialect name derived from the template (never from the URL text). */
    static String engine(JsonNode profile) {
        String transport = profile.path("transport").asText("");
        if (!transport.isBlank() && !transport.equals("jdbc")) return transport;
        String template = profile.path("templateId").asText("custom");
        return switch (template) {
            case "custom" -> {
                String driver = profile.path("driverClass").asText("").toLowerCase(Locale.ROOT);
                if (driver.contains("postgres")) yield "postgresql";
                if (driver.contains("oracle")) yield "oracle";
                if (driver.contains("sqlserver")) yield "sqlserver";
                if (driver.contains("mariadb")) yield "mariadb";
                if (driver.contains("mysql")) yield "mysql";
                if (driver.contains("db2")) yield "db2";
                if (driver.contains("h2")) yield "h2";
                if (driver.contains("sqlite")) yield "sqlite";
                yield "jdbc";
            }
            default -> template;
        };
    }

    /** Repositories (name, path) with their connections; filtered by repository and/or environment. */
    static ObjectNode list(Repositories repositories, List<ObjectNode> profiles, Optional<ObjectNode> onlyRepository, String environment) {
        ObjectNode out = Profiles.JSON.createObjectNode();
        ArrayNode repos = out.putArray("repositories");
        for (JsonNode repo : repositories.list()) {
            if (onlyRepository.isPresent() && !onlyRepository.get().path("id").asText().equals(repo.path("id").asText())) continue;
            ObjectNode r = Profiles.JSON.createObjectNode().put("name", repo.path("name").asText()).put("path", repo.path("path").asText(""));
            ArrayNode connections = r.putArray("connections");
            for (ObjectNode p : profiles) {
                if (!p.path("repositoryId").asText("").equals(repo.path("id").asText())) continue;
                if (p.path("environment").asText("").isBlank()) continue;
                if (environment != null && !environment.isBlank() && !p.path("environment").asText().equalsIgnoreCase(environment)) continue;
                connections.add(connection(p));
            }
            repos.add(r);
        }
        return out;
    }
}
