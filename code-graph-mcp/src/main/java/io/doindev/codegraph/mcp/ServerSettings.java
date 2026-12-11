package io.doindev.codegraph.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.Optional;

/**
 * User-level server settings persisted in {@code <home>/settings.json}, where home is
 * {@code CODE_GRAPH_HOME}, the {@code codegraph.home} system property, or {@code ~/.code-graph}.
 * Precedence everywhere is: explicit command-line flag, then this file, then the built-in default.
 */
public final class ServerSettings {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BYTES = 64 << 10;
    private final Path file;
    private ObjectNode values;

    public ServerSettings(Path file) {
        this.file = file.toAbsolutePath().normalize();
        this.values = read(this.file);
    }

    /** The shared default instance for this user. */
    public static ServerSettings load() { return new ServerSettings(home().resolve("settings.json")); }

    public static Path home() {
        String env = System.getenv("CODE_GRAPH_HOME");
        String property = System.getProperty("codegraph.home");
        String chosen = property != null && !property.isBlank() ? property : env;
        return chosen != null && !chosen.isBlank() ? Path.of(chosen) : Path.of(System.getProperty("user.home"), ".code-graph");
    }

    public Path file() { return file; }

    public synchronized Optional<String> text(String key) {
        JsonNode value = values.get(key);
        return value != null && value.isTextual() && !value.asText().isBlank() ? Optional.of(value.asText()) : Optional.empty();
    }

    public synchronized Optional<JsonNode> node(String key) {
        JsonNode value = values.get(key);
        return value == null || value.isNull() ? Optional.empty() : Optional.of(value.deepCopy());
    }

    public synchronized void putText(String key, String value) {
        ObjectNode next = values.deepCopy();
        if (value == null) next.remove(key); else next.put(key, value);
        write(next);
    }

    public synchronized void putNode(String key, JsonNode value) {
        ObjectNode next = values.deepCopy();
        if (value == null) next.remove(key); else next.set(key, value.deepCopy());
        write(next);
    }

    private void write(ObjectNode next) {
        try {
            Files.createDirectories(file.getParent());
            Path temp = Files.createTempFile(file.getParent(), ".settings-", ".tmp");
            try {
                Files.write(temp, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(next));
                try { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temp); }
            values = next;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot save settings to " + file, e);
        }
    }

    private static ObjectNode read(Path file) {
        try {
            if (!Files.isRegularFile(file)) return JSON.createObjectNode();
            if (Files.size(file) > MAX_BYTES) throw new IOException("settings file exceeds 64 KiB");
            JsonNode node = JSON.readTree(file.toFile());
            if (node instanceof ObjectNode object) return object;
            throw new IOException("settings file must contain a JSON object");
        } catch (IOException e) {
            System.err.println("code-graph: ignoring unreadable settings " + file + ": " + e.getMessage());
            return JSON.createObjectNode();
        }
    }
}
