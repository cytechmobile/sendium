package gr.cytech.sendium.app.storage;

import io.smallrye.config.SmallRyeConfigBuilder;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MessageStorageProfileTest {
    @Test
    void missingSelectorsUseMemoryDefaults() {
        assertThat(profile(Map.of()).toString()).isEqualTo("memory/memory/memory");
    }

    @Test
    void explicitMemoryIsAccepted() {
        assertThat(profile(Map.of(
                MessageStorageProfile.PENDING_BACKEND, "memory",
                MessageStorageProfile.ROUTER_BACKEND, "memory",
                MessageStorageProfile.ROUTED_BACKEND, "memory")))
                .isEqualTo(new MessageStorageProfile("memory", "memory", "memory"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file/memory/memory", "file/file/memory", "file/memory/file", "file/file/file",
        "postgresql/memory/memory", "postgresql/postgresql/memory", "postgresql/memory/postgresql", "postgresql/postgresql/postgresql"})
    void acceptsDurablePendingProfiles(String value) {
        var stages = value.split("/");
        assertThat(profile(Map.of(MessageStorageProfile.PENDING_BACKEND, stages[0],
                MessageStorageProfile.ROUTER_BACKEND, stages[1], MessageStorageProfile.ROUTED_BACKEND, stages[2])).toString())
                .isEqualTo(value);
    }

    @ParameterizedTest
    @MethodSource("unsupportedProfiles")
    void rejectsEveryUnimplementedCombination(String pending, String router, String routed) {
        assertThatThrownBy(() -> profile(Map.of(
                MessageStorageProfile.PENDING_BACKEND, pending,
                MessageStorageProfile.ROUTER_BACKEND, router,
                MessageStorageProfile.ROUTED_BACKEND, routed)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason:unsupportedProfile")
                .hasMessageContaining("supported:memory/memory/memory,file/memory/memory")
                .hasMessageContaining(MessageStorageProfile.PENDING_BACKEND)
                .hasMessageContaining(MessageStorageProfile.ROUTER_BACKEND)
                .hasMessageContaining(MessageStorageProfile.ROUTED_BACKEND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "disk", "MEMORY"})
    void explicitInvalidValuesNeverUseTheDefault(String value) {
        for (String key : List.of(MessageStorageProfile.PENDING_BACKEND,
                MessageStorageProfile.ROUTER_BACKEND, MessageStorageProfile.ROUTED_BACKEND)) {
            assertThatThrownBy(() -> profile(Map.of(key, value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason:unsupportedProfile");
        }
    }

    private static Stream<Arguments> unsupportedProfiles() {
        List<String> backends = List.of("memory", "file", "postgresql");
        return backends.stream().flatMap(pending -> backends.stream().flatMap(router -> backends.stream()
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("memory", "memory", "memory")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("file", "memory", "memory")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("file", "file", "memory")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("file", "memory", "file")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("file", "file", "file")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("postgresql", "memory", "memory")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("postgresql", "postgresql", "memory")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("postgresql", "memory", "postgresql")))
                .filter(routed -> !List.of(pending, router, routed).equals(List.of("postgresql", "postgresql", "postgresql")))
                .map(routed -> Arguments.of(pending, router, routed))));
    }

    private static MessageStorageProfile profile(Map<String, String> settings) {
        var config = new SmallRyeConfigBuilder().withSources(new ConfigSource() {
            @Override
            public Map<String, String> getProperties() {
                return settings;
            }

            @Override
            public Set<String> getPropertyNames() {
                return settings.keySet();
            }

            @Override
            public String getValue(String propertyName) {
                return settings.get(propertyName);
            }

            @Override
            public String getName() {
                return "profile-test";
            }
        }).build();
        return new StandaloneMessageStorage().profile(config);
    }
}
