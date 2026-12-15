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
                if (action != null) CompletableFuture.runAsync(() -> decide.accept(new ApprovalBroker.Decision(action, true)));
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
        assertEquals(before, prompts.get());
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "nope").put("sql", "SELECT 1")));
        assertTrue(unknown.getMessage().contains("dba_list_connections"));
    }
}
