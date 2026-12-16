package io.doindev.codegraph.mcp.http;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SkillDistributionTest {
    @TempDir Path root;

    SkillDistribution distribution(Map<String, String> env) throws Exception {
        return new SkillDistribution(Files.createDirectories(root.resolve("home")), root.resolve("backups"), env);
    }

    @Test void installsEveryClientAtUserScopeAndReportsCurrent() throws Exception {
        var d = distribution(Map.of("CLAUDE_CONFIG_DIR", root.resolve("claude-config").toString()));
        assertEquals(List.of("codex", "copilot", "claude", "windsurf"), d.clientIds());
        for (String client : d.select("all")) {
            assertEquals(SkillDistribution.State.MISSING, d.status(client, null).state());
            assertEquals("installed", d.install(client, null, false));
            assertEquals(SkillDistribution.State.CURRENT, d.status(client, null).state());
            assertEquals("current", d.install(client, null, false));
        }
        assertEquals(root.resolve("claude-config/skills/code-graph").toAbsolutePath(), d.destination("claude", null));
        assertEquals(root.resolve("home/.agents/skills/code-graph").toAbsolutePath(), d.destination("codex", null));
        assertEquals(root.resolve("home/.copilot/skills/code-graph").toAbsolutePath(), d.destination("copilot", null));
        Path skill = d.destination("codex", null);
        assertTrue(Files.readString(skill.resolve("SKILL.md")).startsWith("---\nname: code-graph"));
        assertTrue(Files.exists(skill.resolve("references/databases.md")));
        assertTrue(Files.exists(skill.resolve(SkillDistribution.MANIFEST)));
    }

    @Test void userEditsAreNeverOverwrittenWithoutForceAndBackup() throws Exception {
        var d = distribution(Map.of());
        d.install("claude", null, false);
        Path file = d.destination("claude", null).resolve("SKILL.md");
        Files.writeString(file, "my own notes");
        assertEquals(SkillDistribution.State.MODIFIED, d.status("claude", null).state());
        assertTrue(d.install("claude", null, false).startsWith("modified"));
        assertTrue(d.autoUpdate().isEmpty());
        assertEquals("my own notes", Files.readString(file));
        assertTrue(d.uninstall("claude", null, false).startsWith("modified"));
        String replaced = d.install("claude", null, true);
        assertTrue(replaced.startsWith("updated (previous copy saved to"), replaced);
        try (var backups = Files.list(root.resolve("backups"))) {
            Path backup = backups.findFirst().orElseThrow();
            assertEquals("my own notes", Files.readString(backup.resolve("SKILL.md")));
        }
        assertEquals(SkillDistribution.State.CURRENT, d.status("claude", null).state());
    }

    @Test void outdatedUnmodifiedCopiesAutoUpdate() throws Exception {
        var d = distribution(Map.of());
        d.install("copilot", null, false);
        Path target = d.destination("copilot", null);
        // Simulate an older release: different file content recorded faithfully in the manifest.
        Files.writeString(target.resolve("references/databases.md"), "old");
        String manifest = Files.readString(target.resolve(SkillDistribution.MANIFEST));
        String oldHash = SkillDistribution.hash(d.bundled.get("references/databases.md"));
        Files.writeString(target.resolve(SkillDistribution.MANIFEST), manifest.replace(oldHash, SkillDistribution.hash("old".getBytes())));
        assertEquals(SkillDistribution.State.OUTDATED, d.status("copilot", null).state());
        assertEquals(List.of("copilot"), d.autoUpdate());
        assertEquals(SkillDistribution.State.CURRENT, d.status("copilot", null).state());
    }

    @Test void olderInstallsWithoutManifestUpdateOnlyOnRequestWithBackup() throws Exception {
        var d = distribution(Map.of());
        Path target = d.destination("codex", null);
        Files.createDirectories(target.resolve("references"));
        Files.writeString(target.resolve("SKILL.md"), "---\nname: code-graph\n---\nolder release");
        assertEquals(SkillDistribution.State.LEGACY, d.status("codex", null).state());
        assertTrue(d.autoUpdate().isEmpty(), "No manifest: edits cannot be ruled out, so never auto-update");
        String result = d.install("codex", null, false);
        assertTrue(result.startsWith("updated (previous copy saved to"), result);
        assertEquals(SkillDistribution.State.CURRENT, d.status("codex", null).state());
    }

    @Test void projectScopeInstallsIntoTheRepositoryAndUninstalls() throws Exception {
        var d = distribution(Map.of());
        Path project = Files.createDirectories(root.resolve("repo"));
        d.install("claude", project, false);d.install("copilot", project, false);d.install("codex", project, false);
        assertTrue(Files.exists(project.resolve(".claude/skills/code-graph/SKILL.md")));
        assertTrue(Files.exists(project.resolve(".github/skills/code-graph/SKILL.md")));
        assertTrue(Files.exists(project.resolve(".agents/skills/code-graph/SKILL.md")));
        assertEquals("removed", d.uninstall("claude", project, false));
        assertFalse(Files.exists(project.resolve(".claude/skills/code-graph")));
        assertThrows(IllegalArgumentException.class, () -> d.select("vim"));
    }
}
