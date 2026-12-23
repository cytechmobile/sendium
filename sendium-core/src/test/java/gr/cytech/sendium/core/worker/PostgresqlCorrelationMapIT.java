package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlCorrelationMapIT {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine");
    private static final PGSimpleDataSource DATA_SOURCE = new PGSimpleDataSource();
    private static final Instant ACCEPTED_AT = Instant.parse("2026-12-14T12:30:45.123456Z");

    @BeforeAll
    static void migrateSchema() {
        POSTGRESQL.start();
        DATA_SOURCE.setUrl(POSTGRESQL.getJdbcUrl());
        DATA_SOURCE.setUser(POSTGRESQL.getUsername());
        DATA_SOURCE.setPassword(POSTGRESQL.getPassword());
        Flyway.configure().dataSource(DATA_SOURCE).schemas("sendium_outbound")
                .locations("classpath:db/sendium-outbound/postgresql").load().migrate();
    }

    @AfterAll
    static void stopPostgresql() {
        POSTGRESQL.stop();
    }

    @Test
    void mappingSurvivesRestartWithOriginalMetadata() {
        var first = new Key("carrier_a", "same-id");
        var second = new Key("carrier_b", "same-id");
        var http = correlation(DlrReturnMetadata.httpJson("tenant", "sender", "recipient", "https://example.test/dlr"));
        var smpp = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        var map = reopen(ACCEPTED_AT);
        map.put(first, http);
        map.put(second, smpp);

        var reopened = reopen(ACCEPTED_AT.plusSeconds(5));
        assertThat(reopened.find(first)).contains(http);
        assertThat(reopened.find(second)).contains(smpp);
    }

    @Test
    void earlyLookupWaitsForCommitAndCloseDrainsRemainingWrites() throws Exception {
        var first = new Key("async", "first");
        var second = new Key("async", "second");
        var mapping = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        try (var map = reopen(ACCEPTED_AT); var reader = Executors.newSingleThreadExecutor()) {
            assertThat(map.find(first)).isEmpty();
            try (var lock = DATA_SOURCE.getConnection(); var statement = lock.createStatement()) {
                lock.setAutoCommit(false);
                statement.execute("LOCK TABLE sendium_outbound.provider_correlation IN SHARE MODE");
                var firstWrite = map.putAsync(first, mapping).toCompletableFuture();
                map.putAsync(second, mapping);

                var reading = new CountDownLatch(1);
                var lookup = reader.submit(() -> {
                    reading.countDown();
                    return map.find(first);
                });
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> lookup.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertThat(firstWrite).isNotDone();

                lock.commit();
                assertThat(lookup.get(5, TimeUnit.SECONDS)).contains(mapping);
                firstWrite.get(5, TimeUnit.SECONDS);
            }
        }
        try (var reopened = reopen(ACCEPTED_AT)) {
            assertThat(reopened.find(second)).contains(mapping);
        }
    }

    @Test
    void deletedAndExpiredMappingsAreNotResolvedAfterRestart() {
        var expires = new Key("expiry", "expires");
        var removed = new Key("expiry", "removed");
        var mapping = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        var map = reopen(ACCEPTED_AT);
        map.put(expires, mapping);
        map.put(removed, mapping);
        map.remove(removed, mapping);

        var expiresAt = ACCEPTED_AT.plus(ProviderCorrelationMap.RETENTION);
        var beforeExpiry = reopen(expiresAt.minusSeconds(1));
        assertThat(beforeExpiry.find(removed)).isEmpty();
        assertThat(beforeExpiry.find(expires)).contains(mapping);
        assertThat(reopen(expiresAt).find(expires)).isEmpty();
    }

    @Test
    void removingObservedMappingDoesNotRemoveReplacement() {
        var key = new Key("replacement", "id");
        var original = correlation(DlrReturnMetadata.smpp("account", "old", "sender", "recipient"));
        var replacement = new Correlation(original.sourceId(),
                DlrReturnMetadata.smpp("account", "new", "sender", "recipient"), original.acceptedAt());
        var map = reopen(ACCEPTED_AT);
        map.put(key, original);
        var observed = map.find(key).orElseThrow();
        reopen(ACCEPTED_AT).put(key, replacement);

        map.remove(key, observed);
        assertThat(map.find(key)).contains(replacement);
        map.remove(key, replacement);
        assertThat(map.find(key)).isEmpty();
    }

    private static PostgresqlProviderCorrelationMap reopen(Instant now) {
        return new PostgresqlProviderCorrelationMap(DATA_SOURCE, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static Correlation correlation(DlrReturnMetadata metadata) {
        return new Correlation(UUID.randomUUID().toString(), metadata, ACCEPTED_AT);
    }
}
