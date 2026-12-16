package io.doindev.codegraph.mcp.activity;

import java.util.*;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Turns failures into actionable hints. Rule hints explain common mistakes; a repeat hint fires when
 * the same session hits the same failure signature again within the window, so an agent changes
 * approach instead of retrying identically.
 */
public final class ErrorAdvisor {
    static final long WINDOW_MS = 15 * 60_000L;
    private static final int MAX_KEYS = 10_000;
    private static final Pattern QUOTED = Pattern.compile("'[^']*'|\"[^\"]*\"|`[^`]*`");
    private static final Pattern UUID_LIKE = Pattern.compile("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    private static final Pattern NUMBER = Pattern.compile("\\b\\d+(\\.\\d+)?\\b");
    private static final Pattern PATH = Pattern.compile("(?:[A-Za-z]:)?[\\\\/][^\\s,;:]+");

    public record Advice(String signature, String hint, int repeatCount) {}

    private final LongSupplier clock;
    private final LinkedHashMap<String, Deque<Long>> seen = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) { return size() > MAX_KEYS; }
    };

    public ErrorAdvisor() { this(System::currentTimeMillis); }
    ErrorAdvisor(LongSupplier clock) { this.clock = clock; }

    /** Normalizes literals, ids, numbers and paths so the same mistake has one signature. */
    public static String signature(String tool, String code, String message) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        int newline = m.indexOf('\n');
        if (newline >= 0) m = m.substring(0, newline);
        m = UUID_LIKE.matcher(m).replaceAll("<id>");
        m = QUOTED.matcher(m).replaceAll("?");
        m = PATH.matcher(m).replaceAll("<path>");
        m = NUMBER.matcher(m).replaceAll("#");
        m = m.replaceAll("\\s+", " ").strip();
        if (m.length() > 200) m = m.substring(0, 200);
        return (code == null || code.isBlank() ? "" : code + ": ") + m;
    }

    /** Records a failure (or non-ok outcome) for this session and returns the hint to attach, if any. */
    public synchronized Advice advise(String session, String tool, String status, String code, String message, String sqlState, String engine) {
        String signature = signature(tool, code, message);
        long now = clock.getAsLong();
        String key = (session == null ? "" : session) + "\u0000" + tool + "\u0000" + signature;
        Deque<Long> times = seen.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!times.isEmpty() && now - times.peekFirst() > WINDOW_MS) times.pollFirst();
        times.addLast(now);
        if (times.size() > 50) times.pollFirst();
        int repeats = times.size();
        String rule = rule(tool, status, code, message == null ? "" : message, sqlState, engine);
        String hint = rule;
        if (repeats >= 2) {
            String repeat = "This is the " + ordinal(repeats) + " identical failure of " + tool + " in this session within 15 minutes; change approach rather than retrying the same request.";
            hint = hint == null ? repeat : hint + " " + repeat;
        }
        return new Advice(signature, hint, repeats);
    }

    static String rule(String tool, String status, String code, String message, String sqlState, String engine) {
        String m = message.toLowerCase(Locale.ROOT);
        String state = sqlState == null ? "" : sqlState;
        if ("denied".equals(status)) return "The user denied this request. Do not resubmit it; ask the user in chat what they want instead.";
        if ("approval_timeout".equals(status)) return "Nobody answered the approval prompt in time. Ask the user in chat before submitting again.";
        if (m.contains("max sql size") || m.contains("bytes; the limit is")) return "Split the script into smaller dba_execute calls, or ask the user to raise DBA → Settings → Limits → Max SQL size.";
        if (m.contains("unknown connection") || m.contains("unknown or ambiguous connection") || m.contains("connection name does not match") || m.contains("no connection named"))
            return "Call dba_list_connections and use a connection name exactly as listed for this repository.";
        if (m.contains("unknown repository") || m.contains("repository is not registered"))
            return "Call dba_list_connections to see the registered repositories; the user adds repositories in the /dba page.";
        if (state.equals("42P01") || state.equals("42S02") || m.contains("does not exist") || m.contains("invalid object name") || m.contains("table or view does not exist") || m.contains("ora-00942"))
            return "An object name was not found. Use dba_describe to list schemas and tables, and qualify names with the schema.";
        if (state.startsWith("42") || m.contains("syntax error") || m.contains("ora-00933") || m.contains("ora-00923")) {
            String dialect = dialectHint(engine, m);
            return "The database rejected the SQL syntax." + (dialect == null ? " Check the dialect for this connection's engine." : " " + dialect);
        }
        if ("authentication_failed".equals(code)) return "The saved credentials were rejected. This cannot be fixed by the agent; tell the user to update the connection in /dba.";
        if ("connection_failed".equals(code)) return "The database could not be reached. Try dba_test_connection once; if it fails, tell the user (network/VPN/host) rather than retrying.";
        if ("timeout".equals(code)) return "The statement timed out. Add filters/LIMIT, or ask the user to raise the query timeout.";
        if (m.contains("unknown project") || m.contains("project not found") || m.contains("no project named")) return "Call list_projects (or get_workspace_context) and use an onboarded project name.";
        if (m.contains("symbol not found") || m.contains("no symbol")) return "Search for the symbol first (search_symbols) and use the returned identifier.";
        return null;
    }

    private static String dialectHint(String engine, String message) {
        String e = engine == null ? "" : engine.toLowerCase(Locale.ROOT);
        if (e.contains("oracle")) return "Oracle: use FETCH FIRST n ROWS ONLY (no LIMIT), double-quoted identifiers, and no trailing semicolon inside PL/SQL blocks.";
        if (e.contains("sqlserver") || e.contains("sql server") || e.contains("mssql") || e.contains("azure")) return "SQL Server: use TOP n or OFFSET/FETCH (no LIMIT) and [brackets] or double quotes for identifiers.";
        if (e.contains("mysql") || e.contains("mariadb")) return "MySQL/MariaDB: use backticks for identifiers and LIMIT n.";
        if (e.contains("postgres")) return "PostgreSQL: use double quotes for case-sensitive identifiers and LIMIT n.";
        if (e.contains("db2")) return "Db2: use FETCH FIRST n ROWS ONLY.";
        if (message.contains("limit")) return "Not every database supports LIMIT; check the connection's engine in dba_list_connections.";
        return null;
    }

    private static String ordinal(int n) {
        return switch (n) { case 2 -> "2nd"; case 3 -> "3rd"; default -> n + "th"; };
    }
}
