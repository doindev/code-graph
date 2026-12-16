package io.doindev.codegraph.dba;

import java.util.*;
import java.util.function.LongSupplier;

/** Transport-owned logical sessions. A tool argument is never a session credential. */
final class McpSessions {
    private record Session(String principal, long expires, long startedAt, String client, String clientVersion) {}
    private final Map<String, Session> sessions = new HashMap<>();
    private final LongSupplier clock;
    McpSessions(LongSupplier clock) { this.clock = clock; }
    synchronized void register(String id, String principal, long expires) {
        reap();
        if (id == null || id.isBlank() || id.length() > 256 || expires <= clock.getAsLong())
            throw new IllegalArgumentException("Invalid MCP session");
        Session prior = sessions.get(id);
        if (prior != null && !prior.principal.equals(principal)) throw new SecurityException("Session identity changed");
        if (prior == null && sessions.size() >= 256) throw new IllegalStateException("MCP session limit reached");
        sessions.put(id, prior == null ? new Session(principal, expires, clock.getAsLong(), "", "") : new Session(principal, expires, prior.startedAt, prior.client, prior.clientVersion));
    }
    synchronized boolean alive(String id, String principal) {
        reap(); Session s = sessions.get(id);
        return s != null && s.principal.equals(principal);
    }
    synchronized com.fasterxml.jackson.databind.node.ArrayNode list(String principal){
        reap();var out=Profiles.JSON.createArrayNode();sessions.forEach((id,s)->{if(s.principal.equals(principal))out.addObject().put("label",label(id)).put("expires",s.expires).put("startedAt",s.startedAt).put("client",s.client).put("clientVersion",s.clientVersion);});return out;
    }
    static String label(String id){return Hashes.hash(id).substring(0,12);}
    /** Records the MCP client's self-reported name and version (display only; first report wins). */
    synchronized void describe(String id,String client,String version){
        Session s=sessions.get(id);if(s==null||!s.client.isEmpty()||client==null||client.isBlank())return;
        sessions.put(id,new Session(s.principal,s.expires,s.startedAt,printable(client),printable(version)));
    }
    private static String printable(String value){if(value==null)return "";String v=value.codePoints().filter(c->!Character.isISOControl(c)).collect(StringBuilder::new,StringBuilder::appendCodePoint,StringBuilder::append).toString().strip();return v.length()>80?v.substring(0,80):v;}
    /** The live session ids of a principal (server-side only; never sent to a browser or agent). */
    synchronized java.util.List<String> ids(String principal){reap();java.util.List<String> out=new java.util.ArrayList<>();sessions.forEach((id,s)->{if(s.principal.equals(principal))out.add(id);});return out;}
    synchronized String resolve(String principal,String label){
        reap();for(var entry:sessions.entrySet())if(entry.getValue().principal.equals(principal)&&label(entry.getKey()).equals(label))return entry.getKey();
        throw new IllegalArgumentException("MCP session ended or belongs to another identity");
    }
    synchronized void remove(String id) { sessions.remove(id); }
    synchronized void clear() { sessions.clear(); }
    private void reap() { sessions.values().removeIf(s -> s.expires <= clock.getAsLong()); }
}
