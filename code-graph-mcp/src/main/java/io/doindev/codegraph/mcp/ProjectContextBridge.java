package io.doindev.codegraph.mcp;

import io.doindev.codegraph.dba.*;
import io.doindev.codegraph.index.Workspace;
import io.doindev.codegraph.tools.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Composition-only bridge: tells the DBA runtime which code-graph projects are loaded. */
public final class ProjectContextBridge implements ProjectContextHost {
    /** Maps call arguments to a registered DBA repository for activity attribution. */
    public static java.util.function.Function<JsonNode, java.util.Optional<io.doindev.codegraph.mcp.activity.McpCallRecorder.Repo>> repositoryAttribution(DbaRuntime dba) {
        return args -> dba.repositoryAttribution(args).map(r -> new io.doindev.codegraph.mcp.activity.McpCallRecorder.Repo(r.id(), r.name(), null));
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Workspace workspace;
    private ProjectContextBridge(Workspace workspace){this.workspace=workspace;}
    public static void attach(DbaRuntime dba,Workspace workspace,WorkspaceTools registry,List<GraphTool> tools){
        dba.attachProjectContext(new ProjectContextBridge(workspace));
        // The authenticated AgentTool supplies the combined context; never expose DBA summaries
        // through the anonymous graph-only tool.
        tools.removeIf(tool->tool.spec().name().equals("get_workspace_context"));
    }
    public JsonNode projects(){ArrayNode out=JSON.createArrayNode();for(var p:workspace.projects()){var status=p.graph().status();out.addObject().put("id",DbaRuntime.projectContextId(p.root().toString())).put("name",p.name()).put("root",p.root().toString()).put("generation",status.generation()).put("state",status.state()).put("files",status.filesIndexed()).put("symbols",status.symbolCount()).put("dirtyPending",status.dirtyPending());}return out;}
}
