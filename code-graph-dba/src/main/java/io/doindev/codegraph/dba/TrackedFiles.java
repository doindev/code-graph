package io.doindev.codegraph.dba;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Own raw file handles, so a blocked download or unfinished writer cannot retain them at shutdown. */
final class TrackedFiles implements AutoCloseable {
    private final Set<Closeable> handles=Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;
    synchronized InputStream input(Path path)throws IOException{
        check();InputStream raw=Files.newInputStream(path);handles.add(raw);
        return new FilterInputStream(raw){public void close()throws IOException{try{super.close();}finally{forget(raw);}}};
    }
    synchronized OutputStream output(Path path,OpenOption... options)throws IOException{
        check();OutputStream raw=Files.newOutputStream(path,options);handles.add(raw);
        return new FilterOutputStream(raw){public void write(byte[] bytes,int off,int len)throws IOException{out.write(bytes,off,len);}public void close()throws IOException{try{super.close();}finally{forget(raw);}}};
    }
    BufferedReader reader(Path path)throws IOException{return new BufferedReader(new InputStreamReader(input(path),StandardCharsets.UTF_8));}
    BufferedWriter writer(Path path)throws IOException{return new BufferedWriter(new OutputStreamWriter(output(path,StandardOpenOption.CREATE_NEW),StandardCharsets.UTF_8));}
    private void check()throws IOException{if(closed)throw new IOException("Runtime file handles are closed");}
    private synchronized void forget(Closeable raw){handles.remove(raw);}
    public void close(){
        List<Closeable> closing;synchronized(this){if(closed)return;closed=true;closing=List.copyOf(handles);handles.clear();}
        // Close raw handles without waiting for a buffered writer's lock or flushing aborted output.
        for(Closeable handle:closing)ShutdownResources.close("DBA file handle",handle);
    }
}
