package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/**
 * The approval mode the user chose for an agent session: Default Approvals (no grant; every request prompts unless
 * a rule covers it), Assisted Approvals (verified reads run without asking) or Full Access (everything runs without
 * asking). A mode applies at one level, strictest first: a schema, a database, a connection, or every connection.
 * It lasts for the MCP session unless the connection allows "until revoked" ({@code approvalModeLifetime}); that
 * setting is checked again on every use. Agents can never set a mode: only the approval prompt and /dba do.
 *
 * <p>Grants live in {@link ReusableApprovals}' stores (session grants in memory, saved grants in
 * reusable-approvals.json), so the Permissions page lists, disables and revokes them like other rules, and editing
 * or removing a connection removes its grants.
 */
final class ApprovalModes {
    static final String KIND = "approval_mode", ASSISTED = "assisted", FULL = "full", DEFAULT = "default";
    static final String SCHEMA = "schema", DATABASE = "database", CONNECTION = "connection", SESSION = "session";
    static final List<String> LEVELS = List.of(SCHEMA, DATABASE, CONNECTION, SESSION);
    static final String SESSION_ONLY = "mcp_session", UNTIL_REVOKED = "until_revoked";
    private final ReusableApprovals store; private final Profiles profiles;
    ApprovalModes(ReusableApprovals store, Profiles profiles) { this.store = store; this.profiles = profiles; }

    /** Whether the connection lets approval modes last until revoked (a /dba connection setting). */
    boolean untilRevokedAllowed(String connectionId) {
        try { return UNTIL_REVOKED.equals(profiles.get(connectionId).path("approvalModeLifetime").asText()); }
        catch (IllegalArgumentException removed) { return false; }
    }
    boolean prod(String connectionId) {
        try { return "PROD".equals(profiles.get(connectionId).path("environment").asText()); }
        catch (IllegalArgumentException removed) { return false; }
    }
    boolean anyProd() { for (JsonNode p : profiles.list()) if ("PROD".equals(p.path("environment").asText())) return true; return false; }

    /** Connections that let modes last until revoked. Read before taking the store's lock (Profiles calls into the store). */
    private Set<String> savedAllowed() {
        Set<String> out = new HashSet<>();
        for (JsonNode p : profiles.list()) if (UNTIL_REVOKED.equals(p.path("approvalModeLifetime").asText())) out.add(p.path("id").asText());
        return out;
    }
    private boolean active(JsonNode g, String principal, String session, Set<String> saved) {
        if (!KIND.equals(g.path("kind").asText()) || !g.path("enabled").asBoolean() || !g.path("agentId").asText().equals(principal)) return false;
        if (session == null || !store.sessions.alive(session, principal)) return false;
        if (g.path("lifetime").asText().equals(SESSION_ONLY)) return g.path("session").asText().equals(session);
        return !g.path("level").asText().equals(SESSION) && saved.contains(g.path("scope").path("connectionId").asText());
    }
    /**
     * Whether a grant covers a target {connectionId, database, schema}. reach: how far the statement's references go
     * from the target. wholeConnection: any grant on the target's connection covers it (connection tests).
     */
    static boolean covers(JsonNode g, JsonNode target, StatementSafety.Reach reach, boolean wholeConnection) {
        String level = g.path("level").asText();
        if (level.equals(SESSION)) return true;
        JsonNode scope = g.path("scope");
        if (!scope.path("connectionId").asText().equals(target.path("connectionId").asText())) return false;
        if (level.equals(CONNECTION) || wholeConnection) return true;
        if (!scope.path("database").asText("").equalsIgnoreCase(target.path("database").asText(""))) return false;
        if (level.equals(DATABASE)) return reach == StatementSafety.Reach.SCHEMA || reach == StatementSafety.Reach.DATABASE;
        return level.equals(SCHEMA) && reach == StatementSafety.Reach.SCHEMA && scope.path("schema").asText("").equalsIgnoreCase(target.path("schema").asText(""));
    }
    private static int strength(JsonNode g) { return (g.path("mode").asText().equals(FULL) ? 10 : 0) + LEVELS.indexOf(g.path("level").asText()); }

    /** The strongest active grant of the wanted mode (null: any mode) that covers the target, marking it used; or null. */
    ObjectNode covering(String principal, String session, JsonNode target, StatementSafety.Reach reach, String wanted, boolean wholeConnection) {
        Set<String> saved = savedAllowed();
        synchronized (store) {
            JsonNode best = null;
            for (JsonNode g : store.entries())
                if (active(g, principal, session, saved) && (wanted == null || g.path("mode").asText().equals(wanted)) && covers(g, target, reach, wholeConnection)
                        && (best == null || strength(g) > strength(best))) best = g;
            if (best == null) return null;
            ((ObjectNode)best).put("lastUsedAt", System.currentTimeMillis());
            return best.deepCopy();
        }
    }
    /** Execution-time check: the grant that authorized a request is still active (not replaced, disabled or expired). */
    void require(String id, String principal, String session) {
        Set<String> saved = savedAllowed();
        synchronized (store) {
            for (JsonNode g : store.entries()) if (g.path("id").asText().equals(id) && active(g, principal, session, saved)) return;
        }
        throw new SecurityException("The approval mode that allowed this request was changed or turned off");
    }

    /** The mode shown on a prompt for its target: the strongest grant covering the target itself. */
    ObjectNode current(String principal, String session, JsonNode target, String connectionName) {
        ObjectNode g = covering(principal, session, target, StatementSafety.Reach.SCHEMA, null, false);
        ObjectNode out = Profiles.JSON.createObjectNode();
        if (g == null) return out.put("mode", DEFAULT).put("label", "Default Approvals");
        return out.put("mode", g.path("mode").asText()).put("level", g.path("level").asText()).put("lifetime", g.path("lifetime").asText())
                .put("id", g.path("id").asText()).put("label", modeName(g.path("mode").asText()) + " · " + levelPhrase(g.path("level").asText(), g.path("scope"), connectionName) + " · " + lifetimePhrase(g.path("lifetime").asText()));
    }

    static String modeName(String mode) { return switch (mode) { case FULL -> "Full Access"; case ASSISTED -> "Assisted Approvals"; default -> "Default Approvals"; }; }
    static String lifetimePhrase(String lifetime) { return lifetime.equals(UNTIL_REVOKED) ? "until revoked" : "this session"; }
    static String levelPhrase(String level, JsonNode scope, String connectionName) {
        String name = connectionName == null || connectionName.isBlank() ? scope.path("connectionName").asText("this connection") : connectionName;
        return switch (level) {
            case SESSION -> "every connection";
            case CONNECTION -> name;
            case DATABASE -> name + " · " + scope.path("database").asText();
            default -> BypassScope.label(name, scope);
        };
    }
    /** The server-built text shown before a grant that needs an extra confirmation; empty when none is needed. */
    String confirmation(String mode, String level, JsonNode target, String connectionName) {
        if (!mode.equals(FULL)) return "";
        if (level.equals(SESSION)) return anyProd() ? "Full Access for every connection lets this agent run any SQL or command, including DROP and DELETE, on every connection — PROD included — without asking until this session ends." : "";
        if (!prod(target.path("connectionId").asText())) return "";
        return "Full Access lets this agent run any SQL or command, including DROP and DELETE, on PROD connection " + levelPhrase(level, target, connectionName) + " without asking.";
    }

    /**
     * Sets the mode for a target in a session, replacing every grant that covers the target there (this session's
     * grants and the agent's saved ones); Default removes them. Returns the new grant, or an empty object for Default.
     */
    ObjectNode set(String principal, String session, String mode, String level, String lifetime, JsonNode target, String connectionName, boolean confirmed) {
        if (session == null || !store.sessions.alive(session, principal)) throw new IllegalArgumentException("Approval modes need a live agent session");
        if (!Set.of(DEFAULT, ASSISTED, FULL).contains(mode)) throw new IllegalArgumentException("Unknown approval mode");
        if (mode.equals(DEFAULT)) { clear(principal, session, target, level); return Profiles.JSON.createObjectNode(); }
        if (!LEVELS.contains(level)) throw new IllegalArgumentException("Unknown approval mode level");
        {
            if (!Set.of(SESSION_ONLY, UNTIL_REVOKED).contains(lifetime)) throw new IllegalArgumentException("Choose how long the mode lasts");
            String connectionId = target.path("connectionId").asText("");
            if (!level.equals(SESSION)) { profiles.get(connectionId); if (level.equals(SCHEMA) && target.path("schema").asText("").isBlank() && !target.path("database").asText("").isBlank()) level = DATABASE; }
            if (Set.of(SCHEMA, DATABASE).contains(level) && target.path("database").asText("").isBlank()) throw new IllegalArgumentException("This target has no database to limit the mode to; choose the connection");
            if (lifetime.equals(UNTIL_REVOKED) && (level.equals(SESSION) || !untilRevokedAllowed(connectionId)))
                throw new IllegalArgumentException(level.equals(SESSION) ? "A mode for every connection lasts for this session only" : "This connection keeps approval modes for the session only; change \"Approval modes last\" in its settings in /dba");
            String confirm = confirmation(mode, level, target, connectionName);
            if (!confirm.isEmpty() && !confirmed) throw new IllegalArgumentException("Confirm Full Access on PROD first");
            ObjectNode g = Profiles.JSON.createObjectNode().put("kind", KIND).put("id", UUID.randomUUID().toString()).put("agentId", principal)
                    .put("identity", AgentAccess.TRUSTED_LOCAL_ID.equals(principal) ? "Trusted local agents" : principal)
                    .put("mode", mode).put("level", level).put("lifetime", lifetime).put("enabled", true)
                    .put("createdAt", System.currentTimeMillis()).put("lastUsedAt", 0L);
            if (lifetime.equals(SESSION_ONLY)) g.put("session", session);
            if (!confirm.isEmpty()) g.put("prodConfirmed", true);
            ObjectNode scope = g.putObject("scope");
            if (!level.equals(SESSION)) scope.put("connectionId", connectionId).put("connectionName", connectionName);
            if (Set.of(SCHEMA, DATABASE).contains(level)) scope.put("database", target.path("database").asText(""));
            if (level.equals(SCHEMA)) scope.put("schema", target.path("schema").asText(""));
            synchronized (store) { clear(principal, session, target, level); store.addGrant(g); }
            return ReusableApprovals.publicPolicy(g);
        }
    }
    /** Removes the grants that cover the target in this session (with level SESSION: all of this session's grants). */
    private void clear(String principal, String session, JsonNode target, String level) {
        store.removeIf(g -> KIND.equals(g.path("kind").asText()) && g.path("agentId").asText().equals(principal)
                && (g.path("session").asText().equals(session) || g.path("lifetime").asText().equals(UNTIL_REVOKED))
                && (SESSION.equals(level) && g.path("session").asText().equals(session) || covers(g, target, StatementSafety.Reach.SCHEMA, false)));
    }
    /** Removes every session grant of a session (the /dba "Default Approvals" for a whole session). */
    void clearSession(String principal, String session) {
        store.removeIf(g -> KIND.equals(g.path("kind").asText()) && g.path("agentId").asText().equals(principal) && g.path("session").asText().equals(session));
    }
    /** This session's active grants, public view. */
    ArrayNode sessionGrants(String principal, String session) {
        ArrayNode out = Profiles.JSON.createArrayNode(); Set<String> saved = savedAllowed();
        synchronized (store) { for (JsonNode g : store.entries()) if (active(g, principal, session, saved) && g.path("session").asText().equals(session)) out.add(ReusableApprovals.publicPolicy(g)); }
        return out;
    }
    /** Live sessions (of any agent) with Full Access somewhere, for the /dba header. */
    int fullAccessSessions() {
        Set<String> sessions = new HashSet<>(), saved = savedAllowed();
        synchronized (store) {
            for (JsonNode g : store.entries()) if (KIND.equals(g.path("kind").asText()) && g.path("enabled").asBoolean() && FULL.equals(g.path("mode").asText())) {
                if (g.has("session")) { if (store.sessions.alive(g.path("session").asText(), g.path("agentId").asText())) sessions.add(g.path("session").asText()); }
                else if (saved.contains(g.path("scope").path("connectionId").asText())) sessions.addAll(store.sessions.ids(g.path("agentId").asText()));
            }
        }
        return sessions.size();
    }

    /**
     * The mode menu for a prompt: Default, then Assisted and Full Access rows, strictest first, for this session and
     * (when the connection allows it) until revoked. nativeTarget: a MongoDB/Redis target (no schema level).
     */
    ArrayNode choices(String principal, String session, JsonNode target, String connectionName, boolean nativeTarget) {
        ArrayNode out = Profiles.JSON.createArrayNode();
        boolean live = session != null && store.sessions.alive(session, principal);
        out.addObject().put("id", "mode:default").put("group", DEFAULT).put("mode", DEFAULT).put("label", "Default Approvals").put("enabled", live)
                .put("detail", "Ask for every request this session sends to this target, unless a rule allows it").put("reason", live ? "" : "Needs a live agent session");
        String connectionId = target.path("connectionId").asText();
        boolean saved = untilRevokedAllowed(connectionId);
        List<String> levels = new ArrayList<>();
        if (!nativeTarget && !target.path("schema").asText("").isBlank()) levels.add(SCHEMA);
        if (!target.path("database").asText("").isBlank()) levels.add(DATABASE);
        levels.add(CONNECTION); levels.add(SESSION);
        for (String mode : List.of(ASSISTED, FULL)) {
            String what = mode.equals(FULL) ? "Runs anything without asking" : "Runs verified reads without asking; everything else still asks";
            for (String lifetime : List.of(SESSION_ONLY, UNTIL_REVOKED)) {
                if (lifetime.equals(UNTIL_REVOKED) && !saved) continue;
                for (String level : levels) {
                    if (lifetime.equals(UNTIL_REVOKED) && level.equals(SESSION)) continue;
                    ObjectNode scope = target.deepCopy(); ((ObjectNode)scope).put("connectionName", connectionName);
                    String label = level.equals(SESSION) ? "Every connection" : level.equals(CONNECTION) ? "This connection (" + connectionName + ")"
                            : level.equals(DATABASE) ? "This database (" + levelPhrase(DATABASE, scope, connectionName) + ")" : "This schema (" + levelPhrase(SCHEMA, scope, connectionName) + ")";
                    ObjectNode row = out.addObject().put("id", "mode:" + mode + ":" + level + ":" + (lifetime.equals(SESSION_ONLY) ? "session" : "always"))
                            .put("group", mode).put("mode", mode).put("level", level).put("lifetime", lifetime)
                            .put("label", label).put("detail", what + " · " + lifetimePhrase(lifetime)).put("enabled", live).put("reason", live ? "" : "Needs a live agent session");
                    String confirm = confirmation(mode, level, scope, connectionName);
                    if (!confirm.isEmpty()) row.put("confirm", confirm);
                }
            }
        }
        return out;
    }
    /** Parses "mode:default" or "mode:{assisted|full}:{level}:{session|always}" into {mode, level, lifetime}. */
    static String[] parse(String choice) {
        String[] parts = choice == null ? new String[0] : choice.split(":", -1);
        if (parts.length == 2 && parts[0].equals("mode") && parts[1].equals(DEFAULT)) return new String[]{DEFAULT, "", SESSION_ONLY};
        if (parts.length != 4 || !parts[0].equals("mode") || !Set.of(ASSISTED, FULL).contains(parts[1]) || !LEVELS.contains(parts[2]) || !Set.of("session", "always").contains(parts[3]))
            throw new IllegalArgumentException("Unknown approval mode choice");
        return new String[]{parts[1], parts[2], parts[3].equals("session") ? SESSION_ONLY : UNTIL_REVOKED};
    }
    /** Why a request ran without a prompt. */
    static String reason(JsonNode g, String connectionName, boolean read) {
        String where = levelPhrase(g.path("level").asText(), g.path("scope"), connectionName);
        return modeName(g.path("mode").asText()) + " for " + where + " (" + lifetimePhrase(g.path("lifetime").asText()) + ")" + (read ? ": verified read" : "");
    }
}
