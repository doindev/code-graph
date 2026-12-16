package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Content hashes and bounded argument parsing shared by approvals, permissions and native operations. */
final class Hashes {
    private Hashes() {}

    static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Order-independent text form of JSON, for hashing plans and results. */
    static String stable(JsonNode node) {
        if (node.isArray()) { List<String> values = new ArrayList<>(); node.forEach(v -> values.add(stable(v))); Collections.sort(values); return values.toString(); }
        if (node.isObject()) { TreeMap<String, String> values = new TreeMap<>(); node.fields().forEachRemaining(e -> values.put(e.getKey(), stable(e.getValue()))); return values.toString(); }
        return node.toString();
    }

    /** Identifies one saved version of a connection profile: approvals and grants bound to it lapse when it changes. */
    static String revision(JsonNode profile) { return hash(profile.toString()); }

    static int number(JsonNode n, String key, int fallback, int min, int max) {
        if (!n.has(key)) return fallback;
        if (!n.path(key).canConvertToInt() || !n.path(key).isIntegralNumber()) throw new IllegalArgumentException(key + " must be an integer");
        int value = n.path(key).asInt();
        if (value < min || value > max) throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        return value;
    }
}
