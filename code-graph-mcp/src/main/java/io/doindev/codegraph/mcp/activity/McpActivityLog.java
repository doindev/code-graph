package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * SQLite-backed log of every MCP tool call ({@code calls}, bounded by total size) and of failures
 * ({@code failures}, rolling retention). Writes are asynchronous and batched on one writer thread so
 * tool calls never wait on disk; a full queue drops entries and counts them instead of blocking.
 *
 * <p>Size enforcement deletes the oldest {@code calls} rows first, down to 90% of the limit, and only
 * then the oldest failures, so ordinary traffic cannot push failure history out while the total file
 * stays within the configured limit. {@code auto_vacuum=INCREMENTAL} returns freed pages to the OS.
 */
public final class McpActivityLog implements AutoCloseable {
    static final int SCHEMA_VERSION = 1, QUEUE_CAPACITY = 10_000, BATCH = 500, DELETE_CHUNK = 5_000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COLUMNS = "ts_ms,tool,status,duration_ms,error_code,error_message,signature,hint,repository_id,repository_name,project,client_name,client_version,session_hash,args_json,result_summary_json,request_bytes,response_bytes";

    private final Path file;
    private final Supplier<ActivitySettings> settings;
    private final LongSupplier clock;
    private final BlockingQueue<ActivityEntry> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicLong dropped = new AtomicLong(), written = new AtomicLong(), pruned = new AtomicLong();
    private final Connection writer, reader;
    private final Thread thread;
    private volatile boolean closing;
    private volatile String lastError = "";
    private long insertsSinceCheck, lastSizeCheck, lastRetention;

    public McpActivityLog(Path file, Supplier<ActivitySettings> settings) throws SQLException, IOException {
        this(file, settings, System::currentTimeMillis, true);
    }

    McpActivityLog(Path file, Supplier<ActivitySettings> settings, LongSupplier clock, boolean background) throws SQLException, IOException {
        this.file = file.toAbsolutePath().normalize();
        this.settings = settings;
        this.clock = clock;
        Files.createDirectories(this.file.getParent());
        boolean created = !Files.exists(this.file);
        writer = DriverManager.getConnection("jdbc:sqlite:" + this.file);
        try (Statement s = writer.createStatement()) {
            if (created) s.execute("PRAGMA auto_vacuum=INCREMENTAL"); // must precede the first table
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA foreign_keys=OFF");
        }
        migrate(writer);
        protect(this.file);
        reader = DriverManager.getConnection("jdbc:sqlite:" + this.file);
        try (Statement s = reader.createStatement()) { s.execute("PRAGMA busy_timeout=5000"); s.execute("PRAGMA query_only=ON"); }
        thread = background ? Thread.ofPlatform().daemon().name("mcp-activity-log").start(this::run) : null;
    }

    public Path file() { return file; }

    static void migrate(Connection c) throws SQLException {
        int version;
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("PRAGMA user_version")) { version = rs.next() ? rs.getInt(1) : 0; }
        if (version > SCHEMA_VERSION) throw new SQLException("Activity log schema " + version + " is newer than this server supports");
        if (version < 1) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (String table : List.of("calls", "failures")) {
                    s.execute("CREATE TABLE IF NOT EXISTS " + table + " (id INTEGER PRIMARY KEY AUTOINCREMENT, ts_ms INTEGER NOT NULL, tool TEXT NOT NULL, status TEXT NOT NULL, duration_ms INTEGER NOT NULL,"
                            + " error_code TEXT, error_message TEXT, signature TEXT, hint TEXT, repository_id TEXT, repository_name TEXT, project TEXT,"
                            + " client_name TEXT, client_version TEXT, session_hash TEXT, args_json TEXT, result_summary_json TEXT, request_bytes INTEGER, response_bytes INTEGER)");
                    s.execute("CREATE INDEX IF NOT EXISTS " + table + "_ts ON " + table + "(ts_ms)");
                    s.execute("CREATE INDEX IF NOT EXISTS " + table + "_repo_ts ON " + table + "(repository_id, ts_ms)");
                    s.execute("CREATE INDEX IF NOT EXISTS " + table + "_tool_ts ON " + table + "(tool, ts_ms)");
                    s.execute("CREATE INDEX IF NOT EXISTS " + table + "_status_ts ON " + table + "(status, ts_ms)");
                }
                s.execute("CREATE INDEX IF NOT EXISTS failures_signature ON failures(tool, signature, ts_ms)");
                s.execute("PRAGMA user_version=1");
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }

    private static void protect(Path file) {
        try {
            var view = Files.getFileAttributeView(file, java.nio.file.attribute.PosixFileAttributeView.class);
            if (view != null) view.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (IOException | UnsupportedOperationException ignored) { /* Windows: the user profile ACL applies. */ }
    }

    /** Never blocks the calling tool. */
    public void record(ActivityEntry entry) {
        if (closing || entry == null) return;
        if (!queue.offer(entry)) dropped.incrementAndGet();
    }

    private void run() {
        List<ActivityEntry> batch = new ArrayList<>(BATCH);
        while (!closing || !queue.isEmpty()) {
            try {
                ActivityEntry first = queue.poll(250, TimeUnit.MILLISECONDS);
                if (first != null) { batch.add(first); queue.drainTo(batch, BATCH - 1); }
                if (!batch.isEmpty()) { flush(batch); batch.clear(); }
                maintain(false);
            } catch (InterruptedException e) {
                if (!closing) Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                System.err.println("code-graph: activity log write failed: " + lastError);
                batch.clear();
            }
        }
    }

    /** Synchronous drain for shutdown and tests. */
    synchronized void drain() throws SQLException {
        List<ActivityEntry> batch = new ArrayList<>();
        queue.drainTo(batch);
        for (int i = 0; i < batch.size(); i += BATCH) flush(batch.subList(i, Math.min(batch.size(), i + BATCH)));
        maintain(true);
    }

    private synchronized void flush(List<ActivityEntry> batch) throws SQLException {
        boolean logArgs = settings.get().logArguments();
        writer.setAutoCommit(false);
        try (PreparedStatement calls = writer.prepareStatement("INSERT INTO calls(" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
             PreparedStatement failures = writer.prepareStatement("INSERT INTO failures(" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (ActivityEntry e : batch) {
                bind(calls, e, logArgs); calls.addBatch();
                if (e.failure()) { bind(failures, e, logArgs); failures.addBatch(); }
            }
            calls.executeBatch(); failures.executeBatch();
            writer.commit();
            written.addAndGet(batch.size());
            insertsSinceCheck += batch.size();
        } catch (SQLException e) { writer.rollback(); throw e; }
        finally { writer.setAutoCommit(true); }
    }

    private static void bind(PreparedStatement p, ActivityEntry e, boolean args) throws SQLException {
        int i = 1;
        p.setLong(i++, e.tsMs()); p.setString(i++, e.tool()); p.setString(i++, e.status()); p.setLong(i++, e.durationMs());
        p.setString(i++, e.errorCode()); p.setString(i++, e.errorMessage()); p.setString(i++, e.signature()); p.setString(i++, e.hint());
        p.setString(i++, e.repositoryId()); p.setString(i++, e.repositoryName()); p.setString(i++, e.project());
        p.setString(i++, e.clientName()); p.setString(i++, e.clientVersion()); p.setString(i++, e.sessionHash());
        p.setString(i++, args ? e.argsJson() : null); p.setString(i++, e.resultSummaryJson()); p.setLong(i++, e.requestBytes()); p.setLong(i, e.responseBytes());
    }

    private synchronized void maintain(boolean force) throws SQLException {
        long now = clock.getAsLong();
        if (force || insertsSinceCheck >= DELETE_CHUNK || now - lastSizeCheck >= 60_000) { enforceSize(); lastSizeCheck = now; insertsSinceCheck = 0; }
        if (force || now - lastRetention >= 3_600_000) { pruneFailures(now); lastRetention = now; }
    }

    long liveBytes() throws SQLException {
        try (Statement s = writer.createStatement()) {
            long pages = single(s, "PRAGMA page_count"), free = single(s, "PRAGMA freelist_count"), size = single(s, "PRAGMA page_size");
            return (pages - free) * size;
        }
    }

    private static long single(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) { return rs.next() ? rs.getLong(1) : 0; }
    }

    private void enforceSize() throws SQLException {
        long limit = settings.get().maxBytes();
        long live = liveBytes();
        if (live <= limit) return;
        long target = limit * 9 / 10;
        boolean deleted = false;
        for (String table : List.of("calls", "failures")) {
            while (live > target) {
                long rows;
                try (Statement s = writer.createStatement()) { rows = single(s, "SELECT COUNT(*) FROM " + table); }
                if (rows == 0) break;
                // Delete the oldest rows in proportion to the excess (plus 2%), never the whole table at once.
                long share = (long) Math.ceil(rows * ((double) (live - target) / live + 0.02));
                long chunk = Math.max(1, Math.min(DELETE_CHUNK, Math.min(rows, share)));
                int n;
                try (Statement s = writer.createStatement()) {
                    n = s.executeUpdate("DELETE FROM " + table + " WHERE id IN (SELECT id FROM " + table + " ORDER BY id LIMIT " + chunk + ")");
                }
                if (n == 0) break;
                pruned.addAndGet(n); deleted = true;
                live = liveBytes();
            }
        }
        if (deleted) try (Statement s = writer.createStatement()) { s.execute("PRAGMA incremental_vacuum"); }
    }

    private void pruneFailures(long now) throws SQLException {
        long cutoff = now - TimeUnit.DAYS.toMillis(settings.get().failureRetentionDays());
        try (PreparedStatement p = writer.prepareStatement("DELETE FROM failures WHERE ts_ms < ?")) {
            p.setLong(1, cutoff);
            if (p.executeUpdate() > 0) try (Statement s = writer.createStatement()) { s.execute("PRAGMA incremental_vacuum"); }
        }
    }

    // ---------------------------------------------------------------- queries

    /** Filters: repository, tool, status, client, q (tool or error text), since, until (epoch ms), before (id), limit. */
    public synchronized ObjectNode list(Map<String, String> filter) throws SQLException {
        int limit = clamp(filter.get("limit"), 100, 1, 500);
        List<Object> params = new ArrayList<>();
        String where = where(filter, params);
        if (filter.containsKey("before")) { where += " AND id < ?"; params.add(Long.parseLong(filter.get("before"))); }
        String table = "failures".equals(filter.get("table")) ? "failures" : "calls";
        ObjectNode out = JSON.createObjectNode();
        ArrayNode rows = out.putArray("items");
        try (PreparedStatement p = reader.prepareStatement("SELECT id," + COLUMNS + " FROM " + table + " WHERE " + where + " ORDER BY id DESC LIMIT ?")) {
            int i = bindAll(p, params); p.setInt(i, limit + 1);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    if (rows.size() == limit) { out.put("nextBefore", rows.get(rows.size() - 1).path("id").asLong()); break; }
                    rows.add(row(rs, false));
                }
            }
        }
        return out;
    }

    public synchronized Optional<ObjectNode> get(String table, long id) throws SQLException {
        String t = "failures".equals(table) ? "failures" : "calls";
        try (PreparedStatement p = reader.prepareStatement("SELECT id," + COLUMNS + " FROM " + t + " WHERE id = ?")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) { return rs.next() ? Optional.of(row(rs, true)) : Optional.empty(); }
        }
    }

    /** Failures grouped by (tool, signature), newest first. */
    public synchronized ObjectNode failureGroups(Map<String, String> filter) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = where(filter, params);
        int limit = clamp(filter.get("limit"), 100, 1, 500);
        ObjectNode out = JSON.createObjectNode();
        ArrayNode groups = out.putArray("groups");
        try (PreparedStatement p = reader.prepareStatement("SELECT tool, signature, COUNT(*), MIN(ts_ms), MAX(ts_ms), MAX(id) FROM failures WHERE " + where
                + " GROUP BY tool, signature ORDER BY MAX(ts_ms) DESC LIMIT ?")) {
            int i = bindAll(p, params); p.setInt(i, limit);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ObjectNode g = groups.addObject().put("tool", rs.getString(1)).put("signature", rs.getString(2)).put("count", rs.getLong(3))
                            .put("firstSeen", rs.getLong(4)).put("lastSeen", rs.getLong(5)).put("latestId", rs.getLong(6));
                    get("failures", rs.getLong(6)).ifPresent(sample -> g.set("sample", sample));
                }
            }
        }
        return out;
    }

    public synchronized ArrayNode repositories() throws SQLException {
        ArrayNode out = JSON.createArrayNode();
        try (Statement s = reader.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT repository_id, MAX(repository_name), COUNT(*), MAX(ts_ms) FROM calls GROUP BY repository_id ORDER BY MAX(ts_ms) DESC LIMIT 500")) {
            while (rs.next()) out.addObject().put("id", rs.getString(1) == null ? "" : rs.getString(1))
                    .put("name", rs.getString(2) == null ? "Unattributed" : rs.getString(2)).put("calls", rs.getLong(3)).put("lastSeen", rs.getLong(4));
        }
        return out;
    }

    public synchronized ObjectNode stats() throws SQLException {
        ObjectNode out = JSON.createObjectNode();
        try (Statement s = reader.createStatement()) {
            out.put("callRows", single(s, "SELECT COUNT(*) FROM calls")).put("failureRows", single(s, "SELECT COUNT(*) FROM failures"))
                    .put("oldestCall", single(s, "SELECT COALESCE(MIN(ts_ms),0) FROM calls")).put("oldestFailure", single(s, "SELECT COALESCE(MIN(ts_ms),0) FROM failures"));
        }
        long fileBytes = 0;
        for (String suffix : List.of("", "-wal", "-shm")) try { fileBytes += Files.size(Path.of(file + suffix)); } catch (IOException ignored) {}
        out.put("liveBytes", liveBytes()).put("fileBytes", fileBytes).put("maxBytes", settings.get().maxBytes())
                .put("failureRetentionDays", settings.get().failureRetentionDays()).put("queued", queue.size())
                .put("dropped", dropped.get()).put("written", written.get()).put("pruned", pruned.get())
                .put("lastError", lastError).put("file", file.toString());
        return out;
    }

    public synchronized void clear() throws SQLException {
        queue.clear();
        try (Statement s = writer.createStatement()) {
            s.execute("DELETE FROM calls"); s.execute("DELETE FROM failures"); s.execute("PRAGMA incremental_vacuum");
        }
    }

    /** Applies new settings immediately (a lower size limit is enforced now). */
    public synchronized void settingsChanged() throws SQLException { maintain(true); }

    private static String where(Map<String, String> filter, List<Object> params) {
        StringBuilder w = new StringBuilder("1=1");
        if (filter.containsKey("repository")) {
            String repo = filter.get("repository");
            if (repo.isEmpty()) w.append(" AND repository_id IS NULL"); else { w.append(" AND repository_id = ?"); params.add(repo); }
        }
        for (String[] f : new String[][] {{"tool", "tool"}, {"status", "status"}, {"client", "client_name"}, {"session", "session_hash"}})
            if (filter.containsKey(f[0]) && !filter.get(f[0]).isEmpty()) { w.append(" AND ").append(f[1]).append(" = ?"); params.add(filter.get(f[0])); }
        if (filter.containsKey("since")) { w.append(" AND ts_ms >= ?"); params.add(Long.parseLong(filter.get("since"))); }
        if (filter.containsKey("until")) { w.append(" AND ts_ms <= ?"); params.add(Long.parseLong(filter.get("until"))); }
        if (filter.containsKey("q") && !filter.get("q").isBlank()) {
            w.append(" AND (tool LIKE ? ESCAPE '\\' OR error_message LIKE ? ESCAPE '\\' OR signature LIKE ? ESCAPE '\\')");
            String like = "%" + filter.get("q").replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            params.add(like); params.add(like); params.add(like);
        }
        return w.toString();
    }

    private static int bindAll(PreparedStatement p, List<Object> params) throws SQLException {
        int i = 1;
        for (Object o : params) { if (o instanceof Long l) p.setLong(i++, l); else p.setString(i++, (String) o); }
        return i;
    }

    private static ObjectNode row(ResultSet rs, boolean full) throws SQLException {
        ObjectNode n = JSON.createObjectNode().put("id", rs.getLong("id")).put("ts", rs.getLong("ts_ms")).put("tool", rs.getString("tool"))
                .put("status", rs.getString("status")).put("durationMs", rs.getLong("duration_ms"));
        for (String[] c : new String[][] {{"errorCode", "error_code"}, {"errorMessage", "error_message"}, {"signature", "signature"}, {"hint", "hint"},
                {"repositoryId", "repository_id"}, {"repositoryName", "repository_name"}, {"project", "project"},
                {"clientName", "client_name"}, {"clientVersion", "client_version"}, {"session", "session_hash"}}) {
            String v = rs.getString(c[1]);
            if (v != null) n.put(c[0], v);
        }
        n.put("requestBytes", rs.getLong("request_bytes")).put("responseBytes", rs.getLong("response_bytes"));
        if (full) {
            n.set("arguments", parse(rs.getString("args_json")));
            n.set("resultSummary", parse(rs.getString("result_summary_json")));
        }
        return n;
    }

    private static JsonNode parse(String json) {
        if (json == null) return JSON.nullNode();
        try { return JSON.readTree(json); } catch (IOException e) { return JSON.getNodeFactory().textNode(json); }
    }

    private static int clamp(String value, int fallback, int min, int max) {
        try { return value == null ? fallback : Math.max(min, Math.min(max, Integer.parseInt(value))); }
        catch (NumberFormatException e) { return fallback; }
    }

    @Override public void close() {
        closing = true;
        try {
            if (thread != null) thread.join(5_000);
            drain();
        } catch (Exception e) {
            System.err.println("code-graph: activity log flush on shutdown failed: " + e.getMessage());
        } finally {
            try { reader.close(); } catch (SQLException ignored) {}
            try { writer.close(); } catch (SQLException ignored) {}
        }
    }
}
