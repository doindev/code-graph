package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BypassScopeTest {
    static ObjectNode target(String database, String schema) {
        return Profiles.JSON.createObjectNode().put("connectionId", "c1").put("database", database).put("schema", schema);
    }

    @Test void tablesInTheTargetSchemaOrUnqualifiedAreInside() {
        ObjectNode t = target("SHOP", "PUBLIC");
        for (String sql : List.of("SELECT * FROM ORDERS", "SELECT * FROM PUBLIC.ORDERS", "SELECT * FROM public.orders",
                "SELECT * FROM SHOP.PUBLIC.ORDERS", "UPDATE \"PUBLIC\".\"ORDERS\" SET X=1", "DELETE FROM ORDERS WHERE ID=1",
                "INSERT INTO ORDERS SELECT * FROM PUBLIC.ARCHIVE", "CREATE TABLE PUBLIC.T(ID INT)", "SELECT 1"))
            assertEquals(List.of(), BypassScope.outside(sql, t), sql);
    }

    @Test void tablesInAnotherSchemaOrDatabaseAreOutside() {
        ObjectNode t = target("SHOP", "PUBLIC");
        assertEquals(List.of("BILLING.INVOICES"), BypassScope.outside("UPDATE BILLING.INVOICES SET PAID=1", t));
        assertEquals(List.of("OTHER.T"), BypassScope.outside("INSERT INTO ORDERS SELECT * FROM OTHER.T", t));
        assertEquals(List.of("HR.PUBLIC.PEOPLE"), BypassScope.outside("SELECT * FROM HR.PUBLIC.PEOPLE", t));
        assertEquals(List.of("BILLING.X"), BypassScope.outside("SELECT 1; DROP TABLE BILLING.X", t));
    }

    @Test void mysqlDatabaseQualifiedTablesMatchTheTargetDatabase() {
        ObjectNode t = target("shop", "");
        assertEquals(List.of(), BypassScope.outside("SELECT * FROM shop.orders", t));
        assertEquals(List.of("`billing`.`invoices`"), BypassScope.outside("SELECT * FROM `billing`.`invoices`", t));
    }

    @Test void sqlThatCannotBeParsedIsJudgedByItsTargetAlone() {
        assertEquals(List.of(), BypassScope.outside("BEGIN some_vendor_block(); END;", target("SHOP", "PUBLIC")));
    }

    @Test void labelsNameTheConnectionDatabaseAndSchema() {
        assertEquals("orders · SHOP · PUBLIC", BypassScope.label("orders", target("SHOP", "PUBLIC")));
        assertEquals("cache", BypassScope.label("cache", BypassScope.nativeTarget("c2", null)));
    }
}
