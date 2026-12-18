# Configuration Reference

This page summarizes runtime configuration files, application paths, environment variables, and API discovery endpoints.

## Runtime Configuration Paths

By default, Sendium reads these files relative to the application working directory:

| Property | Default | Description |
| :--- | :--- | :--- |
| `smsg.routing.file.path` | `conf/routingTable.conf` | Routing rules file. |
| `smsg.properties.file.path` | `conf/smsg.properties` | Worker and SMPP configuration file. |
| `smsg.credentials.file.path` | `conf/credentials.yml` | HTTP and SMPP credential file. |

In the Docker image, the working directory is `/work`, so the default configuration directory is `/work/conf`.

## Docker Images

| Image | Runtime |
| :--- | :--- |
| `cytechmobile/sendium:latest` | JVM image based on Eclipse Temurin 25 JRE. |
| `cytechmobile/sendium:latest-native` | Native executable image. |

## Important Files

| File | Description |
| :--- | :--- |
| `credentials.yml` | Authentication profiles for HTTP and SMPP clients. |
| `smsg.properties` | Worker definitions, SMPP server/client configuration, retry behavior, logging-related worker settings. |
| `routingTable.conf` | Routing tables and rules used to select workers. |

## Simulated outbound delivery (test only)

The opt-in `simulator` worker accepts SMS without contacting a provider and
generates synthetic final DLRs through the normal DLR pipeline. It does **not**
send real SMS, verify upstream connectivity, or model handset delivery.

In `conf/smsg.properties`:

```properties
outSms.instance.demo.type=simulator
outSms.instance.demo.enable=true
outSms.instance.demo.outcome=delivered
outSms.instance.demo.generateDlrs=true
outSms.instance.demo.tps=10
```

Add `demo::default:` to your existing `[MESSAGE]` routing table **instead of**
the real provider route for the test traffic. Preserve the normal DLR route to
your SMPP server; do not route DLR messages to the simulator.

| Worker property | Default | Meaning |
| :--- | :--- | :--- |
| `outcome` | `delivered` | Fixed final result: `delivered`, `failed`, or `expired` (case-insensitive). |
| `generateDlrs` | `true` | Generate a receipt only if the submitting client requested one. `false` also skips correlation storage, so it does not leave waiting DLR records. |
| `tps` | `0` | Existing worker rate limit; `0` means unlimited. |

Invalid outcomes/booleans reject worker initialization rather than falling back.
The worker emits an explicit simulation warning when configured. Existing worker
pause, thread count and filter controls remain available. Outcome and receipt
settings are snapshotted per submission, so later edits do not change an in-flight
handoff retry.

Use the normal HTTP callback or SMPP receipt-request options and enable Sendium
DLR persistence as described in [DLR persistence](13-dlr-persistence.md). Both
PostgreSQL and file storage use the same simulator path. The simulator first waits
for correlation acceptance, then resolves the synthetic result. Failed handoffs
retain pending SMS ownership and retry without counting another simulated send;
once the DLR state is committed, the DLR backend owns callback retries or receipts
for disconnected SMPP clients. Crash recovery remains at least once, not exactly once.

There is no configurable receipt delay or random outcome. One simulated request
represents one logical routed SMS; long-message SMPP segmentation is not modeled.
Provider request metrics identify this traffic as `simulator.demo`; acceptance is
always synthetic provider acceptance, even when the later final DLR is failed or
expired. Do not mix these figures with real-provider delivery statistics.
No simulator is enabled by default and Quick Start configuration is unchanged.

## Common Docker Environment Variables

| Variable | Example | Description |
| :--- | :--- | :--- |
| `QUARKUS_LOG_LEVEL` | `INFO` | Root Quarkus log level. |
| `LOG_LEVEL` | `INFO` | Sendium package log level. |
| `QUARKUS_LOG_CONSOLE_ENABLE` | `false` | Enables or disables console logging. |
| `QUARKUS_LOG_FILE_ENABLE` | `true` | Enables or disables file logging. |
| `QUARKUS_LOG_FILE_PATH` | `/work/logs/smsg.log` | Main application log path. |
| `QUARKUS_LOG_FILE_SMPPCLIENT_PATH` | `/work/logs/smppclient.log` | SMPP client log path. |
| `QUARKUS_LOG_FILE_SMPPSERVER_PATH` | `/work/logs/smppserver.log` | SMPP server log path. |
| `QUARKUS_HTTP_ACCESS_LOG_ENABLE` | `true` | Enables HTTP access logging. |
| `QUARKUS_HTTP_ACCESS_LOG_DIRECTORY` | `/work/logs` | HTTP access log directory. |

## Outbound Message Storage Profile

The standalone application reads these global, startup-only settings from Quarkus configuration
(`application.properties`, JVM `-D` properties, or the environment). They are not hot-reloaded worker
settings in `smsg.properties`.

| Property | Environment variable | Default |
| :--- | :--- | :--- |
| `sendium.message.accepted.backend` | `SENDIUM_MESSAGE_ACCEPTED_BACKEND` | `memory` |
| `sendium.message.provider-correlation.backend` | `SENDIUM_MESSAGE_PROVIDER_CORRELATION_BACKEND` | `memory` |
| `sendium.message.file.path` | `SENDIUM_MESSAGE_FILE_PATH` | Required for file storage |
| `sendium.message.postgresql.enabled` | `SENDIUM_MESSAGE_POSTGRESQL_ENABLED` | `false` |
| `sendium.message.accepted.capacity` | `SENDIUM_MESSAGE_ACCEPTED_CAPACITY` | `10000` for memory |
| `sendium.message.accepted.poll-batch-size` | `SENDIUM_MESSAGE_ACCEPTED_POLL_BATCH_SIZE` | `1` |
| `sendium.message.selection-batch-size` | `SENDIUM_MESSAGE_SELECTION_BATCH_SIZE` | `100` |

Set a worker's backend in `smsg.properties` with `outSms.instance.<name>.queue.backend`.
Valid backend values are `memory`, `file`, and `postgresql`. Batch sizes and memory capacity
must be positive. See [Standalone Outbound Storage](14-outbound-storage.md) for datasource settings
and persistence behavior.
See [Outbound Message Storage](14-outbound-storage.md).

The producer and startup observer live only in `sendium-app`. Embedding `sendium-core` does not
activate this validation, configure an outbound coordinator, or enforce the standalone profile list.
Embedding applications own their assembly. Outbound message selectors do not change the independently
configured DLR subsystem below.

## PostgreSQL Receipt Snapshot Metrics

| Property | Environment variable | Default |
| :--- | :--- | :--- |
| `sendium.metrics.storage.enabled` | `SENDIUM_METRICS_STORAGE_ENABLED` | `true` |
| `sendium.metrics.storage.interval` | `SENDIUM_METRICS_STORAGE_INTERVAL` | `60s` |
| `sendium.metrics.storage.timeout` | `SENDIUM_METRICS_STORAGE_TIMEOUT` | `2s` |
| `sendium.metrics.storage.max-rows` | `SENDIUM_METRICS_STORAGE_MAX_ROWS` | `100000` |

The single `enabled` switch defaults to `true` and controls only receipt snapshot reads from the managed DLR backend (PostgreSQL or file). Set it to `false` and restart to stop those reads. Admission and provider event counters and normal processing are unchanged. Receipt collection only exists when the managed DLR persistence subsystem is configured. It reads at most `max-rows + 1` statuses and publishes complete counts only within the budget; disabled, failed, over-budget, uninitialized or stale snapshots are NaN, not zero.

Interval must be at least 1 second, query timeout a positive whole-second duration and row budget between 1 and 2147483646. These settings require restart. For PostgreSQL, timeout applies to the JDBC statement; connection acquisition retains the existing shared datasource limit (5 seconds by default). For file storage, it is an elapsed deadline that interrupts the snapshot query. No overlapping collection runs or scrape-triggered SQL are used. Memory occupancy stays live rather than following the refresh interval. See [Monitoring And Observability](08-monitoring-observability.md#storage-collection-controls-and-availability) for availability signals, cost limitations and shared-store deployment guidance.

## DLR Storage Environment Variables

| Variable | Default | Description |
| :--- | :--- | :--- |
| `SENDIUM_DLR_STORAGE_BACKEND` | `postgresql` | Startup-only DLR backend: `postgresql` or `file`. Other values fail startup. |
| `SENDIUM_DLR_STORAGE_FILE_PATH` | None | Required for `file`: a local directory exclusively owned by one Sendium process, separate from the pending SMS path. |
| `SENDIUM_DLR_STORAGE_FILE_FAILED_RETENTION` | `7D` | File backend: positive retention of finally failed deliveries, measured from the failure. |
| `SENDIUM_DLR_POSTGRESQL_JDBC_URL` | Empty | PostgreSQL JDBC URL. |
| `SENDIUM_DLR_POSTGRESQL_USERNAME` | Empty | PostgreSQL role name when required by the database authentication method. |
| `SENDIUM_DLR_POSTGRESQL_PASSWORD` | Empty | PostgreSQL password when required; provide through an access-controlled environment or secret. |
| `SENDIUM_DLR_POSTGRESQL_POOL_MIN_SIZE` | `0` | Minimum datasource pool size. |
| `SENDIUM_DLR_POSTGRESQL_POOL_MAX_SIZE` | `10` | Maximum datasource pool size. |
| `SENDIUM_DLR_POSTGRESQL_ACQUISITION_TIMEOUT` | `5S` | Maximum wait for a pooled connection. |
| `SENDIUM_DLR_DELIVERY_CLAIM_DURATION` | `5M` | Lease duration for an active HTTP or SMPP DLR delivery attempt. |
| `SENDIUM_DLR_BATCH_SIZE` | `100` | Maximum provider outcomes/receipt events per batch transaction (1–1,000). |
| `SENDIUM_DLR_BATCH_MAX_DELAY` | `500ms` | Positive maximum batch collection wait; full batches flush earlier. Database/backlog waiting is additional. |
| `SENDIUM_DLR_BATCH_QUEUE_CAPACITY` | `10000` | Positive bound on provider events queued, persisting or completing per process. |

PostgreSQL is the default DLR persistence backend, and startup is fail-closed. Startup requires a valid datasource URL and any username, password, certificates, or tokens required by the database authentication method; a bare launch fails rather than falling back to local or in-memory storage. Selecting `file` leaves the PostgreSQL datasource and migration inactive and requires only the file path. File storage is limited to one process and has documented corruption limits; PostgreSQL is recommended for critical or high-volume DLR production. See [DLR Persistence](13-dlr-persistence.md) for the complete durability contract.

### Core Embedding

`sendium.dlr.persistence.enabled` is a build-time setting. The `sendium-core` module leaves it undefined, which means disabled; the standalone `sendium-app` sets it to `true`.

When disabled, Sendium does not create its DLR services, PostgreSQL datasource, Flyway migration, or storage readiness check. Submissions are still accepted and routed, but no gateway DLR state is stored and Sendium emits no delivery receipts of its own. An application that embeds `sendium-core` must declare the property as `true` before Quarkus augmentation to opt into the complete DLR subsystem, then provide the PostgreSQL settings above or select the file backend. The claim duration is configured with `sendium.dlr.delivery-claim-duration`. Enabled persistence is fail-closed at startup, but HTTP and downstream SMPP ingress remain database-independent at runtime. If PostgreSQL is unavailable when an upstream provider outcome arrives, the outbound message is not resubmitted and its later receipt may be unresolvable.

## Logs

| Log | Description |
| :--- | :--- |
| `smsg.log` | Main application log. |
| `smppclient.log` | SMPP client connection and message activity. |
| `smppserver.log` | SMPP server bind, session, and message activity. |
| `httpapi.log` | HTTP API access log when file logging is enabled. |

`httpapi.log` records the HTTP method, request path, protocol, response status, bytes sent, response time, referer, and user agent by default. It intentionally omits the query string because the Kannel-compatible `/sendsms` API carries credentials, phone numbers, callback URLs, and message text in query parameters.

If you customize `quarkus.http.access-log.pattern`, avoid `%r`, `%q`, `%{QUERY_STRING}`, and `%{q,...}` unless the resulting logs are treated as sensitive data.

Worker diagnostic flags such as `log.pdus`, `log.bytes`, `print.msgs`, `print.resps`, and `print.mos` are disabled by default. Enabling them can write SMPP credentials, phone numbers, provider identifiers, callback URLs, and message bodies to logs.

Lifecycle trace logs use `operation|status|field:value` and are controlled by `message.trace.mode`. The default `necessary` mode keeps `submitMessage|accepted`, `submitToProvider|submitted`, `receiveDlr|processed`, and `deliverToClient|sent`; use `off` to disable all message-flow logs or `all` to include route/enqueue/response/retry detail. Internal event identifiers and filtering behavior are unchanged.

## OpenAPI

When the HTTP server is running, Sendium exposes:

| Endpoint | Description |
| :--- | :--- |
| `/swagger-ui` | Interactive Swagger UI. |
| `/openapi.json` | OpenAPI JSON document. |
| `/q/health/ready` | Readiness status and selected DLR storage availability. |
| `/q/metrics` | Prometheus metrics, including DLR storage and datasource metrics. |

## Related Documentation

- [Docker Deployment](02-docker-deployment.md)
- [Authentication and Security](03-auth-security.md)
- [SMPP Configuration](04-smpp-configuration.md)
- [Routing Engine](05-routing-engine.md)
- [DLR Persistence](13-dlr-persistence.md)
- [Outbound Message Storage](14-outbound-storage.md)
