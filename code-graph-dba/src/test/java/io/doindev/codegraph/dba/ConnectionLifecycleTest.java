package io.doindev.codegraph.dba;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionLifecycleTest {
    @TempDir Path root;
    @Test void lifecycleEndpointsRequireBrowserSessionAndCsrf()throws Exception{
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(),0),0);
        try(var runtime=new DbaRuntime(new DbaConfig(root,64L<<20,2,10,5,10),new DbaTest.MemoryVault());var client=java.net.http.HttpClient.newHttpClient()){
            server.createContext("/",runtime::handle);server.start();String base="http://localhost:"+server.getAddress().getPort();
            var login=DbaTest.request(client,base,"/api/dba/bootstrap","POST",Profiles.JSON.createObjectNode(),null,null);String cookie=login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0],csrf=Profiles.JSON.readTree(login.body()).path("csrf").asText();
            var saved=DbaTest.request(client,base,"/api/dba/connections","POST",new DbaTest().input().put("saveUntested",true),cookie,csrf);assertEquals(201,saved.statusCode());String path="/api/dba/connections/"+Profiles.JSON.readTree(saved.body()).path("id").asText();
            // Connect/disconnect, metadata browsing and ordering belonged to the retired database IDE.
            for(String[] retired:new String[][]{{path+"/state","GET"},{path+"/connect","POST"},{path+"/disconnect","POST"},{"/api/dba/metadata/tree","POST"},{"/api/dba/connections/order","PUT"}})
                assertEquals(404,DbaTest.request(client,base,retired[0],retired[1],retired[1].equals("GET")?null:Profiles.JSON.createObjectNode(),cookie,csrf).statusCode(),retired[0]);
            assertEquals(404,DbaTest.request(client,base,"/dba/metadata-tree.js","GET",null,cookie,null).statusCode(),"Removed UI modules are no longer served");
            var color=Profiles.JSON.createObjectNode().put("color","#ed6363");
            assertEquals(403,DbaTest.request(client,base,path+"/appearance","PUT",color,cookie,null).statusCode());
            assertEquals(200,DbaTest.request(client,base,path+"/appearance","PUT",color,cookie,csrf).statusCode());
        }finally{server.stop(0);}
    }
}
