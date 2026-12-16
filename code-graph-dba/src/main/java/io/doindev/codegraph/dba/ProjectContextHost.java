package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;

/** Supplied by the workspace composition layer; DBA has no dependency on code indexing. */
public interface ProjectContextHost {
    /** Loaded code-graph projects: id, name, root and index status. */
    JsonNode projects();
    static ProjectContextHost detached(){return ()->Profiles.JSON.createArrayNode();}
}
