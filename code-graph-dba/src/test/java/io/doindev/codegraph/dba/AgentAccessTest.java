package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentAccessTest {
    @TempDir Path directory;
    static ObjectNode grant(String connection){var n=Profiles.JSON.createObjectNode().put("name","test agent");n.putArray("grants").addObject().put("connectionId",connection).putArray("objects").addObject().put("schema","public").put("name","items");return n;}
    @Test void builtInLocalIdentityPersistsWithoutSecretsOrAutomaticGrants()throws Exception{
        var agents=new AgentAccess(directory);String local=agents.trustedLocal();
        assertEquals(local,agents.trustedLocal());assertEquals(1,agents.list().size());assertTrue(agents.alive("agent:"+local));
        assertTrue(agents.agent(local).path("trustedLocal").asBoolean());assertTrue(agents.agent(local).path("grants").isEmpty());
        assertFalse(Files.readString(directory.resolve("agents.json")).contains("tokenHash"));
        assertThrows(SecurityException.class,()->agents.authenticate(local));
        assertThrows(IllegalArgumentException.class,()->agents.remove(local));
        assertFalse(agents.permitsRead(local,"query",Profiles.JSON.createObjectNode().put("connectionId",UUID.randomUUID().toString())));
        assertEquals(local,new AgentAccess(directory).trustedLocal());
    }
    @Test void localTransportListsNamesOnlyAndCannotWriteWithoutAnApprovalChannel()throws Exception{
        var vault=new DbaTest.MemoryVault();
        try(var runtime=new DbaRuntime(new DbaConfig(directory,64L<<20,2,100,100,5,60,"none"),vault,false)){
            var repo=runtime.repositories().add(Profiles.JSON.createObjectNode().put("path",Files.createDirectories(directory.resolve("app")).toString()).put("name","app"));
            runtime.profiles().put(null,new DbaTest().input().put("templateId","h2").put("password","fixture-secret").put("repositoryId",repo.path("id").asText()).put("environment","DEV"));
            String local=runtime.trustedLocalAgent(),session=UUID.randomUUID().toString();runtime.registerMcpSession(session,local,System.currentTimeMillis()+60_000);
            var list=runtime.agentBlockingCall(local,session,"dba_list_connections",Profiles.JSON.createObjectNode(),null);
            assertEquals("test",list.path("repositories").get(0).path("connections").get(0).path("name").asText(),list.toString());
            for(String leak:List.of("jdbc:","credential","fixture-secret","\"url\""))assertFalse(list.toString().contains(leak),leak);
            var delete=Profiles.JSON.createObjectNode().put("connection","test").put("sql","DELETE FROM PUBLIC.ITEMS");
            try{assertNotEquals("ok",runtime.agentBlockingCall(local,session,"dba_execute",delete,null).path("status").asText());}
            catch(IllegalStateException|SecurityException|IllegalArgumentException expected){/* no approval channel: nothing runs */}
        }
    }
    @Test void tokensAreHashedGrantsPersistAndRevocationDenies()throws Exception{
        var vault=new DbaTest.MemoryVault();String token,id,connection;
        try(var p=new Profiles(directory,vault)){
            connection=p.put(null,new DbaTest().input()).path("id").asText();var agents=new AgentAccess(directory);
            var created=agents.create(grant(connection),p);token=created.path("token").asText();id=created.path("id").asText();
            assertEquals(id,agents.authenticate(token));assertFalse(agents.list().toString().contains("token"));assertFalse(Files.readString(directory.resolve("agents.json")).contains(token));
            assertThrows(SecurityException.class,()->agents.authenticate("x".repeat(43)));
        }
        try(var runtime=new DbaRuntime(new DbaConfig(directory,64L<<20,2,1000,1000,5),vault,false)){
            assertFalse(Files.exists(directory.resolve("browser-token")));assertEquals(id,runtime.authenticateAgent(token));
            assertTrue(runtime.agentAlive(id));
            assertThrows(SecurityException.class,()->runtime.agentBlockingCall(null,null,"dba_list_connections",Profiles.JSON.createObjectNode(),null));
            new AgentAccess(directory).remove(id); // A runtime owns its snapshot; persistence is validated on the next open below.
        }
        var reloaded=new AgentAccess(directory);assertThrows(SecurityException.class,()->reloaded.authenticate(token));
    }
    @Test void allReferencedObjectsAreAuthorizedAndUnsupportedSyntaxFailsClosed(){
        var allowed=Set.of("public.items","public.other","Case.Mixed");
        java.util.function.BiConsumer<String,String> check=(s,n)->{if(!allowed.contains(s+"."+n))throw new IllegalArgumentException("denied");};
        for(String sql:List.of("SELECT * FROM public.items", "SELECT a.id FROM public.items a JOIN public.other b ON a.id=b.id", "SELECT * FROM \"Case\".\"Mixed\"", "SELECT * FROM public.items WHERE id IN (SELECT id FROM public.other)"))assertDoesNotThrow(()->SqlReadGuard.validate(sql,check),sql);
        for(String sql:List.of("SELECT * FROM items", "SELECT * FROM public.secret", "SELECT * FROM public.items WHERE id IN (SELECT id FROM public.secret)", "SELECT * FROM public.items JOIN public.secret ON true", "EXPLAIN ANALYZE SELECT * FROM public.items", "ANALYZE public.items", "SELECT * FROM public.items; DROP TABLE public.items", "WITH x AS (SELECT * FROM public.secret) SELECT * FROM x", "SELECT pg_sleep(1)", "SELECT * FROM public.items ORDER BY dangerous()"))assertThrows(IllegalArgumentException.class,()->SqlReadGuard.validate(sql,check),sql);
    }
    @Test void agentByteAndCellLimitsAreIndependentOfRowLimit()throws Exception {
        try(var c=java.sql.DriverManager.getConnection("jdbc:h2:mem:bytes_"+UUID.randomUUID());var s=c.createStatement();var rs=s.executeQuery("SELECT REPEAT('x',8192) A,REPEAT('y',8192) B FROM SYSTEM_RANGE(1,1000)")){
            var result=QueryJobs.rows(rs,100,1<<20);assertTrue(result.path("truncated").asBoolean());assertTrue(result.path("rowCount").asInt()<100);assertTrue(Profiles.JSON.writeValueAsBytes(result).length<1<<20);
        }
    }
}
