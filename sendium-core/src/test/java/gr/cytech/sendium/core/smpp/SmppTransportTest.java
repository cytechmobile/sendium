package gr.cytech.sendium.core.smpp;

import io.vertx.core.transport.Transport;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmppTransportTest {
    @Test
    void autoPrefersIoUringThenEpollThenNio() {
        var expected = Transport.EPOLL != null && Transport.EPOLL.available() ? Transport.EPOLL : Transport.NIO;
        if (Transport.IO_URING != null && Transport.IO_URING.available()) {
            expected = Transport.IO_URING;
        }
        assertThat(SmppTransport.select("auto")).isSameAs(expected);
    }

    @Test
    void explicitModesRequireTheRequestedTransport() {
        assertThat(SmppTransport.select("nio")).isSameAs(Transport.NIO);
        assertNativeSelection("epoll", Transport.EPOLL);
        assertNativeSelection("io_uring", Transport.IO_URING);
    }

    private void assertNativeSelection(String name, Transport transport) {
        if (transport != null && transport.available()) {
            assertThat(SmppTransport.select(name)).isSameAs(transport);
        } else {
            assertThatThrownBy(() -> SmppTransport.select(name))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("unavailable|transport:" + name);
        }
    }

    @Test
    void rejectsUnknownTransport() {
        assertThatThrownBy(() -> SmppTransport.select("other"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknownTransport");
    }
}
