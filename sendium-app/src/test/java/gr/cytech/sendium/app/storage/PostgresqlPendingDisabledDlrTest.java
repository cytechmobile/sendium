package gr.cytech.sendium.app.storage;

import io.quarkus.test.QuarkusExtensionTest;
import org.junit.jupiter.api.extension.RegisterExtension;

class PostgresqlPendingDisabledDlrTest extends PostgresqlPendingDlrModesTest {
    @RegisterExtension
    static final QuarkusExtensionTest APP = application("disabled");
}
