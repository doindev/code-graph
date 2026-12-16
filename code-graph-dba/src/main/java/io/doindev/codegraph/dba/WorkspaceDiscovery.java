package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import io.doindev.codegraph.query.GenerationCursor;
import java.util.List;

/** get_workspace_context: loaded code-graph projects and the agent-visible connections. No database or driver access. */
final class WorkspaceDiscovery {
    private final GenerationCursor cursors = new GenerationCursor();

    /** {@code connections} is the dba_list_connections view: repositories with connection names, never credentials. */
    ObjectNode page(String principal,JsonNode args,JsonNode projects,JsonNode connections) {
        int limit=args.path("limit").asInt(20);
        if(limit<1||limit>100)throw new IllegalArgumentException("limit must be 1..100");
        var entries=Profiles.JSON.createArrayNode();
        for(JsonNode project:projects) add(entries,"project",project,List.of("id","name","generation","state","files","symbols","dirtyPending"));
        for(JsonNode repository:connections.path("repositories"))
            for(JsonNode connection:repository.path("connections")) {
                ObjectNode row=add(entries,"connection",connection,List.copyOf(AgentConnectionView.AGENT_FIELDS));
                row.put("repository",repository.path("name").asText());
            }
        String fingerprint=Hashes.hash(entries.toString());
        long generation=Long.parseUnsignedLong(fingerprint.substring(0,16),16);
        var position=cursors.read(args.path("cursor").asText(""),principal,generation);
        var out=Profiles.JSON.createObjectNode().put("dbaEnabled",true).put("state","complete")
                .put("generation",fingerprint).put("inventoryComplete",true).put("total",entries.size())
                .put("usage","Pass a connection name (and repository when names repeat) to dba_execute, dba_describe, dba_explain or dba_test_connection. Connections are not read-only to you: submit any SQL with dba_execute; statements the user has not already allowed wait for the user's approval.");
        var page=out.putArray("entries");int start=Math.toIntExact(position.seen()),end=Math.min(entries.size(),start+limit);
        for(int i=start;i<end;i++)page.add(entries.get(i));
        out.put("truncated",end<entries.size());
        if(end<entries.size())out.put("nextCursor",cursors.issue(principal,generation,new GenerationCursor.Position("",end,position.expiresAt())));
        return out;
    }
    private static ObjectNode add(ArrayNode rows,String kind,JsonNode source,List<String> fields) {
        ObjectNode row=rows.addObject().put("kind",kind);
        for(String field:fields)if(source.has(field))row.set(field,source.path(field).deepCopy());
        return row;
    }
}
