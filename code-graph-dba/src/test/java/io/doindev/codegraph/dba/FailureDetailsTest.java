package io.doindev.codegraph.dba;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;

class FailureDetailsTest {
    @TempDir Path directory;

    @Test void sqlErrorsAreReportedAsExecutionFailuresWithTheDriverMessage() {
        var error = new SQLSyntaxErrorException("relation \"orders\" does not exist", "42P01", 0);
        var d = FailureDetails.describe(error, null);
        assertEquals("execute", d.path("phase").asText());
        assertEquals("sql_error", d.path("code").asText());
        assertEquals("42P01", d.path("sqlState").asText());
        assertTrue(d.path("summary").asText().contains("relation \"orders\" does not exist"), d.toString());
        assertFalse(d.toString().contains("Connection setup failed"));
    }

    @Test void wrappedConnectionFailuresReportTheRootReasonAndRedactSecrets() {
        var root = new SQLException("FATAL: password authentication failed for user \"app\" password=hunter2", "28P01");
        var wrapped = new SQLException("JDBC connection or credential lookup failed", root);
        var d = FailureDetails.describe(wrapped, text -> text.replace("app", "[redacted]"));
        assertEquals("connect", d.path("phase").asText());
        assertEquals("authentication_failed", d.path("code").asText());
        assertFalse(d.toString().contains("hunter2"), d.toString());
        assertFalse(d.path("message").asText().contains("\"app\""), d.toString());
        assertTrue(d.path("summary").asText().startsWith("Connection failed:"));
    }

    @Test void urlCredentialsAreRedacted() {
        var d = FailureDetails.describe(new SQLNonTransientConnectionException("Cannot reach jdbc:postgresql://bob:s3cret@db:5432/x"), null);
        assertFalse(d.toString().contains("s3cret"), d.toString());
        assertEquals("connect", d.path("phase").asText());
    }

    @Test void mavenDiagnosticsAreUnwrappedFromAnywhereInTheChain() {
        var diagnostic = DriverDiagnostics.describe("install", "maven", new java.io.IOException("PKIX path building failed"), "build output", java.util.List.of(), 1);
        var nested = new RuntimeException("job failed", new DriverDiagnostics.Failure(diagnostic));
        var d = FailureDetails.describe(nested, null);
        assertEquals("certificate", d.path("code").asText());
        assertTrue(d.path("details").asText().contains("build output"));
        assertFalse(d.toString().contains("withheld"));
    }

    @Test void repositoryMetadataAndSettingsAreParsed() throws Exception {
        var versions = MavenRepositoryVersions.versions("""
            <metadata><versioning><versions><version>42.7.10</version><version>42.7.2</version><version>42.8.0-rc1</version></versions></versioning></metadata>
            """.getBytes());
        assertEquals(java.util.List.of("42.7.2", "42.7.10", "42.8.0-rc1"), versions);
        Path settings = directory.resolve("settings.xml");
        Files.writeString(settings, """
            <settings><mirrors><mirror><id>corp</id><mirrorOf>central</mirrorOf><url>https://nexus.corp/repo/</url></mirror></mirrors>
            <proxies><proxy><active>true</active><protocol>https</protocol><host>proxy.corp</host><port>3128</port><password>secret</password></proxy></proxies></settings>
            """);
        var read = MavenRepositoryVersions.Settings.read(settings);
        assertEquals("https://nexus.corp/repo/", read.mirror());
        assertEquals("proxy.corp", read.proxy().getHostString());
        assertEquals(3128, read.proxy().getPort());
        assertTrue(DriverBundles.centralUrl("org.postgresql", "postgresql", "42.7.10").endsWith("/org.postgresql/postgresql/42.7.10"));
        assertEquals("https://central.sonatype.com/", DriverBundles.centralUrl("bad/../x", "y", null));
    }
}
