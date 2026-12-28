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

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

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
        var third = new Key("async", "third");
        var mapping = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        try (var map = reopen(ACCEPTED_AT); var reader = Executors.newSingleThreadExecutor()) {
            assertThat(map.find(first)).isEmpty();
            try (var lock = DATA_SOURCE.getConnection(); var statement = lock.createStatement()) {
                lock.setAutoCommit(false);
                statement.execute("LOCK TABLE sendium_outbound.provider_correlation IN SHARE MODE");
                var firstWrite = map.putAsync(first, mapping).toCompletableFuture();
                map.putAsync(second, mapping);
                map.putAsync(third, mapping);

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
            assertThat(reopened.find(third)).contains(mapping);
        }
    }

    @Test
    void rejectedBatchRollsBackValidMappings() {
        var valid = new Key("batch", "valid");
        var invalid = new Key("batch", "invalid");
        var mapping = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        var invalidMapping = new Correlation("invalid-uuid", mapping.returnMetadata(), mapping.acceptedAt());
        try (var map = reopen(ACCEPTED_AT)) {
            assertThatThrownBy(() -> map.putBatch(List.of(Map.entry(valid, mapping), Map.entry(invalid, invalidMapping))))
                    .isInstanceOf(JdbcProviderCorrelationMap.StorageFailure.class);
            assertThat(map.find(valid)).isEmpty();
        }
    }

    @Test
    void retriesThroughOutageWithoutRejectingBacklog() throws Exception {
        var unavailable = new AtomicBoolean(true);
        var failedConnections = new CountDownLatch(3);
        var dataSource = new PGSimpleDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                if (unavailable.get()) {
                    failedConnections.countDown();
                    throw new SQLTransientConnectionException("Database unavailable", "08006");
                }
                return DATA_SOURCE.getConnection();
            }
        };
        var clock = Clock.fixed(ACCEPTED_AT, ZoneOffset.UTC);
        var mapping = correlation(DlrReturnMetadata.smpp("account", "system", "sender", "recipient"));
        var invalidMapping = new Correlation("invalid-uuid", mapping.returnMetadata(), mapping.acceptedAt());
        var writes = new ArrayList<CompletableFuture<Void>>();
        try (var map = new PostgresqlProviderCorrelationMap(dataSource, clock)) {
            for (int id = 0; id < 600; id++) {
                writes.add(map.putAsync(new Key("outage", Integer.toString(id)), mapping).toCompletableFuture());
            }
            var invalid = map.putAsync(new Key("outage", "invalid"), invalidMapping).toCompletableFuture();
            var afterInvalid = new Key("outage", "after-invalid");
            writes.add(map.putAsync(afterInvalid, mapping).toCompletableFuture());

            assertThat(failedConnections.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(writes).allSatisfy(write -> assertThat(write).isNotDone());
            unavailable.set(false);

            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
            assertThatThrownBy(invalid::join).hasCauseInstanceOf(JdbcProviderCorrelationMap.StorageFailure.class);
            assertThat(map.find(afterInvalid)).contains(mapping);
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
