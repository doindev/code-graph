package io.doindev.codegraph.mcp.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/** Removes secrets from logged arguments and messages before anything is queued for disk. */
public final class ActivityRedactor {
    private static final Pattern SECRET_KEY = Pattern.compile("(?i).*(password|passphrase|secret|token|apikey|api_key|credential|privatekey|authorization).*");
    private static final int MAX_TEXT = 8 << 10;
    private ActivityRedactor() {}

    public static JsonNode arguments(JsonNode args) {
        if (args == null) return null;
        JsonNode copy = args.deepCopy();
        scrub(copy, 0);
        return copy;
    }

    private static void scrub(JsonNode node, int depth) {
        if (depth > 16) return;
        if (node instanceof ObjectNode object) {
            for (Iterator<Map.Entry<String, JsonNode>> it = object.fields(); it.hasNext(); ) {
                var entry = it.next();
                if (SECRET_KEY.matcher(entry.getKey()).matches() || entry.getKey().equals("secretProperties")) entry.setValue(TextNode.valueOf("[redacted]"));
                // Bind values for ? markers may be passwords or personal data: keep only how many there were.
                else if (entry.getKey().equals("parameters") && entry.getValue() instanceof ArrayNode values) {
                    ArrayNode masked = values.arrayNode();
                    for (int i = 0; i < values.size(); i++) masked.add("[redacted]");
                    entry.setValue(masked);
                }
                else if (entry.getValue().isTextual()) entry.setValue(TextNode.valueOf(text(entry.getValue().asText())));
                else scrub(entry.getValue(), depth + 1);
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                if (array.get(i).isTextual()) array.set(i, TextNode.valueOf(text(array.get(i).asText())));
                else scrub(array.get(i), depth + 1);
            }
        }
    }

    /** Redacts URL user-info, key=value secrets and SQL password clauses, then truncates. */
    public static String text(String value) {
        if (value == null) return null;
        String out = value
                .replaceAll("(?i)([a-z][a-z0-9+.:-]*://)[^\\s/@'\"]+@", "$1[redacted]@")
                .replaceAll("(?i)((?:password|passwd|pwd|passphrase|secret|token|api[-_]?key)\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;&]+)", "$1[redacted]")
                .replaceAll("(?im)((?:proxy-)?authorization\\s*[:=])[^\\r\\n]*", "$1 [redacted]")
                // CREATE/ALTER USER|ROLE ... [ENCRYPTED] PASSWORD 'x' (PostgreSQL, H2, Db2, ...)
                .replaceAll("(?i)(\\bPASSWORD\\s+)(?:'(?:[^']|'')*'|\"(?:[^\"]|\"\")*\")", "$1'[redacted]'")
                // IDENTIFIED [WITH plugin] BY|AS [PASSWORD|VALUES] x (MySQL, MariaDB, Oracle; Oracle allows it unquoted)
                .replaceAll("(?i)(\\bIDENTIFIED\\s+(?:WITH\\s+\\S+\\s+)?(?:BY|AS)(?:\\s+PASSWORD|\\s+VALUES)?\\s+)(?:'(?:[^']|'')*'|\"(?:[^\"]|\"\")*\"|[^\\s;,)]+)", "$1'[redacted]'")
                .replaceAll("(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----", "[redacted private key]");
        return out.length() > MAX_TEXT ? out.substring(0, MAX_TEXT) + "…[truncated]" : out;
    }
}
