package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** The blocking agent surface end to end on H2: approval prompt, rules, scripts, concurrency, no credentials. */
class AgentCallsTest {
    @TempDir Path root;
    @TempDir Path work;
    DbaRuntime runtime;
    final DbaTest.MemoryVault vault = new DbaTest.MemoryVault();
    final BlockingQueue<String> decisions = new LinkedBlockingQueue<>();
    final AtomicInteger prompts = new AtomicInteger();
    final Set<String> shown = ConcurrentHashMap.newKeySet();
    String principal, session, database;
    /** The decision callback of a prompt shown while no decision was queued, to answer it later. */
    volatile java.util.function.Consumer<ApprovalBroker.Decision> held;

    @BeforeEach void start() throws Exception {
        database = "AGENT_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        runtime = new DbaRuntime(new DbaConfig(root, 64L << 20, 4, 100, 100, 15, 30, "desktop", false), vault, false, new ApprovalBroker.Desktop() {
            public boolean available() { return true; }
            public boolean browse(java.net.URI uri) { return false; }
            public void show(JsonNode request, int waiting, java.util.function.Consumer<ApprovalBroker.Decision> decide, Runnable detailed) {
                String id = request.path("id").asText(request.path("approvalId").asText());
                if (!shown.add(id)) return;
                prompts.incrementAndGet();
                String action = decisions.poll();
                // "session_bypass:connection" answers with Bypass approvals at that scope.
                if (action != null) CompletableFuture.runAsync(() -> decide.accept(action.contains(":")
                        ? new ApprovalBroker.Decision(action.substring(0, action.indexOf(':')), true, Profiles.JSON.createObjectNode().put("bypassScope", action.substring(action.indexOf(':') + 1)))
                        : new ApprovalBroker.Decision(action, true)));
                else held = decide;
            }
            public void dismiss() {}
            public void close() {}
        });
        principal = runtime.trustedLocalAgent();
        session = UUID.randomUUID().toString();
        runtime.registerMcpSession(session, principal, System.currentTimeMillis() + 600_000);
        var repo = runtime.repositories().add(Profiles.JSON.createObjectNode().put("path", work.toString()).put("name", "orders-app"));
        runtime.profiles().put(null, new DbaTest().input().put("templateId", "h2").put("name", "orders").put("url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1")
                .put("readOnly", false).put("repositoryId", repo.path("id").asText()).put("environment", "DEV").put("password", "s3cret-password").put("notes", "local dev database"));
    }
    @AfterEach void close() { runtime.close(); }

    JsonNode call(String tool, ObjectNode args) { return runtime.agentBlockingCall(principal, session, tool, args, null); }
    ObjectNode sql(String sql) { return Profiles.JSON.createObjectNode().put("connection", "orders").put("sql", sql); }

    @Test void listingNeverExposesCredentialsOrReadOnly() {
        JsonNode listed = call("dba_list_connections", Profiles.JSON.createObjectNode().put("path", work.resolve("src").toString()));
        String text = listed.toString();
        assertEquals("orders-app", listed.path("matchedRepository").asText(), text);
        JsonNode connection = listed.path("repositories").get(0).path("connections").get(0);
        assertEquals("orders", connection.path("name").asText());
        assertEquals("DEV", connection.path("environment").asText());
        assertEquals("h2", connection.path("engine").asText());
        for (String secret : List.of("s3cret", "jdbc:", "sa\"", "username", "password", "credential", "readOnly", "\"id\"", "url"))
            assertFalse(text.contains(secret), "listing leaks " + secret + ": " + text);
        assertTrue(listed.path("usage").asText().contains("not read-only"));
        assertEquals("allowed_with_approval", connection.path("writes").asText(), "write access is stated, never left to be inferred: " + text);
        for (String tool : List.of("dba_test_connection", "get_workspace_context")) {
            if (tool.equals("dba_test_connection")) decisions.add("approve_once");
            String result = (tool.equals("get_workspace_context") ? runtime.agentToolCall(principal, session, tool, Profiles.JSON.createObjectNode())
                    : call(tool, Profiles.JSON.createObjectNode().put("connection", "orders"))).toString();
            assertFalse(result.contains("readOnly") || result.contains("never grants access"), tool + ": " + result);
            assertTrue(result.contains("allowed_with_approval"), tool + ": " + result);
        }
    }

    @Test void writesWaitForApprovalAndAlwaysAllowSkipsLaterPrompts() throws Exception {
        decisions.add("approve_once");
        JsonNode created = call("dba_execute", sql("CREATE TABLE PUBLIC.ITEMS(ID INT PRIMARY KEY, NAME VARCHAR(20)); INSERT INTO PUBLIC.ITEMS VALUES (1,'one')"));
        assertEquals("ok", created.path("status").asText(), created.toPrettyString());
        assertEquals("approved", created.path("approval").path("decision").asText());
        assertEquals(1, prompts.get());

        decisions.add(ReusableApprovals.EXACT);
        String update = "UPDATE PUBLIC.ITEMS SET NAME='uno' WHERE ID=1";
        JsonNode first = call("dba_execute", sql(update));
        assertEquals("ok", first.path("status").asText(), first.toPrettyString());
        assertEquals(1, first.path("results").get(0).path("affectedRows").asInt(), first.toPrettyString());
        assertEquals(2, prompts.get());
        JsonNode again = call("dba_execute", sql(update));
        assertEquals("ok", again.path("status").asText(), again.toPrettyString());
        assertEquals("allowed_by_rule", again.path("approval").path("decision").asText(), again.toPrettyString());
        assertEquals(2, prompts.get(), "an exact Always allow rule runs without a prompt");

        // A second agent session shares persistent rules (all local agents).
        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        JsonNode shared = runtime.agentBlockingCall(principal, other, "dba_execute", sql(update), null);
        assertEquals("ok", shared.path("status").asText(), shared.toPrettyString());
        assertEquals(2, prompts.get());

        decisions.add("approve_once");
        JsonNode rows = call("dba_execute", sql("SELECT ID, NAME FROM PUBLIC.ITEMS"));
        assertEquals("ok", rows.path("status").asText(), rows.toPrettyString());
        assertEquals("uno", rows.path("results").get(0).path("rows").get(0).get(1).asText(), rows.toPrettyString());
    }

    @Test void sessionRulesCoverScriptsOnlyForThatSessionAndDenialIsTerminal() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.T(ID INT)")).path("status").asText());
        String script = "INSERT INTO PUBLIC.T VALUES (1); INSERT INTO PUBLIC.T VALUES (2)";
        decisions.add(ReusableApprovals.SESSION_EXACT);
        JsonNode first = call("dba_execute", sql(script));
        assertEquals("ok", first.path("status").asText(), first.toPrettyString());
        assertEquals(2, first.path("statementCount").asInt(), first.toPrettyString());
        int before = prompts.get();
        assertEquals("ok", call("dba_execute", sql(script)).path("status").asText());
        assertEquals(before, prompts.get(), "this session's rule covers the identical script");

        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        decisions.add("reject");
        JsonNode denied = runtime.agentBlockingCall(principal, other, "dba_execute", sql(script), null);
        assertEquals("denied", denied.path("status").asText(), denied.toPrettyString());
        assertTrue(denied.path("message").asText().contains("Do not resubmit"));
        assertEquals(before + 1, prompts.get(), "a new session is prompted again");
    }

    @Test void bypassApprovalsRunsTheSessionsLaterRequestsWithoutPromptsUntilRevoked() throws Exception {
        decisions.add(ReusableApprovals.BYPASS);
        JsonNode created = call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)"));
        assertEquals("ok", created.path("status").asText(), created.toPrettyString());
        assertEquals(1, prompts.get());
        for (String statement : List.of("INSERT INTO PUBLIC.B VALUES (1)", "SELECT ID FROM PUBLIC.B", "DROP TABLE PUBLIC.B")) {
            JsonNode result = call("dba_execute", sql(statement));
            assertEquals("ok", result.path("status").asText(), result.toPrettyString());
            assertEquals(AgentAuthorization.BYPASS_REASON, result.path("approval").path("rule").asText(), result.toPrettyString());
        }
        assertEquals(1, prompts.get(), "bypass covers reads, writes and DDL from this session");

        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        decisions.add("reject");
        JsonNode elsewhere = runtime.agentBlockingCall(principal, other, "dba_execute", sql("SELECT 1"), null);
        assertEquals("denied", elsewhere.path("status").asText(), elsewhere.toPrettyString());
        assertEquals(2, prompts.get(), "another session still asks");

        JsonNode rule = null;
        for (JsonNode p : runtime.reusableApprovals().list(principal)) if (ReusableApprovals.BYPASS.equals(p.path("action").asText())) rule = p;
        assertNotNull(rule, "the bypass is listed under Permissions");
        assertEquals("mcp_session", rule.path("lifetime").asText());
        runtime.reusableApprovals().change(principal, rule.path("id").asText(), null);
        decisions.add("approve_once");
        JsonNode afterRevoke = call("dba_execute", sql("SELECT 1"));
        assertEquals("approved", afterRevoke.path("approval").path("decision").asText(), afterRevoke.toPrettyString());
        assertEquals(3, prompts.get(), "revoking the bypass brings the prompt back");
    }

    @Test void bypassApprovalsCoversOnlyItsConnectionDatabaseAndSchema() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE SCHEMA OTHER")).path("status").asText());
        decisions.add(ReusableApprovals.BYPASS);
        JsonNode created = call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)"));
        assertEquals("ok", created.path("status").asText(), created.toPrettyString());
        assertEquals(2, prompts.get());
        JsonNode same = call("dba_execute", sql("INSERT INTO B VALUES (1)"));
        assertEquals(AgentAuthorization.BYPASS_REASON, same.path("approval").path("rule").asText(), same.toPrettyString());
        assertEquals(2, prompts.get(), "the same connection, database and schema runs without asking");

        decisions.add("approve_once");
        JsonNode otherSchema = call("dba_execute", sql("CREATE TABLE T(ID INT)").put("schema", "OTHER"));
        assertEquals("approved", otherSchema.path("approval").path("decision").asText(), otherSchema.toPrettyString());
        assertEquals(3, prompts.get(), "another schema on the same connection asks");

        for (String named : List.of("SELECT ID FROM OTHER.T", "INSERT INTO PUBLIC.B SELECT ID FROM OTHER.T")) {
            decisions.add("approve_once");
            JsonNode crossing = call("dba_execute", sql(named));
            assertEquals("approved", crossing.path("approval").path("decision").asText(), crossing.toPrettyString());
        }
        assertEquals(5, prompts.get(), "statements that name a table in another schema ask");

        addCopyConnection();
        decisions.add("approve_once");
        JsonNode otherConnection = call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "SELECT ID FROM PUBLIC.B"));
        assertEquals("approved", otherConnection.path("approval").path("decision").asText(), otherConnection.toPrettyString());
        assertEquals(6, prompts.get(), "another connection asks");

        JsonNode rule = null;
        for (JsonNode p : runtime.reusableApprovals().list(principal)) if (ReusableApprovals.BYPASS.equals(p.path("action").asText())) rule = p;
        assertNotNull(rule);
        assertEquals("orders", rule.path("scope").path("connectionName").asText(), rule.toPrettyString());
        assertEquals("PUBLIC", rule.path("scope").path("schema").asText(), rule.toPrettyString());
    }

    @Test void bypassApprovalsWidenedToTheConnectionCoversEveryDatabaseAndSchemaOnIt() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE SCHEMA OTHER")).path("status").asText());
        decisions.add(ReusableApprovals.BYPASS + ":" + ReusableApprovals.BYPASS_CONNECTION);
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)")).path("status").asText());
        assertEquals(2, prompts.get());
        for (ObjectNode request : List.of(sql("CREATE TABLE T(ID INT)").put("schema", "OTHER"), sql("INSERT INTO PUBLIC.B SELECT ID FROM OTHER.T"))) {
            JsonNode result = call("dba_execute", request);
            assertEquals(AgentAuthorization.bypassReason(ReusableApprovals.BYPASS_CONNECTION), result.path("approval").path("rule").asText(), result.toPrettyString());
        }
        assertEquals(2, prompts.get(), "other schemas on the same connection run without asking");

        addCopyConnection();
        decisions.add("approve_once");
        JsonNode otherConnection = call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "SELECT ID FROM PUBLIC.B"));
        assertEquals("approved", otherConnection.path("approval").path("decision").asText(), otherConnection.toPrettyString());
        assertEquals(3, prompts.get(), "another connection asks");
    }

    @Test void bypassApprovalsWidenedToTheSessionCoversEveryConnection() throws Exception {
        addCopyConnection();
        decisions.add(ReusableApprovals.BYPASS + ":" + ReusableApprovals.BYPASS_SESSION);
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)")).path("status").asText());
        JsonNode otherConnection = call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "SELECT ID FROM INFORMATION_SCHEMA.TABLES"));
        assertEquals(AgentAuthorization.bypassReason(ReusableApprovals.BYPASS_SESSION), otherConnection.path("approval").path("rule").asText(), otherConnection.toPrettyString());
        assertEquals(1, prompts.get(), "every connection runs without asking");

        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        decisions.add("reject");
        assertEquals("denied", runtime.agentBlockingCall(principal, other, "dba_execute", sql("SELECT 1"), null).path("status").asText());
        assertEquals(2, prompts.get(), "another agent session still asks");

        JsonNode rule = null;
        for (JsonNode p : runtime.reusableApprovals().list(principal)) if (ReusableApprovals.BYPASS.equals(p.path("action").asText())) rule = p;
        assertNotNull(rule);
        assertEquals(ReusableApprovals.BYPASS_SESSION, rule.path("level").asText(), rule.toPrettyString());
        assertFalse(rule.path("scope").has("connectionId"), rule.toPrettyString());
    }

    void addCopyConnection() throws Exception {
        String repo = runtime.repositories().list().get(0).path("id").asText();
        runtime.profiles().put(null, new DbaTest().input().put("templateId", "h2").put("name", "orders-copy").put("url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1")
                .put("readOnly", false).put("repositoryId", repo).put("environment", "DEV"));
    }

    @Test void bypassApprovalsAlsoApprovesTheSessionsWaitingRequests() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<JsonNode> first = pool.submit(() -> call("dba_execute", sql("SELECT 1 AS A")));
            for (int i = 0; i < 200 && held == null; i++) Thread.sleep(25);
            assertNotNull(held, "the first request is on screen, unanswered");
            var onScreen = held;
            Future<JsonNode> second = pool.submit(() -> call("dba_execute", sql("SELECT 2 AS B")));
            Thread.sleep(300); // queued behind the first prompt
            assertFalse(second.isDone());
            onScreen.accept(new ApprovalBroker.Decision(ReusableApprovals.BYPASS, true));
            for (Future<JsonNode> f : List.of(first, second)) {
                JsonNode r = f.get(60, TimeUnit.SECONDS);
                assertEquals("ok", r.path("status").asText(), r.toPrettyString());
            }
            assertEquals(1, prompts.get(), "the waiting request was approved without its own prompt");
        } finally { pool.shutdownNow(); }
    }

    @Test void sqlErrorsReportTheDatabaseMessageNotConnectionSetup() throws Exception {
        decisions.add("approve_once");
        JsonNode failed = call("dba_execute", sql("SELEC 1"));
        String text = failed.toString();
        assertEquals("error", failed.path("status").asText(), failed.toPrettyString());
        assertFalse(text.contains("Connection setup failed"), text);
        assertFalse(failed.path("error").path("sqlState").asText("").isBlank(), failed.toPrettyString());
        assertFalse(text.contains("s3cret"));
    }

    @Test void parallelCallsAllReturnAndLeaveNothingToRelease() throws Exception {
        for (int i = 0; i < 6; i++) decisions.add("approve_once");
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) { int n = i; futures.add(pool.submit(() -> call("dba_execute", sql("SELECT " + n + " AS N")))); }
            for (Future<JsonNode> f : futures) { JsonNode r = f.get(60, TimeUnit.SECONDS); assertEquals("ok", r.path("status").asText(), r.toPrettyString()); }
        } finally { pool.shutdownNow(); }
        // Every result was released: a 40-call burst still fits under the job cap.
        for (int i = 0; i < 40; i++) {
            decisions.add("approve_once");
            assertEquals("ok", call("dba_execute", sql("SELECT 1")).path("status").asText());
        }
    }

    @Test void scriptsOfStatementsWithSavedRulesRunAndLongScriptsComplete() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.T(ID INT)")).path("status").asText());
        for (int i = 1; i <= 2; i++) {
            decisions.add(ReusableApprovals.EXACT);
            JsonNode granted = call("dba_execute", sql("INSERT INTO PUBLIC.T VALUES (" + i + ")"));
            assertEquals("ok", granted.path("status").asText(), granted.toPrettyString());
        }
        int before = prompts.get();
        JsonNode script = call("dba_execute", sql("INSERT INTO PUBLIC.T VALUES (1); INSERT INTO PUBLIC.T VALUES (2)"));
        assertEquals("ok", script.path("status").asText(), script.toPrettyString());
        assertEquals(before, prompts.get(), "each statement matches its own Always allow rule");
        assertEquals("Every statement is covered by a saved rule", script.path("approval").path("rule").asText(), script.toPrettyString());

        // More than 64 statements: the result cap is per statement, so the whole script runs.
        StringBuilder bulk = new StringBuilder();
        for (int i = 0; i < 70; i++) bulk.append("INSERT INTO PUBLIC.T VALUES (").append(100 + i).append(");\n");
        decisions.add("approve_once");
        JsonNode many = call("dba_execute", sql(bulk.toString()));
        assertEquals("ok", many.path("status").asText(), many.toPrettyString());
        assertEquals(70, many.path("statementCount").asInt(), many.toPrettyString());
        decisions.add("approve_once");
        JsonNode count = call("dba_execute", sql("SELECT COUNT(*) FROM PUBLIC.T"));
        assertEquals(74, count.path("results").get(0).path("rows").get(0).get(0).asInt(), count.toPrettyString());
    }

    @SuppressWarnings("unchecked") <T> T field(String name) throws Exception { var f = DbaRuntime.class.getDeclaredField(name); f.setAccessible(true); return (T) f.get(runtime); }
    String connectionId(String name) { for (JsonNode p : runtime.profiles().list()) if (p.path("name").asText().equals(name)) return p.path("id").asText(); throw new AssertionError(name); }

    @Test void exactRulesWorkOnEnginesWithoutAVerifiedTargetCheck() throws Exception {
        // A generic (custom) template cannot have its target verified; an exact rule re-runs the approved statement.
        var repo = runtime.repositories().list().get(0).path("id").asText();
        runtime.profiles().put(null, new DbaTest().input().put("templateId", "custom").put("name", "generic").put("url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1")
                .put("driverClass", "org.h2.Driver").put("readOnly", false).put("repositoryId", repo).put("environment", "DEV"));
        ObjectNode create = Profiles.JSON.createObjectNode().put("connection", "generic").put("sql", "CREATE TABLE PUBLIC.G(ID INT)");
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", create).path("status").asText());
        ObjectNode insert = Profiles.JSON.createObjectNode().put("connection", "generic").put("sql", "INSERT INTO PUBLIC.G VALUES (1)");
        decisions.add(ReusableApprovals.EXACT);
        JsonNode first = call("dba_execute", insert);
        assertEquals("ok", first.path("status").asText(), first.toPrettyString());
        int before = prompts.get();
        JsonNode again = call("dba_execute", insert.deepCopy());
        assertEquals("ok", again.path("status").asText(), again.toPrettyString());
        assertEquals("allowed_by_rule", again.path("approval").path("decision").asText(), again.toPrettyString());
        assertEquals(before, prompts.get());
    }

    @Test void legacyConnectionReadPoliciesApplyWhenTheServerFillsInTheTarget() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.L(ID INT)")).path("status").asText());
        AgentAccess agents = field("agents");
        var entries = AgentAccess.class.getDeclaredField("entries"); entries.setAccessible(true);
        ObjectNode next = ((ObjectNode) entries.get(agents)).deepCopy();
        ((ObjectNode) next.path(principal)).withArray("readPolicies").addObject().put("id", UUID.randomUUID().toString()).put("scope", "connection")
                .put("connectionId", connectionId("orders")).put("capability", "query").put("enabled", true);
        entries.set(agents, next);
        int before = prompts.get();
        JsonNode read = call("dba_execute", sql("SELECT ID FROM PUBLIC.L"));
        assertEquals("ok", read.path("status").asText(), read.toPrettyString());
        assertEquals(before, prompts.get(), "a connection-wide read policy covers a read with no named target");
        decisions.add("reject");
        JsonNode named = call("dba_execute", sql("SELECT ID FROM PUBLIC.L").put("schema", "PUBLIC"));
        assertEquals("denied", named.path("status").asText(), "an explicitly named target still needs review: " + named);
    }

    @Test void yoloAcceptsRequestsWithoutAnExplicitTarget() throws Exception {
        JsonNode profile = runtime.profiles().get(connectionId("orders"));
        ObjectNode input = Profiles.JSON.createObjectNode().put("connectionId", connectionId("orders")).put("connectionName", "orders");
        JsonNode scope = new AgentAuthorization(true, root).scope(profile, input);
        assertEquals("PUBLIC", scope.path("schema").asText(), scope.toString());
        assertThrows(IllegalArgumentException.class, () -> new AgentAuthorization(true, root).scope(profile, input.deepCopy().put("connectionName", "other")));
    }

    @Test void onlyMysqlAndMariadbUseTheSchemaAsTheDefaultDatabase() {
        assertEquals("shop", DbaRuntime.defaultCatalog("mysql", null, "shop"));
        assertEquals("shop", DbaRuntime.defaultCatalog("mariadb", "", "shop"));
        assertNull(DbaRuntime.defaultCatalog("oracle", null, "APP_USER"), "Oracle has no catalog; the user's schema is not a database");
        assertNull(DbaRuntime.defaultCatalog("postgresql", " ", "public"));
        assertEquals("orders", DbaRuntime.defaultCatalog("postgresql", "orders", "public"));
    }

    @Test void skillsInstallOnlyIntoARepositoryWithADirectory() throws Exception {
        assertNull(runtime.skillProject(null));
        String withPath = runtime.repositories().list().get(0).path("id").asText();
        assertEquals(work.toRealPath(), runtime.skillProject(withPath).toRealPath());
        // A repository migrated from an old binding has no directory until its project is loaded.
        var bindings = Profiles.JSON.createArrayNode();
        String migrated = Repositories.id("never-loaded");
        String unassigned = runtime.profiles().put(null, new DbaTest().input().put("name", "legacy")).path("id").asText();
        bindings.addObject().put("projectId", migrated).put("projectName", "legacy-app").put("connectionId", unassigned).put("environment", "local");
        assertEquals(1, RepositoryMigration.fromBindings(runtime.repositories(), runtime.profiles(), bindings));
        var refused = assertThrows(IllegalArgumentException.class, () -> runtime.skillProject(migrated));
        assertTrue(refused.getMessage().contains("has no directory yet"), refused.getMessage());
        assertThrows(IllegalArgumentException.class, () -> runtime.skillProject(UUID.randomUUID().toString()));
    }

    @Test void describeAndTestRunWithoutPromptsAndBlockedWritesFailFast() throws Exception {
        decisions.add("approve_once");
        call("dba_execute", sql("CREATE TABLE PUBLIC.CUSTOMERS(ID INT PRIMARY KEY, EMAIL VARCHAR(80))"));
        int before = prompts.get();
        JsonNode described = call("dba_describe", Profiles.JSON.createObjectNode().put("connection", "orders").put("schema", "public").put("object", "customers"));
        assertEquals("ok", described.path("status").asText(), described.toPrettyString());
        assertEquals(2, described.path("columns").path("rowCount").asInt(), described.toPrettyString());
        JsonNode tested = call("dba_test_connection", Profiles.JSON.createObjectNode().put("connection", "ORDERS"));
        assertEquals("ok", tested.path("status").asText(), tested.toPrettyString());
        assertEquals(before, prompts.get());

        var repo = runtime.repositories().list().get(0).path("id").asText();
        runtime.profiles().put(null, new DbaTest().input().put("templateId", "h2").put("name", "orders-ro").put("url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1")
                .put("readOnly", true).put("repositoryId", repo).put("environment", "PROD"));
        JsonNode blocked = call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-ro").put("sql", "DELETE FROM PUBLIC.CUSTOMERS"));
        assertEquals("writes_blocked", blocked.path("error").path("code").asText(), blocked.toPrettyString());
        assertEquals("blocked_by_user", blocked.path("connection").path("writes").asText(), blocked.toPrettyString());
        assertEquals(before, prompts.get());
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "nope").put("sql", "SELECT 1")));
        assertTrue(unknown.getMessage().contains("dba_list_connections"));
    }
}
