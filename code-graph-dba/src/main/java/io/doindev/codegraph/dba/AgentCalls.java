package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.*;

/**
 * Blocking request/response execution for agents. One tool call submits the request (approval prompt
 * included), waits for the user's decision and the database, returns the result and releases every
 * server-side resource. Agents never poll, release jobs or hold job ids. Concurrent calls each wait on
 * their own request.
 */
final class AgentCalls {
    /** Progress callback (MCP progress notifications keep long approval waits alive in clients). */
    interface Progress { void report(String message, long elapsedMs); Progress NONE = (m, e) -> {}; }

    static final Set<String> APPROVAL_TERMINAL = Set.of("rejected", "expired", "cancelled", "failed_to_submit", "result_expired", "complete", "failed");
    private static final long MAX_WAIT_MS = 24L * 3600_000;
    private static final long PROGRESS_EVERY_MS = 10_000;

    private final Profiles profiles;
    private final Repositories repositories;
    private final QueryJobs jobs;
    private final LongSupplier clock;
    private final Sleeper sleeper;

    interface Sleeper { void sleep(long ms) throws InterruptedException; }

    AgentCalls(Profiles profiles, Repositories repositories, QueryJobs jobs) { this(profiles, repositories, jobs, System::currentTimeMillis, Thread::sleep); }
    AgentCalls(Profiles profiles, Repositories repositories, QueryJobs jobs, LongSupplier clock, Sleeper sleeper) {
        this.profiles = profiles; this.repositories = repositories; this.jobs = jobs; this.clock = clock; this.sleeper = sleeper;
    }

    /** A resolved connection. Only ids and names; credentials never leave {@link Profiles}. */
    record Target(ObjectNode profile, ObjectNode repository) {
        String id() { return profile.path("id").asText(); }
        String name() { return profile.path("name").asText(); }
        ObjectNode view() {
            ObjectNode out = Profiles.JSON.createObjectNode().put("name", name()).put("environment", profile.path("environment").asText(""))
                    .put("engine", AgentConnectionView.engine(profile)).put("writes", AgentConnectionView.writes(profile));
            if (repository != null) out.put("repository", repository.path("name").asText());
            return out;
        }
    }

    /**
     * Resolves {@code connection} (a name, case-insensitive; or an id) within {@code repository} (id, name or
     * path) or the repository containing {@code path}. Connections must be assigned to a repository and environment.
     */
    Target resolve(JsonNode args) {
        String name = args.path("connection").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("connection is required: use a connection name from dba_list_connections");
        String repoRef = args.path("repository").asText("").strip();
        ObjectNode repo = null;
        if (!repoRef.isEmpty()) repo = repositories.find(repoRef).orElseThrow(() -> new IllegalArgumentException("Unknown repository '" + repoRef + "'. Call dba_list_connections to see registered repositories."));
        List<ObjectNode> matches = new ArrayList<>();
        for (JsonNode p : profiles.list())
            if (p.path("id").asText().equals(name) || Profiles.nameKey(p.path("name").asText()).equals(Profiles.nameKey(name))) matches.add((ObjectNode) p);
        if (repo != null) { String id = repo.path("id").asText(); matches.removeIf(p -> !p.path("repositoryId").asText("").equals(id)); }
        else if (matches.size() > 1 && !args.path("path").asText("").isBlank()) {
            var containing = repositories.containing(args.path("path").asText());
            if (containing.isPresent()) { String id = containing.get().path("id").asText(); List<ObjectNode> narrowed = matches.stream().filter(p -> p.path("repositoryId").asText("").equals(id)).toList(); if (!narrowed.isEmpty()) matches = new ArrayList<>(narrowed); }
        }
        if (matches.isEmpty()) throw new IllegalArgumentException("Unknown connection '" + name + "'" + (repo == null ? "" : " in repository '" + repo.path("name").asText() + "'") + ". Call dba_list_connections and use a listed name.");
        if (matches.size() > 1) {
            List<String> where = new ArrayList<>();
            for (ObjectNode p : matches) where.add(repositories.get(p.path("repositoryId").asText("")).map(r -> r.path("name").asText()).orElse("(unassigned)"));
            throw new IllegalArgumentException("Connection name '" + name + "' exists in several repositories (" + String.join(", ", where) + "); pass repository.");
        }
        ObjectNode profile = matches.get(0);
        ObjectNode owner = repositories.get(profile.path("repositoryId").asText("")).orElse(null);
        if (owner == null || profile.path("environment").asText("").isBlank())
            throw new IllegalArgumentException("Connection '" + profile.path("name").asText() + "' is not assigned to a repository and environment yet. Ask the user to finish it in the /dba page.");
        return new Target(profile, owner);
    }

    /**
     * Waits for an approval-backed request to finish. {@code status} returns the request view (state, jobId, job);
     * {@code cancel} cancels it when the caller gives up. Returns the final request view with the job included.
     */
    JsonNode await(Supplier<JsonNode> status, Runnable cancel, BooleanSupplier alive, Progress progress) {
        long start = clock.getAsLong(), lastProgress = start, delay = 20;
        JsonNode current = status.get();
        while (true) {
            String state = current.path("state").asText();
            if (APPROVAL_TERMINAL.contains(state)) return current;
            long now = clock.getAsLong();
            if (!alive.getAsBoolean() || now - start > MAX_WAIT_MS) {
                try { cancel.run(); } catch (RuntimeException ignored) {}
                return ((ObjectNode) current.deepCopy()).put("state", "cancelled").put("failureCode", "session_ended");
            }
            if (now - lastProgress >= PROGRESS_EVERY_MS) {
                lastProgress = now;
                progress.report(state.equals("awaiting_approval") ? "Waiting for the user's decision in the approval prompt" : "Running on the database", now - start);
            }
            try { sleeper.sleep(delay); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                try { cancel.run(); } catch (RuntimeException ignored) {}
                return ((ObjectNode) current.deepCopy()).put("state", "cancelled").put("failureCode", "interrupted");
            }
            delay = Math.min(200, delay * 2);
            current = status.get();
        }
    }

    /** Waits for a job the agent owns, then releases it. Returns the job view with its result. */
    JsonNode awaitJob(String owner, String jobId, BooleanSupplier alive, Progress progress) {
        JsonNode last = await(() -> {
            JsonNode job = jobs.status(owner, jobId);
            String state = job.path("state").asText();
            return Set.of("complete", "failed", "cancelled").contains(state) ? job : ((ObjectNode) job.deepCopy()).put("state", "running");
        }, () -> { try { jobs.cancel(jobs.require(owner, jobId)); } catch (RuntimeException ignored) {} }, alive, progress);
        release(owner, jobId);
        return last;
    }

    void release(String owner, String jobId) {
        if (jobId == null || jobId.isBlank()) return;
        for (int attempt = 0; attempt < 40; attempt++) {
            try { jobs.remove(owner, jobId); return; }
            catch (IllegalArgumentException running) {
                // finished is published just after the terminal state; give it a moment, then let the reaper clean up.
                try { sleeper.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            } catch (SecurityException | IllegalStateException gone) { return; }
        }
    }

    /** Submits through {@code start}, retrying briefly while every job slot is busy instead of failing. */
    <T> T admitted(Supplier<T> start) {
        long deadline = clock.getAsLong() + 60_000;
        long delay = 100;
        while (true) {
            try { return start.get(); }
            catch (IllegalArgumentException full) {
                String message = String.valueOf(full.getMessage());
                if (!message.contains("allowance full") && !message.contains("queue is full") || clock.getAsLong() > deadline) throw full;
                try { sleeper.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw full; }
                delay = Math.min(1000, delay * 2);
            }
        }
    }

    /** Maps a finished request view to the agent response: status, statements/results, approval, error, hint. */
    static ObjectNode response(Target target, JsonNode request, long elapsedMs) {
        ObjectNode out = Profiles.JSON.createObjectNode();
        String state = request.path("state").asText();
        JsonNode job = request.path("job");
        if (job.isMissingNode() && request.has("result")) job = Profiles.JSON.createObjectNode().put("state", state).set("result", request.path("result"));
        out.set("connection", target.view());
        ObjectNode approval = out.putObject("approval");
        String reason = request.path("authorizationReason").asText("");
        approval.put("decision", switch (state) {
            case "rejected" -> "denied";
            case "expired" -> "timeout";
            case "cancelled" -> "cancelled";
            default -> reason.isEmpty() ? "approved" : "approval_mode".equals(request.path("approvalChannel").asText()) ? "allowed_by_mode" : "allowed_by_rule";
        });
        if (!reason.isEmpty()) approval.put("rule", reason);
        // The user relaxed approvals for this session; only the user can change it (in the prompt or in /dba).
        if (request.has("approvalMode")) approval.put("mode", request.path("approvalMode").asText());
        switch (state) {
            case "rejected" -> out.put("status", "denied").put("message", "The user denied this request. Do not resubmit it; ask the user in chat what they want instead.");
            case "expired" -> {
                boolean timeout = request.path("failureCode").asText("approval_timeout").equals("approval_timeout");
                out.put("status", timeout ? "approval_timeout" : "denied").put("message", timeout
                        ? "Nobody answered the approval prompt in time. Ask the user in chat before submitting again."
                        : "Access changed while the request was waiting (session ended or agent revoked).");
            }
            case "cancelled" -> out.put("status", "cancelled").put("message", "The request was cancelled before it completed.");
            case "failed_to_submit", "result_expired" -> out.put("status", "error").put("message", request.path("error").asText("The approved request could not be started; submit it again."));
            default -> {
                String jobState = job.path("state").asText(state);
                if (jobState.equals("complete")) out.put("status", "ok");
                else if (jobState.equals("cancelled")) out.put("status", "cancelled").put("message", "The statement was cancelled.");
                else {
                    out.put("status", "error");
                    JsonNode exception = job.path("exception");
                    ObjectNode error = out.putObject("error");
                    error.put("message", exception.path("summary").asText(job.path("error").asText("The database reported an error")));
                    for (String key : List.of("code", "phase", "sqlState", "vendorCode", "guidance", "details"))
                        if (exception.has(key) && !exception.path(key).isNull() && !exception.path(key).asText().isBlank()) error.set(key, exception.path(key));
                }
            }
        }
        JsonNode result = job.path("result");
        if (result.isObject()) copyResult((ObjectNode) result, out);
        out.put("elapsedMs", elapsedMs);
        return out;
    }

    private static void copyResult(ObjectNode result, ObjectNode out) {
        if (result.has("results")) {
            ArrayNode statements = out.putArray("results");
            for (JsonNode entry : result.path("results")) {
                ObjectNode e = (ObjectNode) entry.deepCopy();
                e.remove(List.of("sourceTable", "editable", "editTarget", "keyColumns"));
                statements.add(e);
            }
            if (result.path("errors").size() > 0) out.set("statementErrors", result.path("errors").deepCopy());
            for (String key : List.of("truncated", "affectedRows", "transactionNotice", "changesMayAlreadyBeCommitted", "outputParameters", "committed", "rolledBack"))
                if (result.has(key)) out.set(key, result.path(key).deepCopy());
            out.put("statementCount", result.has("statementCount") ? result.path("statementCount").asInt() : Math.max(1, result.path("statements").size()));
        } else {
            for (var it = result.fields(); it.hasNext(); ) {
                var e = it.next();
                if (!Set.of("receipt", "id", "connectionId", "credentialRefs", "url", "username").contains(e.getKey())) out.set(e.getKey(), e.getValue().deepCopy());
            }
        }
    }

    long now() { return clock.getAsLong(); }
}
