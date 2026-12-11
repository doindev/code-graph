package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;

/**
 * Process-wide SQL size limit shared by the static SQL validators. The value is owned by
 * {@link RuntimeSettings} (persisted in {@code runtime-settings.json}) and editable in DBA Settings.
 */
public final class DbaLimits {
    public static final int DEFAULT_MAX_SQL_BYTES = 256 << 10, MIN_MAX_SQL_BYTES = 16 << 10, MAX_MAX_SQL_BYTES = 4 << 20;
    private static volatile int maxSqlBytes = DEFAULT_MAX_SQL_BYTES;
    private DbaLimits() {}

    public static int maxSqlBytes() { return maxSqlBytes; }

    static void maxSqlBytes(int value) { maxSqlBytes = validateMaxSqlBytes(value); }

    static int validateMaxSqlBytes(long value) {
        if (value < MIN_MAX_SQL_BYTES || value > MAX_MAX_SQL_BYTES)
            throw new IllegalArgumentException("Max SQL size must be from " + MIN_MAX_SQL_BYTES + " to " + MAX_MAX_SQL_BYTES + " bytes");
        return (int) value;
    }

    /** Validates presence and size; the message names the setting so agents and users know what to change. */
    public static String sql(String sql) {
        if (sql == null || sql.isBlank()) throw new IllegalArgumentException("SQL is required");
        int limit = maxSqlBytes;
        // UTF-8 never encodes a char in fewer than one byte, so a short string cannot exceed the limit.
        if (sql.length() > limit || sql.getBytes(StandardCharsets.UTF_8).length > limit) {
            long size = sql.getBytes(StandardCharsets.UTF_8).length;
            throw new IllegalArgumentException("SQL is " + size + " bytes; the limit is " + limit
                    + " bytes (DBA → Settings → Limits → Max SQL size). Split the script or ask the user to raise the limit.");
        }
        return sql;
    }

    static String sql(JsonNode input, String key) { return sql(input.path(key).isTextual() ? input.path(key).asText() : null); }
}
