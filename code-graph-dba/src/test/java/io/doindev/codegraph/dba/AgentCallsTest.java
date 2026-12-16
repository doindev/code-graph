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
    /** The last request shown in the prompt (its menus are checked). */
    volatile JsonNode lastShown;

    @BeforeEach void start() throws Exception {
        database = "AGENT_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        runtime = new DbaRuntime(new DbaConfig(root, 64L << 20, 4, 100, 100, 15, 30, "desktop", false), vault, false, new ApprovalBroker.Desktop() {
            public boolean available() { return true; }
            public boolean browse(java.net.URI uri) { return false; }
            public void show(JsonNode request, int waiting, java.util.function.Consumer<ApprovalBroker.Decision> decide, Runnable detailed) {
                String id = request.path("id").asText(request.path("approvalId").asText());
                if (!shown.add(id)) return;
                prompts.incrementAndGet();
                lastShown = request;
                String action = decisions.poll();
                // "mode:full:schema:session" chooses an approval mode (the prompt shows again if it doesn't cover the
                // request); "rule:<choice id>" picks from the Allow once menu; anything else is a plain action.
                if (action != null) CompletableFuture.runAsync(() -> {
                    if (action.startsWith("mode:")) { shown.remove(id); decide.accept(new ApprovalBroker.Decision("mode", true, Profiles.JSON.createObjectNode().put("choice", action).put("confirmed", true))); }
                    else if (action.startsWith("rule:")) decide.accept(new ApprovalBroker.Decision("rule", true, Profiles.JSON.createObjectNode().put("choice", action.substring(5)).put("confirmed", true)));
                    else decide.accept(new ApprovalBroker.Decision(action, true));
                });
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

    JsonNode modeGrant() {
        JsonNode grant = null;
        for (JsonNode p : runtime.reusableApprovals().list(principal)) if (ApprovalModes.KIND.equals(p.path("kind").asText())) grant = p;
        return grant;
    }

    @Test void defaultApprovalsAskForEveryRequest() throws Exception {
        for (String statement : List.of("CREATE TABLE PUBLIC.D(ID INT)", "SELECT ID FROM PUBLIC.D", "SELECT ID FROM PUBLIC.D")) {
            decisions.add("approve_once");
            JsonNode result = call("dba_execute", sql(statement));
            assertEquals("approved", result.path("approval").path("decision").asText(), result.toPrettyString());
        }
        assertEquals(3, prompts.get(), "the default is strict: every request asks");
        assertEquals("Default Approvals", lastShown.path("currentMode").path("label").asText(), lastShown.toPrettyString());
    }

    @Test void promptMenusListModesAndRulesStrictestFirst() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.M(ID INT)")).path("status").asText());
        decisions.add("approve_once");
        call("dba_execute", sql("SELECT ID FROM PUBLIC.M"));
        List<String> allow = new ArrayList<>();
        for (JsonNode c : lastShown.path("allowChoices")) allow.add(c.path("id").asText());
        assertEquals(List.of("once", "exact:session", "exact:always", "similar:session", "similar:always",
                "select:object:session", "select:schema:session", "select:database:session", "select:connection:session", "select:all:session",
                "select:object:always", "select:schema:always", "select:database:always", "select:connection:always", "select:all:always", "select:custom"), allow, lastShown.toPrettyString());
        List<String> modes = new ArrayList<>();
        for (JsonNode c : lastShown.path("modeChoices")) modes.add(c.path("id").asText());
        assertEquals(List.of("mode:default", "mode:assisted:schema:session", "mode:assisted:database:session", "mode:assisted:connection:session", "mode:assisted:session:session",
                "mode:full:schema:session", "mode:full:database:session", "mode:full:connection:session", "mode:full:session:session"), modes,
                "session only by default: no until-revoked rows unless the connection allows them");
        decisions.add("approve_once");
        call("dba_execute", sql("INSERT INTO PUBLIC.M VALUES (1)"));
        for (JsonNode c : lastShown.path("allowChoices")) assertFalse(c.path("id").asText().startsWith("select:"), "SELECT rules are offered only for verified SELECTs: " + c);
    }

    @Test void allSelectStatementsRuleCoversItsSchemaOnly() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE SCHEMA OTHER; CREATE TABLE PUBLIC.S(ID INT); CREATE TABLE OTHER.T(ID INT)")).path("status").asText());
        decisions.add("rule:select:schema:session");
        JsonNode first = call("dba_execute", sql("SELECT ID FROM PUBLIC.S"));
        assertEquals("ok", first.path("status").asText(), first.toPrettyString());
        int before = prompts.get();
        JsonNode again = call("dba_execute", sql("SELECT COUNT(ID) FROM S"));
        assertEquals("allowed_by_rule", again.path("approval").path("decision").asText(), again.toPrettyString());
        assertEquals(before, prompts.get());
        decisions.add("reject");
        assertEquals("denied", call("dba_execute", sql("SELECT ID FROM OTHER.T")).path("status").asText());
        assertEquals(before + 1, prompts.get(), "another schema asks");
    }

    @Test void scriptsOfSelectsAndCteQueriesAreOfferedEverySelectRule() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.P(ID INT, NAME VARCHAR(20)); INSERT INTO PUBLIC.P VALUES (1, 'a')")).path("status").asText());
        // Two SELECTs at once: the prompt offers the SELECT rules, including every connection until revoked.
        decisions.add("rule:select:all:always");
        JsonNode script = call("dba_execute", sql("SELECT ID FROM P; SELECT COUNT(*) FROM P"));
        assertEquals("ok", script.path("status").asText(), script.toPrettyString());
        List<String> offered = new ArrayList<>();
        lastShown.path("allowChoices").forEach(c -> { if (c.path("enabled").asBoolean()) offered.add(c.path("id").asText()); });
        assertTrue(offered.containsAll(List.of("select:schema:session", "select:connection:always", "select:all:session", "select:all:always")), offered.toString());
        int before = prompts.get();
        // From now on, scripts of SELECTs and CTE queries with functions run without asking.
        JsonNode cte = call("dba_execute", sql("WITH t AS (SELECT ID, UPPER(NAME) AS N, ROW_NUMBER() OVER (ORDER BY ID) AS RN FROM P) SELECT N, CAST(ID AS VARCHAR(10)) || '-' || RN FROM t; SELECT CURRENT_DATE FROM P"));
        assertEquals("allowed_by_rule", cte.path("approval").path("decision").asText(), cte.toPrettyString());
        assertEquals(before, prompts.get());
        // Writes still ask.
        decisions.add("reject");
        assertEquals("denied", call("dba_execute", sql("DELETE FROM P")).path("status").asText());
        assertEquals(before + 1, prompts.get());
    }

    @Test void unverifiedSelectsShowTheSelectRulesDisabledWithTheReason() throws Exception {
        decisions.add("reject");
        call("dba_execute", sql("SELECT RAND() FROM INFORMATION_SCHEMA.TABLES"));
        JsonNode row = null;
        for (JsonNode c : lastShown.path("allowChoices")) if (c.path("id").asText().equals("select:all:always")) row = c;
        assertNotNull(row, lastShown.path("allowChoices").toString());
        assertFalse(row.path("enabled").asBoolean());
        assertTrue(row.path("reason").asText().contains("RAND"), row.toString());
    }

    @Test void assistedRunsVerifiedReadsAndAsksForEverythingElse() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.A(ID INT); INSERT INTO PUBLIC.A VALUES (7)")).path("status").asText());
        decisions.add("mode:assisted:schema:session");
        JsonNode first = call("dba_execute", sql("SELECT ID FROM PUBLIC.A"));
        assertEquals("ok", first.path("status").asText(), first.toPrettyString());
        assertEquals("allowed_by_mode", first.path("approval").path("decision").asText(), "the new mode covered the request on screen: " + first.toPrettyString());
        assertEquals("assisted", first.path("approval").path("mode").asText(), first.toPrettyString());
        assertEquals(7, first.path("results").get(0).path("rows").get(0).get(0).asInt(), first.toPrettyString());
        int before = prompts.get();
        for (String read : List.of("SELECT COUNT(*) FROM A", "EXPLAIN SELECT ID FROM PUBLIC.A WHERE ID = 7", "SELECT ID FROM PUBLIC.A; SELECT ID FROM PUBLIC.A")) {
            JsonNode result = call("dba_execute", sql(read));
            assertEquals("ok", result.path("status").asText(), read + ": " + result.toPrettyString());
            assertEquals("allowed_by_mode", result.path("approval").path("decision").asText(), result.toPrettyString());
        }
        assertEquals(before, prompts.get(), "verified reads run without asking");
        for (String change : List.of("INSERT INTO PUBLIC.A VALUES (8)", "SELEC ID FROM A", "SELECT ID FROM PUBLIC.A; DELETE FROM PUBLIC.A",
                "SELECT ID FROM PUBLIC.A WHERE ID = 1 -- comment\n;DELETE FROM PUBLIC.A", "SELECT ID FROM PUBLIC.A /*! WHERE 1=0 */", "SELECT ID FROM PUBLIC.A FOR UPDATE")) {
            decisions.add("reject");
            JsonNode result = call("dba_execute", sql(change));
            assertEquals("denied", result.path("status").asText(), change + ": " + result.toPrettyString());
        }
        assertEquals(before + 6, prompts.get(), "changes, unparseable SQL and smuggling attempts ask");
        decisions.add("approve_once");
        assertEquals(1, call("dba_execute", sql("SELECT COUNT(*) FROM PUBLIC.A")).path("results").get(0).path("rows").get(0).get(0).asInt(), "nothing was written");
    }

    @Test void assistedOnH2AsksForViewsInsteadOfRunningThem() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.V0(ID INT); CREATE VIEW PUBLIC.V1 AS SELECT ID FROM PUBLIC.V0")).path("status").asText());
        decisions.add("mode:assisted:schema:session");
        assertEquals("ok", call("dba_execute", sql("SELECT ID FROM PUBLIC.V0")).path("status").asText());
        int before = prompts.get();
        decisions.add("approve_once");
        JsonNode view = call("dba_execute", sql("SELECT ID FROM PUBLIC.V1"));
        assertEquals("ok", view.path("status").asText(), view.toPrettyString());
        assertEquals("approved", view.path("approval").path("decision").asText(), view.toPrettyString());
        assertEquals(before + 1, prompts.get(), "H2 can't run a view read-only, so the user reviews it");
        assertTrue(lastShown.path("reviewReason").asText().contains("view"), lastShown.toPrettyString());
        assertEquals(1, lastShown.path("allowChoices").size(), "a forced review offers Allow once only");
    }

    @Test void fullAccessRunsTheSessionsLaterRequestsUntilChangedBack() throws Exception {
        decisions.add("mode:full:schema:session");
        JsonNode created = call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)"));
        assertEquals("ok", created.path("status").asText(), created.toPrettyString());
        assertEquals("allowed_by_mode", created.path("approval").path("decision").asText(), created.toPrettyString());
        assertEquals(1, prompts.get());
        for (String statement : List.of("INSERT INTO PUBLIC.B VALUES (1)", "SELECT ID FROM PUBLIC.B", "DROP TABLE PUBLIC.B")) {
            JsonNode result = call("dba_execute", sql(statement));
            assertEquals("ok", result.path("status").asText(), result.toPrettyString());
            assertEquals("full", result.path("approval").path("mode").asText(), result.toPrettyString());
            assertTrue(result.path("approval").path("rule").asText().startsWith("Full Access for orders"), result.toPrettyString());
        }
        assertEquals(1, prompts.get(), "Full Access covers reads, writes and DDL from this session");

        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        decisions.add("reject");
        assertEquals("denied", runtime.agentBlockingCall(principal, other, "dba_execute", sql("SELECT 1"), null).path("status").asText());
        assertEquals(2, prompts.get(), "another session still asks");

        JsonNode grant = modeGrant();
        assertNotNull(grant, "the mode is listed under Permissions");
        assertEquals("mcp_session", grant.path("lifetime").asText());
        assertEquals("PUBLIC", grant.path("scope").path("schema").asText(), grant.toPrettyString());
        // Back to Default from the next prompt: the mode is removed for this target.
        runtime.reusableApprovals().change(principal, grant.path("id").asText(), null);
        decisions.add("mode:default");
        decisions.add("approve_once");
        JsonNode after = call("dba_execute", sql("SELECT 1"));
        assertEquals("approved", after.path("approval").path("decision").asText(), after.toPrettyString());
        assertEquals("Default Approvals", lastShown.path("currentMode").path("label").asText());
    }

    @Test void fullAccessAtTheSchemaLevelAsksForOtherSchemasAndConnections() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE SCHEMA OTHER")).path("status").asText());
        decisions.add("mode:full:schema:session");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)")).path("status").asText());
        assertEquals(2, prompts.get());
        assertEquals("allowed_by_mode", call("dba_execute", sql("INSERT INTO B VALUES (1)")).path("approval").path("decision").asText());
        assertEquals(2, prompts.get(), "the same schema runs without asking");
        decisions.add("approve_once");
        assertEquals("approved", call("dba_execute", sql("CREATE TABLE T(ID INT)").put("schema", "OTHER")).path("approval").path("decision").asText());
        for (String named : List.of("SELECT ID FROM OTHER.T", "INSERT INTO PUBLIC.B SELECT ID FROM OTHER.T")) {
            decisions.add("approve_once");
            assertEquals("approved", call("dba_execute", sql(named)).path("approval").path("decision").asText(), named);
        }
        assertEquals(5, prompts.get(), "statements naming another schema ask");
        addCopyConnection();
        decisions.add("approve_once");
        assertEquals("approved", call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "SELECT ID FROM PUBLIC.B")).path("approval").path("decision").asText());
        assertEquals(6, prompts.get(), "another connection asks");
    }

    @Test void fullAccessForTheConnectionAndForEveryConnection() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE SCHEMA OTHER")).path("status").asText());
        decisions.add("mode:full:connection:session");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.B(ID INT)")).path("status").asText());
        for (ObjectNode request : List.of(sql("CREATE TABLE T(ID INT)").put("schema", "OTHER"), sql("INSERT INTO PUBLIC.B SELECT ID FROM OTHER.T")))
            assertEquals("allowed_by_mode", call("dba_execute", request).path("approval").path("decision").asText());
        assertEquals(2, prompts.get(), "other schemas on the connection run without asking");
        addCopyConnection();
        decisions.add("mode:full:session:session");
        JsonNode copied = call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES"));
        assertEquals("ok", copied.path("status").asText(), copied.toPrettyString());
        assertEquals(3, prompts.get());
        assertEquals("allowed_by_mode", call("dba_execute", Profiles.JSON.createObjectNode().put("connection", "orders-copy").put("sql", "CREATE TABLE PUBLIC.C(ID INT)")).path("approval").path("decision").asText());
        assertEquals(3, prompts.get(), "every connection runs without asking");
        assertEquals(ApprovalModes.SESSION, modeGrant().path("level").asText());
        assertFalse(modeGrant().path("scope").has("connectionId"));
    }

    @Test void untilRevokedModesNeedTheConnectionSetting() throws Exception {
        decisions.add("approve_once");
        assertEquals("ok", call("dba_execute", sql("CREATE TABLE PUBLIC.U(ID INT)")).path("status").asText());
        String id = runtime.profiles().list().get(0).path("id").asText();
        ObjectNode target = Profiles.JSON.createObjectNode().put("connectionId", id).put("database", database).put("schema", "PUBLIC");
        var modes = new ApprovalModes(runtime.reusableApprovals(), runtime.profiles());
        assertThrows(IllegalArgumentException.class, () -> modes.set(principal, session, "assisted", "schema", "until_revoked", target, "orders", false));
        runtime.profiles().put(id, Profiles.JSON.createObjectNode().put("approvalModeLifetime", "until_revoked"));
        modes.set(principal, session, "assisted", "schema", "until_revoked", target, "orders", false);
        String other = UUID.randomUUID().toString();
        runtime.registerMcpSession(other, principal, System.currentTimeMillis() + 600_000);
        int before = prompts.get();
        JsonNode read = runtime.agentBlockingCall(principal, other, "dba_execute", sql("SELECT ID FROM PUBLIC.U"), null);
        assertEquals("allowed_by_mode", read.path("approval").path("decision").asText(), "a saved mode applies to a new session: " + read.toPrettyString());
        assertEquals(before, prompts.get());
        // Turning the setting off stops saved modes from applying (and editing the connection removes them).
        runtime.profiles().put(id, Profiles.JSON.createObjectNode().put("approvalModeLifetime", "mcp_session"));
        decisions.add("approve_once");
        assertEquals("approved", runtime.agentBlockingCall(principal, other, "dba_execute", sql("SELECT ID FROM PUBLIC.U"), null).path("approval").path("decision").asText());
    }

    @Test void fullAccessOnProdNeedsConfirmation() throws Exception {
        String id = runtime.profiles().list().get(0).path("id").asText();
        runtime.profiles().put(id, Profiles.JSON.createObjectNode().put("environment", "PROD"));
        ObjectNode target = Profiles.JSON.createObjectNode().put("connectionId", id).put("database", database).put("schema", "PUBLIC");
        var modes = new ApprovalModes(runtime.reusableApprovals(), runtime.profiles());
        assertTrue(modes.confirmation("full", "schema", target, "orders").contains("PROD"));
        assertEquals("", modes.confirmation("assisted", "schema", target, "orders"), "Assisted only reads");
        var refused = assertThrows(IllegalArgumentException.class, () -> modes.set(principal, session, "full", "schema", "mcp_session", target, "orders", false));
        assertTrue(refused.getMessage().contains("PROD"));
        assertEquals(true, modes.set(principal, session, "full", "schema", "mcp_session", target, "orders", true).path("prodConfirmed").asBoolean());
    }

    @Test void noAgentToolCanSetAnApprovalMode() {
        for (String tool : List.of("dba_execute", "dba_list_connections", "get_workspace_context"))
            for (String field : List.of("mode", "approvalMode", "choice")) {
                ObjectNode args = sql("SELECT 1").put(field, "mode:full:session:session");
                try { decisions.add("reject"); runtime.agentBlockingCall(principal, session, tool, args, null); } catch (RuntimeException rejected) { /* unknown field */ }
            }
        assertNull(modeGrant(), "agents can never change the approval mode");
    }

    void addCopyConnection() throws Exception {
        String repo = runtime.repositories().list().get(0).path("id").asText();
        runtime.profiles().put(null, new DbaTest().input().put("templateId", "h2").put("name", "orders-copy").put("url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1")
                .put("readOnly", false).put("repositoryId", repo).put("environment", "DEV"));
    }

    @Test void changingTheModeAlsoApprovesTheSessionsWaitingRequests() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<JsonNode> first = pool.submit(() -> call("dba_execute", sql("SELECT 1 AS A")));
            for (int i = 0; i < 200 && held == null; i++) Thread.sleep(25);
            assertNotNull(held, "the first request is on screen, unanswered");
            var onScreen = held;
            Future<JsonNode> second = pool.submit(() -> call("dba_execute", sql("INSERT INTO PUBLIC.NOWHERE VALUES (2)")));
            Thread.sleep(300); // queued behind the first prompt
            assertFalse(second.isDone());
            onScreen.accept(new ApprovalBroker.Decision("mode", true, Profiles.JSON.createObjectNode().put("choice", "mode:full:connection:session")));
            for (Future<JsonNode> f : List.of(first, second)) {
                JsonNode r = f.get(60, TimeUnit.SECONDS);
                assertEquals("allowed_by_mode", r.path("approval").path("decision").asText(), r.toPrettyString());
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
