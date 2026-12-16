package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.*;
import java.util.*;
import java.util.function.UnaryOperator;

/**
 * Describes a failure so users and agents can act on it: which phase failed (connect vs execute),
 * SQLState / vendor code, and the driver's own message after credential redaction. Driver text is
 * shown because "something failed" without the database's reason is not actionable; secrets are
 * removed by the supplied redactor (profile vault values) plus {@link DriverDiagnostics#redact} patterns.
 */
final class FailureDetails {
    private static final int MESSAGE_LIMIT = 4000;
    private FailureDetails() {}

    static ObjectNode describe(Throwable error, UnaryOperator<String> redactor) {
        UnaryOperator<String> redact = text -> {
            // Any scheme's user-info (jdbc:postgresql://, mongodb://, redis://...), not only http(s).
            String generic = DriverDiagnostics.redact(text == null ? "" : text, List.of())
                    .replaceAll("(?i)([a-z][a-z0-9+.:-]*://)[^\\s/@]+@", "$1[redacted]@");
            String value = redactor == null ? generic : redactor.apply(generic);
            return value.length() > MESSAGE_LIMIT ? value.substring(0, MESSAGE_LIMIT) + " [truncated]" : value;
        };
        List<Throwable> chain = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && chain.size() < 8 && seen.add(t); t = t.getCause()) {
            if (t instanceof DriverDiagnostics.Failure failure) return failure.diagnostic.deepCopy();
            chain.add(t);
        }
        Throwable root = chain.isEmpty() ? error : chain.getLast();
        SQLException primary = null;
        for (Throwable t : chain) if (t instanceof SQLException sql && sql.getMessage() != null && !wrapper(sql)) primary = sql;
        Throwable reported = primary != null ? primary : meaningful(chain, root);

        String phase = connectPhase(chain) ? "connect" : "execute";
        String sqlState = primary == null ? null : primary.getSQLState();
        Integer vendor = primary == null ? null : primary.getErrorCode();
        String code = code(chain, phase, sqlState);
        String message = redact.apply(reported == null ? "" : String.valueOf(reported.getMessage()));
        if (message.isBlank() || message.equals("null")) message = reported == null ? "Unknown failure" : reported.getClass().getSimpleName();

        StringBuilder details = new StringBuilder();
        ArrayNode causes = Profiles.JSON.createArrayNode();
        for (Throwable t : chain) {
            details.append(t.getClass().getSimpleName()).append(": ").append(redact.apply(String.valueOf(t.getMessage()))).append('\n');
            ObjectNode cause = causes.addObject().put("type", t.getClass().getName());
            if (t instanceof SQLException sql) {
                if (sql.getSQLState() != null && sql.getSQLState().matches("[A-Za-z0-9]{5}")) cause.put("sqlState", sql.getSQLState());
                cause.put("vendorCode", sql.getErrorCode());
            }
        }
        String suffix = (sqlState != null && sqlState.matches("[A-Za-z0-9]{5}") ? " (SQLSTATE " + sqlState + (vendor != null && vendor != 0 ? ", vendor code " + vendor : "") + ")" : "");
        String summary = (phase.equals("connect") ? "Connection failed: " : "Database error: ") + firstLine(message) + suffix;
        ObjectNode out = Profiles.JSON.createObjectNode().put("phase", phase).put("code", code).put("summary", summary)
                .put("message", message).put("guidance", guidance(code, sqlState)).put("details", details.toString().strip());
        if (sqlState != null && sqlState.matches("[A-Za-z0-9]{5}")) out.put("sqlState", sqlState);
        if (vendor != null) out.put("vendorCode", vendor);
        out.put("type", (reported == null ? error : reported).getClass().getName());
        out.set("causes", causes);
        return out;
    }

    /** Our own wrappers add no information beyond their cause. */
    private static boolean wrapper(SQLException sql) {
        String m = sql.getMessage();
        return sql.getCause() != null && m != null && (m.equals("JDBC connection or credential lookup failed") || m.startsWith("HikariPool"));
    }

    private static Throwable meaningful(List<Throwable> chain, Throwable root) {
        for (int i = chain.size() - 1; i >= 0; i--) if (chain.get(i).getMessage() != null) return chain.get(i);
        return root;
    }

    private static boolean connectPhase(List<Throwable> chain) {
        for (Throwable t : chain) {
            String name = t.getClass().getName(), message = String.valueOf(t.getMessage());
            if (t instanceof SQLTransientConnectionException || t instanceof SQLNonTransientConnectionException
                    || t instanceof SQLInvalidAuthorizationSpecException
                    || t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException
                    || t instanceof ClassNotFoundException || t instanceof NoClassDefFoundError
                    || name.endsWith("PoolInitializationException")
                    || message.startsWith("JDBC connection or credential lookup failed") || message.startsWith("Driver rejected connection")
                    || message.startsWith("Driver did not select database")) return true;
            if (t instanceof SQLException sql && sql.getSQLState() != null && (sql.getSQLState().startsWith("08") || sql.getSQLState().startsWith("28"))) return true;
        }
        return false;
    }

    private static String code(List<Throwable> chain, String phase, String sqlState) {
        for (Throwable t : chain) {
            if (t instanceof SQLTimeoutException || "57014".equals(sqlState)) return "timeout";
            if (t instanceof ClassNotFoundException || t instanceof NoClassDefFoundError) return "driver_missing";
            if (t instanceof SQLInvalidAuthorizationSpecException) return "authentication_failed";
        }
        if (sqlState != null && sqlState.startsWith("28")) return "authentication_failed";
        if (sqlState != null && sqlState.startsWith("42")) return "sql_error";
        if (sqlState != null && sqlState.startsWith("23")) return "constraint_violation";
        return phase.equals("connect") ? "connection_failed" : "database_error";
    }

    private static String guidance(String code, String sqlState) {
        return switch (code) {
            case "authentication_failed" -> "The database rejected the saved credentials. Ask the user to check the username/password in DBA → Connections.";
            case "driver_missing" -> "The JDBC driver could not be loaded. Ask the user to download or browse to the driver in the connection editor.";
            case "connection_failed" -> "The database could not be reached or refused the connection. Check host, port, network/VPN and the connection's database name.";
            case "timeout" -> "The statement exceeded the query timeout or was cancelled by the server. Narrow the query or ask the user to raise DBA → Settings → Query timeout.";
            case "constraint_violation" -> "The statement violated a constraint; inspect the data being written.";
            case "sql_error" -> "The database rejected the SQL (syntax, unknown object or privileges). Check the dialect, object names and schema" + ("42501".equals(sqlState) ? "; the database account lacks privileges." : ".");
            default -> "The database reported an error while executing the statement; see the message for details.";
        };
    }

    private static String firstLine(String text) {
        int n = text.indexOf('\n');
        String line = n < 0 ? text : text.substring(0, n);
        return line.length() > 500 ? line.substring(0, 500) + "…" : line;
    }
}
