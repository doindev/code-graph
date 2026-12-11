package io.doindev.codegraph.dba;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class RepositoriesTest {
    @TempDir Path directory;
    @TempDir Path work;

    @Test void addsNormalizesToGitRootAndPersists() throws Exception {
        Path repo = Files.createDirectories(work.resolve("orders-app"));
        Files.createDirectories(repo.resolve(".git"));
        Path nested = Files.createDirectories(repo.resolve("src/main"));
        var repositories = new Repositories(directory);
        var added = repositories.add(Profiles.JSON.createObjectNode().put("path", nested.toString()));
        assertEquals(repo.toRealPath().toString(), added.path("path").asText());
        assertEquals("orders-app", added.path("name").asText());
        assertEquals(Repositories.id(repo.toRealPath().toString()), added.path("id").asText());
        assertThrows(IllegalArgumentException.class, () -> repositories.add(Profiles.JSON.createObjectNode().put("path", repo.toString())));
        assertThrows(IllegalArgumentException.class, () -> repositories.add(Profiles.JSON.createObjectNode().put("path", "relative/dir")));

        var reloaded = new Repositories(directory);
        assertEquals(1, reloaded.list().size());
        assertEquals(added.path("id").asText(), reloaded.find("ORDERS-APP").orElseThrow().path("id").asText());
        assertEquals(added.path("id").asText(), reloaded.containing(nested.resolve("File.java").toString()).orElseThrow().path("id").asText());
        assertTrue(reloaded.containing(work.toString()).isEmpty());
        reloaded.update(added.path("id").asText(), Profiles.JSON.createObjectNode().put("name", "Orders"));
        assertEquals("Orders", new Repositories(directory).list().get(0).path("name").asText());
        reloaded.remove(added.path("id").asText());
        assertTrue(new Repositories(directory).list().isEmpty());
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode withoutReadOnly(com.fasterxml.jackson.databind.node.ObjectNode input) { input.remove("readOnly"); return input; }

    @Test void bindingsMigrateToRepositoryAssignmentsAndNamesAreUniquePerRepository() throws Exception {
        var vault = new DbaTest.MemoryVault();
        try (var profiles = new Profiles(directory, vault)) {
            String a = profiles.put(null, withoutReadOnly(new DbaTest().input().put("name", "orders"))).path("id").asText();
            String b = profiles.put(null, new DbaTest().input().put("name", "orders-prod")).path("id").asText();
            assertFalse(profiles.get(a).path("readOnly").asBoolean(), "new connections allow approved writes by default");
            var bindings = Profiles.JSON.createArrayNode();
            String project = Repositories.id(work.toString());
            bindings.addObject().put("projectId", project).put("projectName", "orders-app").put("connectionId", a).put("environment", "local");
            bindings.addObject().put("projectId", project).put("projectName", "orders-app").put("connectionId", b).put("environment", "prod");
            var repositories = new Repositories(directory);
            assertEquals(2, RepositoryMigration.fromBindings(repositories, profiles, bindings));
            assertEquals(0, RepositoryMigration.fromBindings(repositories, profiles, bindings), "migration is idempotent");
            assertEquals("DEV", profiles.get(a).path("environment").asText());
            assertEquals("PROD", profiles.get(b).path("environment").asText());
            assertEquals(project, profiles.get(a).path("repositoryId").asText());
            assertEquals("", repositories.get(project).orElseThrow().path("path").asText());
            RepositoryMigration.resolvePaths(repositories, Profiles.JSON.createArrayNode().add(Profiles.JSON.createObjectNode().put("id", project).put("root", work.toString())));
            assertEquals(work.toRealPath().toString(), repositories.get(project).orElseThrow().path("path").asText());

            // Same name in another repository is allowed; within one repository it is not.
            String other = Repositories.id("elsewhere");
            profiles.put(null, new DbaTest().input().put("name", "orders").put("repositoryId", other).put("environment", "TEST"));
            assertThrows(IllegalArgumentException.class, () -> profiles.put(null, new DbaTest().input().put("name", "ORDERS").put("repositoryId", project).put("environment", "DEV")));
            assertThrows(IllegalArgumentException.class, () -> profiles.put(null, new DbaTest().input().put("name", "x").put("environment", "QA")));
        }
    }
}
