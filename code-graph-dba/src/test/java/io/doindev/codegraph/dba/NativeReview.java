package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/**
 * Test-side review step around the production native path used by dba_native_command:
 * {@link NativeOperations#prepare}, then {@link NativeOperations#validate} and {@link NativeOperations#submit}
 * once the exact prepared command is approved. Only the bookkeeping of pending reviews lives here.
 */
final class NativeReview {
    private record Pending(String owner, JsonNode input, ObjectNode value) {}
    private static final Map<String, Pending> PENDING = Collections.synchronizedMap(new HashMap<>());
    private NativeReview() {}

    static ObjectNode prepare(NativeOperations operations, String owner, JsonNode input) {
        ObjectNode value = operations.prepare(input);
        if (!value.path("mutation").asBoolean()) return value;
        String id = UUID.randomUUID().toString();
        value.put("id", id);
        PENDING.put(id, new Pending(owner, input.deepCopy(), value.deepCopy()));
        return value;
    }

    static ObjectNode apply(NativeOperations operations, String owner, String id) {
        Pending pending = PENDING.get(id);
        if (pending == null || !pending.owner().equals(owner)) throw new SecurityException("Native review expired or belongs to another owner");
        operations.validate(pending.value(), pending.input());
        PENDING.remove(id);
        return operations.submit(owner, pending.value(), pending.input(), () -> {});
    }

    static void discard(String owner, String id) {
        Pending pending = PENDING.get(id);
        if (pending == null) return;
        if (!pending.owner().equals(owner)) throw new SecurityException("Native review belongs to another owner");
        PENDING.remove(id);
    }
}
