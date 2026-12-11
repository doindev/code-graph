package io.doindev.codegraph.mcp;

import io.doindev.codegraph.index.Analyzers;
import io.doindev.codegraph.index.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MainTest {

    @Test void hybridArgumentsValidateBeforeOpeningStorage() {
        var analyzers = Analyzers.of(List.of());
        assertThrows(IllegalArgumentException.class, () -> Main.openWorkspace(new String[] {"--graph-storage", "invalid"}, analyzers));
        assertThrows(IllegalArgumentException.class, () -> Main.openWorkspace(new String[] {"--graph-storage"}, analyzers));
        assertThrows(IllegalArgumentException.class, () -> Main.openWorkspace(new String[] {"--graph-memory", "1m"}, analyzers));
        try (var workspace = Main.openWorkspace(new String[] {"--graph-storage", "hybrid", "--graph-memory", "64m"}, analyzers)) {
            assertEquals("hybrid", workspace.storageStatus().get("mode"));
            assertEquals(64L << 20, workspace.storageStatus().get("budgetBytes"));
        }
    }

    @TempDir
    Path temp;

    @Test void persistedSettingsApplyBelowExplicitFlags() {
        var settings = new ServerSettings(temp.resolve("settings.json"));
        settings.putText(Main.SETTING_PROJECT_TTL, "90m");
        settings.putText(Main.SETTING_GRAPH_MEMORY, "64m");
        var reloaded = new ServerSettings(temp.resolve("settings.json"));
        assertEquals(java.time.Duration.ofMinutes(90), Main.projectTtl(new String[] {}, reloaded));
        assertEquals(java.time.Duration.ofMinutes(5), Main.projectTtl(new String[] {"--project-ttl", "5m"}, reloaded));
        assertEquals("64m", Main.graphMemory(new String[] {}, reloaded, "1g"));
        assertEquals("2g", Main.graphMemory(new String[] {"--graph-memory", "2g"}, reloaded, "1g"));
        reloaded.putText(Main.SETTING_PROJECT_TTL, "forever");
        assertEquals(java.time.Duration.ofHours(4), Main.projectTtl(new String[] {}, reloaded), "invalid persisted value falls back");
    }

    @Test void idleTimeoutArgumentDefaultsAndValidation() {
        var empty = new ServerSettings(temp.resolve("empty-settings.json"));
        assertEquals(java.time.Duration.ofHours(4), Main.projectTtl(new String[] {}, empty));
        assertEquals(java.time.Duration.ofMinutes(30), Main.projectTtl(new String[] {"--project-ttl", "30m"}));
        assertThrows(IllegalArgumentException.class, () -> Main.projectTtl(new String[] {"--project-ttl"}));
        assertThrows(IllegalArgumentException.class, () -> Main.projectTtl(new String[] {"--project-ttl", "0s"}));
    }

    @Test
    void emptyWorkspaceFileStartsWithoutProjects() throws Exception {
        Path file = temp.resolve("workspace.json");
        Files.writeString(file, "{\"projects\":[]}");

        try (Workspace workspace = Main.openWorkspace(
                new String[] {"--workspace", file.toString()}, Analyzers.of(List.of()))) {
            assertEquals(List.of(), workspace.projects());
        }
    }
}
