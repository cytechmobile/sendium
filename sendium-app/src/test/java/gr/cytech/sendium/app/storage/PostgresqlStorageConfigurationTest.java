package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.worker.ManagedDlrStorage;
import io.agroal.api.AgroalDataSource;
import io.quarkus.arc.InjectableInstance;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PostgresqlStorageConfigurationTest {
    private static final Path CORE = Path.of("../sendium-core/src/main/resources/application.properties");
    private static final Path APP = Path.of("src/main/resources/application.properties");

    @ParameterizedTest
    @CsvSource({
        "false, memory, memory, memory, memory, false",
        "false, postgresql, memory, memory, memory, false",
        "true, postgresql, memory, memory, memory, true",
        "true, file, memory, memory, memory, false",
        "true, disabled, postgresql, memory, memory, true",
        "true, memory, postgresql, postgresql, postgresql, true",
        "false, memory, postgresql, memory, memory, true",
        "false, disabled, memory, postgresql, memory, true",
        "false, file, memory, memory, postgresql, true",
        "true, unknown, memory, memory, memory, false"
    })
    void activationUsesEitherSubsystem(boolean dlrEnabled, String dlr, String pending, String selected,
                                      String routed, boolean active) throws Exception {
        var config = config(Map.of(
                "sendium.dlr.persistence.enabled", Boolean.toString(dlrEnabled),
                "sendium.dlr.storage.backend", dlr,
                "sendium.message.pending.backend", pending,
                "sendium.message.router-queue.backend", selected,
                "sendium.message.routed-work.backend", routed));

        assertThat(config.getValue("quarkus.datasource.sendium.active", Boolean.class)).isEqualTo(active);
        assertThat(config.getValue("quarkus.flyway.sendium.active", Boolean.class)).isEqualTo(active);
        assertThat(config.getValue("quarkus.flyway.sendium.migrate-at-start", Boolean.class)).isEqualTo(active);
    }

    @Test
    void commonMigrationOwnsOneSchemaAndHistory() throws Exception {
        var config = config(Map.of());
        assertThat(config.getValue("quarkus.flyway.sendium.schemas", String.class)).isEqualTo("sendium");
        assertThat(config.getValue("quarkus.flyway.sendium.default-schema", String.class)).isEqualTo("sendium");
        assertThat(config.getValue("quarkus.flyway.sendium.table", String.class)).isEqualTo("flyway_schema_history");
        assertThat(config.getValue("quarkus.flyway.sendium.locations", String.class))
                .isEqualTo("db/sendium/postgresql");
    }

    @Test
    void embeddedApplicationWithoutEitherSubsystemKeepsDatasourceInactive() throws Exception {
        var config = new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(CORE.toUri().toURL(), 100)).build();
        assertThat(config.getValue("quarkus.datasource.sendium.active", Boolean.class)).isFalse();
    }

    @Test
    void allFourPostgresqlProfilesAreAvailable() {
        assertThat(new MessageStorageProfile("postgresql", "memory", "memory").toString()).isEqualTo("postgresql/memory/memory");
        assertThat(new MessageStorageProfile("postgresql", "postgresql", "memory").toString()).isEqualTo("postgresql/postgresql/memory");
        assertThat(new MessageStorageProfile("postgresql", "memory", "postgresql").toString()).isEqualTo("postgresql/memory/postgresql");
        assertThat(new MessageStorageProfile("postgresql", "postgresql", "postgresql").toString()).isEqualTo("postgresql/postgresql/postgresql");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                new MessageStorageProfile("postgresql", "file", "postgresql"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupportedProfile");
    }

    @ParameterizedTest
    @ValueSource(strings = {"datasource", "flyway", "migration"})
    @SuppressWarnings("unchecked")
    void inactiveSharedDatabaseOrMigrationCannotFallBack(String disabled) {
        var sources = mock(InjectableInstance.class, RETURNS_DEEP_STUBS);
        when(sources.getHandle().getBean().isActive()).thenReturn(!disabled.equals("datasource"));
        var settings = new SmallRyeConfigBuilder()
                .withDefaultValue("quarkus.flyway.sendium.active", Boolean.toString(!disabled.equals("flyway")))
                .withDefaultValue("quarkus.flyway.sendium.migrate-at-start", Boolean.toString(!disabled.equals("migration"))).build();
        assertThatThrownBy(() -> StandaloneOutboundPipeline.coordinator(
                new MessageStorageProfile("postgresql", "memory", "memory"), settings, null,
                (Instance<ManagedDlrStorage>) mock(Instance.class), (InjectableInstance<AgroalDataSource>) sources))
                .hasMessageContaining("sharedDatasourceOrMigrationInactive").hasMessageContaining("fallback:none");
        verify(sources, never()).get();
    }

    private static SmallRyeConfig config(Map<String, String> overrides) throws Exception {
        return new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(CORE.toUri().toURL(), 90),
                        new PropertiesConfigSource(APP.toUri().toURL(), 100),
                        new PropertiesConfigSource(overrides, "overrides", 400)).build();
    }
}
