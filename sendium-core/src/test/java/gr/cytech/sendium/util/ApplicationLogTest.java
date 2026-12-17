package gr.cytech.sendium.util;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.NOPLoggingEventBuilder;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static gr.cytech.sendium.util.ApplicationLog.field;
import static org.assertj.core.api.Assertions.assertThat;

class ApplicationLogTest {
    @Test
    void rendersFieldsInOrderAndSanitizesTheirValues() {
        String text = ApplicationLog.format("linkProviderMessage", ApplicationLog.Status.SUCCESS,
                field("providerMessageId", "smsc|id\r\nnext"),
                field("gatewayMsgId", 42),
                field("detail", null));

        assertThat(text).isEqualTo("linkProviderMessage|success|providerMessageId:smsc_id__next|gatewayMsgId:42|detail:-");
    }

    @Test
    void rendersEventsWithoutFields() {
        assertThat(ApplicationLog.format("reloadCredentials", ApplicationLog.Status.SUCCESS))
                .isEqualTo("reloadCredentials|success");
    }

    @Test
    void emitsFormattedTextWithTheCallersLoggerLevelAndCause() {
        String category = ApplicationLogTest.class.getName();
        var records = new ArrayList<LogRecord>();
        Logger logger = Logger.getLogger(category);
        Level previousLevel = logger.getLevel();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        var cause = new IllegalStateException("example cause");

        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            ApplicationLog.write(LoggerFactory.getLogger(category).atWarn().setCause(cause),
                    "deliverToClient", MessageTrace.Status.RETRY, field("reason", "temporarilyUnavailable"));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }

        assertThat(records).singleElement().satisfies(record -> {
            assertThat(record.getMessage()).isEqualTo("deliverToClient|retry|reason:temporarilyUnavailable");
            assertThat(record.getLoggerName()).isEqualTo(category);
            assertThat(record.getLevel().intValue()).isEqualTo(Level.WARNING.intValue());
            assertThat(record.getThrown()).isSameAs(cause);
        });
    }

    @Test
    void doesNotRenderFieldValuesWhenLoggingIsDisabled() {
        AtomicBoolean rendered = new AtomicBoolean();
        Object value = new Object() {
            @Override
            public String toString() {
                rendered.set(true);
                return "example";
            }
        };

        ApplicationLog.write(NOPLoggingEventBuilder.singleton(), "reloadCredentials", ApplicationLog.Status.SUCCESS,
                field("detail", value));

        assertThat(rendered.get()).isFalse();
    }
}
