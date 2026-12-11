package io.doindev.codegraph.mcp.http;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.doindev.codegraph.config.loader.ConfigLoader;
import io.doindev.codegraph.dba.DbaConfig;
import io.doindev.codegraph.index.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** The blocking agent DBA tools over the real HTTP and stdio transports. */
class DbaMcpHttpTest {
    static final ObjectMapper JSON=new ObjectMapper();
    @TempDir Path root;
    Path directory,repository;
    @BeforeEach void directories()throws Exception{directory=root.resolve("dba");repository=Files.createDirectories(root.resolve("orders-app"));}

    HttpServer start(int ui,boolean yolo)throws Exception{
        var config=yolo?new DbaConfig(directory,64L<<20,2,1000,100,10,60,"desktop",true):new DbaConfig(directory,64L<<20,2,1000,100,5,60,ui<0?"none":"browser");
        return HttpServer.start(Workspace.open(List.of(),Analyzers.discover(),ConfigLoader::load),0,ui,false,Duration.ofHours(1),config);
    }
    static String h2Jar()throws Exception{return Path.of(org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();}

    /** Registers a repository and an H2 DEV connection through the /dba browser API, as the UI does. */
    String[] browserSetup(HttpClient client,String base)throws Exception{
        var login=rest(client,base,"/bootstrap","POST",JSON.createObjectNode(),null,null);
        assertEquals(200,login.statusCode());String cookie=login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0],csrf=JSON.readTree(login.body()).path("csrf").asText();
        var repo=rest(client,base,"/repositories","POST",JSON.createObjectNode().put("path",repository.toString()).put("name","orders-app"),cookie,csrf);
        assertTrue(repo.statusCode()==200||repo.statusCode()==201,repo.body());String repositoryId=JSON.readTree(repo.body()).path("id").asText();
        var input=JSON.createObjectNode().put("name","orders dev").put("templateId","h2").put("url","jdbc:h2:mem:transport;DB_CLOSE_DELAY=-1").put("driverClass","org.h2.Driver").put("username","sa_secret_user")
                .put("saveUntested",true).put("jar",h2Jar()).put("repositoryId",repositoryId).put("environment","DEV").put("notes","fixture database");
        var saved=rest(client,base,"/connections","POST",input,cookie,csrf);assertEquals(201,saved.statusCode(),saved.body());
        assertEquals(403,rest(client,base,"/repositories","POST",JSON.createObjectNode().put("path",repository.toString()),cookie,null).statusCode(),"CSRF is required");
        return new String[]{cookie,csrf,JSON.readTree(saved.body()).path("id").asText()};
    }

    @Test @Timeout(120) void listingHidesCredentialsAndTransportEnforcesIdentity()throws Exception{
        String token,connection,previous;
        try(var client=HttpClient.newHttpClient()){
            try(var server=start(0,false)){
                assertEquals("127.0.0.1",server.host());String base="http://localhost:"+server.vizPort();
                String[] browser=browserSetup(client,base);connection=browser[2];
                var created=rest(client,base,"/agents","POST",JSON.createObjectNode().put("name","alice").set("grants",JSON.createArrayNode()),browser[0],browser[1]);
                assertEquals(201,created.statusCode(),created.body());token=JSON.readTree(created.body()).path("token").asText();
                assertEquals(200,client.send(HttpRequest.newBuilder(URI.create(base+"/dba")).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode());
                var repos=JSON.readTree(rest(client,base,"/repositories","GET",null,browser[0],null).body());
                assertEquals("orders dev",repos.path("repositories").get(0).path("connections").get(0).path("name").asText());
                String endpoint="http://localhost:"+server.port()+"/mcp";
                String local=initialize(client,endpoint,null);previous=initialize(client,endpoint,token);
                var tools=rpc(client,endpoint,local,null,"tools/list",JSON.createObjectNode()).body();
                for(String name:List.of("dba_list_connections","dba_execute","dba_describe","dba_explain","dba_native_command","dba_test_connection","dba_recent_failures"))assertTrue(tools.contains("\""+name+"\""),name);
                for(String removed:List.of("dba_execute_read_query","dba_job_status","dba_release_job","dba_request_live_sql","dba_get_connection_details"))assertFalse(tools.contains("\""+removed+"\""),removed);
                JsonNode listing=call(client,endpoint,local,null,"dba_list_connections",JSON.createObjectNode());
                String text=listing.toString();
                assertTrue(text.contains("orders-app")&&text.contains("orders dev")&&text.contains("DEV")&&text.contains("fixture database"),text);
                for(String secret:List.of("jdbc:","sa_secret_user",connection,"password","credential"))assertFalse(text.toLowerCase(Locale.ROOT).contains(secret.toLowerCase(Locale.ROOT)),secret+" leaked: "+text);
                assertFalse(text.contains("readOnly"));
                // Sessions are bound to the identity that created them.
                assertEquals(403,rpc(client,endpoint,previous,null,"tools/list",JSON.createObjectNode()).statusCode());
                assertEquals(403,rpc(client,endpoint,local,token,"tools/list",JSON.createObjectNode()).statusCode());
                assertEquals(403,rpc(client,endpoint,previous,"invalid-token","tools/list",JSON.createObjectNode()).statusCode());
                // Headless browser approval mode with no prompt available: the call reports, it never hangs or fakes success.
                JsonNode unknown=call(client,endpoint,local,null,"dba_execute",JSON.createObjectNode().put("connection","missing").put("sql","SELECT 1"));
                assertEquals("error",unknown.path("status").asText(),unknown.toString());assertTrue(unknown.toString().contains("dba_list_connections"));
            }
            try(var server=start(-1,false)){
                String endpoint="http://localhost:"+server.port()+"/mcp";
                assertEquals(404,rpc(client,endpoint,previous,token,"tools/list",JSON.createObjectNode()).statusCode(),"Sessions do not survive a restart");
                String session=initialize(client,endpoint,token);
                assertEquals(200,rpc(client,endpoint,session,token,"tools/list",JSON.createObjectNode()).statusCode());
            }
        }
    }

    @Test @Timeout(120) void yoloExecutesScriptsInOneBlockingCall()throws Exception{
        try(var client=HttpClient.newHttpClient()){
            try(var server=start(0,true)){
                String base="http://localhost:"+server.vizPort();browserSetup(client,base);
                String endpoint="http://localhost:"+server.port()+"/mcp",session=initialize(client,endpoint,null);
                var script=JSON.createObjectNode().put("connection","orders dev").put("repository","orders-app")
                        .put("sql","CREATE TABLE PUBLIC.HTTP_ITEMS(ID INT PRIMARY KEY, NAME VARCHAR(20)); INSERT INTO PUBLIC.HTTP_ITEMS VALUES (1,'a'),(2,'b'); SELECT NAME FROM PUBLIC.HTTP_ITEMS ORDER BY ID");
                JsonNode done=call(client,endpoint,session,null,"dba_execute",script);
                assertEquals("ok",done.path("status").asText(),done.toString());assertEquals(3,done.path("statementCount").asInt(),done.toString());
                assertTrue(done.toString().contains("\"b\""),done.toString());
                // Parallel calls each return their own result; nothing is left to release.
                var pool=Executors.newFixedThreadPool(4);
                try{
                    List<Future<JsonNode>> calls=new ArrayList<>();
                    for(int i=0;i<4;i++){int n=i;calls.add(pool.submit(()->call(client,endpoint,session,null,"dba_execute",JSON.createObjectNode().put("connection","orders dev").put("sql","SELECT "+n+" AS N"))));}
                    for(var f:calls)assertEquals("ok",f.get(60,TimeUnit.SECONDS).path("status").asText());
                }finally{pool.shutdownNow();}
                JsonNode described=call(client,endpoint,session,null,"dba_describe",JSON.createObjectNode().put("connection","orders dev").put("schema","PUBLIC").put("object","HTTP_ITEMS"));
                assertTrue(described.toString().contains("NAME"),described.toString());
                JsonNode tested=call(client,endpoint,session,null,"dba_test_connection",JSON.createObjectNode().put("connection","orders dev"));
                assertEquals("ok",tested.path("status").asText(),tested.toString());
                JsonNode bad=call(client,endpoint,session,null,"dba_execute",JSON.createObjectNode().put("connection","orders dev").put("sql","SELECT * FROM PUBLIC.NOPE"));
                assertEquals("error",bad.path("status").asText());assertFalse(bad.path("error").path("sqlState").asText().isBlank(),bad.toString());
                assertFalse(bad.toString().contains("Connection setup failed"),bad.toString());
            }
        }
    }

    @Test @Timeout(120) void deletedSessionReturnsNotFoundAndClientCanReinitialize()throws Exception{
        try(var client=HttpClient.newHttpClient();var server=start(-1,false)){
            String endpoint="http://localhost:"+server.port()+"/mcp";
            String session=initialize(client,endpoint,null);
            var delete=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(15)).header("Mcp-Session-Id",session).DELETE().build();
            int deleted=client.send(delete,HttpResponse.BodyHandlers.ofString()).statusCode();
            assertTrue(deleted>=200&&deleted<300,"Session termination failed: "+deleted);
            assertEquals(404,rpc(client,endpoint,session,null,"tools/list",JSON.createObjectNode()).statusCode());
            var staleStream=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(15)).header("Mcp-Session-Id",session).header("Accept","text/event-stream").GET().build();
            assertEquals(404,client.send(staleStream,HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404,client.send(delete,HttpResponse.BodyHandlers.ofString()).statusCode());
            String fresh=initialize(client,endpoint,null);assertNotEquals(session,fresh);
            var tools=rpc(client,endpoint,fresh,null,"tools/list",JSON.createObjectNode());
            assertEquals(200,tools.statusCode());assertTrue(tools.body().contains("list_projects"));
        }
    }

    @Test @Timeout(60) void stdioWithoutAgentTokenUsesTrustedLocalIdentity()throws Exception{
        var command=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),"--enable-native-access=ALL-UNNAMED","-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),"io.doindev.codegraph.mcp.Main","--dba","--dba-dir",directory.toString(),"--dba-approval-mode","none");
        command.environment().remove("CODE_GRAPH_DBA_AGENT_TOKEN");command.environment().remove("CODE_GRAPH_ROOT");command.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process child=command.start();var executor=Executors.newSingleThreadExecutor();
        try{
            var reader=new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream()));var writer=new java.io.PrintWriter(child.getOutputStream(),true);
            writer.println("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"local-stdio-test\",\"version\":\"1\"}}}");
            assertTrue(executor.submit(reader::readLine).get(20,TimeUnit.SECONDS).contains("serverInfo"));
            writer.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            writer.println("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"dba_list_connections\",\"arguments\":{}}}");
            String result=executor.submit(reader::readLine).get(20,TimeUnit.SECONDS);
            assertFalse(JSON.readTree(result).path("result").path("isError").asBoolean(true),result);assertTrue(result.contains("repositories"),result);
            writer.close();assertTrue(child.waitFor(15,TimeUnit.SECONDS),"stdio EOF must terminate its session and runtime");
        }finally{child.destroy();if(!child.waitFor(10,TimeUnit.SECONDS))child.destroyForcibly();executor.shutdownNow();}
    }

    static JsonNode call(HttpClient c,String url,String session,String token,String tool,JsonNode arguments)throws Exception{
        var params=JSON.createObjectNode().put("name",tool);params.set("arguments",arguments);
        var response=rpc(c,url,session,token,"tools/call",params);assertEquals(200,response.statusCode(),response.body());
        JsonNode result=payload(response.body()).path("result");
        return JSON.readTree(result.path("content").get(0).path("text").asText());
    }
    static String initialize(HttpClient c,String url,String token)throws Exception{
        var args=JSON.createObjectNode().put("protocolVersion","2025-06-18");args.putObject("capabilities");args.putObject("clientInfo").put("name","dba-test").put("version","1");
        var r=rpc(c,url,null,token,"initialize",args);assertEquals(200,r.statusCode(),r.body());return r.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }
    static HttpResponse<String> rpc(HttpClient c,String url,String session,String token,String method,JsonNode params)throws Exception{
        var body=JSON.createObjectNode().put("jsonrpc","2.0").put("id",1).put("method",method);body.set("params",params);
        var b=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90)).header("Content-Type","application/json").header("Accept","application/json, text/event-stream");if(session!=null)b.header("Mcp-Session-Id",session);if(token!=null)b.header("Authorization","Bearer "+token);
        return c.send(b.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
    static JsonNode payload(String body)throws Exception{for(String line:body.split("\n"))if(line.startsWith("data: "))return JSON.readTree(line.substring(6));return JSON.readTree(body);}
    static HttpResponse<String> rest(HttpClient c,String base,String path,String method,JsonNode data,String cookie,String csrf)throws Exception{
        var b=HttpRequest.newBuilder(URI.create(base+"/api/dba"+path)).header("Origin",base).header("Content-Type","application/json");if(cookie!=null)b.header("Cookie",cookie);if(csrf!=null)b.header("X-Dba-CSRF",csrf);
        return c.send(b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(data.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
}
