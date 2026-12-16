package io.doindev.codegraph.dba;

import java.nio.file.*;
import java.util.*;

/** Own resources immediately after acquisition; release every resource even if one fails. */
public final class ShutdownResources implements AutoCloseable {
    public static final int STOP=0, WORKERS=1, FILES=2, OWNERSHIP=3;
    private record Entry(String name,int phase,AutoCloseable resource){}
    private final List<Entry> entries=new ArrayList<>();
    private boolean closed;
    public synchronized <T extends AutoCloseable> T own(String name,int phase,T resource){
        if(closed)throw new IllegalStateException("Runtime is shutting down");
        if(resource!=null)entries.add(new Entry(name,phase,resource));return resource;
    }
    @Override public void close(){
        List<Entry> closing;
        synchronized(this){if(closed)return;closed=true;closing=new ArrayList<>(entries);entries.clear();}
        Collections.reverse(closing);closing.sort(Comparator.comparingInt(Entry::phase));
        for(Entry entry:closing)close(entry.name,entry.resource);
    }
    public static void close(String name,AutoCloseable resource){
        if(resource==null)return;
        try{resource.close();}catch(Throwable failure){failure("closing "+name,failure);}
    }
    /** Never log driver messages, SQL, connection URLs, or credentials. */
    public static void failure(String phase,Throwable failure){
        // Name the innermost cause's type (wrappers such as UncheckedIOException say nothing); messages stay redacted.
        Throwable root=failure;for(int depth=0;root.getCause()!=null&&root.getCause()!=root&&depth<16;depth++)root=root.getCause();
        String detail=root==failure?failure.getClass().getSimpleName():failure.getClass().getSimpleName()+" caused by "+root.getClass().getSimpleName();
        for(Throwable cause=failure;cause!=null;cause=cause.getCause()){
            if(cause instanceof FileSystemException file){
                detail=cause.getClass().getSimpleName()+" path="+Objects.toString(file.getFile(),"unknown").replaceAll("[\\r\\n]"," ");
                if(cause instanceof AccessDeniedException)detail+="; check filesystem permissions/ownership and access policy; this does not establish a file-lock conflict";
                break;
            }
        }
        System.err.println("code-graph: "+phase+" failed: "+detail);
    }
}
