package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Agent requests that are not SQL: native commands and native connection tests, each approved once. */
class AgentRequestsTest {
    @TempDir Path directory;
    Profiles profiles;Connections connections;ConnectionSetup setup;AgentAccess agents;QueryJobs jobs;AgentRequests requests;NativeOperations nativeOperations;
    String principal,connection;
    @BeforeEach void start()throws Exception{
        profiles=new Profiles(directory,new DbaTest.MemoryVault());
        connection=profiles.put(null,Profiles.JSON.createObjectNode().put("name","Native local").put("templateId","redis-native").put("url","redis://127.0.0.1:1").put("password","never-return-this")).path("id").asText();
        connections=new Connections(profiles);agents=new AgentAccess(directory);
        principal=agents.create(Profiles.JSON.createObjectNode().put("name","builder").set("grants",Profiles.JSON.createArrayNode()),profiles).path("id").asText();
        jobs=new QueryJobs(connections,new DbaConfig(directory,64L<<20,2,100,100,5),agents::alive);setup=new ConnectionSetup(profiles,jobs);
        nativeOperations=new NativeOperations(profiles,jobs);
        requests=new AgentRequests(profiles,setup,agents,jobs);requests.nativeOperations(nativeOperations);
    }
    @AfterEach void stop()throws Exception{requests.close();jobs.close();nativeOperations.close();connections.close();profiles.close();}
    ObjectNode request(String id,String purpose){return Profiles.JSON.createObjectNode().put("requestId",id).put("purpose",purpose);}
    ObjectNode ping(String id){ObjectNode input=request(id,"Inspect local Redis only").put("connectionId",connection).put("connectionName","Native local").put("database","0");input.putArray("command").add("PING");return input;}

    @Test void waitExpiresWithoutRunning()throws Exception{
        var clock=new java.util.concurrent.atomic.AtomicLong(1000);
        try(var pending=new AgentRequests(profiles,setup,agents,jobs,clock::get)){
            pending.nativeOperations(nativeOperations);pending.approvalTimeout(()->10);
            String id=pending.request(principal,"connection_test",request("expire","Test expiry").put("connectionId",connection).put("connectionName","Native local")).path("id").asText();
            clock.addAndGet(10_001);
            JsonNode expired=pending.get(principal,id);assertEquals("expired",expired.path("state").asText());assertEquals("approval_timeout",expired.path("failureCode").asText());
            assertThrows(IllegalArgumentException.class,()->pending.decide("human",id,"approve_once",true,Profiles.JSON.createObjectNode()));
            assertEquals(0,nativeOperations.telemetry().path("clients").asInt());
        }
    }
    @Test void nativeCommandsRequireExactOneTimeReviewAndRejectStaleTargets()throws Exception{
        JsonNode pending=requests.request(principal,"native_command",ping("native-1"));
        assertEquals("awaiting_approval",pending.path("state").asText());assertFalse(pending.path("mutation").asBoolean());
        assertEquals(0,nativeOperations.telemetry().path("clients").asInt());assertFalse(pending.has("jobId"));
        for(String forged:List.of("always_allow","always_connection_read","session_exact"))
            assertThrows(IllegalArgumentException.class,()->requests.decide("human",pending.path("id").asText(),forged,true,Profiles.JSON.createObjectNode()),forged);
        assertEquals("awaiting_approval",requests.get(principal,pending.path("id").asText()).path("state").asText());
        assertThrows(IllegalArgumentException.class,()->requests.decide("human",pending.path("id").asText(),"approve_once",false,Profiles.JSON.createObjectNode()),"approval needs acknowledgement");
        profiles.rename(connection,Profiles.JSON.createObjectNode().put("name","Renamed native").put("expectedName","Native local"));
        assertThrows(IllegalArgumentException.class,()->requests.decide("human",pending.path("id").asText(),"approve_once",true,Profiles.JSON.createObjectNode()));
        assertEquals(0,nativeOperations.telemetry().path("clients").asInt());
    }
    @Test void connectionNameMustMatchTheStableId(){
        ObjectNode input=ping("wrong-name").put("connectionName","Someone else");
        assertTrue(assertThrows(IllegalArgumentException.class,()->requests.request(principal,"native_command",input)).getMessage().contains("exact name must match"));
    }
    @Test void trustedLocalTestsStillNeedHumanApprovalAndCanBeCancelled()throws Exception{
        principal=agents.trustedLocal();
        JsonNode test=requests.request(principal,"connection_test",request("local-test","Test only after approval").put("connectionId",connection).put("connectionName","Native local"));
        assertEquals("awaiting_approval",test.path("state").asText());assertFalse(test.has("jobId"));assertTrue(test.path("approvalChoices").isMissingNode()||test.path("approvalChoices").isArray());
        assertTrue(agents.agent(principal).path("grants").isEmpty());
        assertEquals("cancelled",requests.cancel(principal,test.path("id").asText()).path("state").asText());
        assertThrows(SecurityException.class,()->requests.get(agents.create(Profiles.JSON.createObjectNode().put("name","other").set("grants",Profiles.JSON.createArrayNode()),profiles).path("id").asText(),test.path("id").asText()));
    }
    @Test void retiredRequestTypesAreRejected(){
        for(String type:List.of("connection_create","connection_update","connection_delete","connection_details","binding_create"))
            assertThrows(IllegalArgumentException.class,()->requests.request(principal,type,request("retired-"+type,"Retired").put("connectionId",connection).put("connectionName","Native local")),type);
    }
    @Test void secretsNeverAppearInStatusListOrAudit()throws Exception{
        String id=requests.request(principal,"native_command",ping("secret-check")).path("id").asText();
        assertFalse(requests.get(principal,id).toString().contains("never-return-this"));
        assertFalse(requests.list().toString().contains("never-return-this"));
        assertFalse(Files.readString(directory.resolve("agent-administration-approvals.jsonl")).contains("never-return-this"));
    }
    @Test void unavailableAuditCannotAuthorize()throws Exception{
        String id=requests.request(principal,"native_command",ping("audit-fail")).path("id").asText();
        Path audit=directory.resolve("agent-administration-approvals.jsonl");Files.move(audit,audit.resolveSibling("audit-test-backup"));Files.createDirectory(audit);
        assertThrows(IllegalStateException.class,()->requests.decide("human",id,"approve_once",true,Profiles.JSON.createObjectNode()));
        assertEquals(0,nativeOperations.telemetry().path("clients").asInt());
    }
}
