package io.github.datallmhub.agentflow4j.squad;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import io.github.datallmhub.agentflow4j.core.Experimental;
import io.github.datallmhub.agentflow4j.core.ToolCallRecord;

/**
 * Rewrites the record an {@link ExecutorAgent} keeps of a tool call before it
 * leaves the agent: in the {@code AgentResult}, to listeners, in the events of
 * a stream. The tool still receives its real arguments and the model its real
 * result: only what is recorded changes.
 *
 * <pre>{@code
 * ExecutorAgent.builder()
 *         .toolCallRedactor(ToolCallRedactor.maskingArguments("password", "token", "iban")
 *                 .and(ToolCallRedactor.truncatingResult(500)))
 * }</pre>
 */
@Experimental
@FunctionalInterface
public interface ToolCallRedactor {

    /** What replaces a masked value. */
    String MASK = "***";

    ToolCallRecord redact(ToolCallRecord record);

    /** Keeps the record as it is. */
    ToolCallRedactor NONE = record -> record;

    /**
     * Masks the value of every argument whose name contains one of
     * {@code names}, whatever the case, at any depth of nested objects and
     * lists.
     */
    static ToolCallRedactor maskingArguments(String... names) {
        List<String> needles = new ArrayList<>();
        for (String name : Objects.requireNonNull(names, "names")) {
            needles.add(Objects.requireNonNull(name, "name").toLowerCase(Locale.ROOT));
        }
        return record -> new ToolCallRecord(record.sequence(), record.name(),
                maskMap(record.arguments(), needles), record.result(), record.error(), record.durationMs());
    }

    /** Cuts the result and the error after {@code maxChars} characters. */
    static ToolCallRedactor truncatingResult(int maxChars) {
        if (maxChars < 0) {
            throw new IllegalArgumentException("maxChars must be >= 0");
        }
        return record -> new ToolCallRecord(record.sequence(), record.name(), record.arguments(),
                cut(record.result(), maxChars), cut(record.error(), maxChars), record.durationMs());
    }

    /** Applies this redactor, then {@code next}. */
    default ToolCallRedactor and(ToolCallRedactor next) {
        Objects.requireNonNull(next, "next");
        return record -> next.redact(redact(record));
    }

    private static String cut(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "… (" + (text.length() - maxChars) + " more characters)";
    }

    private static Map<String, Object> maskMap(Map<?, ?> source, List<String> needles) {
        Map<String, Object> masked = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = String.valueOf(entry.getKey());
            masked.put(key, matches(key, needles) ? MASK : maskValue(entry.getValue(), needles));
        }
        return masked;
    }

    private static Object maskValue(Object value, List<String> needles) {
        if (value instanceof Map<?, ?> nested) {
            return maskMap(nested, needles);
        }
        if (value instanceof List<?> items) {
            List<Object> masked = new ArrayList<>(items.size());
            for (Object item : items) {
                masked.add(maskValue(item, needles));
            }
            return masked;
        }
        return value;
    }

    private static boolean matches(String key, List<String> needles) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String needle : needles) {
            if (lower.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
