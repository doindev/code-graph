package io.doindev.codegraph.mcp.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Installs, checks and removes the bundled code-graph agent skill for Claude Code, GitHub Copilot,
 * Codex and Windsurf. Each installed copy carries a manifest of file hashes, so an unmodified copy
 * can be updated safely and a copy the user edited is never overwritten without a backup.
 */
final class SkillDistribution {
    static final String MANIFEST = ".code-graph-skill.json";
    static final String RESOURCE = "/codegraph/skills/";
    static final List<String> FILES = List.of("SKILL.md", "references/code-navigation.md", "references/databases.md");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** LEGACY: written by an older installer without a manifest, so edits cannot be told apart; updated only on request, with a backup. */
    enum State { MISSING, CURRENT, OUTDATED, MODIFIED, LEGACY }
    record Status(String client, String label, Path destination, State state) {}

    final Properties clients = new Properties();
    final Map<String, byte[]> bundled = new LinkedHashMap<>();
    final String version;
    final Path home, backups;
    final Map<String, String> environment;

    SkillDistribution(Path home, Path backups, Map<String, String> environment) throws IOException {
        this.home = home; this.backups = backups; this.environment = environment;
        try (InputStream in = resource("clients.properties")) { clients.load(new InputStreamReader(in, StandardCharsets.UTF_8)); }
        for (String file : FILES) try (InputStream in = resource("code-graph/" + file)) { bundled.put(file, in.readAllBytes()); }
        version = hash(String.join("\n", bundled.keySet().stream().map(f -> f + ":" + hash(bundled.get(f))).toList()).getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }
    static SkillDistribution forCurrentUser() throws IOException {
        Path home = Path.of(System.getProperty("user.home"));
        String cg = System.getenv("CODE_GRAPH_HOME");
        Path data = cg != null && !cg.isBlank() ? Path.of(cg) : home.resolve(".code-graph");
        return new SkillDistribution(home, data.resolve("skill-backups"), System.getenv());
    }
    private static InputStream resource(String name) throws IOException {
        InputStream in = SkillDistribution.class.getResourceAsStream(RESOURCE + name);
        if (in == null) throw new FileNotFoundException("Bundled skill resource missing: " + name);
        return in;
    }

    List<String> clientIds() { return List.of(clients.getProperty("clients").split(",")); }
    List<String> select(String value) {
        if (value == null || value.isBlank() || value.equalsIgnoreCase("all")) return clientIds();
        List<String> out = new ArrayList<>();
        for (String c : value.toLowerCase(Locale.ROOT).split(",")) {
            String id = c.strip();
            if (!clientIds().contains(id)) throw new IllegalArgumentException("Unknown client '" + id + "'. Use all or " + String.join(",", clientIds()));
            if (!out.contains(id)) out.add(id);
        }
        return out;
    }

    /** User scope honours the client's home override (CLAUDE_CONFIG_DIR, COPILOT_HOME); project scope uses the repository folder. */
    Path destination(String client, Path project) {
        if (project != null) return project.toAbsolutePath().normalize().resolve(clients.getProperty(client + ".project")).resolve("skills/code-graph");
        String override = environment.get(clients.getProperty(client + ".homeEnv", ""));
        Path base = override != null && !override.isBlank() ? Path.of(override) : home.resolve(clients.getProperty(client + ".global"));
        return base.toAbsolutePath().normalize().resolve("skills/code-graph");
    }

    Status status(String client, Path project) throws IOException {
        Path target = destination(client, project);
        return new Status(client, clients.getProperty(client + ".label", client), target, state(target));
    }
    State state(Path target) throws IOException {
        if (!Files.isRegularFile(target.resolve("SKILL.md"))) return State.MISSING;
        Map<String, String> recorded = recorded(target);
        if (recorded == null) return matchesBundle(target) ? State.CURRENT : State.LEGACY;
        for (var e : recorded.entrySet()) {
            Path file = target.resolve(e.getKey());
            if (!Files.isRegularFile(file) || !hash(Files.readAllBytes(file)).equals(e.getValue())) return State.MODIFIED;
        }
        return matchesBundle(target) ? State.CURRENT : State.OUTDATED;
    }
    private boolean matchesBundle(Path target) throws IOException {
        for (var e : bundled.entrySet()) {
            Path file = target.resolve(e.getKey());
            if (!Files.isRegularFile(file) || !Arrays.equals(Files.readAllBytes(file), e.getValue())) return false;
        }
        return true;
    }
    private static Map<String, String> recorded(Path target) {
        try {
            JsonNode m = JSON.readTree(target.resolve(MANIFEST).toFile());
            Map<String, String> out = new LinkedHashMap<>();
            m.path("files").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
            for (String key : out.keySet()) if (key.contains("..") || Path.of(key).isAbsolute()) return null;
            return out.isEmpty() ? null : out;
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** Installs or updates. A modified copy is replaced only with {@code force}, after a backup outside the skills folder. */
    String install(String client, Path project, boolean force) throws IOException {
        Path target = destination(client, project);
        State state = state(target);
        if (state == State.CURRENT) return "current";
        if (state == State.MODIFIED && !force) return "modified (kept; rerun with --force to replace it, a backup is made first)";
        Path backup = state == State.MODIFIED || state == State.LEGACY ? backup(client, target) : null;
        Path parent = Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(parent, ".code-graph-skill-");
        try {
            for (var e : bundled.entrySet()) { Path file = staging.resolve(e.getKey()); Files.createDirectories(file.getParent()); Files.write(file, e.getValue()); }
            ObjectNode manifest = JSON.createObjectNode().put("name", "code-graph").put("version", version).put("installedAt", Instant.now().toString());
            ObjectNode files = manifest.putObject("files");
            for (var e : bundled.entrySet()) files.put(e.getKey(), hash(e.getValue()));
            Files.writeString(staging.resolve(MANIFEST), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest));
            if (Files.exists(target)) deleteTree(target);
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } finally { if (Files.exists(staging)) deleteTree(staging); }
        return (state == State.MISSING ? "installed" : "updated") + (backup == null ? "" : " (previous copy saved to " + backup + ")");
    }

    String uninstall(String client, Path project, boolean force) throws IOException {
        Path target = destination(client, project);
        State state = state(target);
        if (state == State.MISSING) return "not installed";
        if (state == State.MODIFIED && !force) return "modified (kept; rerun with --force to remove it, a backup is made first)";
        Path backup = state == State.MODIFIED || state == State.LEGACY ? backup(client, target) : null;
        deleteTree(target);
        return "removed" + (backup == null ? "" : " (saved to " + backup + ")");
    }

    /** Server start: refresh copies the user has not edited. Never touches modified or missing copies. */
    List<String> autoUpdate() {
        List<String> updated = new ArrayList<>();
        for (String client : clientIds()) {
            try { if (state(destination(client, null)) == State.OUTDATED) { install(client, null, false); updated.add(client); } }
            catch (IOException | RuntimeException ignored) {}
        }
        return updated;
    }

    private Path backup(String client, Path target) throws IOException {
        Path to = backups.resolve(client + "-" + Instant.now().toString().replace(':', '-'));
        Files.createDirectories(to);
        try (var walk = Files.walk(target)) {
            for (Path p : walk.toList()) {
                Path dest = to.resolve(target.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(dest); else Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return to;
    }
    private static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) { for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }
    static String hash(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** The /dba Settings panel: same operations as the CLI, as JSON. */
    static io.doindev.codegraph.dba.SkillSource dbaSource() {
        return new io.doindev.codegraph.dba.SkillSource() {
            @Override public JsonNode status(Path project) throws IOException {
                SkillDistribution d = forCurrentUser();
                var rows = JSON.createArrayNode();
                for (String client : d.clientIds()) {
                    Status s = d.status(client, project);
                    rows.addObject().put("client", client).put("label", s.label()).put("destination", s.destination().toString()).put("state", s.state().name().toLowerCase(Locale.ROOT));
                }
                ObjectNode out = JSON.createObjectNode().put("version", d.version).put("scope", project == null ? "user" : "project");
                out.set("clients", rows); return out;
            }
            @Override public JsonNode apply(String action, String clientList, Path project, boolean force) throws IOException {
                SkillDistribution d = forCurrentUser();
                var rows = JSON.createArrayNode();
                for (String client : d.select(clientList))
                    rows.addObject().put("client", client).put("result", action.equals("install") ? d.install(client, project, force) : d.uninstall(client, project, force));
                ObjectNode out = status(project).deepCopy(); out.set("results", rows); return out;
            }
        };
    }

    /** {@code cgraph skills status|install|uninstall [--clients all|claude,copilot,codex] [--project DIR] [--force]} */
    static int command(List<String> args, PrintStream out) throws IOException {
        String action = args.isEmpty() ? "status" : args.get(0);
        String clientsArg = null; Path project = null; boolean force = false;
        for (int i = 1; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--clients" -> clientsArg = value(args, ++i);
                case "--project" -> project = Path.of(value(args, ++i));
                case "--force" -> force = true;
                default -> throw new IllegalArgumentException("Unknown option: " + args.get(i));
            }
        }
        if (project != null && !Files.isDirectory(project)) throw new IllegalArgumentException("Project directory not found: " + project);
        SkillDistribution d = forCurrentUser();
        for (String client : d.select(clientsArg)) {
            Status s = d.status(client, project);
            String result = switch (action) {
                case "status" -> s.state().name().toLowerCase(Locale.ROOT);
                case "install", "update" -> d.install(client, project, force);
                case "uninstall", "remove" -> d.uninstall(client, project, force);
                default -> throw new IllegalArgumentException("Use: cgraph skills status|install|uninstall");
            };
            out.printf("%-15s %-30s %s%n", s.label(), result, s.destination());
        }
        return 0;
    }
    private static String value(List<String> args, int i) {
        if (i >= args.size()) throw new IllegalArgumentException("Missing value for " + args.get(i - 1));
        return args.get(i);
    }
}
