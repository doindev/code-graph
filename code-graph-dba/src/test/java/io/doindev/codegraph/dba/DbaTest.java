package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DbaTest {
    @TempDir Path root;
    static final class MemoryVault implements Vault {
        final Map<String,byte[]> secrets=new HashMap<>();
        public void put(String id,byte[] secret){secrets.put(id,secret.clone());}
        public byte[] get(String id){if(!secrets.containsKey(id))throw new IllegalStateException("Missing vault entry");return secrets.get(id).clone();}
        public void remove(String id){secrets.remove(id);}
    }
    ObjectNode input()throws Exception{return Profiles.JSON.createObjectNode().put("name","test").put("driverClass","org.h2.Driver")
            .put("jar",Path.of(org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString())
            .put("url","jdbc:h2:mem:dba_"+UUID.randomUUID()).put("username","sa").put("readOnly",true);}
    @Test void configurationIsExplicitAndBounded(){assertTrue(DbaConfig.parse(new String[]{}).isEmpty());var c=DbaConfig.parse(new String[]{"--dba"}).orElseThrow();assertEquals(256L<<20,c.memoryBytes());assertEquals(4,c.concurrency());assertEquals(60,c.decisionTimeoutSeconds());assertEquals(75,DbaConfig.parse(new String[]{"--dba","--dba-decision-timeout","75"}).orElseThrow().decisionTimeoutSeconds());assertThrows(IllegalArgumentException.class,()->DbaConfig.parse(new String[]{"--dba-memory","64m"}));assertThrows(IllegalArgumentException.class,()->DbaConfig.parse(new String[]{"--dba","--dba-concurrency","99"}));assertThrows(IllegalArgumentException.class,()->DbaConfig.parse(new String[]{"--dba","--dba-decision-timeout","5"}));assertThrows(IllegalArgumentException.class,()->DbaConfig.parse(new String[]{"--dba","--dba-typo","1"}));}
    @Test void secretsNeverPersistInProfilesAndVaultReplacementsAreRemoved()throws Exception{
        var vault=new MemoryVault();String id;
        try(var p=new Profiles(root.resolve("profiles"),vault)){
            var b=input().put("password","test-secret-never-persist");var saved=p.put(null,b);id=saved.path("id").asText();
            assertFalse(saved.has("credentialRef"));assertFalse(saved.has("password"));assertEquals(1,vault.secrets.size());
            assertFalse(Files.readString(root.resolve("profiles/profiles.json")).contains("test-secret-never-persist"));
            p.put(id,b.put("password","replacement"));assertEquals(1,vault.secrets.size());
            assertFalse(p.publicList().toString().contains("credentialRef"));assertThrows(java.io.IOException.class,()->new Profiles(root.resolve("profiles"),vault));
        }
        try(var p=new Profiles(root.resolve("profiles"),vault)){assertEquals(1,p.publicList().size());p.remove(id);assertTrue(vault.secrets.isEmpty());}
    }
    @Test void secretsEmbeddedInUrlAreRejected()throws Exception{try(var p=new Profiles(root,new MemoryVault())){var b=input().put("url","jdbc:postgresql://localhost/test?password=bad");assertThrows(IllegalArgumentException.class,()->p.put(null,b));}}
    @Test void unrelatedDataDirectoryIsNotAdoptedOrModified()throws Exception{Path existing=root.resolve("keep.txt");Files.writeString(existing,"user content");assertThrows(java.io.IOException.class,()->new Profiles(root,new MemoryVault()));assertEquals("user content",Files.readString(existing));assertFalse(Files.exists(root.resolve(".code-graph-dba-owner")));}
    @ParameterizedTest @ValueSource(strings={"DROP DATABASE x","TRUNCATE x","DELETE FROM x","UPDATE x SET a=1","SELECT 1; DELETE FROM x","SELECT dangerous()","SELECT CAST('a' AS custom_type)","SELECT * INTO x FROM y","SELECT * FROM x FOR UPDATE","WITH gone AS (DELETE FROM x RETURNING *) SELECT * FROM gone","SELECT id FROM x ORDER BY dangerous()","SELECT id FROM x GROUP BY dangerous()","SELECT id FROM x WHERE dangerous() = 1","SELECT * FROM x JOIN y ON dangerous() = 1"})
    void unsupportedWritesAndReadSideEffectsFailClosed(String sql){assertThrows(IllegalArgumentException.class,()->SqlReadGuard.validate(sql));}
    @Test void simpleParameterizedSelectValuesAndQuotedSemicolonsWork(){assertEquals("SELECT 1",SqlReadGuard.validate("SELECT 1"));assertEquals("VALUES (1), (2)",SqlReadGuard.validate("VALUES (1), (2)"));assertDoesNotThrow(()->SqlReadGuard.validate("SELECT ';' AS x FROM public.example WHERE id = ?"));}
    @Test void envPlaceholderFailsWithoutEchoingItsValue(){assertThrows(IllegalArgumentException.class,()->Profiles.expand("${CODE_GRAPH_DBA_MISSING_TEST_1288}"));}
    @Test void jobOwnershipAndReleasedReservations()throws Exception{
        var cfg=new DbaConfig(root,64L<<20,2,10,5,10);
        try(var p=new Profiles(root,new MemoryVault());var connections=new Connections(p);var jobs=new QueryJobs(connections,cfg,s->true)){
            String id=p.put(null,input()).path("id").asText();
            String job=jobs.test("alice",id).path("id").asText();assertThrows(IllegalArgumentException.class,()->jobs.status("bob",job));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);JsonNode result;
            do{result=jobs.status("alice",job);if(result.path("finished").asLong()>0)break;Thread.sleep(20);}while(System.nanoTime()<deadline);
            assertEquals("complete",result.path("state").asText(),result.toString());assertTrue(result.path("result").path("connected").asBoolean());
            assertThrows(IllegalArgumentException.class,()->jobs.remove("bob",job));
            jobs.remove("alice",job);assertEquals(0,jobs.telemetry().path("reservedBytes").asLong());
        }
    }
    @Test void httpAuthenticationProfilesQueriesAndCleanup()throws Exception{
        var vault=new MemoryVault();var cfg=new DbaConfig(root.resolve("http"),64L<<20,2,10,5,10);
        HttpServer server=HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(),0),0);
        try(var runtime=new DbaRuntime(cfg,vault);var client=HttpClient.newHttpClient()){
            server.createContext("/",runtime::handle);server.start();String base="http://localhost:"+server.getAddress().getPort();
            assertEquals(200,request(client,base,"/dba","GET",null,null,null).statusCode());
            assertEquals(403,request(client,base,"/api/dba/connections","GET",null,null,null).statusCode());
            var bad=client.send(HttpRequest.newBuilder(URI.create(base+"/api/dba/login")).header("Origin","http://evil.invalid").header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),HttpResponse.BodyHandlers.ofString());assertEquals(403,bad.statusCode());
            var logged=request(client,base,"/api/dba/bootstrap","POST",Profiles.JSON.createObjectNode(),null,null);assertEquals(200,logged.statusCode());
            String cookie=logged.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0],csrf=Profiles.JSON.readTree(logged.body()).path("csrf").asText();
            assertTrue(logged.headers().firstValue("Set-Cookie").orElseThrow().contains("HttpOnly"));
            assertEquals(403,request(client,base,"/api/dba/connections","POST",input(),cookie,null).statusCode());
            var saved=request(client,base,"/api/dba/connections","POST",input().put("saveUntested",true).put("password","http-secret-value"),cookie,csrf);assertEquals(201,saved.statusCode(),saved.body());String id=Profiles.JSON.readTree(saved.body()).path("id").asText();
            for(String body:List.of(saved.body(),request(client,base,"/api/dba/connections","GET",null,cookie,null).body(),request(client,base,"/api/dba/connections/"+id,"GET",null,cookie,null).body()))
                assertFalse(body.contains("http-secret-value"),body);
            var secondLogin=request(client,base,"/api/dba/bootstrap","POST",Profiles.JSON.createObjectNode(),null,null);String otherCookie=secondLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
            assertEquals(400,request(client,base,"/api/dba/jobs/"+UUID.randomUUID(),"GET",null,otherCookie,null).statusCode());
            for(String retired:List.of("/api/dba/workspace","/api/dba/query/execute","/api/dba/metadata/object/action"))
                assertEquals(404,request(client,base,retired,"POST",Profiles.JSON.createObjectNode(),cookie,csrf).statusCode(),retired);
            assertEquals(403,request(client,base,"/api/dba/connections/"+id,"DELETE",null,cookie,null).statusCode());
            assertEquals(200,request(client,base,"/api/dba/connections/"+id,"DELETE",null,cookie,csrf).statusCode());
            assertEquals(404,request(client,base,"/dba/not-a-file.js","GET",null,null,null).statusCode());
        }finally{server.stop(0);}
        assertFalse(Files.exists(cfg.directory().resolve("browser-token")));
    }
    static HttpResponse<String> request(HttpClient c,String base,String path,String method,JsonNode data,String cookie,String csrf)throws Exception{
        var b=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",base).header("Content-Type","application/json");if(cookie!=null)b.header("Cookie",cookie);if(csrf!=null)b.header("X-Dba-CSRF",csrf);b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(data.toString()));return c.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
}
