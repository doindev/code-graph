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
    DbaConfig config(){return new DbaConfig(root,64L<<20,1,10,5,10,60,"none");}
    @Test void startupFailureReleasesDirectoryLockAndLogsFilesystemCause()throws Exception{
        var vault=new DbaTest.MemoryVault();try(var profiles=new Profiles(root,vault)){}
        Files.createFile(root.resolve("compare-exports")); // Deterministic filesystem startup failure, no ACL edits.
        var log=new ByteArrayOutputStream();PrintStream previous=System.err;
        try{System.setErr(new PrintStream(log));assertThrows(IOException.class,()->new DbaRuntime(config(),vault,false));}
        finally{System.setErr(previous);}
        assertTrue(log.toString().contains("DBA startup failed"));assertTrue(log.toString().contains("compare-exports"));
        try(var reopened=new Profiles(root,vault)){assertEquals(root.toAbsolutePath(),reopened.directory());}
        Files.delete(root.resolve("compare-exports"));
        try(var restarted=new DbaRuntime(config(),vault,false)){}
        try(var reopened=new Profiles(root,vault)){}
    }
    @Test void laterStartupFailureAlsoReleasesPreviouslyOpenedComponents()throws Exception{
        var vault=new DbaTest.MemoryVault();try(var profiles=new Profiles(root,vault)){}
        Files.writeString(root.resolve("oracle-datapump-observations.json"),"not json");
        assertThrows(IOException.class,()->new DbaRuntime(config(),vault,false));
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
    @Test void rawHandlesCloseEvenWhileConsumersRetainTheirStreams()throws Exception{
        var files=new TrackedFiles();Path file=root.resolve("file.part");var out=files.output(file,StandardOpenOption.CREATE_NEW);out.write(1);var in=files.input(file);
        files.close();files.close();assertThrows(IOException.class,()->in.read());assertThrows(IOException.class,()->out.write(2));
        Path renamed=root.resolve("released.part");Files.move(file,renamed);Files.delete(renamed);assertThrows(IOException.class,()->files.input(renamed));
    }
    @Test void activeComparisonDraftIsClosedAndRemovedAtShutdown()throws Exception{
        var artifacts=new CompareArtifacts(root,owner->true);var draft=artifacts.create("human","compare");draft.writer.write("SELECT 1;");draft.writer.flush();
        artifacts.close();artifacts.close();try(var files=Files.list(root.resolve("compare-exports"))){assertEquals(0,files.count());}
        assertThrows(IllegalArgumentException.class,draft::publish);assertThrows(SecurityException.class,()->artifacts.create("human","later"));
        try{draft.close();}catch(IOException expected){}
        assertEquals(0,artifacts.telemetry().path("reservedDiskBytes").asLong());
    }
    @Test @Timeout(10) void shutdownReleasesFileWhileDownloadIsBlockedOnClient()throws Exception{
        var artifacts=new CompareArtifacts(root,owner->true);String id;
        try(var draft=artifacts.create("human","compare")){draft.writer.write("x".repeat(40000));id=draft.publish().path("artifactId").asText();}
        var exchange=new BlockedDownload();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var download=executor.submit(()->{try{artifacts.download("human",id,exchange);return false;}catch(IOException expected){return true;}});
            try{
                assertTrue(exchange.started.await(2,TimeUnit.SECONDS));artifacts.close();
                try(var files=Files.list(root.resolve("compare-exports"))){assertEquals(0,files.count(),"Closing must release the download's file handle without waiting for the client");}
            }finally{exchange.release.countDown();}
            assertTrue(download.get(2,TimeUnit.SECONDS));
        }finally{exchange.release.countDown();artifacts.close();}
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
    @Test void comparisonSpoolClosesHeldReaderBeforeDeletion()throws Exception{
        var budget=new CompareData.Budget(256L<<20);var data=new CompareData(root,budget);Path file=data.path();Files.writeString(file,"row\n");var reader=data.handles.reader(file);
        budget.close();assertFalse(Files.exists(file));assertFalse(Files.exists(data.directory));reader.close();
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
