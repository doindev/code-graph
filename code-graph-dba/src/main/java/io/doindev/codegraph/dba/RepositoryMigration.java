package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/**
 * One-way migration from the retired project database bindings ({@code project-contexts.json}) to repository
 * assignments on connection profiles. Idempotent: connections that already have a repository are left alone.
 * The old file is only read, never changed.
 */
final class RepositoryMigration {
    private RepositoryMigration() {}

    static int fromBindingsFile(Repositories repositories, Profiles profiles, java.nio.file.Path file) {
        try {
            if (!java.nio.file.Files.isRegularFile(file) || java.nio.file.Files.size(file) > 1 << 20) return 0;
            return fromBindings(repositories, profiles, Profiles.JSON.readTree(file.toFile()).path("bindings"));
        } catch (Exception e) {
            System.err.println("code-graph-dba: could not read legacy project bindings " + file + ": " + e.getMessage());
            return 0;
        }
    }

    static int fromBindings(Repositories repositories, Profiles profiles, JsonNode bindings) {
        int assigned = 0;
        Set<String> done = new HashSet<>();
        for (JsonNode b : bindings) {
            String project = b.path("projectId").asText(""), connection = b.path("connectionId").asText("");
            if (project.isBlank() || connection.isBlank() || !done.add(connection)) continue;
            try {
                ObjectNodeHolder profile = ObjectNodeHolder.of(profiles, connection);
                if (profile == null || !profile.node.path("repositoryId").asText("").isBlank()) continue;
                repositories.ensure(project, b.path("projectName").asText(""), "");
                profiles.assign(connection, project, b.path("environment").asText("dev"));
                assigned++;
            } catch (Exception e) {
                System.err.println("code-graph-dba: could not migrate binding for connection " + connection + ": " + e.getMessage());
            }
        }
        return assigned;
    }

    /** Fills in the path of migrated repositories once their project is loaded (ids are derived from the root). */
    static void resolvePaths(Repositories repositories, JsonNode projects) throws java.io.IOException {
        for (JsonNode p : projects) {
            String root = p.path("root").asText("");
            if (root.isBlank()) continue;
            var repo = repositories.get(p.path("id").asText(""));
            if (repo.isPresent() && repo.get().path("path").asText("").isBlank())
                try { repositories.update(repo.get().path("id").asText(), Profiles.JSON.createObjectNode().put("path", root)); }
                catch (IllegalArgumentException conflict) { /* the root is registered separately; leave for the user */ }
        }
    }

    private record ObjectNodeHolder(com.fasterxml.jackson.databind.node.ObjectNode node) {
        static ObjectNodeHolder of(Profiles profiles, String id) {
            try { return new ObjectNodeHolder(profiles.get(id)); } catch (IllegalArgumentException unknown) { return null; }
        }
    }
}
