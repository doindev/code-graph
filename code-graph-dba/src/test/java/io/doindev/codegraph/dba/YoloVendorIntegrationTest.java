package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Runs only against ownership-labelled disposable fixtures provisioned by the harness. */
class YoloVendorIntegrationTest {
    @TempDir Path root;
    @TempDir Path work;
    DbaRuntime runtime;String principal,session,schema;
    JsonNode call(String name,ObjectNode args){return runtime.agentBlockingCall(principal,session,name,args,null);}
    ObjectNode target(){return Profiles.JSON.createObjectNode().put("connection","YOLO vendor").put("database","approval_test").put("schema",schema);}
    JsonNode ok(JsonNode result){assertEquals("ok",result.path("status").asText(),result.toPrettyString());assertNotEquals("approved",result.path("approval").path("decision").asText());return result;}
    JsonNode sql(String source){return ok(call("dba_execute",target().put("sql",source)));}
    @Test @Timeout(180) void automaticWorkflowAgainstDisposableVendor()throws Exception{
        String owner=System.getenv("DBA_REUSABLE_DISPOSABLE");Assumptions.assumeTrue(owner!=null&&owner.matches("cgraph-reusable-qa-[a-f0-9]+"));
        String vendor=System.getenv("DBA_REUSABLE_VENDOR");schema=vendor.equals("postgresql")?"public":"approval_test";
        try(var app=new DbaRuntime(new DbaConfig(root,256L<<20,4,1000,100,30,60,"none",true),new DbaTest.MemoryVault(),false)){
            runtime=app;principal=runtime.trustedLocalAgent();session=UUID.randomUUID().toString();runtime.registerMcpSession(session,principal,System.currentTimeMillis()+600000);
            var repo=runtime.repositories().add(Profiles.JSON.createObjectNode().put("path",work.toString()).put("name","yolo-vendor"));
            var template=DatabaseCatalog.get(vendor);ObjectNode draft=Profiles.JSON.createObjectNode().put("name","YOLO vendor").put("templateId",vendor).put("url",System.getenv("DBA_REUSABLE_URL"))
                .put("jar",System.getenv("DBA_REUSABLE_JAR")).put("driverClass",template.driver()).put("username",System.getenv("DBA_REUSABLE_USER")).put("password",System.getenv("DBA_REUSABLE_PASSWORD")).put("readOnly",false)
                .put("repositoryId",repo.path("id").asText()).put("environment","TEST");
            runtime.profiles().put(null,draft);
            ok(call("dba_test_connection",Profiles.JSON.createObjectNode().put("connection","YOLO vendor")));
            String table=schema+".yolo_items";sql("CREATE TABLE "+table+"(id INT PRIMARY KEY, title VARCHAR(60))");sql("INSERT INTO "+table+" VALUES(1,'synthetic-yolo')");sql("UPDATE "+table+" SET title='updated-yolo' WHERE id=1");
            sql("CREATE VIEW "+schema+".yolo_view AS SELECT id,title FROM "+table);
            assertTrue(sql("SELECT id,title FROM "+table).toString().contains("updated-yolo"));
            ok(call("dba_explain",target().put("sql","SELECT id FROM "+table+" WHERE id=1")));
            ok(call("dba_describe",target().put("object","yolo_items")));
            String function=vendor.equals("postgresql")?"CREATE FUNCTION "+schema+".yolo_fn() RETURNS integer LANGUAGE SQL AS $$ SELECT 7 $$":"CREATE FUNCTION "+schema+".yolo_fn() RETURNS INT DETERMINISTIC RETURN 7";
            sql(function);sql("SELECT "+schema+".yolo_fn()");
            String procedure=vendor.equals("postgresql")?"CREATE PROCEDURE "+schema+".yolo_proc() LANGUAGE SQL AS $$ SELECT 8 $$":"CREATE PROCEDURE "+schema+".yolo_proc() SELECT 8";
            sql(procedure);sql("CALL "+schema+".yolo_proc()");
            sql("DROP PROCEDURE "+schema+".yolo_proc"+(vendor.equals("postgresql")?"()":""));sql("DROP FUNCTION "+schema+".yolo_fn"+(vendor.equals("postgresql")?"()":""));
            sql("DROP VIEW "+schema+".yolo_view");sql("DELETE FROM "+table);sql("TRUNCATE TABLE "+table);sql("DROP TABLE "+table);
            System.out.println("YOLO_VENDOR_VERIFIED "+vendor);
        }
    }
}
