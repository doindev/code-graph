package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** What "reads only" means for Assisted Approvals, per engine. */
class StatementSafetyTest {
    static JsonNode scope(String vendor) { return ReusableOperationTest.scope(vendor); }
    static StatementSafety.Kind kind(String vendor, String sql) { return StatementSafety.classify(sql, scope(vendor)).kind(); }

    @Test void verifiedReads() {
        for (String vendor : List.of("postgresql", "mysql", "mariadb", "h2", "oracle"))
            for (String sql : List.of("SELECT id, name FROM items WHERE id = 1", "SELECT i.id, o.total FROM items i JOIN orders o ON o.item_id = i.id",
                    "SELECT COUNT(*), MAX(total) FROM orders GROUP BY status HAVING COUNT(*) > 1", "SELECT id FROM items WHERE id = ?",
                    "WITH recent AS (SELECT id FROM orders) SELECT id FROM recent", "SELECT id FROM items; SELECT id FROM orders;"))
                assertEquals(StatementSafety.Kind.READ, kind(vendor, sql), vendor + ": " + sql);
        for (String vendor : List.of("postgresql", "mysql", "mariadb", "h2"))
            assertEquals(StatementSafety.Kind.READ, kind(vendor, "EXPLAIN SELECT id FROM items"), vendor);
        for (String sql : List.of("SHOW TABLES", "SHOW FULL TABLES FROM app", "SHOW COLUMNS FROM items", "SHOW INDEX FROM app.items", "SHOW CREATE TABLE items",
                "SHOW TABLE STATUS", "DESCRIBE items", "DESC app.items", "SHOW DATABASES"))
            assertEquals(StatementSafety.Kind.READ, kind("mysql", sql), sql);
        assertEquals(StatementSafety.Kind.READ, kind("postgresql", "SHOW search_path"));
    }

    @Test void canonicalSqlIsQualifiedAndRelationsKnown() {
        var v = StatementSafety.classify("select id from items", scope("postgresql"));
        assertEquals(List.of("SELECT id FROM \"public\".items"), v.units());
        assertEquals(List.of(new ReadQueries.Relation("app", "public", "items")), v.relations());
        var shown = StatementSafety.classify("SHOW COLUMNS FROM other.items", scope("mysql"));
        assertEquals(new ReadQueries.Relation("other", "other", "items"), shown.relations().getFirst());
        assertEquals(StatementSafety.Reach.OTHER, StatementSafety.reach(shown.relations(), BypassScope.sql(scope("mysql"))));
    }

    @Test void changes() {
        Map<String, List<String>> changes = Map.of(
                "postgresql", List.of("WITH d AS (DELETE FROM items RETURNING *) SELECT * FROM d", "SELECT * FROM items FOR UPDATE", "SELECT * INTO copy FROM items",
                        "SELECT pg_read_file('/etc/passwd')", "SELECT nextval('s')", "SELECT * FROM dblink('x','y') AS t(a int)", "EXPLAIN ANALYZE SELECT 1",
                        "EXPLAIN (ANALYZE) SELECT 1", "SET search_path = evil", "LOCK TABLE items", "CALL p()", "COPY items TO PROGRAM 'id'", "SELECT 1; DROP TABLE t",
                        "UPDATE items SET x = 1", "SELECT pg_sleep(10)", "SELECT * FROM generate_series(1, 10)"),
                "mysql", List.of("SELECT * FROM items INTO OUTFILE '/tmp/x'", "SELECT LOAD_FILE('/etc/passwd')", "SELECT SLEEP(5)", "SELECT BENCHMARK(1000000, MD5('a'))",
                        "SHOW PROCESSLIST", "SHOW GRANTS", "EXPLAIN ANALYZE SELECT 1", "SELECT * FROM items LOCK IN SHARE MODE", "DO SLEEP(1)", "LOAD DATA INFILE 'x' INTO TABLE items"),
                "oracle", List.of("EXPLAIN PLAN FOR SELECT 1 FROM dual", "SELECT s.NEXTVAL FROM dual", "SELECT DBMS_LOCK.SLEEP(5) FROM dual"),
                "h2", List.of("SELECT FILE_READ('/etc/passwd')", "SELECT * FROM CSVREAD('x.csv')", "SELECT * FROM LINK_SCHEMA('a','b','c','d','e','f')"),
                "sqlserver", List.of("SELECT * FROM items WITH (UPDLOCK)", "SELECT * FROM OPENROWSET('a','b','c')", "SELECT 1 EXEC xp_cmdshell 'dir'", "WAITFOR DELAY '00:00:05'"));
        changes.forEach((vendor, list) -> {
            for (String sql : list) assertNotEquals(StatementSafety.Kind.READ, kind(vendor, sql), vendor + ": " + sql);
        });
    }

    @Test void unknownWhenItCannotBeParsedOrHidesSomething() {
        for (String sql : List.of("SELEC 1", "SELECT /*! 1 */", "SELECT 1 /* unterminated", "SELECT 'unterminated"))
            assertEquals(StatementSafety.Kind.UNKNOWN, kind("mysql", sql), sql);
    }

    @Test void reachOfStatementsAndGrantCoverage() {
        JsonNode target = BypassScope.sql(scope("postgresql"));
        assertEquals(StatementSafety.Reach.SCHEMA, BypassScope.reach("INSERT INTO items VALUES (1)", target));
        assertEquals(StatementSafety.Reach.DATABASE, BypassScope.reach("INSERT INTO other.items VALUES (1)", target));
        assertEquals(StatementSafety.Reach.OTHER, BypassScope.reach("INSERT INTO db2.other.items VALUES (1)", target));
        assertEquals(StatementSafety.Reach.UNKNOWN, BypassScope.reach("DO $$ BEGIN END $$ garbage(", target));
        var schemaGrant = Profiles.JSON.createObjectNode().put("level", "schema");
        schemaGrant.putObject("scope").put("connectionId", "fixed").put("database", "app").put("schema", "public");
        var databaseGrant = schemaGrant.deepCopy().put("level", "database");
        var connectionGrant = schemaGrant.deepCopy().put("level", "connection");
        for (var reach : StatementSafety.Reach.values()) {
            assertEquals(reach == StatementSafety.Reach.SCHEMA, ApprovalModes.covers(schemaGrant, target, reach, false), "schema " + reach);
            assertEquals(reach == StatementSafety.Reach.SCHEMA || reach == StatementSafety.Reach.DATABASE, ApprovalModes.covers(databaseGrant, target, reach, false), "database " + reach);
            assertTrue(ApprovalModes.covers(connectionGrant, target, reach, false), "connection " + reach);
        }
        var otherConnection = Profiles.JSON.createObjectNode().put("connectionId", "other").put("database", "app").put("schema", "public");
        assertFalse(ApprovalModes.covers(connectionGrant, otherConnection, StatementSafety.Reach.SCHEMA, false));
        assertTrue(ApprovalModes.covers(Profiles.JSON.createObjectNode().put("level", "session"), otherConnection, StatementSafety.Reach.UNKNOWN, false));
    }

    @Test void modeChoicesParseStrictly() {
        assertArrayEquals(new String[]{"full", "schema", "mcp_session"}, ApprovalModes.parse("mode:full:schema:session"));
        assertArrayEquals(new String[]{"assisted", "connection", "until_revoked"}, ApprovalModes.parse("mode:assisted:connection:always"));
        assertEquals("default", ApprovalModes.parse("mode:default")[0]);
        for (String bad : List.of("", "mode:root:schema:session", "mode:full:everything:session", "mode:full:schema:forever", "full"))
            assertThrows(IllegalArgumentException.class, () -> ApprovalModes.parse(bad), bad);
    }

    static JsonNode wrap(com.fasterxml.jackson.databind.node.ArrayNode choices) { var r = Profiles.JSON.createObjectNode(); r.set("allowChoices", choices); return r; }
    @Test void allowChoicesAreOrderedStrictestFirstAndSelectRulesOnlyForReads() {
        var scope = scope("postgresql");
        var read = ReadQueries.analyze("SELECT id FROM items", scope);
        var op = ReusableOperation.classify("SELECT id FROM items", scope);
        List<String> ids = new ArrayList<>();
        for (JsonNode c : ApprovalChoices.allow(op, true, read, scope, "orders", false, true)) ids.add(c.path("id").asText());
        assertEquals(List.of("once", "exact:session", "exact:always", "similar:session", "similar:always", "select:object:session", "select:schema:session",
                "select:database:session", "select:connection:session", "select:all:session", "select:object:always", "select:schema:always", "select:database:always",
                "select:connection:always", "select:all:always", "select:custom"), ids);
        var write = ReusableOperation.classify("DELETE FROM items", scope);
        var choices = ApprovalChoices.allow(write, true, null, scope, "orders", true, false);
        for (JsonNode c : choices) assertFalse(c.path("id").asText().startsWith("select:"), c.toString());
        assertTrue(ApprovalChoices.find(wrap(choices), "exact:always").path("confirm").asText().contains("PROD"), "a write rule on PROD needs confirmation");
        // A SELECT that is not verified still lists the SELECT rows, disabled, with the reason.
        var unverified = ApprovalChoices.allow(op, true, null, scope, "orders", false, false, "Unverified function requires one-time review: evil");
        JsonNode schemaRow = null;
        for (JsonNode c : unverified) if (c.path("id").asText().equals("select:all:always")) schemaRow = c;
        assertNotNull(schemaRow, unverified.toString());
        assertFalse(schemaRow.path("enabled").asBoolean());
        assertTrue(schemaRow.path("reason").asText().contains("evil"), schemaRow.toString());
        var offline = ApprovalChoices.allow(op, false, read, scope, "orders", false, true);
        assertThrows(IllegalArgumentException.class, () -> ApprovalChoices.find(wrap(offline), "select:schema:session"), "no rules without a live session");
        assertEquals("once", ApprovalChoices.find(wrap(offline), "once").path("id").asText());
    }
}
