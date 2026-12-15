package io.doindev.codegraph.dba;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeSettingsTest {
    @TempDir Path directory;

    @AfterEach void resetLimit() { DbaLimits.maxSqlBytes(DbaLimits.DEFAULT_MAX_SQL_BYTES); }

    private DbaConfig config(Set<String> explicit) {
        return new DbaConfig(directory, 256L << 20, 4, 1000, 100, 30, 60, "auto", false, DriverDownloadConfig.embedded(), explicit);
    }

    @Test void retiredCompareTimeoutFlagIsStillAccepted() {
        // Schema comparison was removed; old launch scripts that pass the flag must still start.
        var config = DbaConfig.parse(new String[]{"--dba", "--dba-compare-timeout", "900"}).orElseThrow();
        assertFalse(config.explicitFlags().contains("--dba-compare-timeout"));
    }
    @Test void persistsAcceptedValuesAndExplicitFlagsWin() throws Exception {
        var settings = new RuntimeSettings(directory);
        var request = Profiles.JSON.createObjectNode().put("timeoutSeconds", 120).put("agentRows", 50).put("maxSqlBytes", 65536);
        var accepted = RuntimeSettings.apply(config(Set.of()), request, Set.of());
        settings.save(accepted, request);
        assertEquals(65536, DbaLimits.maxSqlBytes());

        DbaLimits.maxSqlBytes(DbaLimits.DEFAULT_MAX_SQL_BYTES);
        var reloaded = new RuntimeSettings(directory);
        assertEquals(65536, DbaLimits.maxSqlBytes(), "max SQL size is restored on startup");
        var restored = reloaded.overlay(config(Set.of()));
        assertEquals(120, restored.timeoutSeconds());
        assertEquals(50, restored.agentRows());
        assertEquals(1000, restored.uiRows(), "unsaved values keep startup defaults");

        var flagged = reloaded.overlay(config(Set.of("--dba-timeout")));
        assertEquals(30, flagged.timeoutSeconds(), "explicit command-line flag wins");
        assertEquals(java.util.List.of("timeoutSeconds"), reloaded.overridden(flagged));
    }

    @Test void sqlLimitMessageNamesTheSetting() {
        DbaLimits.maxSqlBytes(DbaLimits.MIN_MAX_SQL_BYTES);
        String big = "SELECT '" + "x".repeat(20_000) + "'";
        var error = assertThrows(IllegalArgumentException.class, () -> DbaLimits.sql(big));
        assertTrue(error.getMessage().contains("Max SQL size"), error.getMessage());
        DbaLimits.maxSqlBytes(64 << 10);
        assertEquals(big, DbaLimits.sql(big));
        assertThrows(IllegalArgumentException.class, () -> DbaLimits.maxSqlBytes(1024));
        assertThrows(IllegalArgumentException.class, () -> DbaLimits.sql("  "));
    }

    @Test void invalidFileFallsBackWithWarning() throws Exception {
        Files.writeString(directory.resolve("runtime-settings.json"), "{\"version\":9}");
        var settings = new RuntimeSettings(directory);
        assertFalse(settings.warning().isEmpty());
        assertEquals(30, settings.overlay(config(Set.of())).timeoutSeconds());
    }
}
