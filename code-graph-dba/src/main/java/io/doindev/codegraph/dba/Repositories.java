package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Application repositories/directories that database connections belong to. Persisted in
 * {@code repositories.json}; ids use the same scheme as code-graph project ids so a repository and an
 * onboarded project with the same root line up.
 */
public final class Repositories {
    public static final int MAX = 256;
    private final Path file;
    private ObjectNode state;
    private String warning = "";

    Repositories(Path directory) throws IOException {
        file = directory.resolve("repositories.json");
        ObjectNode loaded = null;
        if (Files.exists(file)) try {
            if (Files.size(file) > (1 << 20)) throw new IOException("repositories.json exceeds 1 MiB");
            JsonNode saved = Profiles.JSON.readTree(file.toFile());
            if (saved instanceof ObjectNode o && o.path("version").asInt() == 1 && o.path("repositories").isArray()) loaded = o;
            else throw new IOException("Unsupported repositories.json version");
        } catch (IOException e) {
            warning = "Saved repositories could not be read (" + e.getMessage() + "); a fresh list is in use and the old file was kept as repositories.json.invalid.";
            try { Files.copy(file, file.resolveSibling("repositories.json.invalid"), StandardCopyOption.REPLACE_EXISTING); } catch (IOException ignored) {}
        }
        if (loaded == null) { loaded = Profiles.JSON.createObjectNode().put("version", 1); loaded.putArray("repositories"); }
        state = loaded;
    }

    public static String id(String normalizedRoot) { return UUID.nameUUIDFromBytes(normalizedRoot.getBytes(StandardCharsets.UTF_8)).toString(); }

    /** The real directory, moved up to the enclosing git work-tree root when there is one. */
    public static Path normalize(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Choose a repository or directory");
        if (raw.length() > 4096) throw new IllegalArgumentException("Path is too long");
        Path path = Path.of(raw.strip());
        if (!path.isAbsolute()) throw new IllegalArgumentException("Use an absolute directory path");
        if (!Files.isDirectory(path)) throw new IllegalArgumentException("Directory does not exist: " + path);
        Path real = path.toRealPath();
        return gitRoot(real).orElse(real);
    }

    static Optional<Path> gitRoot(Path directory) {
        for (Path p = directory; p != null; p = p.getParent()) if (Files.exists(p.resolve(".git"))) return Optional.of(p);
        return Optional.empty();
    }

    synchronized String warning() { return warning; }

    public synchronized ArrayNode list() {
        ArrayNode out = Profiles.JSON.createArrayNode();
        state.path("repositories").forEach(r -> out.add(r.deepCopy()));
        return out;
    }

    public synchronized Optional<ObjectNode> get(String id) {
        for (JsonNode r : state.path("repositories")) if (r.path("id").asText().equals(id)) return Optional.of((ObjectNode) r.deepCopy());
        return Optional.empty();
    }

    /** By id, exact name (case-insensitive) or path. */
    public synchronized Optional<ObjectNode> find(String reference) {
        if (reference == null || reference.isBlank()) return Optional.empty();
        String ref = reference.strip();
        for (JsonNode r : state.path("repositories")) if (r.path("id").asText().equals(ref)) return Optional.of((ObjectNode) r.deepCopy());
        for (JsonNode r : state.path("repositories")) if (Profiles.nameKey(r.path("name").asText()).equals(Profiles.nameKey(ref))) return Optional.of((ObjectNode) r.deepCopy());
        return containing(ref);
    }

    /** The repository whose path is the longest prefix of {@code path}. */
    public synchronized Optional<ObjectNode> containing(String path) {
        if (path == null || path.isBlank()) return Optional.empty();
        Path target;
        try { target = Path.of(path.strip()).toAbsolutePath().normalize(); } catch (InvalidPathException e) { return Optional.empty(); }
        ObjectNode best = null; int bestDepth = -1;
        for (JsonNode r : state.path("repositories")) {
            String root = r.path("path").asText("");
            if (root.isBlank()) continue;
            Path rootPath;
            try { rootPath = Path.of(root).toAbsolutePath().normalize(); } catch (InvalidPathException e) { continue; }
            if (startsWith(target, rootPath) && rootPath.getNameCount() > bestDepth) { best = (ObjectNode) r; bestDepth = rootPath.getNameCount(); }
        }
        return Optional.ofNullable(best == null ? null : best.deepCopy());
    }

    private static boolean startsWith(Path target, Path root) {
        boolean windows = java.io.File.separatorChar == '\\';
        if (!windows) return target.startsWith(root);
        return (target.toString().toLowerCase(Locale.ROOT) + "\\").startsWith(root.toString().toLowerCase(Locale.ROOT).replaceAll("\\\\$", "") + "\\");
    }

    public synchronized ObjectNode add(JsonNode request) throws IOException {
        Path root = normalize(request.path("path").asText(""));
        String id = id(root.toString());
        String name = request.path("name").asText("").strip();
        if (name.isEmpty()) name = root.getFileName() == null ? root.toString() : root.getFileName().toString();
        name = validName(name);
        for (JsonNode r : state.path("repositories")) {
            if (r.path("id").asText().equals(id) || sameRoot(r.path("path").asText(""), root))
                throw new IllegalArgumentException("This repository is already registered as '" + r.path("name").asText() + "'");
            if (Profiles.nameKey(r.path("name").asText()).equals(Profiles.nameKey(name)))
                throw new IllegalArgumentException("Repository names must be unique");
        }
        if (state.path("repositories").size() >= MAX) throw new IllegalArgumentException("Maximum " + MAX + " repositories");
        ObjectNode repo = Profiles.JSON.createObjectNode().put("id", id).put("name", name).put("path", root.toString()).put("createdAt", System.currentTimeMillis());
        ObjectNode next = state.deepCopy();
        ((ArrayNode) next.path("repositories")).add(repo);
        save(next);
        return repo.deepCopy();
    }

    /** Rename, or set the path of a migrated repository whose root was unknown. */
    public synchronized ObjectNode update(String id, JsonNode request) throws IOException {
        ObjectNode next = state.deepCopy();
        ObjectNode target = null;
        for (JsonNode r : next.path("repositories")) if (r.path("id").asText().equals(id)) target = (ObjectNode) r;
        if (target == null) throw new IllegalArgumentException("Unknown repository");
        if (request.has("name")) {
            String name = validName(request.path("name").asText(""));
            for (JsonNode r : next.path("repositories")) if (r != target && Profiles.nameKey(r.path("name").asText()).equals(Profiles.nameKey(name))) throw new IllegalArgumentException("Repository names must be unique");
            target.put("name", name);
        }
        if (request.has("path")) {
            Path root = normalize(request.path("path").asText(""));
            for (JsonNode r : next.path("repositories")) if (r != target && sameRoot(r.path("path").asText(""), root)) throw new IllegalArgumentException("That directory is already registered as '" + r.path("name").asText() + "'");
            target.put("path", root.toString());
        }
        save(next);
        return target.deepCopy();
    }

    public synchronized void remove(String id) throws IOException {
        ObjectNode next = state.deepCopy();
        ArrayNode list = (ArrayNode) next.path("repositories");
        for (int i = list.size() - 1; i >= 0; i--) if (list.get(i).path("id").asText().equals(id)) { list.remove(i); save(next); return; }
        throw new IllegalArgumentException("Unknown repository");
    }

    /** Migration helper: registers a repository under a known id even when its root is not available. */
    synchronized ObjectNode ensure(String id, String name, String path) throws IOException {
        Optional<ObjectNode> existing = get(id);
        if (existing.isPresent()) return existing.get();
        String unique = validName(name == null || name.isBlank() ? "Repository " + id.substring(0, 8) : name);
        Set<String> names = new HashSet<>();
        state.path("repositories").forEach(r -> names.add(Profiles.nameKey(r.path("name").asText())));
        for (int n = 2; names.contains(Profiles.nameKey(unique)); n++) unique = name + " (" + n + ")";
        ObjectNode repo = Profiles.JSON.createObjectNode().put("id", id).put("name", unique).put("path", path == null ? "" : path).put("createdAt", System.currentTimeMillis());
        ObjectNode next = state.deepCopy();
        ((ArrayNode) next.path("repositories")).add(repo);
        save(next);
        return repo.deepCopy();
    }

    private static boolean sameRoot(String saved, Path root) {
        if (saved.isBlank()) return false;
        try { return Path.of(saved).toAbsolutePath().normalize().equals(root.toAbsolutePath().normalize()); } catch (InvalidPathException e) { return false; }
    }

    static String validName(String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty() || name.length() > 120 || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Repository name must be 1-120 printable characters");
        return name;
    }

    private void save(ObjectNode next) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".repositories-", ".json");
        try {
            Profiles.protect(temporary);
            Files.write(temporary, Profiles.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(next));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            state = next;
            warning = "";
        } finally { Files.deleteIfExists(temporary); }
    }
}
