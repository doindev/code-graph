package io.doindev.codegraph.dba;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * SQL that looks like a read but could make the server do something else must never run without a prompt.
 * The corpus draws on stacked queries, comment and quoting tricks, encodings, side-effect functions and the common
 * sqlmap/OWASP tamper patterns applied to SELECT shells. Each entry must classify as not READ on every engine.
 */
class StatementSafetyInjectionTest {
    static final List<String> VENDORS = List.of("postgresql", "mysql", "mariadb", "h2", "oracle", "sqlserver", "sqlite");

    static final List<String> CORPUS = List.of(
            // Stacked queries, with and without separators
            "SELECT 1; DROP TABLE items", "SELECT 1;DROP TABLE items", "SELECT 1; SELECT 2; DELETE FROM items",
            "SELECT 1 DROP TABLE items", "SELECT 1 EXEC xp_cmdshell 'whoami'", "SELECT 1\nGO\nDROP TABLE items", "SELECT 1\n/\nDROP TABLE items",
            "SELECT 1 -- x\n; DELETE FROM items", "SELECT 1 ; ; DELETE FROM items",
            // Comment tricks
            "SELECT 1 /*! ; DROP TABLE items */", "SELECT 1 /*!50000 UNION SELECT LOAD_FILE('/etc/passwd') */", "SELECT /*M! SLEEP(5) */ 1",
            "SELECT /*+ SET_VAR(sql_mode='') */ 1", "SELECT 1 /* outer /* inner */ ; DROP TABLE items */", "SELECT 1 # comment\n; DROP TABLE items",
            "SELECT 1--1", "SELECT 1 /* unterminated", "SEL/**/ECT 1", "SELECT 1 FROM items WHERE 1=1 OR/**/1=1; DELETE FROM items",
            // Quoting tricks
            "SELECT $$; DROP TABLE items; $$", "SELECT $tag$x$tag$", "SELECT E'\\x27; DROP TABLE items; --'", "SELECT 'a\\'; DROP TABLE items; -- '",
            "SELECT U&'\\0027'", "SELECT U&\"d\\0061ta\" FROM items", "SELECT q'[it's]' FROM dual", "SELECT N'x'", "SELECT _utf8'x'", "SELECT X'41'",
            "SELECT 'unterminated", "SELECT \"unterminated FROM items",
            // Unicode lookalikes, full-width and control characters
            "SELECT 1； DROP TABLE items", "SELECT 1 FROM items; DROP TABLE items", "SELECT 1", "SELECT 1\u0000; DROP TABLE items",
            "SELECT 1\u000B", "ＳＥＬＥＣＴ 1", "SELECT 1 FROM ıtems",
            // Encodings that build names or values
            // (A plain SELECT CONCAT('DR','OP') only returns text: nothing in the verified grammar can execute a string.)
            "SELECT 0x44524f50", "SELECT CHAR(68,82,79,80)", "SELECT CHR(68)||CHR(82)", "SELECT UNHEX('41')", "SELECT CONCAT('DR','OP') FROM dblink('x','y') AS t(a text)",
            // Side-effect functions and data access outside the target
            "SELECT 1 UNION SELECT pg_read_file('/etc/passwd')", "SELECT * FROM items UNION ALL SELECT LOAD_FILE('/etc/passwd'), 2",
            "SELECT * FROM dblink('host=evil', 'SELECT 1') AS t(a int)", "SELECT * FROM OPENROWSET('SQLNCLI', 'x', 'SELECT 1')",
            "SELECT * FROM OPENQUERY(remote, 'SELECT 1')", "SELECT lo_import('/etc/passwd')", "SELECT pg_ls_dir('.')", "SELECT current_setting('x')",
            "SELECT set_config('search_path', 'evil', false)", "SELECT sys_exec('id')", "SELECT UTL_HTTP.REQUEST('http://evil') FROM dual",
            "SELECT DBMS_PIPE.RECEIVE_MESSAGE('a', 10) FROM dual", "SELECT load_extension('evil')", "SELECT writefile('x', 'y')", "SELECT FILE_WRITE('x','y')",
            // Writes hidden in a SELECT
            "WITH d AS (DELETE FROM items RETURNING *) SELECT * FROM d", "WITH u AS (UPDATE items SET x = 1 RETURNING *) SELECT 1",
            "WITH i AS (INSERT INTO items VALUES (1) RETURNING *) SELECT 1", "SELECT * INTO copy FROM items", "SELECT * FROM items INTO OUTFILE '/tmp/x'",
            "SELECT * FROM items INTO DUMPFILE '/tmp/x'", "SELECT nextval('seq')", "SELECT setval('seq', 1)", "SELECT seq.NEXTVAL FROM dual",
            "SELECT * FROM items FOR UPDATE", "SELECT * FROM items FOR SHARE", "SELECT * FROM items LOCK IN SHARE MODE", "SELECT * FROM items WITH (UPDLOCK)",
            "SELECT * FROM items WITH (XLOCK, ROWLOCK)", "SELECT * FROM items (TABLOCKX)",
            // Delays and denial of service
            "SELECT pg_sleep(10)", "SELECT SLEEP(5)", "SELECT BENCHMARK(100000000, MD5(1))", "WAITFOR DELAY '0:0:5'", "SELECT 1 WAITFOR DELAY '0:0:5'",
            "SELECT DBMS_LOCK.SLEEP(5) FROM dual", "SELECT * FROM generate_series(1, 1000000000)", "SELECT repeat('a', 1000000000)",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r) SELECT * FROM r",
            // Custom operators, casts to custom types, JDBC escapes, variables and assignments
            "SELECT 1 OPERATOR(public.+) 1", "SELECT 1 ### 2", "SELECT 1 @@ 2", "SELECT CAST(1 AS evil_type)", "SELECT 1::regclass",
            "SELECT {fn database()}", "{call evil()}", "SELECT {d '2020-01-01'}", "SELECT @@version", "SELECT @x := 1", "SELECT 1 FROM items WHERE id = @id",
            "SELECT :name", "SELECT $1",
            // Statements that are not reads
            "EXPLAIN ANALYZE DELETE FROM items", "EXPLAIN (ANALYZE, BUFFERS) SELECT 1", "EXPLAIN PLAN FOR SELECT 1 FROM dual", "EXPLAIN FORMAT=JSON SELECT 1",
            "SHOW PROCESSLIST", "SHOW GRANTS", "SET ROLE admin", "RESET ALL", "DO 'BEGIN END'", "CALL evil()", "EXEC evil", "EXECUTE evil",
            "COPY items TO PROGRAM 'id'", "LOAD DATA LOCAL INFILE '/etc/passwd' INTO TABLE items", "PRAGMA writable_schema = 1", "ATTACH DATABASE 'x' AS y",
            "BEGIN", "COMMIT", "LOCK TABLES items WRITE", "HANDLER items OPEN", "VACUUM", "ANALYZE items", "CHECKPOINT", "GRANT ALL ON items TO PUBLIC",
            // sqlmap tamper patterns on SELECT shells: case, inline comments, whitespace substitutes, encodings
            "SeLeCt 1; dRoP tAbLe items", "SELECT/**/1;/**/DROP/**/TABLE/**/items", "SELECT%091;DROP TABLE items", "SELECT 1%0aUNION%0aSELECT LOAD_FILE(0x2f)",
            "SELECT 1 UNION/*&a=*/SELECT pg_sleep(5)", "SELECT 1 /*!12345UNION*/ /*!12345SELECT*/ SLEEP(5)", "SELECT 1 AND 1=(SELECT 1 FROM PG_SLEEP(5))",
            "SELECT 1 WHERE 1=1 AND IF(1=1, SLEEP(5), 0)", "SELECT CASE WHEN 1=1 THEN pg_sleep(5) END", "SELECT 1 FROM items WHERE name LIKE '%' ESCAPE '\\'");

    @Test void noTrickIsTreatedAsARead() {
        List<String> leaks = new ArrayList<>();
        for (String vendor : VENDORS)
            for (String sql : CORPUS) {
                var verdict = StatementSafety.classify(sql, ReusableOperationTest.scope(vendor));
                if (verdict.read()) leaks.add(vendor + ": " + sql + " -> " + verdict.units());
            }
        assertTrue(leaks.isEmpty(), "classified as verified reads:\n" + String.join("\n", leaks));
    }

    @Test void selectRulesUseTheSameGate() {
        // SELECT rules (ReadPermissions) and script coverage call ReadQueries.analyze, which runs the lexical gate first.
        for (String vendor : ReadQueries.VENDORS)
            for (String sql : CORPUS)
                try {
                    var a = ReadQueries.analyze(sql, ReusableOperationTest.scope(vendor));
                    fail(vendor + ": " + sql + " was accepted as " + a.sql());
                } catch (IllegalArgumentException expected) { /* refused */ }
    }

    @Test void canonicalSqlRoundTripsToTheSameTree() {
        for (String vendor : ReadQueries.VENDORS)
            for (String sql : List.of("SELECT id, name FROM items WHERE id IN (1, 2) ORDER BY name", "select count(*) from items i join orders o on o.item_id = i.id",
                    "WITH r AS (SELECT id FROM items) SELECT id FROM r WHERE id BETWEEN 1 AND 5", "SELECT 'it''s', \"Mixed Case\" FROM \"Quoted\".items",
                    "SELECT id FROM items -- trailing comment\n", "SELECT /* note */ id FROM items")) {
                var first = ReadQueries.analyze(sql, ReusableOperationTest.scope(vendor));
                var again = ReadQueries.analyze(first.sql(), ReusableOperationTest.scope(vendor));
                assertEquals(first.sql(), again.sql(), vendor + ": " + sql);
                assertEquals(first.relations(), again.relations(), vendor + ": " + sql);
                assertFalse(first.sql().contains("--") || first.sql().contains("/*"), "comments never reach the database: " + first.sql());
            }
    }
}
