package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.*;

/**
 * What one Bypass approvals choice covers: requests from one agent session to one target. A SQL target is the
 * connection, database and schema the request runs against; a native target is the connection (and the
 * MongoDB database when the command names one). A statement that names a table in another database or schema
 * is not covered, as far as the parser can tell; SQL it cannot parse is judged by its target alone.
 */
final class BypassScope {
    private BypassScope() {}

    /** The target a SQL request runs against, from its resolved permission scope. */
    static ObjectNode sql(JsonNode scope) {
        return Profiles.JSON.createObjectNode().put("connectionId", scope.path("connectionId").asText())
                .put("database", scope.path("database").asText("")).put("schema", scope.path("schema").asText(""));
    }

    /** The target of a native command or connection test. */
    static ObjectNode nativeTarget(String connectionId, String database) {
        ObjectNode out = Profiles.JSON.createObjectNode().put("connectionId", connectionId);
        if (database != null && !database.isBlank()) out.put("database", database);
        return out;
    }

    /** "connection · database · schema" for prompts and the Permissions page. */
    static String label(String connectionName, JsonNode target) {
        List<String> parts = new ArrayList<>();
        parts.add(connectionName);
        for (String key : List.of("database", "schema")) {
            String value = target.path(key).asText("");
            if (!value.isBlank() && !parts.contains(value)) parts.add(value);
        }
        return String.join(" · ", parts);
    }

    /**
     * Tables the SQL names explicitly in a database or schema other than the target's, as written. Empty when
     * there are none, and when the SQL can't be parsed (its target alone then decides).
     */
    static List<String> outside(String sql, JsonNode target) {
        String database = target.path("database").asText(""), schema = target.path("schema").asText("");
        Set<String> found = new LinkedHashSet<>();
        try {
            for (var statement : CCJSqlParserUtil.parseStatements(sql, p -> p.withTimeOut(500))) {
                new TablesNamesFinder<Void>() {
                    @Override public <S> Void visit(Table table, S context) {
                        String tableSchema = bare(table.getSchemaName());
                        String tableDatabase = table.getDatabase() == null ? "" : bare(table.getDatabase().getDatabaseName());
                        // MySQL/MariaDB: db.table parses as schema.table, and their database is the schema.
                        String expectedSchema = schema.isBlank() ? database : schema;
                        boolean otherSchema = !tableSchema.isEmpty() && !tableSchema.equalsIgnoreCase(expectedSchema)
                                && !tableSchema.equalsIgnoreCase(database);
                        boolean otherDatabase = !tableDatabase.isEmpty() && !tableDatabase.equalsIgnoreCase(database);
                        if ((otherSchema || otherDatabase) && found.size() < 16) found.add(table.getFullyQualifiedName());
                        return super.visit(table, context);
                    }
                }.getTables(statement);
            }
        } catch (Exception | StackOverflowError unparsed) {
            return List.of();
        }
        return List.copyOf(found);
    }

    private static String bare(String name) {
        if (name == null) return "";
        String n = name.strip();
        if (n.length() >= 2 && ("\"`[".indexOf(n.charAt(0)) >= 0)) n = n.substring(1, n.length() - 1);
        return n;
    }
}
