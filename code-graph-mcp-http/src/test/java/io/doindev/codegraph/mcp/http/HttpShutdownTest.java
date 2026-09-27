package io.doindev.codegraph.mcp.http;

import io.doindev.codegraph.index.*;
import io.doindev.codegraph.config.CodeGraphConfig;
import io.doindev.codegraph.dba.DbaConfig;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpShutdownTest {
    @TempDir Path root;
    static HttpServer start(Path directory)throws Exception{
        var workspace=Workspace.open(List.of(),Analyzers.discover(),p->CodeGraphConfig.defaults(),true,64L<<20);
        return HttpServer.start(workspace,0,0,true,Duration.ofHours(1),new DbaConfig(directory,64L<<20,1,10,5,10,60,"none"));
    }
    @Test @Timeout(30) void closeReleasesPortsAndAllowsImmediateDbaRestart()throws Exception{
        var server=start(root.resolve("dba"));int port=server.port(),viz=server.vizPort();server.close();server.close();
        try(var listener=new java.net.ServerSocket(port);var ui=new java.net.ServerSocket(viz);var restarted=start(root.resolve("dba"))){assertTrue(restarted.port()>0);}
    }
    @Test @Timeout(40) void normalJvmExitRunsHttpShutdownHook()throws Exception{
        Path temp=Files.createDirectory(root.resolve("temp")),data=root.resolve("dba"),log=root.resolve("child.log");
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),
            "--enable-native-access=ALL-UNNAMED","-Djava.awt.headless=true","-Djava.io.tmpdir="+temp,"-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),Child.class.getName(),data.toString());
        builder.environment().remove("CODE_GRAPH_ROOT");builder.redirectError(log.toFile());Process child=builder.start();
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream()));var executor=Executors.newVirtualThreadPerTaskExecutor()){
            assertEquals("READY",executor.submit(reader::readLine).get(20,TimeUnit.SECONDS));
            child.getOutputStream().write(1);child.getOutputStream().flush();assertTrue(child.waitFor(15,TimeUnit.SECONDS));assertEquals(0,child.exitValue(),Files.readString(log));
            assertTrue(Files.readString(log).contains("code-graph-http: shutdown cleanup finished"));
            try(var paths=Files.list(temp)){assertTrue(paths.noneMatch(p->p.getFileName().toString().startsWith("code-graph-session-")));}
            try(var restarted=start(data)){}
        }finally{if(child.isAlive()){child.destroy();if(!child.waitFor(3,TimeUnit.SECONDS))child.destroyForcibly();}}
    }
    public static class Child {
        public static void main(String[] args)throws Exception{
            start(Path.of(args[0]));System.out.println("READY");System.out.flush();System.in.read();System.exit(0);
        }
    }
}
