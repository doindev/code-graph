package io.doindev.codegraph.dba;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReadQueriesTest {
    @Test void commonReadsAndCteScopes(){
        for(String vendor:List.of("mysql","mariadb","postgresql")){
            var scope=ReusableOperationTest.scope(vendor);
            for(String sql:List.of(
                "SELECT COUNT(*) FROM items",
                "SELECT name, SUM(amount) FROM items GROUP BY name HAVING SUM(amount)>?",
                "WITH first AS (SELECT id FROM items), second AS (SELECT id FROM first) SELECT * FROM second UNION ALL SELECT id FROM other",
                "SELECT CASE WHEN id>1 THEN LOWER(name) ELSE UPPER(name) END FROM items",
                "SELECT COALESCE(name, 'empty'), NULLIF(id,0), ABS(id), CHAR_LENGTH(name) FROM items",
                "SELECT id FROM items WHERE EXISTS (SELECT 1 FROM other WHERE other.id=items.id)"
            )){
                var a=ReadQueries.analyze(sql,scope);assertFalse(a.relations().isEmpty(),sql);
                assertTrue(a.relations().stream().noneMatch(r->Set.of("first","second").contains(r.object())),sql);
            }
            assertEquals(1,ReadQueries.analyze("WITH items AS (SELECT id FROM actual) SELECT * FROM items",scope).relations().size());
        }
    }
    @Test void rejectsUnsafeSyntax(){
        for(String sql:List.of("DELETE FROM items","SELECT 1; SELECT 2","SELECT * FROM items FOR UPDATE","SELECT * FROM items FOR SHARE","SELECT * FROM items LOCK IN SHARE MODE","SELECT * FROM items INTO DUMPFILE '/tmp/copy'","SELECT * INTO copy FROM items",
            "SELECT * FROM items INTO OUTFILE '/tmp/copy'","SELECT evil(id) FROM items","SELECT ABS(id,id) FROM items","SELECT LOWER() FROM items","SELECT pg_sleep(3)",
            "WITH RECURSIVE x AS (SELECT 1 UNION ALL SELECT 1 FROM x) SELECT * FROM x",
            "WITH x AS (DELETE FROM items RETURNING *) SELECT * FROM x",
            "SELECT @secret","SELECT /*!50000 evil() */ 1","SELECT other.abs(1)","SELECT CAST(id AS customtype) FROM items",
            "SELECT * FROM app.public.items","SELECT CAST(id AS regclass) FROM items","SELECT CAST(id AS VARCHAR(x)) FROM items","SELECT evil() OVER () FROM items",
            "SELECT REPEAT('a', 1000000000)","SELECT LPAD('a', 1000000000, 'b')","SELECT IF(1=1, SLEEP(5), 0)")){
            assertThrows(IllegalArgumentException.class,()->ReadQueries.analyze(sql,ReusableOperationTest.scope("mysql")),sql);
        }
    }
    /** Read-only syntax real queries use (CTEs with casts, window functions, date functions, ||, derived tables). */
    @Test void acceptsEverydayReadQueries(){
        Map<String,List<String>> byVendor=Map.of(
            "postgresql",List.of(
                "WITH recent AS (SELECT o.id, o.total, CAST(o.created_at AS DATE) AS day FROM orders o WHERE o.created_at >= CURRENT_DATE - INTERVAL '7 days') SELECT day, COUNT(*), ROUND(SUM(total), 2) FROM recent GROUP BY day ORDER BY day",
                "SELECT id, ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY created_at DESC) AS rn FROM orders",
                "WITH a AS (SELECT customer_id, SUM(total) AS spent FROM orders GROUP BY customer_id), b AS (SELECT customer_id FROM a WHERE spent > 100) SELECT c.first_name || ' ' || c.last_name, EXTRACT(YEAR FROM c.created_at), c.id::text FROM customers c JOIN b ON b.customer_id = c.id",
                "SELECT DATE_TRUNC('month', created_at) AS month, STRING_AGG(name, ', '), LAG(total, 1) OVER (ORDER BY id), COALESCE(note, '') FROM orders",
                "SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) WHERE o.id = ANY (SELECT order_id FROM refunds) AND o.paid IS TRUE"),
            "mysql",List.of("WITH t AS (SELECT id, DATE_FORMAT(created_at, '%Y-%m') AS m FROM orders) SELECT m, COUNT(*) FROM t GROUP BY m","SELECT IFNULL(note, ''), IF(total > 10, 'big', 'small'), LEFT(name, 3) FROM orders"),
            "oracle",List.of("WITH t AS (SELECT id, NVL(note, 'none') AS note, TO_CHAR(created_at, 'YYYY-MM') AS m FROM orders) SELECT m, COUNT(*) FROM t GROUP BY m","SELECT DECODE(status, 'A', 1, 0), TRUNC(created_at) FROM orders"),
            "h2",List.of("WITH t AS (SELECT ID, YEAR(CREATED_AT) AS Y FROM ORDERS) SELECT Y, COUNT(*) FROM t GROUP BY Y"));
        byVendor.forEach((vendor,list)->{for(String sql:list)assertDoesNotThrow(()->ReadQueries.analyze(sql,ReusableOperationTest.scope(vendor)),vendor+": "+sql);});
        // PostgreSQL calls resolve to pg_catalog; SQL keywords (COALESCE, NULLIF, GREATEST, LEAST) stay as written.
        String pg=ReadQueries.analyze("SELECT DATE_TRUNC('day', created_at), COALESCE(a, b) FROM orders",ReusableOperationTest.scope("postgresql")).sql();
        assertTrue(pg.contains("pg_catalog.date_trunc(")&&pg.contains("COALESCE("),pg);
    }
    @Test void quotedNamesCrossSchemasAndAliases(){
        var mysql=ReadQueries.analyze("SELECT a.id FROM app.items a JOIN other.items b ON a.id=b.id",ReusableOperationTest.scope("mysql"));
        assertEquals(Set.of("app","other"),new HashSet<>(mysql.relations().stream().map(ReadQueries.Relation::database).toList()));
        var pg=ReadQueries.analyze("SELECT x.\"ID\" FROM \"Odd.Schema\".\"A.B\" x JOIN public.items y ON x.\"ID\"=y.id",ReusableOperationTest.scope("postgresql"));
        assertTrue(pg.relations().contains(new ReadQueries.Relation("app","Odd.Schema","A.B")));
        assertEquals(2,pg.relations().size());
        assertTrue(ReadQueries.analyze("SELECT ABS(id) FROM items",ReusableOperationTest.scope("postgresql")).sql().contains("pg_catalog.abs"));
    }
    @Test void inspectionAndNestedAliasesDoNotBroadenRelations(){
        var mysql=ReusableOperationTest.scope("mysql");
        assertEquals(List.of(new ReadQueries.Relation("other","","")),ReadQueries.inspection("SHOW CREATE DATABASE `other`",mysql).relations());
        assertEquals(List.of(new ReadQueries.Relation("other","other","a.b")),ReadQueries.inspection("SHOW CREATE TABLE `other`.`a.b`",mysql).relations());
        assertThrows(IllegalArgumentException.class,()->ReadQueries.inspection("SHOW CREATE TABLE a; SELECT * FROM secret",mysql));
        assertThrows(IllegalArgumentException.class,()->ReadQueries.analyze("SELECT /*m! evil() */ 1",mysql));
        var nested=ReadQueries.analyze("WITH x AS (SELECT * FROM first_table) SELECT * FROM x WHERE EXISTS (WITH x AS (SELECT * FROM second_table) SELECT * FROM x)",mysql);
        assertEquals(Set.of("first_table","second_table"),new HashSet<>(nested.relations().stream().map(ReadQueries.Relation::object).toList()));
        var shadow=ReadQueries.analyze("WITH x AS (SELECT * FROM x) SELECT * FROM x",mysql);
        assertEquals("x",shadow.relations().getFirst().object());
    }
    @Test void legacyGrammarDoesNotExpand(){
        for(String sql:List.of("SELECT COUNT(*) FROM items","WITH x AS (SELECT * FROM items) SELECT * FROM x","SELECT 1 UNION SELECT 2")){
            assertThrows(IllegalArgumentException.class,()->SqlReadGuard.validate(sql));
            assertFalse(ReusableOperation.classify(sql,ReusableOperationTest.scope("mysql")).eligible());
        }
    }
    @Test void oracleOwnerScopesPagingAndSequencePseudocolumns(){
        var scope=Profiles.JSON.createObjectNode().put("vendor","oracle").put("database","PDB1").put("schema","APP");
        var query=ReadQueries.analyze("SELECT a.id FROM items a JOIN other.items b ON a.id=b.id OFFSET 1 ROWS FETCH NEXT 3 ROWS ONLY",scope);
        assertEquals(Set.of(new ReadQueries.Relation("PDB1","APP","ITEMS"),new ReadQueries.Relation("PDB1","OTHER","ITEMS")),Set.copyOf(query.relations()));
        assertTrue(query.sql().contains("\"APP\".items"),query.sql());
        assertEquals(List.of(new ReadQueries.Relation("PDB1","Odd.Owner","Odd.Table")),ReadQueries.analyze("SELECT * FROM \"Odd.Owner\".\"Odd.Table\"",scope).relations());
        for(String sql:List.of("SELECT s.NEXTVAL FROM items","SELECT s.\"NEXTVAL\" FROM items","SELECT s.CURRVAL FROM items","SELECT * FROM items@remote","SELECT pkg.f(id) FROM items","SELECT * FROM items FOR UPDATE"))assertThrows(IllegalArgumentException.class,()->ReadQueries.analyze(sql,scope),sql);
        var cte=ReadQueries.analyze("WITH chosen AS (SELECT id FROM items) SELECT * FROM chosen UNION ALL SELECT id FROM items",scope);assertEquals(1,cte.relations().size());
    }

}