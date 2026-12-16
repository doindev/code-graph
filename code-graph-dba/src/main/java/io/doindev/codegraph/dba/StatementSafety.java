package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.regex.*;

/**
 * What "reads only" means for Assisted Approvals, and the one gate every SQL statement passes before it runs
 * without a prompt as a read (Assisted Approvals, SELECT rules and per-statement script coverage all call
 * {@link ReadQueries#analyze}, which calls {@link #lexical} first).
 *
 * <p>A script is {@link Kind#READ} only when every statement is a verified read: a SELECT that passes the positive
 * grammar in {@link ReadQueries}, an EXPLAIN of one (without ANALYZE or other options), or one of a few fixed
 * metadata statements. Anything else that parses is {@link Kind#CHANGE}; anything that doesn't is
 * {@link Kind#UNKNOWN}. Nothing is rewritten into something permitted: the executor runs the canonical SQL in
 * {@link Verdict#units}, re-serialized from the checked syntax tree, never the agent's text.
 */
final class StatementSafety {
    private StatementSafety() {}
    enum Kind { READ, CHANGE, UNKNOWN }
    /**
     * units: the canonical SQL to execute, one entry per statement (empty unless READ). relations: every relation
     * the statements read. metadata: a statement other than a SELECT (EXPLAIN, SHOW, DESCRIBE).
     */
    record Verdict(Kind kind, String reason, List<String> units, List<ReadQueries.Relation> relations, boolean functions, boolean metadata) {
        boolean read() { return kind == Kind.READ; }
        static Verdict of(Kind kind, String reason) { return new Verdict(kind, reason, List.of(), List.of(), false, false); }
    }

    private static final Set<String> EXPLAIN_VENDORS = Set.of("postgresql", "mysql", "mariadb", "h2");

    /** Classifies a whole request (one statement or a script) for the connection's resolved scope. */
    static Verdict classify(String sql, JsonNode scope) {
        String vendor = scope.path("vendor").asText("");
        // Before splitting: a NUL or other control character can end the splitter's view of the text early.
        try { for (int i = 0; i < sql.length(); i++) control(sql.charAt(i)); }
        catch (IllegalArgumentException rejected) { return Verdict.of(Kind.UNKNOWN, rejected.getMessage()); }
        List<SqlScript.Unit> units;
        try { units = SqlScript.extract(sql, vendor); }
        catch (RuntimeException unsplittable) { return Verdict.of(Kind.UNKNOWN, "The statements could not be separated reliably"); }
        if (units.isEmpty()) return Verdict.of(Kind.UNKNOWN, "No statement found");
        if (units.size() > 1 && units.stream().anyMatch(u -> u.parameters() > 0))
            return Verdict.of(Kind.CHANGE, "A script with parameters is reviewed as a whole");
        List<String> canonical = new ArrayList<>(); Set<ReadQueries.Relation> relations = new LinkedHashSet<>();
        boolean functions = false, metadata = false; Verdict worst = null;
        for (SqlScript.Unit unit : units) {
            Verdict v = unit(unit.sql(), scope, units.size() > 1);
            if (!v.read()) { if (worst == null || v.kind() == Kind.UNKNOWN && worst.kind() != Kind.UNKNOWN) worst = v; continue; }
            canonical.addAll(v.units()); relations.addAll(v.relations()); functions |= v.functions(); metadata |= v.metadata();
        }
        if (worst != null) return units.size() == 1 ? worst : Verdict.of(worst.kind(), "Statement not verified as a read: " + worst.reason());
        return new Verdict(Kind.READ, units.size() == 1 ? "Verified read" : "Every statement is a verified read", List.copyOf(canonical), List.copyOf(relations), functions, metadata);
    }

    /** One statement. inScript: part of a multi-statement script (PostgreSQL SHOW must then run on its own). */
    private static Verdict unit(String sql, JsonNode scope, boolean inScript) {
        String vendor = scope.path("vendor").asText("");
        try { lexical(sql, vendor); }
        catch (IllegalArgumentException rejected) { return Verdict.of(Kind.UNKNOWN, rejected.getMessage()); }
        String text = sql.strip(); if (text.endsWith(";")) text = text.substring(0, text.length() - 1).strip();
        Matcher explain = EXPLAIN.matcher(text);
        if (explain.matches()) {
            if (!EXPLAIN_VENDORS.contains(vendor)) return Verdict.of(Kind.CHANGE, "EXPLAIN on this engine is not verified as read-only");
            try {
                ReadQueries.Analysis a = ReadQueries.analyze(explain.group(1), scope);
                return new Verdict(Kind.READ, "EXPLAIN of a verified SELECT", List.of("EXPLAIN " + a.sql()), a.relations(), a.functions(), true);
            } catch (IllegalArgumentException notRead) { return Verdict.of(Kind.CHANGE, "EXPLAIN of a statement that is not a verified SELECT: " + notRead.getMessage()); }
        }
        if (text.regionMatches(true, 0, "EXPLAIN", 0, 7))
            return Verdict.of(Kind.CHANGE, "EXPLAIN with options (ANALYZE, PLAN, FORMAT …) can run or record the statement");
        Verdict shown = metadata(text, scope, inScript);
        if (shown != null) return shown;
        try {
            ReadQueries.Analysis a = ReadQueries.analyze(text, scope);
            return new Verdict(Kind.READ, "Verified SELECT", List.of(a.sql()), a.relations(), a.functions(), false);
        } catch (IllegalArgumentException notRead) {
            return parses(text) ? Verdict.of(Kind.CHANGE, notRead.getMessage()) : Verdict.of(Kind.UNKNOWN, "The statement could not be parsed: " + notRead.getMessage());
        }
    }

    private static boolean parses(String sql) {
        try { return !net.sf.jsqlparser.parser.CCJSqlParserUtil.parseStatements(sql, p -> p.withTimeOut(500)).isEmpty(); }
        catch (Exception | StackOverflowError e) { return false; }
    }

    private static final Pattern EXPLAIN = Pattern.compile("(?is)EXPLAIN\\s+((?:SELECT|WITH)\\b.*)");
    private static final String ID = "(?:[A-Za-z_][A-Za-z0-9_]*|`[^`]{1,128}`)";
    private static final String QID = "(" + ID + ")(?:\\.(" + ID + "))?";
    private static final Pattern MYSQL_TABLES = Pattern.compile("(?i)SHOW\\s+(?:FULL\\s+)?TABLES(?:\\s+(?:FROM|IN)\\s+(" + ID + "))?");
    private static final Pattern MYSQL_STATUS = Pattern.compile("(?i)SHOW\\s+TABLE\\s+STATUS(?:\\s+(?:FROM|IN)\\s+(" + ID + "))?");
    private static final Pattern MYSQL_COLUMNS = Pattern.compile("(?i)SHOW\\s+(?:FULL\\s+)?(?:COLUMNS|FIELDS|INDEX|INDEXES|KEYS)\\s+(?:FROM|IN)\\s+" + QID + "(?:\\s+(?:FROM|IN)\\s+(" + ID + "))?");
    private static final Pattern MYSQL_CREATE = Pattern.compile("(?i)SHOW\\s+CREATE\\s+(?:TABLE|VIEW)\\s+" + QID);
    private static final Pattern MYSQL_CREATE_DATABASE = Pattern.compile("(?i)SHOW\\s+CREATE\\s+(?:DATABASE|SCHEMA)\\s+(" + ID + ")");
    private static final Pattern MYSQL_DATABASES = Pattern.compile("(?i)SHOW\\s+(?:DATABASES|SCHEMAS)");
    private static final Pattern MYSQL_DESCRIBE = Pattern.compile("(?i)(?:DESCRIBE|DESC)\\s+" + QID);
    /** Words other engines use after SHOW for server state; never treated as a PostgreSQL setting name. */
    private static final Set<String> NOT_SETTINGS = Set.of("PROCESSLIST", "FULL PROCESSLIST", "GRANTS", "STATUS", "VARIABLES", "ENGINE", "ENGINES", "PRIVILEGES",
            "PROFILE", "PROFILES", "MASTER", "SLAVE", "REPLICA", "BINARY", "ERRORS", "WARNINGS", "EVENTS", "TRIGGERS", "PLUGINS", "USERS");
    private static final Pattern POSTGRES_SHOW = Pattern.compile("(?i)SHOW\\s+([A-Za-z_][A-Za-z0-9_.]{0,127})");

    /** The fixed metadata statements that read; null when the text is none of them. */
    private static Verdict metadata(String text, JsonNode scope, boolean inScript) {
        String vendor = scope.path("vendor").asText(""), database = scope.path("database").asText("");
        String flat = text.replaceAll("\\s+", " ");
        if (Set.of("mysql", "mariadb").contains(vendor)) {
            Matcher m;
            if ((m = MYSQL_TABLES.matcher(text)).matches() || (m = MYSQL_STATUS.matcher(text)).matches())
                return show(flat, schema(m.group(1), database, vendor, ""));
            if ((m = MYSQL_COLUMNS.matcher(text)).matches()) {
                String db = m.group(3) != null ? m.group(3) : m.group(2) != null ? m.group(1) : null;
                String table = m.group(2) != null ? m.group(2) : m.group(1);
                return show(flat, schema(db, database, vendor, ReadQueries.identifier(table, vendor)));
            }
            if ((m = MYSQL_CREATE.matcher(text)).matches() || (m = MYSQL_DESCRIBE.matcher(text)).matches()) {
                String db = m.group(2) != null ? m.group(1) : null, table = m.group(2) != null ? m.group(2) : m.group(1);
                return show(flat, schema(db, database, vendor, ReadQueries.identifier(table, vendor)));
            }
            if ((m = MYSQL_CREATE_DATABASE.matcher(text)).matches()) return show(flat, schema(m.group(1), database, vendor, ""));
            // Lists every database on the server, so only a connection-wide choice covers it.
            if (MYSQL_DATABASES.matcher(text).matches()) return show(flat, new ReadQueries.Relation("", "", ""));
            return null;
        }
        if (vendor.equals("postgresql") && POSTGRES_SHOW.matcher(text).matches() && !NOT_SETTINGS.contains(text.substring(4).strip().toUpperCase(Locale.ROOT))) {
            if (inScript) return Verdict.of(Kind.CHANGE, "Run SHOW on its own; in a script it would report the read-only session's settings");
            return new Verdict(Kind.READ, "Shows a setting", List.of(flat), List.of(), false, true);
        }
        return null;
    }
    private static ReadQueries.Relation schema(String named, String fallback, String vendor, String object) {
        String db = named == null ? fallback : ReadQueries.identifier(named, vendor);
        return new ReadQueries.Relation(db, db, object);
    }
    private static Verdict show(String sql, ReadQueries.Relation relation) {
        return new Verdict(Kind.READ, "Metadata statement", List.of(sql), List.of(relation), false, true);
    }

    /**
     * Lexical gate on the raw text, before parsing. Rejects anything the database could read differently from the
     * parser: control and non-ASCII characters outside literals, executable/optimizer/nested/unterminated comments,
     * MySQL '#' and '--' without a following space, backslashes, prefixed strings (E'', N'', U&'', q'', X'',
     * _charset''), dollar quoting and $n, JDBC {escapes}, variables (@, @@), ':=', batch separators (GO, /) and
     * any ';' except one at the end.
     */
    static void lexical(String sql, String vendor) {
        int n = sql.length(); StringBuilder code = new StringBuilder(n);
        boolean brackets = vendor.equals("sqlserver");
        for (int i = 0; i < n; ) {
            char c = sql.charAt(i), next = i + 1 < n ? sql.charAt(i + 1) : '\0';
            control(c);
            if (c == '\'') {
                char prev = i > 0 ? sql.charAt(i - 1) : ' ';
                if (Character.isLetterOrDigit(prev) || prev == '_' || prev == '&' || prev == '$')
                    throw new IllegalArgumentException("Prefixed string literals (E'', N'', U&'', q'', X'', _charset'') are not verified reads");
                i = quoted(sql, i, '\'', "string literal"); code.append("''"); continue;
            }
            if (c == '"' || c == '`' || brackets && c == '[') {
                if (i > 0 && sql.charAt(i - 1) == '&') throw new IllegalArgumentException("Unicode escape identifiers (U&\"\") are not verified reads");
                i = quoted(sql, i, c == '[' ? ']' : c, "quoted identifier"); code.append("\"q\""); continue;
            }
            if (c == '-' && next == '-') {
                if (i + 2 < n && " \t\r\n".indexOf(sql.charAt(i + 2)) < 0)
                    throw new IllegalArgumentException("'--' comments need a following space (MySQL reads '--x' as arithmetic)");
                while (i < n && sql.charAt(i) != '\n') { control(sql.charAt(i)); i++; }
                code.append(' '); continue;
            }
            if (c == '/' && next == '*') {
                if (i + 2 < n && "!+".indexOf(sql.charAt(i + 2)) >= 0 || sql.regionMatches(true, i + 2, "M!", 0, 2))
                    throw new IllegalArgumentException("Executable comments and optimizer hints are not verified reads");
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) throw new IllegalArgumentException("Unterminated comment");
                if (sql.substring(i + 2, end).contains("/*")) throw new IllegalArgumentException("Nested comments are not verified reads");
                for (int j = i + 2; j < end; j++) control(sql.charAt(j));
                i = end + 2; code.append(' '); continue;
            }
            if (c == '#') throw new IllegalArgumentException("'#' comments and operators are not verified reads");
            if (c == '\\') throw new IllegalArgumentException("Backslash escapes are not verified reads");
            if (c == '$') throw new IllegalArgumentException("Dollar quoting and positional parameters are not verified reads");
            if (c == '{' || c == '}') throw new IllegalArgumentException("JDBC escape syntax is not a verified read");
            if (c == '@') throw new IllegalArgumentException("Variables are not verified reads");
            if (c == ':' && next == '=') throw new IllegalArgumentException("Assignments are not verified reads");
            if (c > 0x7e) throw new IllegalArgumentException("Non-ASCII characters outside string literals and quoted identifiers are not verified reads");
            code.append(c); i++;
        }
        String text = code.toString();
        int semicolon = text.indexOf(';');
        if (semicolon >= 0 && !text.substring(semicolon + 1).isBlank()) throw new IllegalArgumentException("More than one statement");
        if (Pattern.compile("(?im)^\\s*(GO|/)\\s*$").matcher(text).find()) throw new IllegalArgumentException("Batch separators are not verified reads");
    }
    private static void control(char c) {
        if (c < 0x20 && c != '\t' && c != '\n' && c != '\r' || c == 0x7f) throw new IllegalArgumentException("Control characters are not verified reads");
    }
    /** Index after the closing quote; a doubled closing quote is an escaped quote. */
    private static int quoted(String sql, int start, char close, String what) {
        for (int j = start + 1; j < sql.length(); j++) {
            char d = sql.charAt(j); control(d);
            if (d == '\\') throw new IllegalArgumentException("Backslash escapes are not verified reads");
            if (d == close) { if (j + 1 < sql.length() && sql.charAt(j + 1) == close) { j++; continue; } return j + 1; }
        }
        throw new IllegalArgumentException("Unterminated " + what);
    }

    /**
     * How far a set of relations reaches from a target: within its schema, within its database (another schema),
     * or beyond it. No relations: within the target.
     */
    enum Reach { SCHEMA, DATABASE, OTHER, UNKNOWN }
    static Reach reach(Collection<ReadQueries.Relation> relations, JsonNode target) {
        String database = target.path("database").asText(""), schema = target.path("schema").asText("");
        Reach out = Reach.SCHEMA;
        for (ReadQueries.Relation r : relations) {
            if (!r.database().equalsIgnoreCase(database)) return Reach.OTHER;
            if (!r.schema().equalsIgnoreCase(schema)) out = Reach.DATABASE;
        }
        return out;
    }
}
