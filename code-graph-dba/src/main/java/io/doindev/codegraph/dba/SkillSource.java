package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;

/** Agent-skill install status and actions, supplied by the server distribution that bundles the skill. */
public interface SkillSource {
    /** Per-client status rows: client, label, destination, state (missing/current/outdated/modified). Null project means user scope. */
    JsonNode status(Path project) throws Exception;
    /** action is install or uninstall; clients is "all" or a comma list. Returns the per-client results. */
    JsonNode apply(String action, String clients, Path project, boolean force) throws Exception;
}
