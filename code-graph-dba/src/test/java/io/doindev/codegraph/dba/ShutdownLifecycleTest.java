package io.doindev.codegraph.dba;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ShutdownLifecycleTest {
    @TempDir Path root;
    static void ioFailure(org.junit.jupiter.api.function.Executable startup){
        Throwable failure=assertThrows(Exception.class,startup);while(failure!=null&&!(failure instanceof IOException))failure=failure.getCause();
        assertNotNull(failure,"startup must fail because of the filesystem");
    }
    DbaConfig config(){return new DbaConfig(root,64L<<20,1,10,5,10,60,"none");}
    @Test void startupFailureReleasesDirectoryLockAndLogsRootCause()throws Exception{
        var vault=new DbaTest.MemoryVault();try(var profiles=new Profiles(root,vault)){}
        Files.writeString(root.resolve("reusable-approvals.json"),"not json"); // Deterministic startup failure after the directory lock, no ACL edits.
        var log=new ByteArrayOutputStream();PrintStream previous=System.err;
        try{System.setErr(new PrintStream(log));ioFailure(()->new DbaRuntime(config(),vault,false));}
        finally{System.setErr(previous);}
        assertTrue(log.toString().contains("DBA startup failed"));assertTrue(log.toString().contains("caused by JsonParseException"),log.toString());
        try(var reopened=new Profiles(root,vault)){assertEquals(root.toAbsolutePath(),reopened.directory());}
        Files.delete(root.resolve("reusable-approvals.json"));
        try(var restarted=new DbaRuntime(config(),vault,false)){}
        try(var reopened=new Profiles(root,vault)){}
    }
    @Test void laterStartupFailureAlsoReleasesPreviouslyOpenedComponents()throws Exception{
        var vault=new DbaTest.MemoryVault();try(var profiles=new Profiles(root,vault)){}
        Files.writeString(root.resolve("reusable-approvals.json"),"not json");
        ioFailure(()->new DbaRuntime(config(),vault,false));
        try(var reopened=new Profiles(root,vault)){}
    }
    @Test void cleanupContinuesAfterFailureAndOwnershipIsReleasedLast()throws Exception{
        var resources=new ShutdownResources();var events=new ArrayList<String>();
        var profiles=resources.own("ownership",ShutdownResources.OWNERSHIP,new Profiles(root,new DbaTest.MemoryVault()));
        resources.own("files",ShutdownResources.FILES,()->{assertThrows(IOException.class,()->new Profiles(root,new DbaTest.MemoryVault()));events.add("files");});
        resources.own("workers",ShutdownResources.WORKERS,()->events.add("workers"));
        resources.own("broken",ShutdownResources.STOP,()->{events.add("stop");throw new IOException("secret-test-marker");});
        var log=new ByteArrayOutputStream();PrintStream previous=System.err;
        try{System.setErr(new PrintStream(log));resources.close();resources.close();}finally{System.setErr(previous);}
        assertEquals(List.of("stop","workers","files"),events);assertFalse(log.toString().contains("secret-test-marker"));
        profiles.close();try(var reopened=new Profiles(root,new DbaTest.MemoryVault())){}
    }
    @Test void accessDeniedDiagnosticDoesNotClaimLockAndRedactsOtherMessages(){
        var log=new ByteArrayOutputStream();PrintStream previous=System.err;
        try{System.setErr(new PrintStream(log));ShutdownResources.failure("DBA startup",new AccessDeniedException(root.resolve("compare-exports").toString()));ShutdownResources.failure("closing driver",new java.sql.SQLException("password=secret-test-marker"));}finally{System.setErr(previous);}
        assertTrue(log.toString().contains("permissions/ownership"));assertTrue(log.toString().contains("does not establish a file-lock conflict"));assertFalse(log.toString().contains("secret-test-marker"));
    }
    static final class BlockedDownload extends com.sun.net.httpserver.HttpExchange {
        final CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        final com.sun.net.httpserver.Headers headers=new com.sun.net.httpserver.Headers();
        public com.sun.net.httpserver.Headers getRequestHeaders(){return headers;}
        public com.sun.net.httpserver.Headers getResponseHeaders(){return headers;}
        public java.net.URI getRequestURI(){return java.net.URI.create("http://localhost/download");}
        public String getRequestMethod(){return "GET";}
        public com.sun.net.httpserver.HttpContext getHttpContext(){return null;}
        public void close(){release.countDown();}
        public InputStream getRequestBody(){return InputStream.nullInputStream();}
        public OutputStream getResponseBody(){return new OutputStream(){public void write(int b)throws IOException{write(new byte[]{(byte)b},0,1);}public void write(byte[] b,int offset,int length)throws IOException{started.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}}};}
        public void sendResponseHeaders(int code,long length){}
        public java.net.InetSocketAddress getRemoteAddress(){return new java.net.InetSocketAddress("127.0.0.1",1);}
        public int getResponseCode(){return 200;}
        public java.net.InetSocketAddress getLocalAddress(){return getRemoteAddress();}
        public String getProtocol(){return "HTTP/1.1";}
        public Object getAttribute(String name){return null;}
        public void setAttribute(String name,Object value){}
        public void setStreams(InputStream in,OutputStream out){}
        public com.sun.net.httpserver.HttpPrincipal getPrincipal(){return null;}
    }
    @Test @Timeout(15) void shutdownCancelsRunningWorkAndDisposesQueuedWorkExactlyOnce()throws Exception{
        try(var profiles=new Profiles(root,new DbaTest.MemoryVault());var connections=new Connections(profiles);var jobs=new QueryJobs(connections,config(),owner->true)){
            var started=new CountDownLatch(1);var runningCleanup=new AtomicInteger();var queuedCleanup=new AtomicInteger();var executed=new AtomicInteger();
            jobs.local("human",job->{started.countDown();new CountDownLatch(1).await();return Profiles.JSON.createObjectNode();},runningCleanup::incrementAndGet);
            assertTrue(started.await(3,TimeUnit.SECONDS));
            var queued=jobs.local("human",job->{executed.incrementAndGet();return Profiles.JSON.createObjectNode();},queuedCleanup::incrementAndGet);
            jobs.close();jobs.close();assertEquals(1,runningCleanup.get());assertEquals(1,queuedCleanup.get());assertEquals(0,executed.get());
            assertEquals("cancelled",jobs.status("human",queued.path("id").asText()).path("state").asText());
        }
    }
    @Test void normalRuntimeCloseIsIdempotentAndAllowsImmediateRestart()throws Exception{
        var vault=new DbaTest.MemoryVault();var runtime=new DbaRuntime(config(),vault,false);runtime.close();runtime.close();
        try(var next=new DbaRuntime(config(),vault,false)){}
    }
}
