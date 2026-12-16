package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/**
 * The "Allow once ▾" menu of an approval prompt, built on the server so the browser and desktop prompts offer
 * exactly the same choices, strictest first: Allow once; this exact statement (this session, always); similar
 * statements (this session, always); for verified SELECTs, all SELECT statements on these tables, this schema, this
 * database, this connection or every connection (this session, then until revoked); and Choose tables….
 * Each entry: {id, group, label, detail, enabled, reason, lifetime, confirm?, selectors?}.
 */
final class ApprovalChoices {
    private ApprovalChoices() {}
    static final String ONCE = "once", CUSTOM = "select:custom";

    /** Allow once only (native commands, connection tests, forced reviews). */
    static ArrayNode once() {
        ArrayNode out = Profiles.JSON.createArrayNode();
        out.addObject().put("id", ONCE).put("group", "once").put("label", "Allow once").put("detail", "Run this request once").put("enabled", true).put("reason", "").put("lifetime", "once");
        return out;
    }
    static ArrayNode allow(ReusableOperation.Result op, boolean live, ReadQueries.Analysis read, JsonNode scope, String connectionName, boolean prod, boolean verifiedRead) {
        return allow(op, live, read, scope, connectionName, prod, verifiedRead, null);
    }
    /**
     * {@code notVerified}: why a statement (or script) made only of SELECTs could not be verified as a read. The
     * "All SELECT statements" rows are then still listed, disabled, with that reason, so the user can see why.
     */
    static ArrayNode allow(ReusableOperation.Result op, boolean live, ReadQueries.Analysis read, JsonNode scope, String connectionName, boolean prod, boolean verifiedRead, String notVerified) {
        ArrayNode out = Profiles.JSON.createArrayNode();
        out.addObject().put("id", ONCE).put("group", "once").put("label", "Allow once").put("detail", "Run this request once").put("enabled", true).put("reason", "").put("lifetime", "once");
        String session = live ? "" : "Needs a live agent session";
        String target = BypassScope.label(connectionName, scope);
        String confirm = prod && !verifiedRead ? "This lets the agent run this on PROD connection " + target + " again without asking. Continue?" : "";
        rule(out, "exact:session", "exact", "This exact statement · this session", "The identical SQL and parameters on " + target + ", until this agent session ends", live, session, ReusableApprovals.SESSION_EXACT, "mcp_session", confirm);
        rule(out, "exact:always", "exact", "This exact statement · always", "The identical SQL and parameters on " + target + ", for all local agents, until you revoke it", live, session, ReusableApprovals.EXACT, "until_revoked", confirm);
        String category = op.category() == null || op.category().isBlank() ? "statements" : op.category();
        String similarReason = !live ? session : op.eligible() ? "" : op.reason();
        rule(out, "similar:session", "similar", "Similar statements (" + category + ") · this session", "The same kind of statement on " + target + ", until this agent session ends", live && op.eligible(), similarReason, ReusableApprovals.SESSION, "mcp_session", confirm);
        rule(out, "similar:always", "similar", "Similar statements (" + category + ") · always", "The same kind of statement on " + target + ", until you revoke it", live && op.eligible(), similarReason, ReusableApprovals.SIMILAR, "until_revoked", confirm);
        String connectionId = scope.path("connectionId").asText();
        if (read == null) {
            if (notVerified == null || notVerified.isBlank()) return out;
            String why = "Not a verified read: " + notVerified;
            for (String suffix : List.of("session", "always")) {
                String group = suffix.equals("session") ? "select_session" : "select_always", lifetime = suffix.equals("session") ? "mcp_session" : "until_revoked";
                ArrayNode none = Profiles.JSON.createArrayNode();
                if (!scope.path("schema").asText().isEmpty()) select(out, "select:schema:" + suffix, group, "This schema (" + scope.path("database").asText() + " · " + scope.path("schema").asText() + ")", "", none, lifetime, false, why);
                if (!scope.path("database").asText().isEmpty()) select(out, "select:database:" + suffix, group, "This database (" + scope.path("database").asText() + ")", "", none, lifetime, false, why);
                select(out, "select:connection:" + suffix, group, "This connection (" + connectionName + ")", "", none, lifetime, false, why);
                select(out, "select:all:" + suffix, group, "Every connection", "", none, lifetime, false, why);
            }
            return out;
        }
        List<ReadQueries.Relation> relations = read.relations().isEmpty()
                ? List.of(new ReadQueries.Relation(scope.path("database").asText(), scope.path("schema").asText(), "")) : read.relations();
        for (String lifetime : List.of("mcp_session", "until_revoked")) {
            String group = lifetime.equals("mcp_session") ? "select_session" : "select_always", suffix = lifetime.equals("mcp_session") ? "session" : "always";
            String when = lifetime.equals("mcp_session") ? "until this agent session ends" : "until you revoke it";
            if (relations.stream().noneMatch(r -> r.object().isEmpty())) {
                ArrayNode selectors = Profiles.JSON.createArrayNode(); Set<String> names = new LinkedHashSet<>();
                for (var r : relations) { selectors.addObject().put("connectionId", connectionId).put("level", "object").put("database", r.database()).put("schema", r.schema()).put("object", r.object()); names.add(r.object()); }
                select(out, "select:object:" + suffix, group, "These tables/views (" + names(names) + ")", "Any SELECT that reads only these tables and views, " + when, selectors, lifetime, live, session);
            }
            ArrayNode schemas = Profiles.JSON.createArrayNode(), databases = Profiles.JSON.createArrayNode(); Set<String> schemaNames = new LinkedHashSet<>(), databaseNames = new LinkedHashSet<>();
            for (var r : relations) {
                if (!r.schema().isEmpty() && schemaNames.add(r.database() + "\u0000" + r.schema())) schemas.addObject().put("connectionId", connectionId).put("level", "schema").put("database", r.database()).put("schema", r.schema());
                if (!r.database().isEmpty() && databaseNames.add(r.database())) databases.addObject().put("connectionId", connectionId).put("level", "database").put("database", r.database());
            }
            if (!schemas.isEmpty()) select(out, "select:schema:" + suffix, group, (schemas.size() == 1 ? "This schema (" : "These schemas (") + names(schemaNames.stream().map(s -> s.replace("\u0000", " · ")).toList()) + ")", "Any SELECT in " + (schemas.size() == 1 ? "this schema" : "these schemas") + " on " + connectionName + ", " + when, schemas, lifetime, live, session);
            if (!databases.isEmpty()) select(out, "select:database:" + suffix, group, (databases.size() == 1 ? "This database (" : "These databases (") + names(databaseNames) + ")", "Any SELECT in " + (databases.size() == 1 ? "this database" : "these databases") + " on " + connectionName + ", " + when, databases, lifetime, live, session);
            ArrayNode connection = Profiles.JSON.createArrayNode(); connection.addObject().put("connectionId", connectionId).put("level", "connection");
            select(out, "select:connection:" + suffix, group, "This connection (" + connectionName + ")", "Any SELECT on " + connectionName + ", " + when, connection, lifetime, live, session);
            ArrayNode all = Profiles.JSON.createArrayNode(); all.addObject().put("level", "all");
            select(out, "select:all:" + suffix, group, "Every connection", "Any verified SELECT on any connection, including ones added later, " + when, all, lifetime, live, session);
        }
        out.addObject().put("id", CUSTOM).put("group", "custom").put("label", "Choose tables…").put("detail", "Pick exactly which tables, schemas or databases SELECTs may read").put("enabled", live).put("reason", session).put("lifetime", "custom");
        return out;
    }
    private static void rule(ArrayNode out, String id, String group, String label, String detail, boolean enabled, String reason, String action, String lifetime, String confirm) {
        ObjectNode c = out.addObject().put("id", id).put("group", group).put("label", label).put("detail", detail).put("enabled", enabled).put("reason", enabled ? "" : reason).put("lifetime", lifetime).put("action", action);
        if (!confirm.isEmpty()) c.put("confirm", confirm);
    }
    private static void select(ArrayNode out, String id, String group, String label, String detail, ArrayNode selectors, String lifetime, boolean live, String reason) {
        ObjectNode c = out.addObject().put("id", id).put("group", group).put("label", label).put("detail", detail).put("enabled", live).put("reason", live ? "" : reason).put("lifetime", lifetime).put("action", ReadPermissions.ACTION);
        c.set("selectors", selectors);
    }
    private static String names(Collection<String> names) {
        List<String> list = new ArrayList<>(names);
        return list.size() <= 3 ? String.join(", ", list) : String.join(", ", list.subList(0, 3)) + " +" + (list.size() - 3) + " more";
    }
    /** The offered entry with this id, or an error when it was not offered or is unavailable. */
    static JsonNode find(JsonNode request, String id) {
        for (JsonNode c : request.path("allowChoices")) if (c.path("id").asText().equals(id)) {
            if (!c.path("enabled").asBoolean()) throw new IllegalArgumentException("Not available for this request: " + c.path("reason").asText());
            return c;
        }
        throw new IllegalArgumentException("That choice was not offered for this request");
    }
}
