package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** YOLO mode on the blocking agent surface: no prompts, no grants, but sessions, revocation, audit and result caps still hold. */
class YoloTest {
    @TempDir Path root;
    @TempDir Path work;
    DbaRuntime runtime;
    final DbaTest.MemoryVault vault=new DbaTest.MemoryVault();
    String principal,session,database;
    @BeforeEach void start()throws Exception{
        database="YOLO_"+UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
        runtime=new DbaRuntime(new DbaConfig(root,64L<<20,2,100,100,15,60,"desktop",true),vault,false,new ApprovalBroker.Desktop(){
            public boolean available(){throw new AssertionError("YOLO must not probe the desktop");}
            public boolean browse(java.net.URI uri){throw new AssertionError("No browser");}
            public void show(JsonNode request,int waiting,java.util.function.Consumer<ApprovalBroker.Decision> decide,Runnable detailed){throw new AssertionError("No prompt");}
            public void dismiss(){}
        });
        principal=runtime.trustedLocalAgent();session=UUID.randomUUID().toString();runtime.registerMcpSession(session,principal,System.currentTimeMillis()+600000);
        var repo=runtime.repositories().add(Profiles.JSON.createObjectNode().put("path",work.toString()).put("name","yolo-app"));
        runtime.profiles().put(null,new DbaTest().input().put("templateId","h2").put("name","YOLO fixture").put("url","jdbc:h2:mem:"+database+";DB_CLOSE_DELAY=-1")
                .put("readOnly",false).put("repositoryId",repo.path("id").asText()).put("environment","PROD"));
    }
    @AfterEach void close(){runtime.close();}
    JsonNode call(String operation,ObjectNode input){return runtime.agentBlockingCall(principal,session,operation,input,null);}
    JsonNode sql(String sql){
        JsonNode result=call("dba_execute",Profiles.JSON.createObjectNode().put("connection","YOLO fixture").put("sql",sql));
        assertEquals("ok",result.path("status").asText(),result.toPrettyString());
        return result;
    }

    @Test void strictStartupFlagsAndDefaultOff(){
        assertFalse(DbaConfig.parse(new String[]{"--dba"}).orElseThrow().yolo());
        assertTrue(DbaConfig.parse(new String[]{"--dba","--yolo"}).orElseThrow().yolo());
        for(String[] args:List.of(new String[]{"--yolo"},new String[]{"--dba","--yolo=false"},new String[]{"--dba","--yolo","false"},new String[]{"--dba","--YOLO"},new String[]{"--dba","--no-dba","--yolo"}))
            assertThrows(IllegalArgumentException.class,()->DbaConfig.parse(args));
    }
    @Test void readsWritesAndDestructiveSqlNeedNoPromptOrGrant()throws Exception{
        assertTrue(runtime.approvalsEnabled());
        sql("CREATE TABLE PUBLIC.ITEMS(ID INT PRIMARY KEY, NAME VARCHAR(40))");
        sql("INSERT INTO PUBLIC.ITEMS VALUES(1,'fixture')");
        sql("UPDATE PUBLIC.ITEMS SET NAME='changed' WHERE ID=1");
        assertTrue(sql("SELECT * FROM PUBLIC.ITEMS").toString().contains("changed"));
        sql("CREATE VIEW PUBLIC.ITEM_VIEW AS SELECT ID FROM PUBLIC.ITEMS");
        sql("DROP VIEW PUBLIC.ITEM_VIEW");sql("DELETE FROM PUBLIC.ITEMS");sql("TRUNCATE TABLE PUBLIC.ITEMS");sql("DROP TABLE PUBLIC.ITEMS");
        ApprovalQueue approvals=field("approvals");assertTrue(approvals.reusable.list(principal).isEmpty());
    }
    @Test void endedSessionsCannotCallTools(){
        sql("SELECT 1");
        runtime.endMcpSession(session);
        assertThrows(SecurityException.class,()->call("dba_list_connections",Profiles.JSON.createObjectNode()));
    }
    @Test void auditFailureIsFailClosed()throws Exception{
        Path audit=root.resolve("agent-automatic-authorization.jsonl");Files.deleteIfExists(audit);Files.createDirectory(audit);
        JsonNode result;
        try{result=call("dba_execute",Profiles.JSON.createObjectNode().put("connection","YOLO fixture").put("sql","CREATE TABLE PUBLIC.MUST_NOT_EXIST(ID INT)"));}
        catch(IllegalStateException expected){result=null;}
        if(result!=null)assertNotEquals("ok",result.path("status").asText(),result.toString());
        Files.delete(audit);
        JsonNode probe=call("dba_execute",Profiles.JSON.createObjectNode().put("connection","YOLO fixture").put("sql","SELECT * FROM PUBLIC.MUST_NOT_EXIST"));
        assertEquals("error",probe.path("status").asText(),"The unaudited statement must not have run: "+probe);
    }
    @Test void syntaxAndParametersFailBeforeExecutingAnything(){
        for(String sql:List.of("SELECT 'unterminated","SELECT ?","DELIMITER $$\nSELECT 1","SELECT 1;".repeat(SqlScript.MAX_UNITS+1)))
            assertThrows(IllegalArgumentException.class,()->call("dba_execute",Profiles.JSON.createObjectNode().put("connection","YOLO fixture").put("sql",sql)),sql);
    }
    @Test void automaticSqlRetainsAgentResultCaps(){
        JsonNode result=sql("SELECT X FROM SYSTEM_RANGE(1, 500)");List<JsonNode> rows=result.findValues("rows");
        assertTrue(rows.stream().anyMatch(n->n.isArray()&&n.size()==100),result.toPrettyString());
        assertTrue(rows.stream().allMatch(n->!n.isArray()||n.size()<=100));assertTrue(result.toString().contains("\"truncated\":true"));
    }
    @SuppressWarnings("unchecked") <T>T field(String name)throws Exception{var field=DbaRuntime.class.getDeclaredField(name);field.setAccessible(true);return (T)field.get(runtime);}
    @Test void namedAgentNeedsNoGrantsAndRevocationStillWorks()throws Exception{
        AgentAccess agents=field("agents");Profiles profiles=field("profiles");
        principal=agents.create(Profiles.JSON.createObjectNode().put("name","Named YOLO").set("grants",Profiles.JSON.createArrayNode()),profiles).path("id").asText();
        session=UUID.randomUUID().toString();runtime.registerMcpSession(session,principal,System.currentTimeMillis()+600000);
        assertEquals(1,call("dba_list_connections",Profiles.JSON.createObjectNode()).path("repositories").size());
        sql("CREATE TABLE PUBLIC.NAMED_AGENT(ID INT)");sql("DROP TABLE PUBLIC.NAMED_AGENT");
        agents.remove(principal);assertThrows(SecurityException.class,()->call("dba_list_connections",Profiles.JSON.createObjectNode()));
    }
}
