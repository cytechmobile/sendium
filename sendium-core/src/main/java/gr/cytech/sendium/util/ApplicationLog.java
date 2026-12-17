package gr.cytech.sendium.util;

import org.slf4j.spi.LoggingEventBuilder;

public final class ApplicationLog {
    private ApplicationLog() {
    }

    public static void write(LoggingEventBuilder event, String operation, Outcome status, Field... fields) {
        event.log(() -> format(operation, status, fields));
    }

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

    /** Pass only values safe to disclose. Formatting does not redact secrets. */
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
