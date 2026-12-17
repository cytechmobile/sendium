package gr.cytech.sendium.util;

import org.slf4j.spi.LoggingEventBuilder;

/** Formats application events from explicitly selected, safe-to-log fields. */
public final class ApplicationLog {
    private ApplicationLog() {
    }

    /**
     * Uses the caller's logger, level and optional cause. Text is rendered only
     * if the logging backend consumes the message.
     */
    public static void write(LoggingEventBuilder event, String operation, Outcome status, Field... fields) {
        event.log(() -> format(operation, status, fields));
    }

    /** Renders an event as text, for example when constructing an exception message. */
    public static String format(String operation, Outcome status, Field... fields) {
        StringBuilder text = new StringBuilder(operation).append('|').append(status.token());
        for (Field field : fields) {
            appendField(text, field.name(), field.value());
        }
        return text.toString();
    }

    static void appendField(StringBuilder text, String name, Object value) {
        if (!text.isEmpty()) {
            text.append('|');
        }
        text.append(name).append(':').append(sanitizeValue(value == null ? null : value.toString()));
    }

    /** Use a stable field name and a value that is safe to disclose. */
    public static Field field(String name, Object value) {
        return new Field(name, value);
    }

    static String sanitizeValue(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replace('\r', '_')
                .replace('|', '_')
                .replace('\n', '_')
                .replace('\t', '_')
                .replace(' ', '_');
    }

    public record Field(String name, Object value) {
    }

    /** The result of an operation, independent of the SLF4J logging level. */
    public interface Outcome {
        String token();
    }

    public enum Status implements Outcome {
        SUCCESS("success"),
        ERROR("error");

        private final String token;

        Status(String token) {
            this.token = token;
        }

        @Override
        public String token() {
            return token;
        }
    }
}
